package com.nuvio.app.features.player

import android.app.Application
import android.net.Uri
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Stream warm-up before the player opens a source (fork change, see docs/FORK_CHANGES.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StreamStartupWarmupTest {
    private val server = MockWebServer()
    private val fileSize = 64L shl 20
    private val ranges: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val addonHits = AtomicInteger()
    private val stall = CountDownLatch(1)
    @Volatile private var cdnForbidden = false
    /** Holds the add-on's first answer, so a reader attached right after start is there before the resolve ends. */
    @Volatile private var addonDelayMs = 0L
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()

    private val source get() = server.url("/addon/resolve").toString()
    private val finalUrl get() = server.url("/cdn/file.mkv?token=abc").toString()

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path?.substringBefore('?')) {
                "/addon/resolve" -> {
                    addonHits.incrementAndGet()
                    if (addonDelayMs > 0) Thread.sleep(addonDelayMs)
                    MockResponse().setResponseCode(302).setHeader("Location", "/hop2")
                }
                "/hop2" -> MockResponse().setResponseCode(307).setHeader("Location", finalUrl)
                "/cdn/file.mkv" -> if (cdnForbidden) MockResponse().setResponseCode(403) else serveRange(request)
                "/slow" -> {
                    stall.await(10, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(204)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        stall.countDown()
        server.shutdown()
    }

    private fun serveRange(request: RecordedRequest): MockResponse {
        val header = request.getHeader("Range").orEmpty()
        ranges += header
        val (from, to) = header.removePrefix("bytes=").split('-').let { it[0].toLong() to it[1].toLong() }
        val length = (to - from + 1).toInt()
        return MockResponse()
            .setResponseCode(206)
            .setHeader("Content-Range", "bytes $from-$to/$fileSize")
            .setBody(Buffer().write(ByteArray(length)))
    }

    private fun engine(budgetMs: Long = 5_000L) =
        StreamStartupWarmupEngine(client, allowLoopback = true, resolveBudgetMs = budgetMs)

    private fun StreamStartupWarmupEngine.startPlain(url: String, resumeFraction: Double? = null, warm: Boolean = true) =
        start(url, emptyMap(), streamType = null, resumeFraction = resumeFraction, fetchWarmRanges = warm)

    @Test
    fun followsRedirectsAndHandsThePlayerTheFinalUrl() {
        val engine = engine()
        engine.startPlain(source)
        assertEquals(finalUrl, engine.finalUrlFor(source))
        assertEquals(finalUrl, engine.sourceForPlayer(source))
    }

    @Test
    fun theMpvSourceIsUsedOnlyOnce() {
        val engine = engine()
        engine.startPlain(source)
        assertEquals(finalUrl, engine.sourceForPlayer(source))
        assertEquals(source, engine.sourceForPlayer(source))
    }

    @Test
    fun playerRequestsSkipTheRedirectChain() {
        val engine = engine()
        engine.startPlain(source)
        val player = OkHttpClient.Builder().addInterceptor { engine.intercept(it) }.build()
        repeat(3) { index ->
            player.newCall(Request.Builder().url(source).header("Range", "bytes=$index-$index").build()).execute().use { response ->
                assertEquals(206, response.code)
            }
        }
        // Only the warm-up's own resolve went through the add-on.
        assertEquals(1, addonHits.get())
    }

    @Test
    fun aFailingFinalUrlFallsBackToTheAddonUrl() {
        val engine = engine()
        engine.startPlain(source)
        assertEquals(finalUrl, engine.finalUrlFor(source))
        cdnForbidden = true
        val player = OkHttpClient.Builder().addInterceptor { engine.intercept(it) }.build()
        player.newCall(Request.Builder().url(source).build()).execute().close()
        assertEquals(2, addonHits.get())
        assertNull(engine.finalUrlFor(source))
    }

    @Test
    fun resumesWarmTheStartEndAndResumeArea() {
        val engine = engine()
        engine.startPlain(source, resumeFraction = 0.5)
        engine.finalUrlFor(source)
        assertEquals(3, engine.lastWarmDone.get(10, TimeUnit.SECONDS))
        val mb = 1L shl 20
        val half = fileSize / 2
        val expected = setOf(
            "bytes=0-${4 * mb - 1}",
            "bytes=${fileSize - 4 * mb}-${fileSize - 1}",
            "bytes=${half - 2 * mb}-${half + 6 * mb - 1}",
        )
        assertTrue(ranges.containsAll(expected), "warm ranges were $ranges")
    }

    @Test
    fun aCacheReaderGetsTheEndAndResumeAreaButNotTheHead() {
        val engine = engine()
        val read = Collections.synchronizedList(mutableListOf<LongRange>())
        addonDelayMs = 300
        engine.startPlain(source, resumeFraction = 0.5)
        engine.attachCacheReader(source) { range, _ ->
            read += range
            range.last - range.first + 1
        }
        assertEquals(2, engine.lastWarmDone.get(10, TimeUnit.SECONDS))
        val mb = 1L shl 20
        val half = fileSize / 2
        assertEquals(setOf((fileSize - 4 * mb)..(fileSize - 1), (half - 2 * mb)..(half + 6 * mb - 1)), read.toSet())
        // The reader fetched them; the warm-up itself only resolved.
        assertEquals(listOf("bytes=0-0"), ranges.toList())
    }

    @Test
    fun meteredNetworksAndPlaysFromTheStartOnlyResolve() {
        val engine = engine()
        engine.startPlain(source, resumeFraction = null)
        assertEquals(finalUrl, engine.finalUrlFor(source))
        engine.startPlain(source, resumeFraction = 0.5, warm = false)
        assertEquals(finalUrl, engine.finalUrlFor(source))
        Thread.sleep(300)
        assertEquals(listOf("bytes=0-0", "bytes=0-0"), ranges.toList())
        assertTrue(engine.lastWarmRanges.isEmpty())
    }

    @Test
    fun aSlowResolveFallsBackToTheOriginalUrlWithinTheBudget() {
        val engine = engine(budgetMs = 300L)
        val slow = server.url("/slow").toString()
        engine.startPlain(slow)
        val started = System.nanoTime()
        assertNull(engine.finalUrlFor(slow))
        assertEquals(slow, engine.sourceForPlayer(slow))
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000, "player waited past the budget")
    }

    @Test
    fun headerStreamsAdaptiveStreamsAndOtherUrlsAreLeftUntouched() {
        val engine = engine()
        engine.start(source, mapOf("Referer" to "https://example.com"), null, null, true)
        assertNull(engine.finalUrlFor(source))
        engine.start(source, emptyMap(), "hls", null, true)
        assertNull(engine.finalUrlFor(source))
        engine.startPlain(server.url("/addon/master.m3u8").toString())
        assertNull(engine.finalUrlFor(server.url("/addon/master.m3u8").toString()))
        engine.startPlain(source)
        assertNull(engine.finalUrlFor(server.url("/other").toString()))
        assertEquals(finalUrl, engine.finalUrlFor(source))
        assertEquals(1, addonHits.get())
    }

    @Test
    fun loopbackAndNonHttpSourcesAreNotWarmedByDefault() {
        val engine = StreamStartupWarmupEngine(client)
        engine.startPlain(source)
        assertNull(engine.finalUrlFor(source))
        engine.startPlain("file:///sdcard/video.mkv")
        assertEquals("file:///sdcard/video.mkv", engine.sourceForPlayer("file:///sdcard/video.mkv"))
        assertEquals(0, addonHits.get())
    }

    @Test
    fun releaseEndsOnlyTheWarmUpItStarted() {
        val engine = engine()
        val first = engine.startPlain(source)
        val second = engine.startPlain(source)
        // The earlier playback's surface going away must not end the newer one.
        engine.release(first)
        assertEquals(finalUrl, engine.finalUrlFor(source))
        engine.release(second)
        assertNull(engine.finalUrlFor(source))
    }

    @Test
    fun releaseStopsAPendingResolve() {
        val engine = engine()
        val slow = server.url("/slow").toString()
        val token = engine.startPlain(slow)
        engine.release(token)
        assertEquals(slow, engine.sourceForPlayer(slow))
    }

    @Test
    fun aPlayerReadWaitsForAWarmReadOfTheSameAreaToStop() {
        val engine = engine()
        val reading = CountDownLatch(1)
        val stoppedSeen = CountDownLatch(1)
        addonDelayMs = 300
        engine.startPlain(source, resumeFraction = 0.5)
        engine.attachCacheReader(source) { range, shouldStop ->
            if (range.last == fileSize - 1) {
                reading.countDown()
                while (!shouldStop()) Thread.sleep(5)
                stoppedSeen.countDown()
            }
            1L
        }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        // A read outside every warm range does not wait.
        engine.yieldTo(source, 10L)
        assertEquals(1L, stoppedSeen.count)
        engine.yieldTo(source, fileSize - 100)
        assertEquals(0L, stoppedSeen.count)
    }

    @Test
    fun theCacheReaderFillsThePlayersCacheUnderTheSourceKey() {
        val context = RuntimeEnvironment.getApplication()
        val dir = File(context.cacheDir, "warmup-test-${System.nanoTime()}")
        val cache = SimpleCache(dir, NoOpCacheEvictor(), StandaloneDatabaseProvider(context))
        try {
            val data = ByteArray(5 shl 20) { (it % 251).toByte() }
            val factory = CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory { ByteArrayDataSource(data) }
            val url = "https://addon.example.com/resolve/file.mkv"
            val range = (1L shl 20)..((3L shl 20) + 10)
            val read = cacheWarmRangeReader(factory, url).read(range) { false }
            assertEquals(range.last - range.first + 1, read)
            assertTrue(cache.isCached(Uri.parse(url).toString(), range.first, read))
            assertTrue(!cache.isCached(url, 0L, 1L))
        } finally {
            cache.release()
            dir.deleteRecursively()
        }
    }

    @Test
    fun warmRangesStayInsideSmallFilesAndSkipCoveredResumeAreas() {
        val mb = 1L shl 20
        assertEquals(listOf(0L..(mb - 1)), StreamStartupWarmupEngine.warmRanges(mb, 0.5))
        val tenMb = 10 * mb
        val early = StreamStartupWarmupEngine.warmRanges(tenMb, 0.05)
        // Resume at 5% = 0.5 MB: its window starts at 0 (clamped) and runs to 6.5 MB.
        assertEquals(listOf(0L..(4 * mb - 1), (6 * mb)..(tenMb - 1), 0L..(6 * mb + mb / 2 - 1)), early)
        // A resume area already inside the tail fetch is not requested twice.
        assertEquals(2, StreamStartupWarmupEngine.warmRanges(tenMb, 0.95).size)
        assertEquals(emptyList(), StreamStartupWarmupEngine.warmRanges(0, null))
        // Without the head (ExoPlayer reads it itself): the end and the resume area only.
        val hundredMb = 100 * mb
        assertEquals(
            listOf((96 * mb)..(hundredMb - 1), (48 * mb)..(56 * mb - 1)),
            StreamStartupWarmupEngine.warmRanges(hundredMb, 0.5, includeHead = false),
        )
        // A small file whose resume area lies inside the head is not fetched for it either.
        assertEquals(emptyList(), StreamStartupWarmupEngine.warmRanges(3 * mb, 0.5, includeHead = false))
    }
}
