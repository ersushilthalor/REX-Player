package xyz.mpv.rex.feature.downloader

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class YouTubeDownloaderPipelineTest {

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  @Test
  fun urlUtils_sanitizesSensitiveTokensCookiesAndFullUrls() {
    val secretUrl =
      "https://rr3---sn-test.googlevideo.com/videoplayback?itag=137&c=TVHTML5&expire=1999999999&clen=252700000&n=abc123&pot=MY_SUPER_SECRET_PO_TOKEN&sig=MY_SECRET_SIGNATURE"
    val sanitized = YouTubeUrlUtils.sanitizeUrlForLog(secretUrl)

    assertTrue(sanitized.contains("rr3---sn-test.googlevideo.com/videoplayback"))
    assertTrue(sanitized.contains("itag=137"))
    assertTrue(sanitized.contains("c=TVHTML5"))
    assertTrue(sanitized.contains("hasPot=true"))
    assertTrue(sanitized.contains("hasSig=true"))
    assertFalse("PO token must never be logged", sanitized.contains("MY_SUPER_SECRET_PO_TOKEN"))
    assertFalse("Signature must never be logged", sanitized.contains("MY_SECRET_SIGNATURE"))

    val rawError =
      "Access denied for https://rr1.googlevideo.com/videoplayback?pot=SECRET_POT cookie: SID=SECRET_COOKIE authorization=BearerXYZ"
    val sanitizedBody = YouTubeUrlUtils.sanitizeResponseSnippet(rawError)
    assertFalse(sanitizedBody.contains("googlevideo.com"))
    assertFalse(sanitizedBody.contains("SECRET_COOKIE"))
    assertFalse(sanitizedBody.contains("BearerXYZ"))
    assertTrue(sanitizedBody.contains("[URL_REDACTED]"))
  }

  @Test
  fun urlUtils_replacesQueryParamsAndDetectsExpiration() {
    val url = "https://example.googlevideo.com/videoplayback?itag=140&n=OLD_N&expire=1000"
    val updated = YouTubeUrlUtils.replaceOrAddQueryParam(url, "n", "NEW_N")
    val withPot = YouTubeUrlUtils.replaceOrAddQueryParam(updated, "pot", "TOKEN123")

    val parsed = YouTubeUrlUtils.parseQueryParams(withPot)
    assertEquals("NEW_N", parsed["n"])
    assertEquals("TOKEN123", parsed["pot"])
    assertEquals("140", parsed["itag"])

    assertTrue(YouTubeUrlUtils.isUrlExpired(withPot, nowEpochSeconds = 1000L))
    assertTrue(YouTubeUrlUtils.isUrlExpired(withPot, nowEpochSeconds = 975L, skewSeconds = 30L))
    assertFalse(YouTubeUrlUtils.isUrlExpired(withPot, nowEpochSeconds = 900L, skewSeconds = 30L))
  }

  @Test
  fun scriptEngine_parsesSignatureCipherAndExecutesReverseSpliceSwap() = runBlocking {
    val fakePlayerJs = """
      var Xy={
        a:function(a){a.reverse()},
        b:function(a,b){a.splice(0,b)},
        c:function(a,b){var c=a[0];a[0]=a[b%a.length];a[b%a.length]=c}
      };
      DecSig=function(a){a=a.split("");Xy.c(a,2);Xy.a(a);Xy.b(a,1);return a.join("")};
      var nFuncs=[DecN];
      DecN=function(a){return a+"_ok"};
      if(e.get("n"))&&(b=nFuncs[0](b));
    """.trimIndent()

    val client = OkHttpClient.Builder()
      .addInterceptor(
        Interceptor { chain ->
          val url = chain.request().url.toString()
          val body = when {
            url.endsWith("base.js") -> fakePlayerJs
            else -> ""
          }
          Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(if (body.isNotEmpty()) 200 else 404)
            .message("OK")
            .body(body.toResponseBody("application/javascript".toMediaType()))
            .build()
        }
      )
      .build()

    val fakeEvaluator = object : YouTubeJsEvaluator {
      override suspend fun evaluateScript(scriptCode: String): String {
        assertTrue(scriptCode.contains("DecN"))
        return "DECIPHERED_N_VALUE"
      }
    }

    val engine = YouTubePlayerScriptEngine(client, json, fakeEvaluator)
    val sigProg = engine.parseSignatureProgram(fakePlayerJs)
    assertNotNull("parseSignatureProgram returned null for fakePlayerJs", sigProg)
    val cipher = "s=ABCDEF&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fitag%3D137%26n%3DSCRAMBLED_N"
    val result = engine.decipherStreamFormat(
      directUrl = null,
      signatureCipher = cipher,
      playerJsUrl = "https://www.youtube.com/s/player/test/base.js",
      applyNDecipher = true,
    )

    assertNotNull("decipherStreamFormat returned null (sigProg=$sigProg)", result)
    assertTrue(result!!.signatureDeciphered)
    assertTrue(result.nDeciphered)

    // Trace "ABCDEF": swap(2) -> "CBADEF", reverse -> "FEDABC", splice(1) -> "EDABC"
    val params = YouTubeUrlUtils.parseQueryParams(result.url)
    assertEquals("EDABC", params["sig"])
    assertEquals("DECIPHERED_N_VALUE", params["n"])
  }

  @Test
  fun extractor_rotatesClients_acquiresPoTokenOn403_filtersDrm_andRespectsHeaderProfiles() = runBlocking {
    val playerCalls = mutableListOf<Pair<String, String?>>()
    val cdnCalls = mutableListOf<Triple<String, Boolean, String?>>()
    val futureExpire = (System.currentTimeMillis() / 1000L) + 21600L

    val mockInterceptor = Interceptor { chain ->
      val req = chain.request()
      val url = req.url.toString()

      when {
        url.contains("/watch?v=") -> {
          val html = """
            <html><head>
            <script src="/s/player/test123/base.js"></script>
            </head><body>
            <script>ytcfg.set({"STS":20786,"visitorData":"VISITOR_123"});</script>
            </body></html>
          """.trimIndent()
          Response.Builder()
            .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(html.toResponseBody("text/html".toMediaType()))
            .build()
        }

        url.endsWith("base.js") -> {
          val js = """
            var H1={r:function(a){a.reverse()}};
            SigFn=function(a){a=a.split("");H1.r(a);return a.join("")};
          """.trimIndent()
          Response.Builder()
            .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(js.toResponseBody("application/javascript".toMediaType()))
            .build()
        }

        url.contains("/youtubei/v1/player") -> {
          val buf = Buffer()
          req.body?.writeTo(buf)
          val reqBody = buf.readUtf8()
          val clientName = Regex(""""clientName"\s*:\s*"([^"]+)"""").find(reqBody)?.groupValues?.get(1) ?: "UNKNOWN"
          val poToken = Regex(""""poToken"\s*:\s*"([^"]+)"""").find(reqBody)?.groupValues?.get(1)
          playerCalls.add(clientName to poToken)

          val base = "https://rr1.googlevideo.com/videoplayback?c=$clientName&expire=$futureExpire"
          val jsonPayload = if (clientName == "ANDROID_VR") {
            // ANDROID_VR returns formats whose CDN endpoint returns 403 (testing fallback)
            buildPlayerJson(
              videoUrl1080_60 = "$base&itag=299&clen=252700000&tag=vr403",
              videoUrl1080 = "$base&itag=137&clen=150000000&tag=vr403",
              videoUrl720 = "$base&itag=136&clen=80000000&tag=vr403",
              videoUrl480 = "$base&itag=135&clen=40000000&tag=vr403",
              videoUrl360 = "$base&itag=18&clen=20000000&tag=vr403",
              audioUrl140 = "$base&itag=140&clen=5000000&tag=vr403",
              useCipher = false,
            )
          } else {
            // TVHTML5 returns 403 without pot, and succeeds via alr redirect once pot is attached
            val suffix = if (poToken != null) "&tag=ok_pot" else "&tag=needs_pot"
            buildPlayerJson(
              videoUrl1080_60 = "$base&itag=299&clen=252700000$suffix",
              videoUrl1080 = "$base&itag=137&clen=150000000$suffix",
              videoUrl720 = "$base&itag=136&clen=80000000$suffix",
              videoUrl480 = "$base&itag=135&clen=40000000$suffix",
              videoUrl360 = "$base&itag=18&clen=20000000$suffix",
              audioUrl140 = "$base&itag=140&clen=5000000$suffix",
              useCipher = true,
            )
          }

          Response.Builder()
            .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(jsonPayload.toResponseBody("application/json".toMediaType()))
            .build()
        }

        url.contains("googlevideo.com/videoplayback") -> {
          val hasBrowserOrigin = req.header("Origin") != null && req.header("Referer") != null
          val pot = req.url.queryParameter("pot")
          val tag = req.url.queryParameter("tag")
          val c = req.url.queryParameter("c") ?: ""
          cdnCalls.add(Triple(c, hasBrowserOrigin, pot))

          // Native client ANDROID_VR must NEVER send browser Origin/Referer headers
          if (c == "ANDROID_VR") {
            assertFalse("ANDROID_VR must not send browser Origin/Referer", hasBrowserOrigin)
          } else if (c == "TVHTML5") {
            assertTrue("TVHTML5 must send browser Origin/Referer", hasBrowserOrigin)
          }

          when {
            tag == "vr403" || tag == "needs_pot" || pot != "VALID_BG_POT" -> {
              Response.Builder()
                .request(req).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
                .body("Forbidden".toResponseBody("text/plain".toMediaType()))
                .build()
            }
            url.contains("alr_done=1") -> {
              Response.Builder()
                .request(req).protocol(Protocol.HTTP_1_1).code(206).message("Partial Content")
                .header("Content-Range", "bytes 0-1023/252700000")
                .body(ByteArray(1024).toResponseBody("video/mp4".toMediaType()))
                .build()
            }
            else -> {
              // Simulate YouTube alr=yes redirect
              val redirected = "$url&alr_done=1"
              Response.Builder()
                .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(redirected.toResponseBody("text/plain".toMediaType()))
                .build()
            }
          }
        }

        else -> Response.Builder()
          .request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
          .body("".toResponseBody("text/plain".toMediaType()))
          .build()
      }
    }

    val okHttp = OkHttpClient.Builder().addInterceptor(mockInterceptor).build()
    val poAcquireCount = AtomicInteger(0)
    val fakePoProvider = object : YouTubePoTokenProvider {
      override suspend fun acquireSession(videoId: String, userAgent: String, forceRefresh: Boolean): PoTokenResult {
        poAcquireCount.incrementAndGet()
        return PoTokenResult.Available(
          PoTokenSession(
            poToken = "VALID_BG_POT",
            visitorData = "VISITOR_123",
            cookies = "CONSENT=YES+1",
            userAgent = userAgent,
          )
        )
      }
    }

    val scriptEngine = YouTubePlayerScriptEngine(okHttp, json)
    val extractor = YouTubeExtractor(okHttp, json, scriptEngine, fakePoProvider)

    val result = extractor.extract("https://youtu.be/2Jw3eHW99VM")
    assertTrue(
      "Extraction failed: ${result.exceptionOrNull()?.message} | playerCalls=$playerCalls | cdnCalls=$cdnCalls",
      result.isSuccess,
    )
    val info = result.getOrThrow()

    assertEquals("2Jw3eHW99VM", info.videoId)
    assertEquals("TV_HTML5", info.playerClient)
    assertTrue(info.streamValidated)
    assertTrue(info.poTokenApplied)
    assertEquals(1, poAcquireCount.get())

    // Ensure DRM format (itag 999) was filtered out and all 6 target formats exist with avc1/mp4a
    assertFalse(info.formats.any { it.itag == 999 })
    val labels = info.formats.map { it.label }
    assertTrue("Missing 1080p 60fps MP4 in $labels", labels.any { it == "1080p 60fps MP4" })
    assertTrue("Missing 1080p MP4 in $labels", labels.any { it == "1080p MP4" })
    assertTrue("Missing 720p MP4 in $labels", labels.any { it == "720p MP4" })
    assertTrue("Missing 480p MP4 in $labels", labels.any { it == "480p MP4" })
    assertTrue("Missing 360p MP4 in $labels", labels.any { it == "360p MP4" })
    assertTrue("Missing Audio Only (M4A) in $labels", labels.any { it == "Audio Only (M4A)" })

    // Verify 1080p60 chose avc1 (itag 299) over av01 (itag 399), and has deciphered signature
    val hd60 = info.formats.first { it.label == "1080p 60fps MP4" }
    assertEquals(299, hd60.itag)
    assertEquals(140, hd60.audioItag)
    assertTrue(hd60.hasSignatureCipher)
    assertTrue(hd60.poTokenApplied)
    assertEquals("DCB", YouTubeUrlUtils.parseQueryParams(hd60.videoUrl)["sig"])
  }

  @Test
  fun extractor_stopsAndFailsCleanlyWhenAllClientsRequireLogin() = runBlocking {
    val mockInterceptor = Interceptor { chain ->
      val req = chain.request()
      val body = when {
        req.url.toString().contains("/youtubei/v1/player") -> {
          """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in to confirm you’re not a bot"}}"""
        }
        else -> ""
      }
      Response.Builder()
        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()
    }
    val okHttp = OkHttpClient.Builder().addInterceptor(mockInterceptor).build()
    val extractor = YouTubeExtractor(okHttp, json, YouTubePlayerScriptEngine(okHttp, json), null)

    val result = extractor.extract("https://youtu.be/2Jw3eHW99VM")
    assertTrue("Must not falsely succeed when no downloadable formats exist", result.isFailure)
    assertTrue(result.exceptionOrNull()?.message?.contains("bot", ignoreCase = true) == true)

    assertTrue(
      extractor.diagnoseFailure(401, "https://rr1.googlevideo.com/videoplayback", null, false, false, "WEB").isTerminalAuthOrPolicy
    )
    assertEquals(
      Http403Diagnosis.MISSING_OR_INVALID_PO_TOKEN,
      extractor.diagnoseFailure(403, "https://rr1.googlevideo.com/videoplayback?c=IOS", "", false, false, "IOS"),
    )
  }

  @Test
  fun downloadTask_remainsBackwardCompatibleWithLegacyPersistedJson() {
    val legacyJson = """
      [{
        "id": "task-1",
        "videoId": "2Jw3eHW99VM",
        "title": "Sample Video",
        "channel": "Sample Channel",
        "thumbnailUrl": null,
        "qualityLabel": "1080p 60fps MP4",
        "formatSubLabel": "HD MP4",
        "videoUrl": "https://rr1.googlevideo.com/videoplayback?itag=299",
        "audioUrl": "https://rr1.googlevideo.com/videoplayback?itag=140",
        "isAudioOnly": false,
        "needsMuxing": true,
        "containerExtension": "mp4",
        "totalBytes": 252700000,
        "downloadedBytes": 0,
        "speedBytesPerSec": 0,
        "status": "FAILED"
      }]
    """.trimIndent()

    val decoded = json.decodeFromString<List<DownloadTask>>(legacyJson)
    assertEquals(1, decoded.size)
    assertEquals("2Jw3eHW99VM", decoded[0].videoId)
    assertEquals("", decoded[0].playerClient)
    assertEquals(0, decoded[0].itag)
    assertFalse(decoded[0].sendBrowserHeaders)
  }

  @Test
  fun liveTestVideo_2Jw3eHW99VM_extractsOrReportsGenuinePlayabilityStatusWithoutFalseSuccess() = runBlocking {
    val client = OkHttpClient.Builder()
      .connectTimeout(15, TimeUnit.SECONDS)
      .readTimeout(15, TimeUnit.SECONDS)
      .build()
    val extractor = YouTubeExtractor(client, json, YouTubePlayerScriptEngine(client, json), null)

    val result = extractor.extract("https://youtu.be/2Jw3eHW99VM", validateStreams = true)
    if (result.isSuccess) {
      val info = result.getOrThrow()
      assertTrue("Returned extraction must be stream-validated", info.streamValidated)
      val expectedLabels = listOf("1080p 60fps MP4", "1080p MP4", "720p MP4", "480p MP4", "360p MP4", "Audio Only (M4A)")
      for (label in expectedLabels) {
        val option = info.formats.firstOrNull { it.label == label } ?: continue
        val probe = extractor.probeStreamUrl(
          url = option.videoUrl,
          videoId = info.videoId,
          userAgent = info.userAgent,
          sendBrowserHeaders = info.sendBrowserHeaders,
          playerClient = info.playerClient,
          itag = option.itag,
          qualityLabel = option.label,
          hasSignatureCipher = option.hasSignatureCipher,
          nDeciphered = option.nParameterDeciphered,
          poTokenApplied = option.poTokenApplied,
        )
        assertTrue("Format $label failed media probe with HTTP ${probe.httpStatus} (${probe.diagnosis})", probe.isDownloadable)
      }
    } else {
      // On datacenter/CI IPs without residential cookies/WebView BotGuard, YouTube explicitly enforces LOGIN_REQUIRED/bot check;
      // verify we fail transparently rather than displaying broken 403 format metadata.
      val msg = result.exceptionOrNull()?.message.orEmpty()
      assertTrue("Unexpected blank failure message", msg.isNotBlank())
    }
  }

  private fun buildPlayerJson(
    videoUrl1080_60: String,
    videoUrl1080: String,
    videoUrl720: String,
    videoUrl480: String,
    videoUrl360: String,
    audioUrl140: String,
    useCipher: Boolean,
  ): String {
    fun streamEntry(
      itag: Int,
      mime: String,
      url: String,
      clen: Long,
      bitrate: Long,
      w: Int? = null,
      h: Int? = null,
      fps: Int? = null,
      qLabel: String? = null,
      drm: Boolean = false,
    ): String {
      val escapedMime = mime.replace("\"", "\\\"")
      val encodedUrl = java.net.URLEncoder.encode(url, "UTF-8")
      val urlField = if (useCipher) {
        """"signatureCipher": "s=BCD&sp=sig&url=$encodedUrl""""
      } else {
        """"url": "$url""""
      }
      val drmField = if (drm) ""","drmFamilies":["WIDEVINE"]""" else ""
      val dims = if (w != null && h != null) ""","width":$w,"height":$h,"fps":${fps ?: 30},"qualityLabel":"$qLabel"""" else ""
      return """{"itag":$itag,"mimeType":"$escapedMime","bitrate":$bitrate,"contentLength":"$clen"$dims$drmField,$urlField}"""
    }

    return """
      {
        "playabilityStatus": {"status": "OK"},
        "videoDetails": {
          "videoId": "2Jw3eHW99VM",
          "title": "Test 4K/1080p60 Video",
          "author": "TestChannel",
          "lengthSeconds": "300"
        },
        "streamingData": {
          "formats": [
            ${streamEntry(18, "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"", videoUrl360, 20_000_000L, 500_000L, 640, 360, 30, "360p")}
          ],
          "adaptiveFormats": [
            ${streamEntry(999, "video/mp4; codecs=\"avc1.640028\"", videoUrl1080_60, 250_000_000L, 6_000_000L, 1920, 1080, 60, "1080p60", drm = true)},
            ${streamEntry(399, "video/mp4; codecs=\"av01.0.09M.08\"", videoUrl1080_60, 210_000_000L, 5_000_000L, 1920, 1080, 60, "1080p60")},
            ${streamEntry(299, "video/mp4; codecs=\"avc1.64002A\"", videoUrl1080_60, 252_700_000L, 6_500_000L, 1920, 1080, 60, "1080p60")},
            ${streamEntry(137, "video/mp4; codecs=\"avc1.640028\"", videoUrl1080, 150_000_000L, 4_000_000L, 1920, 1080, 30, "1080p")},
            ${streamEntry(136, "video/mp4; codecs=\"avc1.4d401f\"", videoUrl720, 80_000_000L, 2_200_000L, 1280, 720, 30, "720p")},
            ${streamEntry(135, "video/mp4; codecs=\"avc1.4d401f\"", videoUrl480, 40_000_000L, 1_100_000L, 854, 480, 30, "480p")},
            ${streamEntry(134, "video/mp4; codecs=\"avc1.4d401e\"", videoUrl360, 20_000_000L, 600_000L, 640, 360, 30, "360p")},
            ${streamEntry(140, "audio/mp4; codecs=\"mp4a.40.2\"", audioUrl140, 5_000_000L, 128_000L)}
          ]
        }
      }
    """.trimIndent()
  }
}
