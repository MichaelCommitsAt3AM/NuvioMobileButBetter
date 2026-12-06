# Fork changes

A detailed reference of changes this fork (`MichaelCommitsAt3AM/NuvioMobileButBetter`) makes
compared to upstream [`NuvioMedia/NuvioMobile`](https://github.com/NuvioMedia/NuvioMobile).
It's meant for maintainers. The user-facing summary belongs in `README.md`. Newest entries first;
earlier fork changes are described in their commits and the README.

### Playback fixes ported from the desktop fork — 2026-12-06

Ported from NuvioDesktopButBetter (`feature/react-tauri-desktop-rewrite`): `3191289e8`,
`4ff723144`, `ba620b0f4` and `05b389481`. The desktop fork's `docs/FORK_CHANGES.md` has the
benchmarks behind the warm-up.

#### "No streams found" when two searches for the same title overlap

`StreamSearchSessions.kt` (commonMain), same code as desktop:

- `acquire` checks for cancellation inside its `mutex.withLock`. `Mutex.lock` doesn't check when
  the lock is free, so a search cancelled by a newer request could still replace that request's
  session and leave it ending with no results.
- `search`: a viewer whose session is replaced (invalidated) before it emitted anything follows the
  session that replaced it instead of ending empty.
- Desktop's React `StreamsPage.tsx` part doesn't apply here.
- Covered by `StreamSearchSessionsRaceTest` (androidHostTest).

#### Next stream when a dead link plays an error video

Some debrid services (StremThru seen) answer a dead link with a ~30 s "Something went wrong" video
instead of an error.

- `PlayerScreenRuntimeSourceFallback.kt`: `tryFallbackAfterErrorClip` runs from the player's
  snapshot callback right after `updatePlaybackSnapshot`.
  - It treats the source as an error clip (`looksLikeErrorClip`) when the first duration reported
    is under the watch-progress real-content length (about two minutes) on a remote HTTP(S) host.
  - Loopback hosts (torrents, local files), YouTube and add-on sizes under 100 MB are left alone.
  - It is checked once per source, also for picked sources and with fallback on failure off. It
    pauses the clip and plays the next source auto selection would pick, keeping the title's
    resume position. If no further source is allowed, it shows `player_error_source_error_clip`.
- The fallback loop is shared with failure fallback (`startSourceFallback`).
- Logs carry the host only (`sourceHostForLog`).
- Every engine reports `durationMs` in its snapshots, 0 while unknown: ExoPlayer
  (`duration.coerceAtLeast(0)`), Android mpv (`duration` property) and iOS (`getDurationMs()`).
- Covered by `PlayerErrorClipFallbackTest` (androidHostTest, Robolectric).

#### Warm the stream before the player opens it (Android)

ExoPlayer plays the add-on URL through OkHttp with redirects followed. Each of its sequential
Matroska opens (header, Cues at the end, resume seek) walked the add-on's redirect chain again to
cold debrid storage. On desktop the warm-up cut resume start-up from a mean of 9.3 s to 6.3 s, with
no gain from the start.

- `PrepareStreamStartup` (commonMain `expect`, called just before `PlatformPlayerSurface`; a no-op
  on iOS) starts `StreamStartupWarmup` (androidMain) for the surface's source and releases it when
  the surface for that playback leaves composition.
- **Resolve**: follows redirects with one-byte `Range` requests (at most 8 hops, 5 s budget) on a
  client that follows no redirects and records no Sentry breadcrumbs.
- **ExoPlayer**: an innermost interceptor on the playback OkHttp client sends requests for the
  add-on URL to the final URL.
  - It works below the caches, so cache keys, `ContentLengthProbeDataSource`, AutoSync and
    everything else that matches on the add-on URL are unchanged, and the Sentry breadcrumb
    interceptor still records the add-on URL.
  - A first request waits for the resolve until the budget runs out, then uses the add-on URL.
  - It applies to every open of that playback, not once as on desktop, because skipping the
    repeated hops is the point. If the final URL answers 4xx/5xx or fails (not a cancelled load),
    the add-on URL is used for the rest of the playback.
- **Warm ranges**: for resumes on unmetered networks only (`isActiveNetworkMetered`), it reads the
  last 4 MB and an 8 MB window around the estimated resume offset.
  - The offset is the resume position over the duration from watch progress (else the duration the
    player last reported), or the saved progress fraction.
  - The ranges are read through the player's own cache factory (`cacheWarmRangeReader`), whichever
    cache is active (`PlayerDiskCache` or the VOD cache), keyed by the add-on URL as the player
    reads, so ExoPlayer then reads them from disk.
  - The head isn't warmed for ExoPlayer: the player reads it as soon as the URL resolves.
  - Reads go 1 MB per open. Before a player read of the source, `WarmupYieldingDataSourceFactory`
    stops any warm range containing its position after its current chunk (waiting at most 3 s).
    Otherwise the player could reach a cache span locked by the warm write, and `CacheDataSource`
    would then read the rest of that open from the network uncached.
- **Android mpv**: `loadSource` opens the final URL when it resolved in time (single use; `retry()`
  opens the add-on URL). Warm ranges are fetched and discarded as on desktop (head, tail, resume
  window), so the storage has them ready.
- **Skipped**: streams with request headers, YouTube, HLS/DASH, non-HTTP(S) and loopback sources
  (torrents, local servers). Plays from the start only resolve.
- Logs carry hosts only, never URLs or tokens.
- **iOS**: left alone.
- Covered by `StreamStartupWarmupTest` (androidHostTest, MockWebServer). It covers the redirect
  walk, player requests skipping the add-on, fallback on a failing final URL, warm ranges with and
  without a cache reader, metered and from-the-start plays, budget fallback, skipped sources,
  releasing only the playback's own warm-up, the yield, the cache fill under the source key, and
  the range maths.
- **Not measured on a device yet.** The desktop numbers above are the only measurement.

#### Subtitle format chip

- `subtitleFormatBadgeFromName` (`SubtitleAudioModels.kt`) reads PGS/SUP/HDMV, VobSub/IDX, DVB and
  ASS/SSA as whole words from a name.
- `SubtitleModal`'s option row shows it as a small chip beside the language. Built-in tracks read
  the format from the track label (ExoPlayer labels carry it through
  `CustomDefaultTrackNameProvider`), and add-on subtitles from their title, label or display name.
- Mobile's `SubtitleTrack` has no codec field, so desktop's mpv codec lookup isn't ported.
- Covered in `SubtitleSelectionModelTest`.
