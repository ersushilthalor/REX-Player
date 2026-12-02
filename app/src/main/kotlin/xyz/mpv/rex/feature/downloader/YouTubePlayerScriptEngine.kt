package xyz.mpv.rex.feature.downloader

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

data class WatchPageContext(
  val videoId: String,
  val visitorData: String? = null,
  val signatureTimestamp: Int? = null,
  val playerJsUrl: String? = null,
  val playerResponseJson: JsonObject? = null,
  val cookies: String? = null,
)

data class DecipheredStreamUrl(
  val url: String,
  val signatureDeciphered: Boolean = false,
  val nDeciphered: Boolean = false,
)

class YouTubePlayerScriptEngine(
  private val okHttpClient: OkHttpClient,
  private val json: Json,
  private val jsEvaluator: YouTubeJsEvaluator? = null,
) {
  companion object {
    private const val TAG = "YtScriptEngine"
    private const val DESKTOP_WATCH_USER_AGENT =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

    private val JS_URL_REGEX = Regex("""["']jsUrl["']\s*:\s*["']([^"']+base\.js)["']""")
    private val SCRIPT_SRC_JS_REGEX = Regex("""src=["'](/s/player/[^"']+base\.js)["']""")
    private val STS_REGEX = Regex("""["']STS["']\s*:\s*(\d+)""")
    private val VISITOR_DATA_REGEX = Regex("""["']visitorData["']\s*:\s*["']([^"']+)["']""")
  }

  sealed interface SigOperation {
    data object Reverse : SigOperation
    data class Splice(val count: Int) : SigOperation
    data class Swap(val index: Int) : SigOperation
  }

  data class ParsedSigProgram(
    val operations: List<SigOperation>,
    val rawJsSnippet: String? = null,
    val functionCallTemplate: String? = null,
  ) {
    fun execute(signature: String): String {
      val chars = signature.toCharArray().toMutableList()
      for (op in operations) {
        when (op) {
          SigOperation.Reverse -> chars.reverse()
          is SigOperation.Splice -> {
            val removeCount = op.count.coerceIn(0, chars.size)
            repeat(removeCount) { chars.removeAt(0) }
          }
          is SigOperation.Swap -> {
            if (chars.isNotEmpty()) {
              val idx = ((op.index % chars.size) + chars.size) % chars.size
              val tmp = chars[0]
              chars[0] = chars[idx]
              chars[idx] = tmp
            }
          }
        }
      }
      return String(chars.toCharArray())
    }
  }

  private data class CachedPlayerScript(
    val jsUrl: String,
    val rawJs: String,
    val signatureTimestamp: Int?,
    val sigProgram: ParsedSigProgram?,
    val nFunctionWrapperJs: String?,
    val nFunctionName: String?,
  )

  private val scriptCache = ConcurrentHashMap<String, CachedPlayerScript>()
  private val nParamCache = ConcurrentHashMap<String, String>()

  fun fetchWatchPageContext(videoId: String): WatchPageContext? {
    return runCatching {
      val request = Request.Builder()
        .url("https://www.youtube.com/watch?v=$videoId&hl=en&bpctr=9999999999&has_verified=1")
        .header("User-Agent", DESKTOP_WATCH_USER_AGENT)
        .header("Accept-Language", "en-US,en;q=0.9")
        .build()

      okHttpClient.newCall(request).execute().use { response ->
        if (!response.isSuccessful) {
          Log.w(TAG, "Watch page HTTP ${response.code} for video=$videoId")
          return@use null
        }
        val html = response.body.string()
        val rawCookies = response.headers("Set-Cookie")
          .mapNotNull { it.substringBefore(';').trim().takeIf { c -> c.contains('=') } }
          .joinToString("; ")
          .ifBlank { null }

        val rawJsUrl = JS_URL_REGEX.find(html)?.groupValues?.getOrNull(1)
          ?: SCRIPT_SRC_JS_REGEX.find(html)?.groupValues?.getOrNull(1)
        val normalizedJsUrl = rawJsUrl?.let { path ->
          val unescaped = path.replace("\\/", "/")
          if (unescaped.startsWith("http")) unescaped else "https://www.youtube.com$unescaped"
        }
        val sts = STS_REGEX.find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val visitorData = VISITOR_DATA_REGEX.find(html)?.groupValues?.getOrNull(1)
        val playerJson = extractInitialPlayerResponse(html)

        WatchPageContext(
          videoId = videoId,
          visitorData = visitorData,
          signatureTimestamp = sts,
          playerJsUrl = normalizedJsUrl,
          playerResponseJson = playerJson,
          cookies = rawCookies,
        )
      }
    }.onFailure { e ->
      Log.w(TAG, "Failed to fetch watch context for video=$videoId: ${e.javaClass.simpleName}")
    }.getOrNull()
  }

  fun extractInitialPlayerResponse(html: String): JsonObject? {
    val markers = listOf(
      "var ytInitialPlayerResponse = ",
      "window[\"ytInitialPlayerResponse\"] = ",
      "ytInitialPlayerResponse = ",
    )
    for (marker in markers) {
      val idx = html.indexOf(marker)
      if (idx >= 0) {
        val jsonStart = idx + marker.length
        val extracted = extractBalancedJson(html, jsonStart) ?: continue
        val parsed = runCatching { json.parseToJsonElement(extracted).jsonObject }.getOrNull()
        if (parsed != null) return parsed
      }
    }
    return null
  }

  suspend fun decipherStreamFormat(
    directUrl: String?,
    signatureCipher: String?,
    playerJsUrl: String?,
    applyNDecipher: Boolean,
  ): DecipheredStreamUrl? {
    var workingUrl: String
    var sigDeciphered = false

    if (!directUrl.isNullOrBlank()) {
      workingUrl = directUrl
    } else if (!signatureCipher.isNullOrBlank()) {
      val cipherParams = parseSignatureCipher(signatureCipher)
      val baseUrl = cipherParams["url"] ?: return null
      val scrambledSig = cipherParams["s"]
      val sp = cipherParams["sp"].takeIf { !it.isNullOrBlank() } ?: "sig"

      if (scrambledSig.isNullOrBlank()) {
        workingUrl = baseUrl
      } else {
        val script = playerJsUrl?.let { getOrFetchPlayerScript(it) }
        val decodedSig = if (script != null) {
          decipherSignature(scrambledSig, script)
        } else {
          null
        }
        if (decodedSig.isNullOrBlank()) {
          Log.w(TAG, "Unable to decipher signatureCipher (scriptLoaded=${script != null})")
          return null
        }
        workingUrl = YouTubeUrlUtils.replaceOrAddQueryParam(baseUrl, sp, decodedSig)
        sigDeciphered = true
      }
    } else {
      return null
    }

    var nDeciphered = false
    if (applyNDecipher && playerJsUrl != null) {
      val nVal = YouTubeUrlUtils.parseQueryParams(workingUrl)["n"]
      if (!nVal.isNullOrBlank()) {
        val transformedN = decipherNParameter(nVal, playerJsUrl)
        if (!transformedN.isNullOrBlank() && transformedN != nVal) {
          workingUrl = YouTubeUrlUtils.replaceOrAddQueryParam(workingUrl, "n", transformedN)
          nDeciphered = true
        }
      }
    }

    return DecipheredStreamUrl(
      url = workingUrl,
      signatureDeciphered = sigDeciphered,
      nDeciphered = nDeciphered,
    )
  }

  fun parseSignatureCipher(cipherText: String): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    for (pair in cipherText.split('&')) {
      if (pair.isBlank()) continue
      val idx = pair.indexOf('=')
      if (idx > 0) {
        val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
        val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
        result[k] = v
      }
    }
    return result
  }

  private fun getOrFetchPlayerScript(jsUrl: String): CachedPlayerScript? {
    scriptCache[jsUrl]?.let { return it }
    return runCatching {
      val req = Request.Builder()
        .url(jsUrl)
        .header("User-Agent", DESKTOP_WATCH_USER_AGENT)
        .build()
      okHttpClient.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) return@use null
        val js = resp.body.string()
        val sts = Regex("""signatureTimestamp\s*:\s*(\d+)""").find(js)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val sigProg = parseSignatureProgram(js)
        val nPair = extractNFunctionCode(js)
        CachedPlayerScript(
          jsUrl = jsUrl,
          rawJs = js,
          signatureTimestamp = sts,
          sigProgram = sigProg,
          nFunctionWrapperJs = nPair?.first,
          nFunctionName = nPair?.second,
        ).also { scriptCache[jsUrl] = it }
      }
    }.onFailure { e ->
      Log.w(TAG, "Failed to fetch player script: ${e.javaClass.simpleName}")
    }.getOrNull()
  }

  fun parseSignatureProgram(playerJs: String): ParsedSigProgram? {
    // Pattern 1: Standard function(a){a=a.split("");XX.yy(a,N);...return a.join("")}
    val funcPatterns = listOf(
      Regex("""([a-zA-Z0-9_$]+)\s*=\s*function\(\s*([a-zA-Z0-9_$]+)\s*\)\s*\{\s*\2\s*=\s*\2\.split\(\s*""\s*\)\s*;([^}]+)\breturn\s+\2\.join\(\s*""\s*\)\s*\}"""),
      Regex("""function\s+([a-zA-Z0-9_$]+)\(\s*([a-zA-Z0-9_$]+)\s*\)\s*\{\s*\2\s*=\s*\2\.split\(\s*""\s*\)\s*;([^}]+)\breturn\s+\2\.join\(\s*""\s*\)\s*\}"""),
    )

    for (regex in funcPatterns) {
      val match = regex.find(playerJs) ?: continue
      val funcName = match.groupValues[1]
      val body = match.groupValues[3]
      val callRegex = Regex("""([a-zA-Z0-9_$]+)\.([a-zA-Z0-9_$]+)\([^,)]+(?:,\s*(\d+))?\)""")
      val calls = callRegex.findAll(body).toList()
      if (calls.isEmpty()) continue

      val helperName = calls.first().groupValues[1]
      val helperAssignRegex = Regex("""(?:^|\b(?:var|let|const)\s+|[,;]\s*)${Regex.escape(helperName)}\s*=\s*\{""")
      val helperAssignMatch = helperAssignRegex.find(playerJs) ?: continue
      val helperBraceIdx = playerJs.indexOf('{', helperAssignMatch.range.first)
      val helperObjectLiteral = extractBalancedJson(playerJs, helperBraceIdx) ?: continue
      val helperBody = helperObjectLiteral.substring(1, helperObjectLiteral.length - 1)

      val opMap = parseHelperObjectOperations(helperBody)
      val ops = calls.mapNotNull { call ->
        val method = call.groupValues[2]
        val arg = call.groupValues.getOrNull(3)?.toIntOrNull() ?: 0
        when (opMap[method]) {
          "reverse" -> SigOperation.Reverse
          "splice" -> SigOperation.Splice(arg)
          "swap" -> SigOperation.Swap(arg)
          else -> null
        }
      }
      if (ops.size == calls.size && ops.isNotEmpty()) {
        val snippet = "var $helperName={$helperBody};var $funcName=function(a){a=a.split(\"\");$body return a.join(\"\")};"
        return ParsedSigProgram(
          operations = ops,
          rawJsSnippet = snippet,
          functionCallTemplate = funcName,
        )
      }
    }
    return null
  }

  private fun parseHelperObjectOperations(helperBody: String): Map<String, String> {
    val map = mutableMapOf<String, String>()
    val methodRegex = Regex("""([a-zA-Z0-9_$]+)\s*(?::\s*function)?\s*\([^)]*\)\s*\{([^}]*)\}""")
    for (m in methodRegex.findAll(helperBody)) {
      val name = m.groupValues[1]
      val body = m.groupValues[2]
      when {
        body.contains(".reverse()") -> map[name] = "reverse"
        body.contains(".splice(") -> map[name] = "splice"
        body.contains("%") || body.contains("length") -> map[name] = "swap"
      }
    }
    return map
  }

  private suspend fun decipherSignature(scrambledSig: String, script: CachedPlayerScript): String? {
    val program = script.sigProgram ?: return null
    if (program.operations.isNotEmpty()) {
      return program.execute(scrambledSig)
    }
    val snippet = program.rawJsSnippet
    val fnName = program.functionCallTemplate
    if (snippet != null && fnName != null && jsEvaluator != null) {
      val escaped = scrambledSig.replace("\\", "\\\\").replace("\"", "\\\"")
      return jsEvaluator.evaluateScript("$snippet return $fnName(\"$escaped\");")
    }
    return null
  }

  private fun extractNFunctionCode(playerJs: String): Pair<String, String>? {
    // Classic & ES6 patterns: .get("n"))&&(b=FUNC(b) or String.fromCharCode enhanced_except_
    val nCallRegex = Regex("""\.get\("n"\)\)&&\([a-zA-Z0-9_$]+=([a-zA-Z0-9_$]+)(?:\[(\d+)\])?\(""")
    val match = nCallRegex.find(playerJs)
    if (match != null) {
      var targetName = match.groupValues[1]
      val arrIndex = match.groupValues.getOrNull(2)?.toIntOrNull()
      if (arrIndex != null) {
        val arrMatch = Regex("""(?:var|let|const)\s+${Regex.escape(targetName)}\s*=\s*\[([^\]]+)\]""").find(playerJs)
        val items = arrMatch?.groupValues?.getOrNull(1)?.split(',')?.map { it.trim() }.orEmpty()
        targetName = items.getOrNull(arrIndex) ?: targetName
      }
      val fnAssignRegex = Regex("""(?:function\s+)?${Regex.escape(targetName)}\s*(?:=\s*function)?\(""")
      val fnMatch = fnAssignRegex.find(playerJs)
      if (fnMatch != null) {
        val fnAssignIdx = fnMatch.range.first
        val braceStart = playerJs.indexOf('{', fnAssignIdx)
        val fnBody = extractBalancedJson(playerJs, braceStart)
        if (fnBody != null) {
          val header = playerJs.substring(fnAssignIdx, braceStart)
          val code = if (header.trimStart().startsWith("function")) "$header$fnBody;" else "var $header$fnBody;"
          return Pair(code, targetName)
        }
      }
    }
    return null
  }

  private suspend fun decipherNParameter(nValue: String, playerJsUrl: String): String? {
    val cacheKey = "$playerJsUrl|$nValue"
    nParamCache[cacheKey]?.let { return it }

    val script = getOrFetchPlayerScript(playerJsUrl) ?: return null
    val fnJs = script.nFunctionWrapperJs ?: return null
    val fnName = script.nFunctionName ?: return null
    val evaluator = jsEvaluator ?: return null

    val escaped = nValue.replace("\\", "\\\\").replace("\"", "\\\"")
    val result = evaluator.evaluateScript("$fnJs return $fnName(\"$escaped\");")
    if (!result.isNullOrBlank() && !result.startsWith("enhanced_except_")) {
      nParamCache[cacheKey] = result
      return result
    }
    return null
  }

  fun extractBalancedJson(source: String, startIndex: Int): String? {
    if (startIndex < 0 || startIndex >= source.length || source[startIndex] != '{') return null
    var depth = 0
    var inString = false
    var escaped = false
    for (i in startIndex until source.length) {
      val ch = source[i]
      if (inString) {
        if (escaped) {
          escaped = false
        } else if (ch == '\\') {
          escaped = true
        } else if (ch == '"') {
          inString = false
        }
      } else {
        when (ch) {
          '"' -> inString = true
          '{' -> depth++
          '}' -> {
            depth--
            if (depth == 0) {
              return source.substring(startIndex, i + 1)
            }
          }
        }
      }
    }
    return null
  }
}
