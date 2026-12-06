package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import com.nuvio.app.features.watchprogress.WatchProgressRepository

/**
 * Fork change (docs/FORK_CHANGES.md): lets the platform prepare a direct stream while the player
 * surface is created, so the player's own opens skip the add-on's redirect chain and, for resumes,
 * find the parts of the file it reads first already fetched. Placed just before the player surface
 * for the same source; leaving composition ends the preparation. Android only (ExoPlayer and mpv);
 * a no-op elsewhere.
 *
 * [resumeFraction] is where playback will resume as a fraction of the title, or null when it plays
 * from the start.
 */
@Composable
internal expect fun PrepareStreamStartup(
    sourceUrl: String,
    requestHeaders: Map<String, String>,
    streamType: String?,
    resumeFraction: Double?,
)

/**
 * Where the player will resume as a fraction of the title, for warming that part of the file:
 * the resume position over the title's duration (from watch progress, else the duration the player
 * last reported), or the saved progress fraction when only that is known. Null when playing from
 * the start or when it cannot be estimated.
 */
internal fun PlayerScreenRuntime.streamStartupResumeFraction(): Double? {
    val positionMs = activeInitialPositionMs
    val fraction = if (positionMs > 0L) {
        val progressDurationMs = activeVideoId?.let { videoId ->
            runCatching {
                WatchProgressRepository.progressForVideo(videoId, parentMetaId, activeSeasonNumber, activeEpisodeNumber)
            }.getOrNull()?.durationMs
        }?.takeIf { it > 0L }
        val durationMs = progressDurationMs ?: playbackSnapshot.durationMs.takeIf { it > 0L }
        durationMs?.let { positionMs.toDouble() / it }
    } else {
        activeInitialProgressFraction?.toDouble()
    }
    return fraction?.takeIf { it > 0.0 && it < 1.0 }
}
