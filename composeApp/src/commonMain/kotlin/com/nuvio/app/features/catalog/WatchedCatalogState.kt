package com.nuvio.app.features.catalog

import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.library.LibraryUiState
import com.nuvio.app.features.library.WatchedArtworkRepository
import com.nuvio.app.features.library.withWatchedArtwork
import com.nuvio.app.features.library.buildLibraryWatchedRows
import com.nuvio.app.features.watched.WatchedUiState
import com.nuvio.app.features.watchprogress.WatchProgressUiState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * The full-screen list behind a Watched-tab row's arrow: every watched movie (or
 * series) from the watch history, in the order the tab was sorted by when opened.
 */
internal fun watchedCatalogStates(
    target: CatalogTarget.Watched,
    watched: Flow<WatchedUiState>,
    progress: Flow<WatchProgressUiState>,
    library: Flow<LibraryUiState>,
): Flow<CatalogUiState> =
    combine(watched, progress, library) { watchedState, progressState, libraryState ->
        watchedCatalogState(target, watchedState, progressState, libraryState)
    }.distinctUntilChanged()

/** Poster-less titles take the artwork saved for them earlier, so it shows at once. */
internal fun List<MetaPreview>.withSavedWatchedArtwork(): List<MetaPreview> = map { item ->
    if (item.poster != null) item else item.withWatchedArtwork(WatchedArtworkRepository.cached(item.type, item.id))
}

internal fun watchedCatalogState(
    target: CatalogTarget.Watched,
    watched: WatchedUiState,
    progress: WatchProgressUiState,
    library: LibraryUiState,
): CatalogUiState {
    val rows = buildLibraryWatchedRows(
        watchedItems = watched.items,
        progressEntries = progress.entries,
        libraryItems = library.sections.flatMap { it.items },
        sortOption = target.sortOption,
    )
    val entries = if (target.contentType == "movie") rows.movies else rows.series
    return CatalogUiState(
        items = entries.map { it.toMetaPreview() }.let(::dedupeCatalogItems),
        isLoading = !watched.isLoaded,
    )
}
