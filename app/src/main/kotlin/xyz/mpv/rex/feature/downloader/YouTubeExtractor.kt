package xyz.mpv.rex.feature.downloader

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.util.Locale

class YouTubeExtractor(
  private val okHttpClient: OkHttpClient,
  private val json: Json,
  private val scriptEngine: YouTubePlayerScriptEngine = YouTubePlayerScriptEngine(okHttpClient, json),
  private val poTokenProvider: YouTubePoTokenProvider? = null,
) {
  companion object {
    private const val TAG = "YouTubeExtractor"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{11}$")
    private const val MAX_ALR_REDIRECTS = 3
  }

  internal data class ClientProfile(
    val name: String,
    val clientName: String,
    val clientVersion: String,
    val clientId: Int,
    val userAgent: String,
    val sendBrowserHeaders: Boolean,
    val usesSignatureTimestamp: Boolean,
    val usesPlayerJsDecipher: Boolean,
    val supportsPoToken: Boolean,
    val thirdPartyEmbed: Boolean = false,
    val extraClientFields: Map<String, Any> = emptyMap(),
  )

  internal val clientProfiles = listOf(
    ClientProfile(
      name = "ANDROID_VR",
      clientName = "ANDROID_VR",
      clientVersion = "1.61.48",
      clientId = 28,
      userAgent = "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
      sendBrowserHeaders = false,
      usesSignatureTimestamp = false,
      usesPlayerJsDecipher = false,
      supportsPoToken = false,
      extraClientFields = mapOf(
        "deviceMake" to "Oculus",
        "deviceModel" to "Quest 3",
        "androidSdkVersion" to 32,
        "osName" to "Android",
        "osVersion" to "12L",
      ),
    ),
    ClientProfile(
      name = "TV_HTML5",
      clientName = "TVHTML5",
      clientVersion = "7.20250312.16.00",
      clientId = 7,
      userAgent = "Mozilla/5.0 (SMART-TV; Linux; Tizen 6.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/108.0.5359.125 TV Safari/537.36",
      sendBrowserHeaders = true,
      usesSignatureTimestamp = true,
      usesPlayerJsDecipher = true,
      supportsPoToken = true,
      extraClientFields = mapOf(
        "deviceMake" to "Samsung",
        "deviceModel" to "UKS9800",
        "osName" to "Tizen",
        "osVersion" to "6.0",
      ),
    ),
    ClientProfile(
      name = "MWEB",
      clientName = "MWEB",
      clientVersion = "2.20250312.01.00",
      clientId = 2,
      userAgent = DEFAULT_YOUTUBE_USER_AGENT,
      sendBrowserHeaders = true,
      usesSignatureTimestamp = true,
      usesPlayerJsDecipher = true,
      supportsPoToken = true,
    ),
    ClientProfile(
      name = "WEB",
      clientName = "WEB",
      clientVersion = "2.20250312.04.00",
      clientId = 1,
      userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36",
      sendBrowserHeaders = true,
      usesSignatureTimestamp = true,
      usesPlayerJsDecipher = true,
      supportsPoToken = true,
    ),
    ClientProfile(
      name = "WEB_EMBEDDED",
      clientName = "WEB_EMBEDDED_PLAYER",
      clientVersion = "1.20250312.01.00",
      clientId = 56,
      userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15",
      sendBrowserHeaders = true,
      usesSignatureTimestamp = true,
      usesPlayerJsDecipher = true,
      supportsPoToken = true,
      thirdPartyEmbed = true,
    ),
    ClientProfile(
      name = "IOS",
      clientName = "IOS",
      clientVersion = "20.10.4",
      clientId = 5,
      userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
      sendBrowserHeaders = false,
      usesSignatureTimestamp = false,
      usesPlayerJsDecipher = false,
      supportsPoToken = false,
      extraClientFields = mapOf(
        "deviceMake" to "Apple",
        "deviceModel" to "iPhone16,2",
        "osName" to "iPhone",
        "osVersion" to "18.3.2.22D82",
      ),
    ),
    ClientProfile(
      name = "ANDROID",
      clientName = "ANDROID",
      clientVersion = "20.10.38",
      clientId = 3,
      userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip",
      sendBrowserHeaders = false,
      usesSignatureTimestamp = false,
      usesPlayerJsDecipher = false,
      supportsPoToken = false,
      extraClientFields = mapOf(
        "androidSdkVersion" to 34,
        "osName" to "Android",
        "osVersion" to "14",
      ),
    ),
    ClientProfile(
      name = "VISIONOS",
      clientName = "VISIONOS",
      clientVersion = "0.1",
      clientId = 101,
      userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
      sendBrowserHeaders = false,
      usesSignatureTimestamp = false,
      usesPlayerJsDecipher = false,
      supportsPoToken = false,
      extraClientFields = mapOf(
        "deviceMake" to "Apple",
        "deviceModel" to "RealityDevice17,1",
        "osName" to "visionOS",
        "osVersion" to "2.0",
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
          val queryId = YouTubeUrlUtils.parseRawQueryParams(uri.rawQuery)["v"]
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

  suspend fun extract(
    urlOrId: String,
    excludedProfiles: Set<String> = emptySet(),
    validateStreams: Boolean = true,
    preferredQualityHeight: Int? = null,
    preferredIsAudioOnly: Boolean = false,
  ): Result<ExtractedVideoInfo> = withContext(Dispatchers.IO) {
    val videoId = extractVideoId(urlOrId)
      ?: return@withContext Result.failure(IllegalArgumentException("Please enter a valid YouTube video or Shorts link."))

    val watchContext = scriptEngine.fetchWatchPageContext(videoId)
    var cachedPoTokenSession: PoTokenSession? = null
    var poTokenUnavailableReason: String? = null
    var lastPlayabilityError: String? = null
    var sawLoginRequired = false
    val failureDetails = mutableListOf<String>()

    for (profile in clientProfiles.filterNot { it.name in excludedProfiles }) {
      try {
        val playerJson = fetchInnerTubePlayer(
          videoId = videoId,
          profile = profile,
          visitorData = watchContext?.visitorData,
          signatureTimestamp = watchContext?.signatureTimestamp,
          poToken = null,
          cookies = null,
        )

        if (playerJson != null) {
          val status = playerJson["playabilityStatus"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull
          val reason = playerJson["playabilityStatus"]?.jsonObject?.get("reason")?.jsonPrimitive?.contentOrNull
          if (status == "LOGIN_REQUIRED") {
            sawLoginRequired = true
          }
          if (!reason.isNullOrBlank()) {
            lastPlayabilityError = reason
          }

          val parsed = parsePlayerResponse(
            videoId = videoId,
            sourceUrl = urlOrId,
            root = playerJson,
            profile = profile,
            playerJsUrl = watchContext?.playerJsUrl,
            visitorData = watchContext?.visitorData,
            poToken = null,
          )

          if (parsed != null && parsed.formats.isNotEmpty()) {
            if (!validateStreams) {
              return@withContext Result.success(parsed)
            }

            val probeOutcome = validateCandidateFormats(
              info = parsed,
              preferredQualityHeight = preferredQualityHeight,
              preferredIsAudioOnly = preferredIsAudioOnly,
            )
            if (probeOutcome.isDownloadable) {
              return@withContext Result.success(
                parsed.copy(
                  streamValidated = true,
                  diagnosticSummary = "Verified via ${profile.name} (HTTP ${probeOutcome.httpStatus})",
                )
              )
            }

            failureDetails.add(
              "${profile.name}: HTTP ${probeOutcome.httpStatus} (${probeOutcome.diagnosis?.name ?: "REJECTED"})"
            )

            // Retry same client WITH an inbuilt BotGuard PO token if supported and rejected with 401/403/410
            if (probeOutcome.httpStatus in setOf(401, 403, 410) && profile.supportsPoToken && poTokenProvider != null) {
              if (cachedPoTokenSession == null && poTokenUnavailableReason == null) {
                when (val tokRes = poTokenProvider.acquireSession(videoId, profile.userAgent)) {
                  is PoTokenResult.Available -> cachedPoTokenSession = tokRes.session
                  is PoTokenResult.Unavailable -> poTokenUnavailableReason = tokRes.reason
                }
              }

              val session = cachedPoTokenSession
              if (session != null) {
                val retriedJson = fetchInnerTubePlayer(
                  videoId = videoId,
                  profile = profile,
                  visitorData = session.visitorData ?: watchContext?.visitorData,
                  signatureTimestamp = watchContext?.signatureTimestamp,
                  poToken = session.poToken,
                  cookies = session.cookies,
                )
                if (retriedJson != null) {
                  val retriedParsed = parsePlayerResponse(
                    videoId = videoId,
                    sourceUrl = urlOrId,
                    root = retriedJson,
                    profile = profile,
                    playerJsUrl = watchContext?.playerJsUrl,
                    visitorData = session.visitorData ?: watchContext?.visitorData,
                    poToken = session.poToken,
                  )
                  if (retriedParsed != null && retriedParsed.formats.isNotEmpty()) {
                    val poProbe = validateCandidateFormats(
                      info = retriedParsed,
                      preferredQualityHeight = preferredQualityHeight,
                      preferredIsAudioOnly = preferredIsAudioOnly,
                    )
                    if (poProbe.isDownloadable) {
                      return@withContext Result.success(
                        retriedParsed.copy(
                          streamValidated = true,
                          poTokenApplied = true,
                          diagnosticSummary = "Verified via ${profile.name}+PO_TOKEN (HTTP ${poProbe.httpStatus})",
                        )
                      )
                    }
                    failureDetails.add(
                      "${profile.name}+POT: HTTP ${poProbe.httpStatus} (${poProbe.diagnosis?.name ?: "REJECTED"})"
                    )
                  }
                }
              }
            }
          } else {
            failureDetails.add("${profile.name}: ${status ?: "NO_FORMATS"}${reason?.let { " ($it)" } ?: ""}")
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "Profile ${profile.name} extraction failed: ${e.javaClass.simpleName}")
        failureDetails.add("${profile.name}: ${e.javaClass.simpleName}")
        lastPlayabilityError = lastPlayabilityError ?: e.localizedMessage
      }
    }

    // Try Watch Page HTML player response if not excluded
    if ("WATCH_PAGE" !in excludedProfiles && watchContext?.playerResponseJson != null) {
      val watchProfile = ClientProfile(
        name = "WATCH_PAGE",
        clientName = "WEB",
        clientVersion = "2.20250312.04.00",
        clientId = 1,
        userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36",
        sendBrowserHeaders = true,
        usesSignatureTimestamp = true,
        usesPlayerJsDecipher = true,
        supportsPoToken = true,
      )
      val ps = watchContext.playerResponseJson["playabilityStatus"]?.jsonObject
      val status = ps?.get("status")?.jsonPrimitive?.contentOrNull
      val reason = ps?.get("reason")?.jsonPrimitive?.contentOrNull
      if (status == "LOGIN_REQUIRED") sawLoginRequired = true
      if (!reason.isNullOrBlank()) lastPlayabilityError = reason

      val parsedWatch = parsePlayerResponse(
        videoId = videoId,
        sourceUrl = urlOrId,
        root = watchContext.playerResponseJson,
        profile = watchProfile,
        playerJsUrl = watchContext.playerJsUrl,
        visitorData = watchContext.visitorData,
        poToken = cachedPoTokenSession?.poToken,
      )
      if (parsedWatch != null && parsedWatch.formats.isNotEmpty()) {
        if (!validateStreams) return@withContext Result.success(parsedWatch)
        val probe = validateCandidateFormats(parsedWatch, preferredQualityHeight, preferredIsAudioOnly)
        if (probe.isDownloadable) {
          return@withContext Result.success(parsedWatch.copy(streamValidated = true))
        }
        failureDetails.add("WATCH_PAGE: HTTP ${probe.httpStatus}")
      }
    }

    // Last resort: if WebView BotGuard captured a playable playerResponse directly
    if ("WEBVIEW_SESSION" !in excludedProfiles && poTokenProvider != null) {
      val session = cachedPoTokenSession ?: when (val res = poTokenProvider.acquireSession(videoId, DEFAULT_YOUTUBE_USER_AGENT)) {
        is PoTokenResult.Available -> res.session
        is PoTokenResult.Unavailable -> {
          poTokenUnavailableReason = poTokenUnavailableReason ?: res.reason
          null
        }
      }
      val capturedRaw = session?.playerResponseJson
      if (session != null && !capturedRaw.isNullOrBlank()) {
        val capturedRoot = runCatching { json.parseToJsonElement(capturedRaw).jsonObject }.getOrNull()
        if (capturedRoot != null) {
          val wvProfile = ClientProfile(
            name = "WEBVIEW_SESSION",
            clientName = "MWEB",
            clientVersion = "2.20250312.01.00",
            clientId = 2,
            userAgent = session.userAgent,
            sendBrowserHeaders = true,
            usesSignatureTimestamp = true,
            usesPlayerJsDecipher = true,
            supportsPoToken = true,
          )
          val parsedWv = parsePlayerResponse(
            videoId = videoId,
            sourceUrl = urlOrId,
            root = capturedRoot,
            profile = wvProfile,
            playerJsUrl = watchContext?.playerJsUrl,
            visitorData = session.visitorData ?: watchContext?.visitorData,
            poToken = session.poToken,
          )
          if (parsedWv != null && parsedWv.formats.isNotEmpty()) {
            if (!validateStreams) return@withContext Result.success(parsedWv)
            val probe = validateCandidateFormats(parsedWv, preferredQualityHeight, preferredIsAudioOnly)
            if (probe.isDownloadable) {
              return@withContext Result.success(parsedWv.copy(streamValidated = true, poTokenApplied = true))
            }
          }
        }
      }
    }

    val diagnosticMessage = buildString {
      if (sawLoginRequired && !lastPlayabilityError.isNullOrBlank()) {
        append(lastPlayabilityError)
      } else if (!poTokenUnavailableReason.isNullOrBlank()) {
        append(poTokenUnavailableReason)
      } else if (!lastPlayabilityError.isNullOrBlank()) {
        append(lastPlayabilityError)
      } else {
        append("YouTube did not provide a downloadable stream from any supported player client.")
      }
      if (failureDetails.isNotEmpty()) {
        Log.w(TAG, "Extraction failed for video=$videoId attempts=${failureDetails.joinToString("; ")}")
      }
    }

    Result.failure(IllegalStateException(diagnosticMessage))
  }

  private fun fetchInnerTubePlayer(
    videoId: String,
    profile: ClientProfile,
    visitorData: String?,
    signatureTimestamp: Int?,
    poToken: String?,
    cookies: String?,
  ): JsonObject? {
    val clientObj = buildJsonObject {
      put("clientName", profile.clientName)
      put("clientVersion", profile.clientVersion)
      put("userAgent", profile.userAgent)
      put("hl", "en")
      put("gl", "US")
      if (!visitorData.isNullOrBlank()) {
        put("visitorData", visitorData)
      }
      profile.extraClientFields.forEach { (k, v) ->
        when (v) {
          is Int -> put(k, v)
          is Long -> put(k, v)
          is Boolean -> put(k, v)
          is String -> put(k, v)
          else -> put(k, JsonPrimitive(v.toString()))
        }
      }
    }

    val contextObj = buildJsonObject {
      put("client", clientObj)
      if (profile.thirdPartyEmbed) {
        put("thirdParty", buildJsonObject { put("embedUrl", "https://www.youtube.com/") })
      }
    }

    val payload = buildJsonObject {
      put("videoId", videoId)
      put("contentCheckOk", true)
      put("racyCheckOk", true)
      put("context", contextObj)
      if (profile.usesSignatureTimestamp && signatureTimestamp != null) {
        put("playbackContext", buildJsonObject {
          put("contentPlaybackContext", buildJsonObject {
            put("signatureTimestamp", signatureTimestamp)
          })
        })
      }
      if (!poToken.isNullOrBlank()) {
        put("serviceIntegrityDimensions", buildJsonObject {
          put("poToken", poToken)
        })
      }
    }

    val reqBuilder = Request.Builder()
      .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
      .header("User-Agent", profile.userAgent)
      .header("X-YouTube-Client-Name", profile.clientId.toString())
      .header("X-YouTube-Client-Version", profile.clientVersion)
      .header("Content-Type", "application/json")
      .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))

    if (!visitorData.isNullOrBlank()) {
      reqBuilder.header("X-Goog-Visitor-Id", visitorData)
    }
    if (profile.sendBrowserHeaders) {
      reqBuilder.header("Origin", "https://www.youtube.com")
      reqBuilder.header("Referer", "https://www.youtube.com/watch?v=$videoId")
    }
    if (!cookies.isNullOrBlank()) {
      reqBuilder.header("Cookie", cookies)
    }

    okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
      if (!response.isSuccessful) {
        Log.w(TAG, "InnerTube client=${profile.name} HTTP=${response.code}")
        return null
      }
      val body = response.body.string()
      return json.parseToJsonElement(body).jsonObject
    }
  }

  private suspend fun validateCandidateFormats(
    info: ExtractedVideoInfo,
    preferredQualityHeight: Int?,
    preferredIsAudioOnly: Boolean,
  ): StreamProbeResult {
    val targetOption = selectProbeCandidate(info.formats, preferredQualityHeight, preferredIsAudioOnly)
      ?: return StreamProbeResult(isDownloadable = false, httpStatus = 0, diagnosis = Http403Diagnosis.UNKNOWN)

    val videoProbe = probeStreamUrl(
      url = targetOption.videoUrl,
      videoId = info.videoId,
      userAgent = info.userAgent,
      sendBrowserHeaders = info.sendBrowserHeaders,
      playerClient = info.playerClient,
      itag = targetOption.itag,
      qualityLabel = targetOption.label,
      hasSignatureCipher = targetOption.hasSignatureCipher,
      nDeciphered = targetOption.nParameterDeciphered,
      poTokenApplied = targetOption.poTokenApplied,
    )
    if (!videoProbe.isDownloadable) return videoProbe

    val audioUrl = targetOption.audioUrl
    if (targetOption.needsMuxing && !audioUrl.isNullOrBlank()) {
      val audioProbe = probeStreamUrl(
        url = audioUrl,
        videoId = info.videoId,
        userAgent = info.userAgent,
        sendBrowserHeaders = info.sendBrowserHeaders,
        playerClient = info.playerClient,
        itag = targetOption.audioItag ?: 140,
        qualityLabel = "${targetOption.label}-audio",
        hasSignatureCipher = targetOption.hasSignatureCipher,
        nDeciphered = targetOption.nParameterDeciphered,
        poTokenApplied = targetOption.poTokenApplied,
      )
      if (!audioProbe.isDownloadable) return audioProbe
    }
    return videoProbe
  }

  private fun selectProbeCandidate(
    formats: List<VideoFormatOption>,
    preferredQualityHeight: Int?,
    preferredIsAudioOnly: Boolean,
  ): VideoFormatOption? {
    if (formats.isEmpty()) return null
    if (preferredIsAudioOnly) {
      return formats.firstOrNull { it.isAudioOnly } ?: formats.first()
    }
    if (preferredQualityHeight != null) {
      formats.firstOrNull { !it.isAudioOnly && it.height == preferredQualityHeight }?.let { return it }
    }
    return formats.firstOrNull { !it.isAudioOnly && (it.height ?: 0) <= 1080 } ?: formats.first()
  }

  internal fun probeStreamUrl(
    url: String,
    videoId: String,
    userAgent: String,
    sendBrowserHeaders: Boolean,
    playerClient: String,
    itag: Int,
    qualityLabel: String,
    hasSignatureCipher: Boolean,
    nDeciphered: Boolean,
    poTokenApplied: Boolean,
    cookies: String? = null,
  ): StreamProbeResult {
    var currentUrl = url
    val expire = YouTubeUrlUtils.parseExpirationEpochSeconds(currentUrl)
    val nowSec = System.currentTimeMillis() / 1000L
    if (expire != null && nowSec >= expire - 30L) {
      Log.w(TAG, "Probe skipped (expired URL): client=$playerClient itag=$itag quality=$qualityLabel expire=$expire")
      return StreamProbeResult(
        isDownloadable = false,
        httpStatus = 403,
        diagnosis = Http403Diagnosis.EXPIRED_URL,
      )
    }

    repeat(MAX_ALR_REDIRECTS + 1) { hop ->
      val reqBuilder = Request.Builder()
        .url(currentUrl)
        .header("User-Agent", userAgent.ifBlank { DEFAULT_YOUTUBE_USER_AGENT })
        .header("Accept", "*/*")
        .header("Accept-Encoding", "identity")
        .header("Range", "bytes=0-1023")

      if (sendBrowserHeaders) {
        reqBuilder.header("Origin", "https://www.youtube.com")
        reqBuilder.header("Referer", "https://www.youtube.com/watch?v=$videoId")
      }
      if (!cookies.isNullOrBlank()) {
        reqBuilder.header("Cookie", cookies)
      }

      okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
        val contentType = response.header("Content-Type")
        val contentRange = response.header("Content-Range")
        val totalLen = parseTotalLengthFromHeaders(contentRange, response.header("Content-Length"))
        val bodyBytes = response.body.bytes()

        // Handle YouTube application-level redirect (alr=yes returns 200 text/plain with redirect URL)
        if (response.isSuccessful && contentType?.startsWith("text/plain", ignoreCase = true) == true && bodyBytes.size in 16..4096) {
          val text = String(bodyBytes).trim()
          if ((text.startsWith("https://") || text.startsWith("http://")) && hop < MAX_ALR_REDIRECTS) {
            currentUrl = text
            return@use
          }
        }

        val sanitizedBody = if (!response.isSuccessful || contentType?.contains("html", ignoreCase = true) == true) {
          YouTubeUrlUtils.sanitizeResponseSnippet(String(bodyBytes))
        } else {
          null
        }

        val validMediaResponse = response.isSuccessful &&
          bodyBytes.isNotEmpty() &&
          contentType?.startsWith("text/html", ignoreCase = true) != true

        if (validMediaResponse) {
          Log.i(
            TAG,
            "Probe OK: client=$playerClient itag=$itag quality=$qualityLabel http=${response.code} " +
              "sigCipher=$hasSignatureCipher nDeciphered=$nDeciphered pot=$poTokenApplied " +
              "expire=${expire ?: "none"} bytes=${totalLen ?: bodyBytes.size} url=${YouTubeUrlUtils.sanitizeUrlForLog(currentUrl)}",
          )
          return StreamProbeResult(
            isDownloadable = true,
            httpStatus = response.code,
            contentLengthBytes = totalLen,
            contentType = contentType,
            finalUrlHost = runCatching { URI(currentUrl).host }.getOrNull(),
          )
        }

        val diagnosis = diagnoseFailure(
          httpStatus = response.code,
          url = currentUrl,
          sanitizedBody = sanitizedBody,
          hasSignatureCipher = hasSignatureCipher,
          poTokenApplied = poTokenApplied,
          playerClient = playerClient,
        )
        Log.w(
          TAG,
          "Probe REJECTED: client=$playerClient itag=$itag quality=$qualityLabel http=${response.code} " +
            "diagnosis=${diagnosis.name} sigCipher=$hasSignatureCipher nDeciphered=$nDeciphered " +
            "pot=$poTokenApplied expire=${expire ?: "none"} body=\"${sanitizedBody.orEmpty()}\" " +
            "url=${YouTubeUrlUtils.sanitizeUrlForLog(currentUrl)}",
        )
        return StreamProbeResult(
          isDownloadable = false,
          httpStatus = response.code,
          contentLengthBytes = totalLen,
          contentType = contentType,
          sanitizedResponseBody = sanitizedBody,
          diagnosis = diagnosis,
          finalUrlHost = runCatching { URI(currentUrl).host }.getOrNull(),
        )
      }
    }

    return StreamProbeResult(isDownloadable = false, httpStatus = 403, diagnosis = Http403Diagnosis.UNKNOWN)
  }

  internal fun diagnoseFailure(
    httpStatus: Int,
    url: String,
    sanitizedBody: String?,
    hasSignatureCipher: Boolean,
    poTokenApplied: Boolean,
    playerClient: String,
  ): Http403Diagnosis {
    if (YouTubeUrlUtils.isUrlExpired(url)) {
      return Http403Diagnosis.EXPIRED_URL
    }
    val lowerBody = sanitizedBody.orEmpty().lowercase(Locale.ROOT)
    if (httpStatus == 401 || lowerBody.contains("login") || lowerBody.contains("sign in") || lowerBody.contains("age")) {
      return Http403Diagnosis.AUTH_OR_AGE_RESTRICTED
    }
    if (lowerBody.contains("region") || lowerBody.contains("country") || lowerBody.contains("blocked")) {
      return Http403Diagnosis.REGIONAL_OR_IP_BLOCK
    }
    val queryParams = YouTubeUrlUtils.parseRawQueryParams(runCatching { URI(url).rawQuery }.getOrNull())
    val cParam = queryParams["c"].orEmpty().uppercase(Locale.ROOT)
    val hasPotInUrl = !queryParams["pot"].isNullOrBlank() || poTokenApplied
    if (!hasPotInUrl && (cParam in setOf("ANDROID", "IOS", "WEB", "MWEB", "WEB_EMBEDDED_PLAYER", "TVHTML5") ||
        playerClient in setOf("ANDROID", "IOS", "MWEB", "WEB", "WEB_EMBEDDED", "TV_HTML5", "TV_SAMSUNG"))
    ) {
      return Http403Diagnosis.MISSING_OR_INVALID_PO_TOKEN
    }
    if (hasSignatureCipher) {
      return Http403Diagnosis.SIGNATURE_OR_N_CIPHER_FAILURE
    }
    if (httpStatus == 403 || httpStatus == 410) {
      return Http403Diagnosis.CLIENT_POLICY_REJECTED
    }
    return Http403Diagnosis.UNKNOWN
  }

  private fun parseTotalLengthFromHeaders(contentRange: String?, contentLength: String?): Long? {
    if (!contentRange.isNullOrBlank()) {
      val slashIdx = contentRange.lastIndexOf('/')
      if (slashIdx >= 0 && slashIdx + 1 < contentRange.length) {
        val total = contentRange.substring(slashIdx + 1).trim().toLongOrNull()
        if (total != null && total > 0L) return total
      }
    }
    return contentLength?.toLongOrNull()?.takeIf { it > 0L }
  }

  internal suspend fun parsePlayerResponse(
    videoId: String,
    sourceUrl: String,
    root: JsonObject,
    profile: ClientProfile,
    playerJsUrl: String?,
    visitorData: String?,
    poToken: String?,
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
      val hasSignatureCipher: Boolean,
      val nDeciphered: Boolean,
      val poTokenApplied: Boolean,
      val expiresAt: Long?,
    )

    suspend fun List<JsonElement>.toRawStreams(): List<RawStream> {
      val list = mutableListOf<RawStream>()
      for (el in this) {
        val obj = el.jsonObject
        // Skip DRM-encrypted formats that cannot be downloaded/played without Widevine keys
        val drmFamilies = obj["drmFamilies"]?.jsonArray
        if (drmFamilies != null && drmFamilies.isNotEmpty()) continue

        val itag = obj["itag"]?.jsonPrimitive?.intOrNull ?: continue
        val directUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val signatureCipher = obj["signatureCipher"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
          ?: obj["cipher"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

        val deciphered = scriptEngine.decipherStreamFormat(
          directUrl = directUrl,
          signatureCipher = signatureCipher,
          playerJsUrl = playerJsUrl,
          applyNDecipher = profile.usesPlayerJsDecipher,
        ) ?: continue

        var finalUrl = deciphered.url
        var potApplied = YouTubeUrlUtils.parseRawQueryParams(runCatching { URI(finalUrl).rawQuery }.getOrNull())
          .containsKey("pot")
        if (!potApplied && !poToken.isNullOrBlank()) {
          finalUrl = YouTubeUrlUtils.replaceOrAddQueryParam(finalUrl, "pot", poToken)
          potApplied = true
        }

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

        list.add(
          RawStream(
            itag = itag,
            url = finalUrl,
            mimeType = mimeType,
            qualityLabel = qualityLabel,
            width = width,
            height = height,
            fps = fps,
            bitrate = bitrate,
            contentLength = contentLength,
            hasSignatureCipher = signatureCipher != null,
            nDeciphered = deciphered.nDeciphered,
            poTokenApplied = potApplied,
            expiresAt = YouTubeUrlUtils.parseExpirationEpochSeconds(finalUrl),
          )
        )
      }
      return list
    }

    val progressive = progressiveList.toRawStreams()
    val adaptive = adaptiveList.toRawStreams()

    // Prefer AAC (mp4a) for MP4 muxing compatibility with Android MediaMuxer.
    val bestMp4Audio = adaptive
      .filter { it.mimeType.startsWith("audio/mp4", ignoreCase = true) }
      .sortedWith(
        compareByDescending<RawStream> { if (it.mimeType.contains("mp4a", ignoreCase = true)) 1 else 0 }
          .thenByDescending { it.bitrate ?: 0L }
      )
      .firstOrNull()

    val bestWebmAudio = adaptive
      .filter { it.mimeType.startsWith("audio/webm", ignoreCase = true) }
      .maxByOrNull { it.bitrate ?: 0L }

    val options = mutableListOf<VideoFormatOption>()

    // 1. Adaptive MP4 (prefer H.264 / avc1) paired with AAC M4A audio (muxed locally via MediaMuxer)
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
            hasSignatureCipher = directSame.hasSignatureCipher,
            nParameterDeciphered = directSame.nDeciphered,
            poTokenApplied = directSame.poTokenApplied,
            expiresAtEpochSeconds = directSame.expiresAt,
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
            audioItag = bestMp4Audio.itag,
            hasSignatureCipher = vid.hasSignatureCipher || bestMp4Audio.hasSignatureCipher,
            nParameterDeciphered = vid.nDeciphered || bestMp4Audio.nDeciphered,
            poTokenApplied = vid.poTokenApplied && bestMp4Audio.poTokenApplied,
            expiresAtEpochSeconds = vid.expiresAt,
            audioExpiresAtEpochSeconds = bestMp4Audio.expiresAt,
          )
        )
      }
    }

    // 2. Include progressive MP4 options that weren't added above (e.g., 360p/720p direct)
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
              hasSignatureCipher = direct.hasSignatureCipher,
              nParameterDeciphered = direct.nDeciphered,
              poTokenApplied = direct.poTokenApplied,
              expiresAtEpochSeconds = direct.expiresAt,
            )
          )
        }
      }

    // 3. Adaptive WebM resolutions not covered by MP4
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
                audioItag = bestWebmAudio.itag,
                hasSignatureCipher = webm.hasSignatureCipher || bestWebmAudio.hasSignatureCipher,
                nParameterDeciphered = webm.nDeciphered || bestWebmAudio.nDeciphered,
                poTokenApplied = webm.poTokenApplied && bestWebmAudio.poTokenApplied,
                expiresAtEpochSeconds = webm.expiresAt,
                audioExpiresAtEpochSeconds = bestWebmAudio.expiresAt,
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
          hasSignatureCipher = audio.hasSignatureCipher,
          nParameterDeciphered = audio.nDeciphered,
          poTokenApplied = audio.poTokenApplied,
          expiresAtEpochSeconds = audio.expiresAt,
        )
      )
    }

    if (options.isEmpty()) return null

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
      userAgent = profile.userAgent,
      playerClient = profile.name,
      clientName = profile.clientName,
      clientVersion = profile.clientVersion,
      sendBrowserHeaders = profile.sendBrowserHeaders,
      visitorData = visitorData,
      poTokenApplied = sortedOptions.any { it.poTokenApplied },
    )
  }

  private fun estimateSize(bitrate: Long?, durationSeconds: Long): Long? {
    if (bitrate == null || bitrate <= 0L || durationSeconds <= 0L) return null
    return (bitrate * durationSeconds) / 8L
  }
}
