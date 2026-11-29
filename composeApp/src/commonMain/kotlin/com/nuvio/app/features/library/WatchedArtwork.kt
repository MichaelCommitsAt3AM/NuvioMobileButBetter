package com.nuvio.app.features.library

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.home.MetaPreview
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Card artwork for a watch-history title whose history entry had no poster. */
@Serializable
internal data class WatchedArtwork(
    val poster: String? = null,
    val background: String? = null,
    val logo: String? = null,
    val releaseInfo: String? = null,
)

internal expect object WatchedArtworkStorage {
    fun loadPayload(): String?
    fun savePayload(payload: String)
}

/**
 * Artwork for the Watched tab's poster-less titles (often ones synced from another
 * device). Cards look it up only once they are on screen, with the light
 * [MetaDetailsRepository.fetchCardArtwork] (no TMDB enrichment), a few at a time,
 * and what comes back is saved on the device so later launches show it at once.
 * It describes the title, not the profile.
 */
internal object WatchedArtworkRepository {
    private const val MAX_SAVED = 2_000
    private const val CONCURRENT_LOOKUPS = 6
    private val json = Json { ignoreUnknownKeys = true }
    private val lookups = Semaphore(CONCURRENT_LOOKUPS)
    private val writeLock = Mutex()

    @Volatile private var saved: Map<String, WatchedArtwork>? = null

    private fun savedArtwork(): Map<String, WatchedArtwork> = saved ?: (
        WatchedArtworkStorage.loadPayload()
            ?.let { runCatching { json.decodeFromString<Map<String, WatchedArtwork>>(it) }.getOrNull() }
            .orEmpty()
        ).also { saved = it }

    fun cached(type: String, id: String): WatchedArtwork? = savedArtwork()[key(type, id)]

    /** Saved artwork, or a lookup for it; null when the title's meta has no poster either. */
    suspend fun resolve(type: String, id: String): WatchedArtwork? {
        cached(type, id)?.let { return it }
        val meta = lookups.withPermit {
            runCatching { MetaDetailsRepository.fetchCardArtwork(type, id) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
        } ?: return null
        val artwork = meta.toWatchedArtwork() ?: return null
        writeLock.withLock {
            // Newest last; past the cap, the oldest saved titles make room.
            val updated = LinkedHashMap(savedArtwork()).apply {
                remove(key(type, id))
                put(key(type, id), artwork)
                while (size > MAX_SAVED) remove(keys.first())
            }
            saved = updated
            WatchedArtworkStorage.savePayload(json.encodeToString(updated))
        }
        return artwork
    }

    private fun key(type: String, id: String) = "$type:$id"
}

internal fun MetaDetails.toWatchedArtwork(): WatchedArtwork? {
    val poster = poster?.takeIf { it.isNotBlank() } ?: return null
    return WatchedArtwork(
        poster = poster,
        background = background?.takeIf { it.isNotBlank() },
        logo = logo?.takeIf { it.isNotBlank() },
        releaseInfo = releaseInfo?.takeIf { it.isNotBlank() },
    )
}

internal fun LibraryWatchedEntry.withArtwork(artwork: WatchedArtwork?): LibraryWatchedEntry =
    if (artwork == null) {
        this
    } else {
        copy(
            poster = poster ?: artwork.poster,
            banner = banner ?: artwork.background,
            logo = logo ?: artwork.logo,
            releaseInfo = releaseInfo ?: artwork.releaseInfo,
        )
    }

internal fun MetaPreview.withWatchedArtwork(artwork: WatchedArtwork?): MetaPreview =
    if (artwork == null) {
        this
    } else {
        copy(
            poster = poster ?: artwork.poster,
            banner = banner ?: artwork.background,
            logo = logo ?: artwork.logo,
            releaseInfo = releaseInfo ?: artwork.releaseInfo,
        )
    }

/**
 * A Watched card's title with its artwork: saved artwork straight away, otherwise
 * looked up while the card is composed, which in a lazy row or grid means while
 * it is on screen.
 */
@Composable
internal fun rememberWatchedArtwork(item: MetaPreview): MetaPreview {
    val resolved by produceState(
        initialValue = item.withWatchedArtwork(WatchedArtworkRepository.cached(item.type, item.id)),
        item,
    ) {
        if (value.poster != null) return@produceState
        value = item.withWatchedArtwork(WatchedArtworkRepository.resolve(item.type, item.id))
    }
    return resolved
}
