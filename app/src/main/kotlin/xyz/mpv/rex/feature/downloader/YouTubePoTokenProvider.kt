package xyz.mpv.rex.feature.downloader

interface YouTubeJsEvaluator {
  suspend fun evaluateScript(scriptCode: String): String?
}

data class PoTokenSession(
  val poToken: String,
  val visitorData: String? = null,
  val cookies: String? = null,
  val userAgent: String = DEFAULT_YOUTUBE_USER_AGENT,
  val playerResponseJson: String? = null,
  val capturedMediaUrls: Map<Int, String> = emptyMap(),
  val createdAtMs: Long = System.currentTimeMillis(),
) {
  fun isFresh(ttlMs: Long = 20 * 60 * 1000L, nowMs: Long = System.currentTimeMillis()): Boolean =
    poToken.isNotBlank() && (nowMs - createdAtMs) in 0L..ttlMs
}

sealed interface PoTokenResult {
  data class Available(val session: PoTokenSession) : PoTokenResult
  data class Unavailable(val reason: String) : PoTokenResult
}

interface YouTubePoTokenProvider {
  suspend fun acquireSession(
    videoId: String,
    userAgent: String,
    forceRefresh: Boolean = false,
  ): PoTokenResult
}
