package com.nuvio.app.features.player

import android.content.Context
import android.net.ConnectivityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.nuvio.app.features.streams.normalizeStreamType

/** Starts [StreamStartupWarmup] for this source; leaving composition releases it. */
@Composable
internal actual fun PrepareStreamStartup(
    sourceUrl: String,
    requestHeaders: Map<String, String>,
    streamType: String?,
    resumeFraction: Double?,
) {
    val context = LocalContext.current
    val sanitizedHeaders = remember(requestHeaders) { sanitizePlaybackHeaders(requestHeaders) }
    // Started during composition, so it is under way before the player surface below builds its
    // data sources and makes its first request.
    val token = remember(sourceUrl, sanitizedHeaders, streamType) {
        StreamStartupWarmup.start(
            sourceUrl = sourceUrl,
            requestHeaders = sanitizedHeaders,
            streamType = normalizeStreamType(streamType),
            resumeFraction = resumeFraction,
            // Warm ranges cost extra data; resolving the final URL does not.
            fetchWarmRanges = context.isOnUnmeteredNetwork(),
        )
    }
    DisposableEffect(token) {
        onDispose { StreamStartupWarmup.release(token) }
    }
}

private fun Context.isOnUnmeteredNetwork(): Boolean = runCatching {
    val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
    manager.activeNetwork != null && !manager.isActiveNetworkMetered
}.getOrDefault(false)
