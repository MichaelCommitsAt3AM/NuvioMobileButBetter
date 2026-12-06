package com.nuvio.app.features.player

import androidx.compose.runtime.Composable

/** No stream warm-up on iOS (fork change, see docs/FORK_CHANGES.md): its player keeps opening the add-on URL. */
@Composable
internal actual fun PrepareStreamStartup(
    sourceUrl: String,
    requestHeaders: Map<String, String>,
    streamType: String?,
    resumeFraction: Double?,
) = Unit
