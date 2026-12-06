package com.nuvio.app.features.player

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Warms a direct stream before the player opens it (fork change, see docs/FORK_CHANGES.md; ported
 * from the desktop fork's `StreamStartupWarmup`).
 *
 * ExoPlayer opens a remote Matroska file with several requests in a row (header, the Cues index at
 * the end, then the resume position), and every one of them used to walk the add-on's redirect
 * chain again to the debrid storage. Debrid storage (TorBox measured on desktop) also answers the
 * first request for a part of a file slowly (~1.2 s) and repeat requests quickly (~0.5 s).
 *
 * - While the player surface is built, this follows the add-on link's redirects to the final
 *   download URL. Requests the player makes for the add-on URL are then sent straight to the final
 *   URL by [interceptor], below the player's caches, so cache keys and everything else that
 *   matches on the add-on URL are unchanged. A first request waits for the resolve at most until
 *   [StreamStartupWarmupEngine.RESOLVE_BUDGET_MS] after the start, then goes to the add-on URL.
 *   If the final URL fails, the add-on URL is used for the rest of the playback.
 * - For resumes on an unmetered network, it also fetches the end of the file and the area around
 *   the resume position. With ExoPlayer they are read through the player's own disk cache
 *   ([cacheWarmRangeReader]), so the player then reads them from disk; with mpv the data is only
 *   fetched, so the storage has it ready. Plays from the start only resolve.
 *
 * Streams with request headers, non-HTTP(S) sources, loopback hosts (torrents, local servers) and
 * HLS/DASH are left alone. Logs carry the host only, never the URL or its tokens.
 */
internal object StreamStartupWarmup {
    private val engine by lazy { StreamStartupWarmupEngine(PlayerPlaybackNetworking.warmupHttpClient) }

    /** Requests for a warmed add-on URL go to its final URL. Installed on the player's HTTP client. */
    val interceptor: Interceptor = Interceptor { chain -> engine.intercept(chain) }

    /** Starts warming [sourceUrl], replacing any earlier warm-up. Returns a token for [release]. */
    fun start(
        sourceUrl: String,
        requestHeaders: Map<String, String>,
        streamType: String?,
        resumeFraction: Double?,
        fetchWarmRanges: Boolean,
    ): Any = engine.start(sourceUrl, requestHeaders, streamType, resumeFraction, fetchWarmRanges)

    /** Ends the warm-up [token] started, if it is still the current one. */
    fun release(token: Any) = engine.release(token)

    /** Lets warm ranges of [sourceUrl] be read through the player's cache instead of only fetched. */
    fun attachCacheReader(sourceUrl: String, reader: WarmRangeReader) = engine.attachCacheReader(sourceUrl, reader)

    /** Called before the player reads [sourceUrl] from [position]; see [StreamStartupWarmupEngine.yieldTo]. */
    fun yieldTo(sourceUrl: String, position: Long) = engine.yieldTo(sourceUrl, position)

    /**
     * The URL mpv should open for [sourceUrl]: the final URL if resolved within the budget, else
     * [sourceUrl]. Single use: a later reload of the same source opens the add-on URL as before.
     * Blocks, so call it off the main thread.
     */
    fun sourceForPlayer(sourceUrl: String): String = engine.sourceForPlayer(sourceUrl)
}

/** Reads a part of the source, normally through the player's cache, until done or told to stop. */
internal fun interface WarmRangeReader {
    /** Reads [range] (inclusive byte offsets); returns the bytes read. Stops early once [shouldStop]. */
    fun read(range: LongRange, shouldStop: () -> Boolean): Long
}

internal class StreamStartupWarmupEngine(
    private val client: OkHttpClient,
    private val allowLoopback: Boolean = false,
    /** How long after [start] the player may wait for the final URL before using the original. */
    private val resolveBudgetMs: Long = RESOLVE_BUDGET_MS,
    private val warmFetchTimeoutMs: Long = WARM_FETCH_TIMEOUT_MS,
    /** Longest a player read waits for a warm read of the same area to stop. */
    private val yieldWaitMs: Long = YIELD_WAIT_MS,
    private val entryLifetimeMs: Long = ENTRY_LIFETIME_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class WarmRange(val range: LongRange) {
        @Volatile var stopped = false
        val done = CountDownLatch(1)
    }

    private class Entry(
        val sourceUrl: String,
        val startedAtMs: Long,
        val resumeFraction: Double?,
        val fetchWarmRanges: Boolean,
    ) {
        val resolved = CompletableFuture<Resolved?>()
        val tasks = mutableListOf<Future<*>>()
        val calls = CopyOnWriteArrayList<Call>()
        val warmRanges = CopyOnWriteArrayList<WarmRange>()
        @Volatile var cancelled = false
        @Volatile var playerSourceTaken = false
        @Volatile var finalUrlFailed = false
        @Volatile var cacheReader: WarmRangeReader? = null
    }

    internal data class Resolved(val url: String, val sizeBytes: Long?, val hops: Int)

    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "nuvio-stream-warmup").apply { isDaemon = true }
    }
    private val lock = Any()
    private var current: Entry? = null

    /** Ranges and outcome of the last warm-up, exposed for tests. */
    @Volatile internal var lastWarmRanges: List<LongRange> = emptyList()
        private set
    internal val lastWarmDone = CompletableFuture<Int>()
    internal val warmBytesRead = AtomicLong()

    fun start(
        sourceUrl: String,
        requestHeaders: Map<String, String>,
        streamType: String?,
        resumeFraction: Double?,
        fetchWarmRanges: Boolean,
    ): Any {
        cancelCurrent()
        if (!isEligible(sourceUrl, requestHeaders, streamType)) return Unit
        val entry = Entry(sourceUrl, clock(), resumeFraction, fetchWarmRanges)
        synchronized(lock) { current = entry }
        submit(entry) {
            val resolved = runCatching { resolve(entry, sourceUrl) }.getOrNull()
            entry.resolved.complete(resolved)
            if (entry.cancelled) return@submit
            val host = sourceHostForLog(sourceUrl)
            if (resolved == null) {
                Log.i(TAG, "unresolved host=$host ms=${clock() - entry.startedAtMs}")
                return@submit
            }
            Log.i(
                TAG,
                "resolved host=$host final=${sourceHostForLog(resolved.url)} hops=${resolved.hops} " +
                    "ms=${clock() - entry.startedAtMs} sizeKnown=${resolved.sizeBytes != null}",
            )
            warm(entry, resolved)
        }
        return entry
    }

    fun release(token: Any) {
        val released = synchronized(lock) {
            if (current === token) current.also { current = null } else null
        } ?: return
        cancel(released)
    }

    fun attachCacheReader(sourceUrl: String, reader: WarmRangeReader) {
        currentFor(sourceUrl)?.cacheReader = reader
    }

    /**
     * A warm read locks the part of the player's cache it is filling, and a player read reaching a
     * locked part would bypass the cache for the rest of that read. So before the player reads
     * [sourceUrl] from [position], every unfinished warm range containing it stops after its current
     * chunk, and this waits (at most [yieldWaitMs]) until it has.
     */
    fun yieldTo(sourceUrl: String, position: Long) {
        val entry = currentFor(sourceUrl) ?: return
        val deadline = clock() + yieldWaitMs
        entry.warmRanges.forEach { warmRange ->
            if (position !in warmRange.range || warmRange.done.count == 0L) return@forEach
            warmRange.stopped = true
            val waitMs = (deadline - clock()).coerceAtLeast(0L)
            runCatching { warmRange.done.await(waitMs, TimeUnit.MILLISECONDS) }
        }
    }

    fun sourceForPlayer(sourceUrl: String): String {
        val entry = synchronized(lock) {
            current?.takeIf { it.sourceUrl == sourceUrl && !it.cancelled && !it.playerSourceTaken }
                ?.also { it.playerSourceTaken = true }
        } ?: return sourceUrl
        if (clock() - entry.startedAtMs > entryLifetimeMs) return sourceUrl
        val resolved = awaitResolved(entry)
        return if (resolved != null && resolved.url != sourceUrl) {
            Log.i(TAG, "player opens final URL host=${sourceHostForLog(resolved.url)} hops=${resolved.hops}")
            resolved.url
        } else {
            sourceUrl
        }
    }

    /** The final URL a player request for [url] should go to, or null to keep [url]. May wait for the resolve. */
    fun finalUrlFor(url: String): String? {
        val entry = currentFor(url) ?: return null
        if (entry.finalUrlFailed) return null
        val resolved = awaitResolved(entry) ?: return null
        if (entry.cancelled || entry.finalUrlFailed) return null
        return resolved.url.takeIf { it != url }
    }

    fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val originalUrl = request.url.toString()
        val finalUrl = finalUrlFor(originalUrl)?.toHttpUrlOrNull() ?: return chain.proceed(request)
        val response = try {
            chain.proceed(request.newBuilder().url(finalUrl).build())
        } catch (error: IOException) {
            // A cancelled load (seek, stop) is not the final URL's fault.
            if (chain.call().isCanceled()) throw error
            markFinalUrlFailed(originalUrl, "error=${error::class.simpleName}")
            return chain.proceed(request)
        }
        if (response.code >= 400) {
            response.close()
            markFinalUrlFailed(originalUrl, "status=${response.code}")
            return chain.proceed(request)
        }
        return response
    }

    private fun markFinalUrlFailed(sourceUrl: String, reason: String) {
        val entry = currentFor(sourceUrl) ?: return
        if (entry.finalUrlFailed) return
        entry.finalUrlFailed = true
        Log.w(TAG, "final URL failed ($reason), using the add-on URL host=${sourceHostForLog(sourceUrl)}")
    }

    private fun currentFor(sourceUrl: String): Entry? = synchronized(lock) {
        current?.takeIf { it.sourceUrl == sourceUrl && !it.cancelled }
    }

    private fun awaitResolved(entry: Entry): Resolved? {
        val waitMs = (entry.startedAtMs + resolveBudgetMs - clock()).coerceAtLeast(0L)
        return runCatching { entry.resolved.get(waitMs, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private fun cancelCurrent() {
        val previous = synchronized(lock) { current.also { current = null } } ?: return
        cancel(previous)
    }

    private fun cancel(entry: Entry) {
        entry.cancelled = true
        entry.resolved.complete(null)
        entry.warmRanges.forEach { it.stopped = true }
        entry.calls.forEach { it.cancel() }
        synchronized(entry.tasks) { entry.tasks.forEach { it.cancel(true) } }
    }

    private fun isEligible(sourceUrl: String, requestHeaders: Map<String, String>, streamType: String?): Boolean {
        // Streams that need custom headers keep their existing path untouched.
        if (requestHeaders.isNotEmpty()) return false
        if (streamType == "hls" || streamType == "dash") return false
        val url = sourceUrl.toHttpUrlOrNull() ?: return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        if (!allowLoopback && isLoopbackHost(url.host)) return false
        val path = url.encodedPath.lowercase()
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return false
        return true
    }

    /** Follows redirects with one-byte range requests; returns the final URL and the file size. */
    private fun resolve(entry: Entry, sourceUrl: String): Resolved? {
        var url = sourceUrl.toHttpUrlOrNull() ?: return null
        for (hops in 0..MAX_REDIRECTS) {
            if (entry.cancelled) return null
            val remainingMs = entry.startedAtMs + resolveBudgetMs - clock()
            if (remainingMs <= 0L) return null
            execute(entry, url.toString(), "bytes=0-0", remainingMs).use { response ->
                response.body?.byteStream()?.readBounded(1L)
                val location = response.header("Location")
                when {
                    response.code in REDIRECT_STATUSES && location != null -> {
                        url = url.resolve(location) ?: return null
                    }
                    response.code == 206 || response.code == 200 ->
                        return Resolved(url.toString(), totalSizeFrom(response), hops)
                    else -> return null
                }
            }
        }
        return null
    }

    private fun warm(entry: Entry, resolved: Resolved) {
        // From the start the player reads the head itself straight away: parallel fetches only
        // compete with it (measured on desktop: no gain). Resolve only.
        val fraction = entry.resumeFraction?.takeIf { it > 0.0 && it < 1.0 } ?: return
        if (!entry.fetchWarmRanges) return
        val size = resolved.sizeBytes ?: return
        val reader = entry.cacheReader
        // ExoPlayer reads the head as soon as the URL resolves, through its cache: a warm read of it
        // would only lock that part of the cache in its way. mpv gets the head fetched as on desktop.
        val ranges = warmRanges(size, fraction, includeHead = reader == null)
        lastWarmRanges = ranges
        val warmRanges = ranges.map(::WarmRange)
        entry.warmRanges += warmRanges
        val fetches = warmRanges.map { warmRange ->
            val future = CompletableFuture<Boolean>()
            submit(entry) {
                val ok = try {
                    runCatching {
                        if (reader != null) {
                            val read = reader.read(warmRange.range) { entry.cancelled || warmRange.stopped }
                            warmBytesRead.addAndGet(read)
                            read > 0L
                        } else {
                            fetchAndDiscard(entry, resolved.url, warmRange.range)
                        }
                    }.getOrDefault(false)
                } finally {
                    warmRange.done.countDown()
                }
                future.complete(ok)
            }
            future
        }
        CompletableFuture.allOf(*fetches.toTypedArray()).whenComplete { _, _ ->
            val ok = fetches.count { it.getNow(false) }
            lastWarmDone.complete(ok)
            if (!entry.cancelled) {
                Log.i(
                    TAG,
                    "warmed ranges=${ranges.size} ok=$ok viaCache=${reader != null} ms=${clock() - entry.startedAtMs}",
                )
            }
        }
    }

    private fun fetchAndDiscard(entry: Entry, url: String, range: LongRange): Boolean =
        execute(entry, url, "bytes=${range.first}-${range.last}", warmFetchTimeoutMs).use { response ->
            // Read at most the requested length even if the server ignores the range.
            response.body?.byteStream()?.readBounded(range.last - range.first + 1)
            val ok = response.code in 200..299
            if (ok) warmBytesRead.addAndGet(range.last - range.first + 1)
            ok
        }

    private fun execute(entry: Entry, url: String, range: String, timeoutMs: Long): Response {
        val call = client.newCall(
            Request.Builder()
                .url(url)
                .header("Range", range)
                .header("User-Agent", PlayerPlaybackNetworking.DEFAULT_USER_AGENT)
                .get()
                .build(),
        )
        call.timeout().timeout(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        entry.calls += call
        try {
            if (entry.cancelled) call.cancel()
            return call.execute()
        } finally {
            entry.calls -= call
        }
    }

    private fun submit(entry: Entry, task: () -> Unit) {
        synchronized(entry.tasks) {
            if (entry.cancelled) return
            entry.tasks += executor.submit { runCatching(task) }
        }
    }

    internal companion object {
        private const val TAG = "StreamWarmup"
        const val RESOLVE_BUDGET_MS = 5_000L
        const val WARM_FETCH_TIMEOUT_MS = 20_000L
        const val YIELD_WAIT_MS = 3_000L
        const val ENTRY_LIFETIME_MS = 120_000L
        const val MAX_REDIRECTS = 8
        private const val MB = 1L shl 20
        const val HEAD_BYTES = 4 * MB
        const val TAIL_BYTES = 4 * MB
        const val RESUME_BEFORE_BYTES = 2 * MB
        const val RESUME_AFTER_BYTES = 6 * MB
        /** Warm reads through the cache go a chunk at a time, so a player read waits at most one chunk. */
        const val CACHE_CHUNK_BYTES = MB
        private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)

        /**
         * The start of the file (when [includeHead]), its end (where Matroska/MP4 indexes usually
         * live) and the estimated resume area.
         */
        fun warmRanges(sizeBytes: Long, resumeFraction: Double?, includeHead: Boolean = true): List<LongRange> {
            if (sizeBytes <= 0L) return emptyList()
            val last = sizeBytes - 1
            val head = 0L..minOf(HEAD_BYTES - 1, last)
            val ranges = mutableListOf<LongRange>()
            if (includeHead) ranges += head
            if (sizeBytes > HEAD_BYTES) ranges += maxOf(HEAD_BYTES, sizeBytes - TAIL_BYTES)..last
            val fraction = resumeFraction?.takeIf { it > 0.0 && it < 1.0 }
            if (fraction != null) {
                val offset = (sizeBytes * fraction).toLong()
                val from = (offset - RESUME_BEFORE_BYTES).coerceIn(0L, last)
                val to = (offset + RESUME_AFTER_BYTES - 1).coerceIn(from, last)
                val covered = (ranges + listOf(head)).any { from >= it.first && to <= it.last }
                if (!covered) ranges += from..to
            }
            return ranges
        }

        fun totalSizeFrom(response: Response): Long? {
            response.header("Content-Range")?.let { contentRange ->
                return contentRange.substringAfterLast('/', "").trim().toLongOrNull()
            }
            if (response.code != 200) return null
            return response.header("Content-Length")?.trim()?.toLongOrNull()
        }

        fun isLoopbackHost(host: String): Boolean {
            val normalized = host.lowercase().trim('[', ']')
            return normalized == "localhost" || normalized.endsWith(".localhost") ||
                normalized == "::1" || normalized.startsWith("127.") || normalized == "0.0.0.0"
        }

        private fun InputStream.readBounded(maxBytes: Long) {
            val buffer = ByteArray(64 * 1024)
            var remaining = maxBytes
            while (remaining > 0) {
                val read = read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) break
                remaining -= read
            }
        }
    }
}

/**
 * A [WarmRangeReader] that reads through [factory], the player's own (cached) data source factory,
 * keyed by [sourceUrl] exactly as the player's reads are, so the warmed bytes land in the cache the
 * player reads from. Reads a [StreamStartupWarmupEngine.CACHE_CHUNK_BYTES] chunk per open.
 */
internal fun cacheWarmRangeReader(factory: DataSource.Factory, sourceUrl: String): WarmRangeReader =
    WarmRangeReader { range, shouldStop ->
        val uri = Uri.parse(sourceUrl)
        val buffer = ByteArray(64 * 1024)
        var position = range.first
        var total = 0L
        while (position <= range.last && !shouldStop()) {
            val length = minOf(StreamStartupWarmupEngine.CACHE_CHUNK_BYTES, range.last - position + 1)
            val source = factory.createDataSource()
            var read = 0L
            try {
                source.open(DataSpec.Builder().setUri(uri).setPosition(position).setLength(length).build())
                while (read < length) {
                    val n = source.read(buffer, 0, minOf(buffer.size.toLong(), length - read).toInt())
                    if (n == C.RESULT_END_OF_INPUT) break
                    read += n
                }
            } finally {
                runCatching { source.close() }
            }
            total += read
            if (read < length) break
            position += length
        }
        total
    }

/**
 * Passes everything to [upstream], but before a read of [sourceUrl] lets a warm read of the same
 * area finish its chunk and stop ([StreamStartupWarmup.yieldTo]).
 */
internal class WarmupYieldingDataSourceFactory(
    private val upstream: DataSource.Factory,
    private val sourceUrl: String,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = object : DataSource {
        private val delegate = upstream.createDataSource()

        override fun addTransferListener(transferListener: TransferListener) =
            delegate.addTransferListener(transferListener)

        override fun open(dataSpec: DataSpec): Long {
            if (dataSpec.uri.toString() == sourceUrl) StreamStartupWarmup.yieldTo(sourceUrl, dataSpec.position)
            return delegate.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = delegate.read(buffer, offset, length)

        override fun getUri(): Uri? = delegate.uri

        override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

        override fun close() = delegate.close()
    }
}
