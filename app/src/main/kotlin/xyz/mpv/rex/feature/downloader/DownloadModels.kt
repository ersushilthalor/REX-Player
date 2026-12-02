package xyz.mpv.rex.feature.downloader

import kotlinx.serialization.Serializable
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

const val DEFAULT_YOUTUBE_USER_AGENT =
  "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

@Serializable
data class VideoFormatOption(
  val itag: Int,
  val label: String,
  val subLabel: String,
  val mimeType: String,
  val qualityLabel: String,
  val width: Int? = null,
  val height: Int? = null,
  val fps: Int? = null,
  val bitrate: Long? = null,
  val contentLengthBytes: Long? = null,
  val videoUrl: String,
  val audioUrl: String? = null,
  val isAudioOnly: Boolean = false,
  val needsMuxing: Boolean = false,
  val containerExtension: String = "mp4",
  val audioItag: Int? = null,
  val hasSignatureCipher: Boolean = false,
  val nParameterDeciphered: Boolean = false,
  val poTokenApplied: Boolean = false,
  val expiresAtEpochSeconds: Long? = null,
  val audioExpiresAtEpochSeconds: Long? = null,
)

@Serializable
data class ExtractedVideoInfo(
  val videoId: String,
  val sourceUrl: String,
  val title: String,
  val channel: String,
  val durationSeconds: Long,
  val thumbnailUrl: String?,
  val formats: List<VideoFormatOption>,
  val userAgent: String = DEFAULT_YOUTUBE_USER_AGENT,
  val playerClient: String = "",
  val clientName: String = "",
  val clientVersion: String = "",
  val sendBrowserHeaders: Boolean = false,
  val visitorData: String? = null,
  val poTokenApplied: Boolean = false,
  val streamValidated: Boolean = false,
  val diagnosticSummary: String? = null,
)

@Serializable
enum class DownloadStatus {
  QUEUED,
  DOWNLOADING,
  MUXING,
  COMPLETED,
  FAILED,
  CANCELLED,
}

@Serializable
data class DownloadTask(
  val id: String,
  val videoId: String,
  val title: String,
  val channel: String,
  val thumbnailUrl: String?,
  val qualityLabel: String,
  val formatSubLabel: String,
  val videoUrl: String,
  val audioUrl: String? = null,
  val isAudioOnly: Boolean = false,
  val needsMuxing: Boolean = false,
  val containerExtension: String = "mp4",
  val totalBytes: Long = 0L,
  val downloadedBytes: Long = 0L,
  val speedBytesPerSec: Long = 0L,
  val status: DownloadStatus = DownloadStatus.QUEUED,
  val outputUri: String? = null,
  val outputFileName: String? = null,
  val errorMessage: String? = null,
  val createdAtMs: Long = System.currentTimeMillis(),
  // Keep the client identity used to extract YouTube's temporary media URLs.
  val userAgent: String = DEFAULT_YOUTUBE_USER_AGENT,
  // Default keeps older persisted download history backward-compatible.
  val playerClient: String = "",
  val itag: Int = 0,
  val audioItag: Int? = null,
  val clientName: String = "",
  val clientVersion: String = "",
  val sendBrowserHeaders: Boolean = false,
  val visitorData: String? = null,
  val poTokenApplied: Boolean = false,
  val hasSignatureCipher: Boolean = false,
  val videoExpiresAtEpochSeconds: Long? = null,
  val audioExpiresAtEpochSeconds: Long? = null,
) {
  val progressFraction: Float
    get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

enum class Http403Diagnosis(val description: String, val isTerminalAuthOrPolicy: Boolean) {
  EXPIRED_URL("Signed media URL expired", false),
  MISSING_OR_INVALID_PO_TOKEN("Missing or rejected GVS PO token", false),
  SIGNATURE_OR_N_CIPHER_FAILURE("Signature or n-parameter challenge failed", false),
  CLIENT_POLICY_REJECTED("Player client rejected by media server", false),
  AUTH_OR_AGE_RESTRICTED("Video requires sign-in, age verification, or unavailable PO token", true),
  REGIONAL_OR_IP_BLOCK("Blocked by regional or IP restriction", false),
  UNKNOWN("HTTP access rejected", false),
}

data class StreamProbeResult(
  val isDownloadable: Boolean,
  val httpStatus: Int,
  val contentLengthBytes: Long? = null,
  val contentType: String? = null,
  val sanitizedResponseBody: String? = null,
  val diagnosis: Http403Diagnosis? = null,
  val finalUrlHost: String? = null,
)

object YouTubeUrlUtils {
  private val SENSITIVE_PARAM_KEYS = setOf(
    "sig", "lsig", "s", "pot", "po_token", "signature", "key", "ip", "ipbits", "sparams", "ei", "mh", "mm", "mn", "ms", "mv", "mvi", "pl", "initcwndbps", "lmt", "txp"
  )

  fun parseQueryParams(url: String): Map<String, String> {
    val rawQuery = runCatching { URI(url).rawQuery }.getOrNull() ?: return emptyMap()
    if (rawQuery.isBlank()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (pair in rawQuery.split('&')) {
      if (pair.isBlank()) continue
      val idx = pair.indexOf('=')
      if (idx > 0) {
        val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
        val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
        result[k] = v
      } else {
        result[pair] = ""
      }
    }
    return result
  }

  fun parseRawQueryParams(rawQuery: String?): Map<String, String> {
    if (rawQuery.isNullOrBlank()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (pair in rawQuery.split('&')) {
      if (pair.isBlank()) continue
      val idx = pair.indexOf('=')
      if (idx > 0) {
        result[pair.substring(0, idx)] = pair.substring(idx + 1)
      } else {
        result[pair] = ""
      }
    }
    return result
  }

  fun replaceOrAddQueryParam(url: String, key: String, value: String): String {
    val qIdx = url.indexOf('?')
    if (qIdx == -1) {
      return "$url?${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
    }
    val base = url.substring(0, qIdx)
    val fragmentIdx = url.indexOf('#', qIdx)
    val rawQuery = if (fragmentIdx >= 0) url.substring(qIdx + 1, fragmentIdx) else url.substring(qIdx + 1)
    val fragment = if (fragmentIdx >= 0) url.substring(fragmentIdx) else ""
    val encodedKey = URLEncoder.encode(key, "UTF-8")
    val encodedVal = URLEncoder.encode(value, "UTF-8")

    var replaced = false
    val parts = rawQuery.split('&').filter { it.isNotBlank() }.map { pair ->
      val eq = pair.indexOf('=')
      val k = if (eq > 0) pair.substring(0, eq) else pair
      if (k == key || k == encodedKey) {
        replaced = true
        "$encodedKey=$encodedVal"
      } else {
        pair
      }
    }.toMutableList()

    if (!replaced) {
      parts.add("$encodedKey=$encodedVal")
    }
    return "$base?${parts.joinToString("&")}$fragment"
  }

  fun parseExpirationEpochSeconds(url: String): Long? =
    parseRawQueryParams(runCatching { URI(url).rawQuery }.getOrNull())["expire"]?.toLongOrNull()

  fun isUrlExpired(url: String, nowEpochSeconds: Long = System.currentTimeMillis() / 1000L, skewSeconds: Long = 30L): Boolean {
    val expire = parseExpirationEpochSeconds(url) ?: return false
    return nowEpochSeconds >= (expire - skewSeconds)
  }

  fun sanitizeUrlForLog(url: String): String {
    return runCatching {
      val uri = URI(url)
      val host = uri.host ?: "unknown-host"
      val path = uri.path ?: ""
      val params = parseRawQueryParams(uri.rawQuery)
      val safeSummary = buildList {
        params["itag"]?.let { add("itag=$it") }
        params["c"]?.let { add("c=$it") }
        params["expire"]?.let { add("expire=$it") }
        params["clen"]?.let { add("clen=$it") }
        add("hasN=${params.containsKey("n")}")
        add("hasPot=${params.containsKey("pot")}")
        add("hasSig=${params.containsKey("sig") || params.containsKey("signature") || params.containsKey("lsig")}")
      }
      "https://$host$path?[${safeSummary.joinToString(",")}]"
    }.getOrElse { "[invalid-url]" }
  }

  fun sanitizeResponseSnippet(raw: String?, maxLen: Int = 280): String {
    if (raw.isNullOrBlank()) return ""
    var cleaned = raw
      .replace(Regex("""https?://[^\s"'<>]+"""), "[URL_REDACTED]")
      .replace(Regex("""(?i)(pot|poToken|sig|lsig|cookie|set-cookie|authorization|visitorData)\s*[:=]\s*[^\s,;}"']+"""), "$1=[REDACTED]")
      .replace(Regex("""[\r\n\t]+"""), " ")
      .trim()
    if (cleaned.length > maxLen) {
      cleaned = cleaned.take(maxLen) + "…"
    }
    return cleaned
  }
}
