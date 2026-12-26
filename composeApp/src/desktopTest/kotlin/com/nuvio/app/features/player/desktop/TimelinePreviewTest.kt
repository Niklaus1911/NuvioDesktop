package com.nuvio.app.features.player.desktop

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimelinePreviewTest {
    private class FakeReader(
        val onRead: (Long) -> ByteArray?,
        val closed: CountDownLatch = CountDownLatch(1),
    ) : TimelineFrameReader {
        override fun read(positionMs: Long): ByteArray? = onRead(positionMs)
        override fun close() = closed.countDown()
    }

    private val delivered = Collections.synchronizedList(mutableListOf<Pair<Long, Boolean>>())

    private fun awaitDelivered(count: Int) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (delivered.size < count && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals(count, delivered.size, "delivered=$delivered")
    }

    @Test
    fun onlyTheNewestWaitingPositionIsRead() {
        val reads = Collections.synchronizedList(mutableListOf<Long>())
        val firstStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reader = FakeReader({ position ->
            reads += position
            firstStarted.countDown()
            release.await(3, TimeUnit.SECONDS)
            byteArrayOf(1)
        })
        val preview = TimelinePreview({ reader }, { true }, { position, jpeg -> delivered += position to (jpeg != null) })

        preview.request(1L)
        assertTrue(firstStarted.await(3, TimeUnit.SECONDS))
        preview.request(2L)
        preview.request(3L)
        release.countDown()
        awaitDelivered(2)

        assertEquals(listOf(1L, 3L), reads.toList())
        assertEquals(listOf(1L to true, 3L to true), delivered.toList())
        preview.request(1L)
        awaitDelivered(3)
        assertEquals(2, reads.size, "a cached frame must not be read again")
        preview.close()
    }

    @Test
    fun nothingIsReadWhilePlaybackNeedsTheConnection() {
        val opened = AtomicInteger()
        val preview = TimelinePreview(
            openReader = {
                opened.incrementAndGet()
                null
            },
            mayRead = { false },
            deliver = { position, jpeg -> delivered += position to (jpeg != null) },
        )
        preview.request(1L)
        awaitDelivered(1)
        assertEquals(0, opened.get())
        assertEquals(listOf(1L to false), delivered.toList())
        preview.close()
    }

    @Test
    fun theReaderIsClosedWhenPlaybackRunsLow() {
        val mayRead = AtomicBoolean(true)
        val reader = FakeReader({ byteArrayOf(1) })
        val preview = TimelinePreview(
            openReader = { reader },
            mayRead = mayRead::get,
            deliver = { position, jpeg -> delivered += position to (jpeg != null) },
        )
        preview.request(1L)
        awaitDelivered(1)
        mayRead.set(false)
        preview.request(2L)
        awaitDelivered(2)
        assertEquals(0L, reader.closed.count)
        preview.request(1L)
        awaitDelivered(3)
        assertEquals(listOf(1L to true, 2L to false, 1L to true), delivered.toList())
        preview.close()
    }

    @Test
    fun givesUpOnASourceThatKeepsFailing() {
        val opened = AtomicInteger()
        val preview = TimelinePreview(
            openReader = {
                opened.incrementAndGet()
                error("refused")
            },
            mayRead = { true },
            deliver = { position, jpeg -> delivered += position to (jpeg != null) },
        )
        repeat(5) { index ->
            preview.request(index.toLong())
            awaitDelivered(index + 1)
        }
        assertEquals(2, opened.get())
        assertTrue(delivered.none { it.second })
        preview.close()
    }

    @Test
    fun aSourceThatWorkedIsTriedAgainAfterAPause() {
        val online = AtomicBoolean(true)
        val reads = AtomicInteger()
        val preview = TimelinePreview(
            openReader = {
                FakeReader({
                    reads.incrementAndGet()
                    if (online.get()) byteArrayOf(1) else null
                })
            },
            mayRead = { true },
            deliver = { position, jpeg -> delivered += position to (jpeg != null) },
            retryAfterMs = 300L,
        )
        fun request(position: Long) {
            preview.request(position)
            awaitDelivered(position.toInt())
        }
        request(1L)
        online.set(false)
        request(2L)
        request(3L)
        request(4L)
        assertEquals(3, reads.get(), "no reads during the pause")
        online.set(true)
        Thread.sleep(350)
        request(5L)
        assertEquals(listOf(true, false, false, false, true), delivered.map { it.second })
        preview.close()
    }

    @Test
    fun closesTheReaderWhenIdleAndReopensItOnDemand() {
        val readers = Collections.synchronizedList(mutableListOf<FakeReader>())
        val preview = TimelinePreview(
            openReader = { FakeReader({ byteArrayOf(1) }).also { readers += it } },
            mayRead = { true },
            deliver = { position, jpeg -> delivered += position to (jpeg != null) },
            idleMs = 50L,
        )
        preview.request(1L)
        awaitDelivered(1)
        assertTrue(readers.single().closed.await(3, TimeUnit.SECONDS))
        preview.request(2L)
        awaitDelivered(2)
        assertEquals(2, readers.size)
        preview.close()
    }

    @Test
    fun closeCancelsTheReadAndDeliversNothing() {
        val started = CountDownLatch(1)
        lateinit var reader: FakeReader
        val preview = TimelinePreview(
            openReader = { isCancelled ->
                FakeReader({
                    started.countDown()
                    while (!isCancelled()) Thread.sleep(5)
                    byteArrayOf(1)
                }).also { reader = it }
            },
            mayRead = { true },
            deliver = { position, jpeg -> delivered += position to (jpeg != null) },
        )
        preview.request(1L)
        assertTrue(started.await(3, TimeUnit.SECONDS))
        preview.close()
        assertTrue(reader.closed.await(3, TimeUnit.SECONDS))
        preview.request(2L)
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun localEngineStreamsGetNoSecondReader() {
        assertFalse(supportsTimelinePreview("http://127.0.0.1:11470/hash/0"))
        assertFalse(supportsTimelinePreview("http://localhost:8080/stream.mkv"))
        assertFalse(supportsTimelinePreview("magnet:?xt=urn:btih:abc"))
        assertFalse(supportsTimelinePreview(""))
        assertTrue(supportsTimelinePreview("https://cdn.example.invalid/movie.mkv"))
        assertTrue(supportsTimelinePreview("http://192.168.1.10:8096/movie.mkv"))
        assertTrue(supportsTimelinePreview("/home/user/Movie [2020].mkv"))
    }

    @Test
    fun remoteReadsNeedBufferedPlayback() {
        assertFalse(hasTimelinePreviewHeadroom(60_000L, 62_000L, 600_000L))
        assertTrue(hasTimelinePreviewHeadroom(60_000L, 70_000L, 600_000L))
        assertTrue(hasTimelinePreviewHeadroom(598_000L, 600_000L, 600_000L))
        assertFalse(hasTimelinePreviewHeadroom(0L, 0L, 0L))
    }

    @Test
    fun jsonCarriesAnInlineImageOrNone() {
        assertEquals("{\"positionMs\":5,\"image\":\"\"}", timelinePreviewJson(5L, null))
        assertEquals(
            "{\"positionMs\":5,\"image\":\"data:image/jpeg;base64,AQI=\"}",
            timelinePreviewJson(5L, byteArrayOf(1, 2)),
        )
    }

    @Test
    fun onlyHdrCurvesAreToneMapped() {
        assertNull(timelinePreviewToneMap("bt.1886"))
        assertNull(timelinePreviewToneMap(null))
        assertTrue("smpte2084" in timelinePreviewToneMap("pq").orEmpty())
        assertTrue("arib-std-b67" in timelinePreviewToneMap("hlg").orEmpty())
        assertContentEquals(charArrayOf(']'), timelinePreviewToneMap("pq")!!.takeLast(1).toCharArray())
    }
}
