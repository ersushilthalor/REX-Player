package xyz.mpv.rex.feature.downloader

import androidx.annotation.Keep
import android.annotation.SuppressLint
import android.content.Context
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Inbuilt Android WebView bridge providing:
 * 1. V8 JavaScript evaluation for YouTube player deciphering (`n` and `sig` functions).
 * 2. Legitimate on-device Web BotGuard PO-token acquisition without external apps.
 */
class AndroidWebViewYouTubeBridge(
  private val context: Context,
) : YouTubeJsEvaluator, YouTubePoTokenProvider {

  companion object {
    private const val TAG = "YtWebViewBridge"
    private const val JS_TIMEOUT_MS = 5_000L
    private const val PO_TOKEN_TIMEOUT_MS = 12_000L
    private const val SESSION_TTL_MS = 20 * 60 * 1000L
  }

  private val jsMutex = Mutex()
  private val poTokenMutex = Mutex()
  private val sessionCache = ConcurrentHashMap<String, PoTokenSession>()

  private fun hasAndroidMainLooper(): Boolean =
    runCatching { Looper.getMainLooper() != null }.getOrDefault(false)

  override suspend fun evaluateScript(scriptCode: String): String? {
    if (!hasAndroidMainLooper()) return null

    return jsMutex.withLock {
      withTimeoutOrNull(JS_TIMEOUT_MS) {
        withContext(Dispatchers.Main) {
          var webView: WebView? = null
          try {
            val deferred = CompletableDeferred<String?>()
            webView = WebView(context).apply {
              settings.javaScriptEnabled = true
              settings.allowFileAccess = false
              settings.allowContentAccess = false
            }
            val wrapped = "(function(){try{var r=(function(){$scriptCode})();return r==null?null:String(r);}catch(e){return '__ERR__:'+e.message;}})();"
            webView.evaluateJavascript(wrapped) { raw ->
              val unquoted = unquoteJsResult(raw)
              if (unquoted != null && unquoted.startsWith("__ERR__:")) {
                Log.w(TAG, "JS evaluation error: ${YouTubeUrlUtils.sanitizeResponseSnippet(unquoted)}")
                deferred.complete(null)
              } else {
                deferred.complete(unquoted)
              }
            }
            deferred.await()
          } catch (e: Throwable) {
            Log.w(TAG, "WebView JS evaluation unavailable: ${e.javaClass.simpleName}")
            null
          } finally {
            runCatching {
              webView?.stopLoading()
              webView?.destroy()
            }
          }
        }
      }
    }
  }

  override suspend fun acquireSession(
    videoId: String,
    userAgent: String,
    forceRefresh: Boolean,
  ): PoTokenResult {
    if (!hasAndroidMainLooper()) {
      return PoTokenResult.Unavailable("On-device WebView runtime is not available in this environment.")
    }

    if (!forceRefresh) {
      sessionCache[videoId]?.takeIf { it.isFresh(SESSION_TTL_MS) }?.let { cached ->
        Log.i(TAG, "Reusing cached BotGuard session for video=$videoId (poTokenAvailable=true)")
        return PoTokenResult.Available(cached)
      }
    }

    return poTokenMutex.withLock {
      if (!forceRefresh) {
        sessionCache[videoId]?.takeIf { it.isFresh(SESSION_TTL_MS) }?.let { cached ->
          return@withLock PoTokenResult.Available(cached)
        }
      }

      val acquired = runWebViewBotGuardSession(videoId, userAgent)
      if (acquired != null && acquired.poToken.isNotBlank()) {
        sessionCache[videoId] = acquired
        Log.i(
          TAG,
          "Acquired BotGuard PO token session for video=$videoId " +
            "(visitorDataPresent=${!acquired.visitorData.isNullOrBlank()}, " +
            "capturedItags=${acquired.capturedMediaUrls.keys})",
        )
        PoTokenResult.Available(acquired)
      } else {
        PoTokenResult.Unavailable(
          "Could not obtain a valid YouTube BotGuard PO token for this session."
        )
      }
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private suspend fun runWebViewBotGuardSession(
    videoId: String,
    userAgent: String,
  ): PoTokenSession? = withTimeoutOrNull(PO_TOKEN_TIMEOUT_MS) {
    withContext(Dispatchers.Main) {
      var webView: WebView? = null
      val resultDeferred = CompletableDeferred<PoTokenSession?>()
      val capturedMediaUrls = ConcurrentHashMap<Int, String>()
      val capturedPoToken = java.util.concurrent.atomic.AtomicReference<String?>(null)
      val capturedVisitorData = java.util.concurrent.atomic.AtomicReference<String?>(null)
      val capturedPlayerJson = java.util.concurrent.atomic.AtomicReference<String?>(null)

      fun maybeComplete() {
        val pot = capturedPoToken.get()
        if (!pot.isNullOrBlank() && !resultDeferred.isCompleted) {
          val cookieHeader = runCatching {
            CookieManager.getInstance().getCookie("https://www.youtube.com")
          }.getOrNull()
          resultDeferred.complete(
            PoTokenSession(
              poToken = pot,
              visitorData = capturedVisitorData.get(),
              cookies = cookieHeader,
              userAgent = userAgent,
              playerResponseJson = capturedPlayerJson.get(),
              capturedMediaUrls = capturedMediaUrls.toMap(),
            )
          )
        }
      }

      try {
        CookieManager.getInstance().setAcceptCookie(true)
        val bridge = @Keep object {
          @Keep
          @JavascriptInterface
          fun onPlayerRequest(poToken: String?, visitorData: String?) {
            if (!visitorData.isNullOrBlank()) capturedVisitorData.set(visitorData)
            if (!poToken.isNullOrBlank()) {
              capturedPoToken.set(poToken)
              maybeComplete()
            }
          }

          @Keep
          @JavascriptInterface
          fun onPlayerResponse(rawJson: String?) {
            if (!rawJson.isNullOrBlank() && rawJson.contains("streamingData")) {
              capturedPlayerJson.set(rawJson)
            }
          }
        }

        webView = WebView(context).apply {
          settings.javaScriptEnabled = true
          settings.domStorageEnabled = true
          settings.mediaPlaybackRequiresUserGesture = false
          settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
          settings.userAgentString = userAgent
          addJavascriptInterface(bridge, "RexYtBridge")
          webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
              super.onPageStarted(view, url, favicon)
              view?.evaluateJavascript(INJECTED_HOOK_JS, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
              super.onPageFinished(view, url)
              view?.evaluateJavascript(INJECTED_HOOK_JS, null)
            }

            override fun shouldInterceptRequest(
              view: WebView?,
              request: WebResourceRequest?,
            ): WebResourceResponse? {
              val reqUri = request?.url ?: return null
              val urlStr = reqUri.toString()
              val host = reqUri.host?.lowercase().orEmpty()

              if (host.contains("googlevideo.com") && urlStr.contains("videoplayback")) {
                val pot = reqUri.getQueryParameter("pot")
                val itag = reqUri.getQueryParameter("itag")?.toIntOrNull()
                if (itag != null) {
                  capturedMediaUrls[itag] = urlStr
                }
                if (!pot.isNullOrBlank()) {
                  capturedPoToken.set(pot)
                  maybeComplete()
                }
                // Abort heavy media byte transfers in the background WebView.
                return WebResourceResponse(
                  "application/octet-stream",
                  null,
                  ByteArrayInputStream(ByteArray(0)),
                )
              }
              return null
            }
          }
          loadUrl("https://m.youtube.com/watch?v=$videoId&hl=en")
        }

        resultDeferred.await()
      } catch (e: Throwable) {
        Log.w(TAG, "WebView BotGuard session error: ${e.javaClass.simpleName}")
        null
      } finally {
        runCatching {
          webView?.stopLoading()
          webView?.removeJavascriptInterface("RexYtBridge")
          webView?.destroy()
        }
      }
    }
  }

  private fun unquoteJsResult(raw: String?): String? {
    if (raw == null || raw == "null") return null
    return runCatching {
      Json.parseToJsonElement("{\"v\":$raw}")
        .jsonObject["v"]
        ?.jsonPrimitive
        ?.contentOrNull
        ?.takeIf { it != "null" }
    }.getOrElse {
      raw.trim('"')
    }
  }

  private val INJECTED_HOOK_JS = """
    (function() {
      if (window.__rexHookInstalled) return;
      window.__rexHookInstalled = true;
      function inspectBody(body) {
        if (!body || typeof body !== 'string') return;
        try {
          var obj = JSON.parse(body);
          var vd = obj && obj.context && obj.context.client && obj.context.client.visitorData;
          var pot = obj && obj.serviceIntegrityDimensions && obj.serviceIntegrityDimensions.poToken;
          if (vd || pot) {
            window.RexYtBridge.onPlayerRequest(pot || '', vd || '');
          }
        } catch (_) {}
      }
      var origFetch = window.fetch;
      if (origFetch) {
        window.fetch = function(input, init) {
          var url = (typeof input === 'string') ? input : (input && input.url) || '';
          if (url.indexOf('/youtubei/v1/player') !== -1 && init && init.body) {
            inspectBody(init.body);
          }
          return origFetch.apply(this, arguments).then(function(resp) {
            if (url.indexOf('/youtubei/v1/player') !== -1 && resp && resp.clone) {
              resp.clone().text().then(function(t) {
                if (t && t.indexOf('streamingData') !== -1) {
                  window.RexYtBridge.onPlayerResponse(t);
                }
              }).catch(function(){});
            }
            return resp;
          });
        };
      }
      var origSend = XMLHttpRequest.prototype.send;
      var origOpen = XMLHttpRequest.prototype.open;
      XMLHttpRequest.prototype.open = function(method, url) {
        this.__rexUrl = url || '';
        return origOpen.apply(this, arguments);
      };
      XMLHttpRequest.prototype.send = function(body) {
        if (this.__rexUrl && this.__rexUrl.indexOf('/youtubei/v1/player') !== -1) {
          inspectBody(body);
          this.addEventListener('load', function() {
            if (this.responseText && this.responseText.indexOf('streamingData') !== -1) {
              window.RexYtBridge.onPlayerResponse(this.responseText);
            }
          });
        }
        return origSend.apply(this, arguments);
      };
    })();
  """.trimIndent()
}
