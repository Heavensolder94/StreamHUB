package de.streamhub.tv

/** Pure, testable playback policy; independent of Android and media providers. */
internal object PlaybackProgressPolicy {
    fun resumePosition(positionMs: Long): Long = if (positionMs > 10_000L) positionMs else 0L

    fun storedPosition(positionMs: Long, durationMs: Long): Long =
        if (durationMs > 0L && positionMs.toDouble() / durationMs >= 0.95) 0L
        else positionMs.coerceAtLeast(0L)

    fun shouldCheckpoint(previous: Long, position: Long, ended: Boolean): Boolean =
        ended || previous < 0L || kotlin.math.abs(previous - position) >= 1000L
}
