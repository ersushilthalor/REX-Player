package xyz.mpv.rex.feature.downloader

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.util.Locale

class YouTubeExtractor(
  private val okHttpClient: OkHttpClient,
  private val json: Json,
) {
  companion object {
    private const val TAG = "YouTubeExtractor"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{11}$")
    private const val WATCH_PAGE_USER_AGENT = DEFAULT_YOUTUBE_USER_AGENT
  }

  private data class ClientProfile(
    val name: String,
    val clientName: String,
    val clientVersion: String,
    val clientId: Int,
    val userAgent: String,
    val extraClientFields: Map<String, Any> = emptyMap(),
  )

  // Prefer the TV/VisionOS clients currently used by yt-dlp for unauthenticated
  // extraction. Mobile clients remain secondary fallbacks because YouTube's
  // media-server policies and available formats vary by player client.
  private val clientProfiles = listOf(
    // web_embedded is a useful fallback for media-server 403s seen with
    // mobile/legacy clients. Keep it first so new downloads avoid stale VR URLs.
    ClientProfile(
      name = "WEB_EMBEDDED",
      clientName = "WEB_EMBEDDED_PLAYER",
      clientVersion = "2.20260708.00.00",
      clientId = 56,
      userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.5 Safari/605.1.15,gzip(gfe)",
    ),
    ClientProfile(
      name = "TV_SAMSUNG",
      clientName = "TVHTML5",
      clientVersion = "5.20260707",
      clientId = 7,
      userAgent = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
      extraClientFields = mapOf(
        "deviceMake" to "Samsung",
        "deviceModel" to "UKS9800",
        "osName" to "Tizen",
        "osVersion" to "2.4.0",
      ),
    ),
    ClientProfile(
      name = "VISIONOS",
      clientName = "VISIONOS",
      clientVersion = "1.02",
      clientId = 101,
      userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
      extraClientFields = mapOf(
        "deviceMake" to "Apple",
        "deviceModel" to "RealityDevice17,1",
        "osName" to "visionOS",
        "osVersion" to "26.5.23O471",
      ),
    ),
    ClientProfile(
      name = "ANDROID",
      clientName = "ANDROID",
      clientVersion = "21.26.364",
      clientId = 3,
      userAgent = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
      extraClientFields = mapOf(
        "androidSdkVersion" to 30,
        "osName" to "Android",
        "osVersion" to "11",
      ),
    ),
    ClientProfile(
      name = "IOS",
      clientName = "IOS",
      clientVersion = "21.26.4",
      clientId = 5,
      userAgent = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
      extraClientFields = mapOf(
        "deviceMake" to "Apple",
        "deviceModel" to "iPhone16,2",
        "osName" to "iPhone",
        "osVersion" to "18.3.2.22D82",
      ),
    ),
    // Last-resort legacy client: it has been associated with intermittent
    // HTTP 403 responses and must never be the first extraction attempt.
    ClientProfile(
      name = "ANDROID_VR",
      clientName = "ANDROID_VR",
      clientVersion = "1.60.19",
      clientId = 28,
      userAgent = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
      extraClientFields = mapOf(
        "deviceMake" to "Oculus",
        "deviceModel" to "Quest 3",
        "androidSdkVersion" to 32,
        "osName" to "Android",
        "osVersion" to "12L",
      ),
    ),
  )

  fun extractVideoId(input: String): String? {
    val trimmed = input.trim()
    if (trimmed.isBlank()) return null
    if (VIDEO_ID_REGEX.matches(trimmed)) return trimmed

    return runCatching {
      val normalized = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
        trimmed
      } else {
        "https://$trimmed"
      }
      val uri = URI(normalized)
      val host = (uri.host ?: "").lowercase(Locale.ROOT)
      val path = uri.path ?: ""

      when {
        host.contains("youtu.be") -> {
          path.trim('/').split('/').firstOrNull()?.takeIf { VIDEO_ID_REGEX.matches(it) }
        }
        host.contains("youtube.com") || host.contains("youtube-nocookie.com") -> {
          val queryId = parseQueryParam(uri.rawQuery, "v")
          if (queryId != null && VIDEO_ID_REGEX.matches(queryId)) {
            return@runCatching queryId
          }
          val segments = path.trim('/').split('/')
          when {
            segments.size >= 2 && segments[0] in setOf("shorts", "live", "embed", "v") ->
              segments[1].takeIf { VIDEO_ID_REGEX.matches(it) }
            else -> null
          }
        }
        else -> null
      }
    }.getOrNull()
  }

  private fun parseQueryParam(rawQuery: String?, key: String): String? {
    if (rawQuery.isNullOrBlank()) return null
    return rawQuery.split('&').firstNotNullOfOrNull { pair ->
      val idx = pair.indexOf('=')
      if (idx > 0 && pair.substring(0, idx) == key) {
        pair.substring(idx + 1)
      } else {
        null
      }
    }
  }

  suspend fun extract(
    urlOrId: String,
    excludedProfiles: Set<String> = emptySet(),
  ): Result<ExtractedVideoInfo> = withContext(Dispatchers.IO) {
    val videoId = extractVideoId(urlOrId)
      ?: return@withContext Result.failure(IllegalArgumentException("Please enter a valid YouTube video or Shorts link."))

    var lastError: String? = null

    for (profile in clientProfiles.filterNot { it.name in excludedProfiles }) {
      try {
        val playerJson = fetchInnerTubePlayer(videoId, profile)
        if (playerJson != null) {
          val parsed = parsePlayerResponse(videoId, urlOrId, playerJson, profile.userAgent)
            ?.copy(playerClient = profile.name)
          if (parsed != null && parsed.formats.isNotEmpty()) {
            return@withContext Result.success(parsed)
          }
          val reason = playerJson["playabilityStatus"]?.jsonObject?.get("reason")?.jsonPrimitive?.contentOrNull
          if (!reason.isNullOrBlank()) {
            lastError = reason
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "Profile ${profile.name} extraction failed", e)
        lastError = e.localizedMessage
      }
    }

    // Only use the generic watch-page client for a fresh extraction. A download
    // retry must rotate to a different Innertube client, not recycle the same URL.
    if (excludedProfiles.isEmpty()) {
      try {
        val htmlPlayerJson = fetchWatchPagePlayerJson(videoId)
        if (htmlPlayerJson != null) {
          val parsed = parsePlayerResponse(videoId, urlOrId, htmlPlayerJson, WATCH_PAGE_USER_AGENT)
            ?.copy(playerClient = "WATCH_PAGE")
          if (parsed != null && parsed.formats.isNotEmpty()) {
            return@withContext Result.success(parsed)
          }
          val reason = htmlPlayerJson["playabilityStatus"]?.jsonObject?.get("reason")?.jsonPrimitive?.contentOrNull
          if (!reason.isNullOrBlank()) {
            lastError = reason
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "HTML fallback extraction failed", e)
        lastError = lastError ?: e.localizedMessage
      }
    }

    Result.failure(
      IllegalStateException(
        lastError ?: if (excludedProfiles.isNotEmpty()) {
          "YouTube did not provide a downloadable stream from the remaining player clients. The video may require a signed-in session or a PO token."
        } else {
          "Unable to fetch downloadable streams for this YouTube video."
        }
      )
    )
  }

  private fun fetchInnerTubePlayer(videoId: String, profile: ClientProfile): JsonObject? {
    val clientObj = JSONObject().apply {
      put("clientName", profile.clientName)
      put("clientVersion", profile.clientVersion)
      put("userAgent", profile.userAgent)
      put("hl", "en")
      put("gl", "US")
      profile.extraClientFields.forEach { (k, v) -> put(k, v) }
    }
    val payload = JSONObject().apply {
      put("videoId", videoId)
      put("contentCheckOk", true)
      put("racyCheckOk", true)
      val context = JSONObject().put("client", clientObj)
      if (profile.name == "WEB_EMBEDDED") {
        context.put(
          "thirdParty",
          JSONObject().put("embedUrl", "https://www.youtube.com/"),
        )
      }
      put("context", context)
    }

    val request = Request.Builder()
      .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
      .header("User-Agent", profile.userAgent)
      .header("X-YouTube-Client-Name", profile.clientId.toString())
      .header("X-YouTube-Client-Version", profile.clientVersion)
      .header("Content-Type", "application/json")
      .header("Origin", "https://www.youtube.com")
      .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
      .build()

    okHttpClient.newCall(request).execute().use { response ->
      if (!response.isSuccessful) {
        Log.w(TAG, "InnerTube ${profile.name} HTTP ${response.code}")
        return null
      }
      val body = response.body?.string() ?: return null
      return json.parseToJsonElement(body).jsonObject
    }
  }

  private fun fetchWatchPagePlayerJson(videoId: String): JsonObject? {
    val request = Request.Builder()
      .url("https://www.youtube.com/watch?v=$videoId&hl=en&bpctr=9999999999")
      .header("User-Agent", WATCH_PAGE_USER_AGENT)
      .build()

    okHttpClient.newCall(request).execute().use { response ->
      if (!response.isSuccessful) return null
      val html = response.body?.string() ?: return null
      val marker = "var ytInitialPlayerResponse = "
      val startIdx = html.indexOf(marker)
      if (startIdx == -1) return null
      val jsonStart = startIdx + marker.length
      val extracted = extractBalancedJson(html, jsonStart) ?: return null
      return json.parseToJsonElement(extracted).jsonObject
    }
  }

  private fun extractBalancedJson(source: String, startIndex: Int): String? {
    if (startIndex >= source.length || source[startIndex] != '{') return null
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

  private fun parsePlayerResponse(
    videoId: String,
    sourceUrl: String,
    root: JsonObject,
    userAgent: String,
  ): ExtractedVideoInfo? {
    val playabilityStatus = root["playabilityStatus"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull
    val streamingData = root["streamingData"]?.jsonObject ?: return null
    if (playabilityStatus != null && playabilityStatus != "OK" && streamingData.isEmpty()) {
      return null
    }

    val details = root["videoDetails"]?.jsonObject
    val title = details?.get("title")?.jsonPrimitive?.contentOrNull?.ifBlank { null }
      ?: "YouTube Video ($videoId)"
    val channel = details?.get("author")?.jsonPrimitive?.contentOrNull?.ifBlank { null }
      ?: "YouTube"
    val durationSec = details?.get("lengthSeconds")?.jsonPrimitive?.longOrNull ?: 0L
    val thumbs = details?.get("thumbnail")?.jsonObject?.get("thumbnails")?.jsonArray
    val thumbnailUrl = thumbs?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
      ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

    val progressiveList = streamingData["formats"]?.jsonArray.orEmpty()
    val adaptiveList = streamingData["adaptiveFormats"]?.jsonArray.orEmpty()

    data class RawStream(
      val itag: Int,
      val url: String,
      val mimeType: String,
      val qualityLabel: String,
      val width: Int?,
      val height: Int?,
      val fps: Int?,
      val bitrate: Long?,
      val contentLength: Long?,
    )

    fun List<JsonElement>.toRawStreams(): List<RawStream> = mapNotNull { el ->
      val obj = el.jsonObject
      val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
      val itag = obj["itag"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
      val mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull ?: ""
      val qualityLabel = obj["qualityLabel"]?.jsonPrimitive?.contentOrNull
        ?: obj["quality"]?.jsonPrimitive?.contentOrNull
        ?: "Standard"
      val width = obj["width"]?.jsonPrimitive?.intOrNull
      val height = obj["height"]?.jsonPrimitive?.intOrNull
      val fps = obj["fps"]?.jsonPrimitive?.intOrNull
      val bitrate = obj["bitrate"]?.jsonPrimitive?.longOrNull
      val contentLength = obj["contentLength"]?.jsonPrimitive?.longOrNull
        ?: estimateSize(bitrate, durationSec)

      RawStream(
        itag = itag,
        url = url,
        mimeType = mimeType,
        qualityLabel = qualityLabel,
        width = width,
        height = height,
        fps = fps,
        bitrate = bitrate,
        contentLength = contentLength,
      )
    }

    val progressive = progressiveList.toRawStreams()
    val adaptive = adaptiveList.toRawStreams()

    val bestMp4Audio = adaptive
      .filter { it.mimeType.startsWith("audio/mp4", ignoreCase = true) }
      .maxByOrNull { it.bitrate ?: 0L }

    val bestWebmAudio = adaptive
      .filter { it.mimeType.startsWith("audio/webm", ignoreCase = true) }
      .maxByOrNull { it.bitrate ?: 0L }

    val options = mutableListOf<VideoFormatOption>()

    // 1. Adaptive high-res MP4 (H.264 / avc1) paired with M4A audio (muxed locally via MediaMuxer)
    val adaptiveMp4Videos = adaptive
      .filter { it.mimeType.startsWith("video/mp4", ignoreCase = true) && it.height != null }
      .sortedWith(
        compareByDescending<RawStream> { it.height ?: 0 }
          .thenByDescending { if (it.mimeType.contains("avc1", ignoreCase = true)) 1 else 0 }
          .thenByDescending { it.fps ?: 30 }
          .thenByDescending { it.bitrate ?: 0L }
      )

    val seenResLabels = mutableSetOf<String>()

    for (vid in adaptiveMp4Videos) {
      val resKey = "${vid.height}p${if ((vid.fps ?: 30) > 30) "_${vid.fps}" else ""}"
      if (!seenResLabels.add(resKey)) continue

      // Check if we already have a direct progressive MP4 at the same height (e.g. 360p)
      val directSame = progressive.firstOrNull {
        it.mimeType.startsWith("video/mp4", ignoreCase = true) && it.height == vid.height
      }

      if (directSame != null && (vid.height ?: 0) <= 360) {
        options.add(
          VideoFormatOption(
            itag = directSame.itag,
            label = "${directSame.height}p MP4",
            subLabel = "Direct MP4 (Audio + Video)",
            mimeType = directSame.mimeType,
            qualityLabel = directSame.qualityLabel,
            width = directSame.width,
            height = directSame.height,
            fps = directSame.fps,
            bitrate = directSame.bitrate,
            contentLengthBytes = directSame.contentLength,
            videoUrl = directSame.url,
            audioUrl = null,
            isAudioOnly = false,
            needsMuxing = false,
            containerExtension = "mp4",
          )
        )
      } else if (bestMp4Audio != null) {
        val fpsTag = if ((vid.fps ?: 30) > 30) " ${vid.fps}fps" else ""
        val combinedSize = if (vid.contentLength != null && bestMp4Audio.contentLength != null) {
          vid.contentLength + bestMp4Audio.contentLength
        } else {
          vid.contentLength
        }
        options.add(
          VideoFormatOption(
            itag = vid.itag,
            label = "${vid.height}p$fpsTag MP4",
            subLabel = if ((vid.height ?: 0) >= 1080) "HD MP4 · Video + Audio" else "MP4 · Video + Audio",
            mimeType = vid.mimeType,
            qualityLabel = vid.qualityLabel,
            width = vid.width,
            height = vid.height,
            fps = vid.fps,
            bitrate = vid.bitrate,
            contentLengthBytes = combinedSize,
            videoUrl = vid.url,
            audioUrl = bestMp4Audio.url,
            isAudioOnly = false,
            needsMuxing = true,
            containerExtension = "mp4",
          )
        )
      }
    }

    // 2. Include any progressive MP4 options that weren't added above (e.g., 720p direct or 360p direct)
    progressive
      .filter { it.mimeType.startsWith("video/mp4", ignoreCase = true) }
      .sortedByDescending { it.height ?: 0 }
      .forEach { direct ->
        val alreadyHasSameHeightDirect = options.any { !it.needsMuxing && !it.isAudioOnly && it.height == direct.height }
        if (!alreadyHasSameHeightDirect) {
          val heightLabel = direct.height?.let { "${it}p" } ?: direct.qualityLabel
          options.add(
            VideoFormatOption(
              itag = direct.itag,
              label = "$heightLabel Fast MP4",
              subLabel = "Direct MP4 (Fastest Download)",
              mimeType = direct.mimeType,
              qualityLabel = direct.qualityLabel,
              width = direct.width,
              height = direct.height,
              fps = direct.fps,
              bitrate = direct.bitrate,
              contentLengthBytes = direct.contentLength,
              videoUrl = direct.url,
              audioUrl = null,
              isAudioOnly = false,
              needsMuxing = false,
              containerExtension = "mp4",
            )
          )
        }
      }

    // 3. Adaptive WebM resolutions not covered by MP4 (e.g., 1440p/4K VP9 if MP4 absent)
    if (bestWebmAudio != null) {
      adaptive
        .filter { it.mimeType.startsWith("video/webm", ignoreCase = true) && (it.height ?: 0) >= 720 }
        .sortedByDescending { it.height ?: 0 }
        .forEach { webm ->
          val h = webm.height ?: return@forEach
          val hasHeight = options.any { !it.isAudioOnly && it.height == h }
          if (!hasHeight) {
            val fpsTag = if ((webm.fps ?: 30) > 30) " ${webm.fps}fps" else ""
            val combinedSize = if (webm.contentLength != null && bestWebmAudio.contentLength != null) {
              webm.contentLength + bestWebmAudio.contentLength
            } else {
              webm.contentLength
            }
            options.add(
              VideoFormatOption(
                itag = webm.itag,
                label = "${h}p$fpsTag WebM",
                subLabel = "VP9 WebM · Video + Audio",
                mimeType = webm.mimeType,
                qualityLabel = webm.qualityLabel,
                width = webm.width,
                height = webm.height,
                fps = webm.fps,
                bitrate = webm.bitrate,
                contentLengthBytes = combinedSize,
                videoUrl = webm.url,
                audioUrl = bestWebmAudio.url,
                isAudioOnly = false,
                needsMuxing = true,
                containerExtension = "webm",
              )
            )
          }
        }
    }

    // 4. Audio-only M4A option
    bestMp4Audio?.let { audio ->
      val kbps = audio.bitrate?.div(1000L)
      options.add(
        VideoFormatOption(
          itag = audio.itag,
          label = "Audio Only (M4A)",
          subLabel = if (kbps != null) "AAC Audio · ${kbps} kbps" else "High Quality AAC Audio",
          mimeType = audio.mimeType,
          qualityLabel = "Audio",
          bitrate = audio.bitrate,
          contentLengthBytes = audio.contentLength,
          videoUrl = audio.url,
          audioUrl = null,
          isAudioOnly = true,
          needsMuxing = false,
          containerExtension = "m4a",
        )
      )
    }

    val sortedOptions = options.sortedWith(
      compareBy<VideoFormatOption> { it.isAudioOnly }
        .thenByDescending { it.height ?: 0 }
        .thenBy { it.needsMuxing }
    )

    return ExtractedVideoInfo(
      videoId = videoId,
      sourceUrl = sourceUrl,
      title = title,
      channel = channel,
      durationSeconds = durationSec,
      thumbnailUrl = thumbnailUrl,
      formats = sortedOptions,
      userAgent = userAgent,
    )
  }

  private fun estimateSize(bitrate: Long?, durationSeconds: Long): Long? {
    if (bitrate == null || bitrate <= 0L || durationSeconds <= 0L) return null
    return (bitrate * durationSeconds) / 8L
  }
}
