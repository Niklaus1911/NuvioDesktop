package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.audiosync.LibmpvSpotReader
import com.sun.jna.Function
import com.sun.jna.Platform
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Real decoding. Skipped without libmpv and ffmpeg, unless NUVIO_REQUIRE_LIBMPV_TESTS is set. */
class LibmpvFrameReaderTest {
    private val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)

    private fun available(): Boolean {
        val ffmpeg = runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false)
        val ready = ffmpeg && LibmpvSpotReader.mpv != null
        // libmpv refuses to start under a comma-decimal locale; in the app the player bridge sets this.
        if (ready) {
            Function.getFunction(Platform.C_LIBRARY_NAME, "setlocale")
                .invokePointer(arrayOf<Any>(if (Platform.isLinux()) 1 else 4, "C"))
        }
        if (System.getenv("NUVIO_REQUIRE_LIBMPV_TESTS") != null) assertTrue(ready, "libmpv and ffmpeg are required")
        return ready
    }

    private fun withClip(vararg encode: String, size: String = "1280x720", filter: String = "", test: (File) -> Unit) {
        val directory = Files.createTempDirectory("timeline-preview-test").toFile()
        try {
            val clip = directory.resolve("clip.mkv")
            val command = buildList {
                addAll(listOf("ffmpeg", "-v", "error", "-y"))
                listOf("0xff0000", "0x00ff00", "0x0000ff", "0xffff00").forEach { color ->
                    addAll(listOf("-f", "lavfi", "-i", "color=c=$color:s=$size:r=25:d=5"))
                }
                addAll(listOf("-filter_complex", "concat=n=4:v=1:a=0$filter"))
                addAll(encode)
                add(clip.absolutePath)
            }
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), output)
            test(clip)
        } finally {
            directory.deleteRecursively()
        }
    }

    private val sdr = arrayOf("-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "25")

    private fun open(url: String, headers: Map<String, String> = emptyMap()) =
        assertNotNull(LibmpvFrameReader.open(url, headers, "") { false })

    private fun decode(jpeg: ByteArray?): BufferedImage =
        assertNotNull(ImageIO.read(ByteArrayInputStream(assertNotNull(jpeg))))

    private fun assertColor(expected: Color, image: BufferedImage, message: String) {
        val actual = Color(image.getRGB(image.width / 2, image.height / 2))
        val distance = abs(expected.red - actual.red) + abs(expected.green - actual.green) + abs(expected.blue - actual.blue)
        assertTrue(distance < 120, "$message: expected $expected, got $actual")
    }

    @Test
    fun everySeekReturnsTheFrameOfItsOwnPosition() {
        if (!available()) return
        withClip(*sdr) { clip ->
            open(clip.absolutePath).use { reader ->
                val random = Random(7)
                repeat(60) { index ->
                    val positionMs = random.nextLong(0L, 19_900L)
                    val image = decode(reader.read(positionMs))
                    assertEquals(320 to 180, image.width to image.height)
                    assertColor(colors[(positionMs / 5_000L).toInt()], image, "read $index at $positionMs")
                }
                decode(reader.read(20_000L))
            }
        }
    }

    @Test
    fun anExactReadReturnsTheFrameItselfAndNotItsKeyframe() {
        if (!available()) return
        // One keyframe for the whole clip, so that every other frame has to be decoded from there.
        withClip("-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "9999", "-sc_threshold", "0") { clip ->
            open(clip.absolutePath).use { reader ->
                assertColor(Color.BLUE, decode(reader.readExact(12_000L) { false }), "as the first read")
                assertColor(Color.RED, decode(reader.read(12_000L)), "keyframe")
                // The color changes at 5 and 10 s, one frame is 40 ms.
                for ((positionMs, color) in listOf(4_920L to Color.RED, 5_040L to Color.GREEN, 9_920L to Color.GREEN, 10_040L to Color.BLUE)) {
                    assertColor(color, decode(reader.readExact(positionMs) { false }), "exact at $positionMs")
                }
            }
        }
    }

    @Test
    fun anAbandonedExactReadDoesNotAnswerTheNextOne() {
        if (!available()) return
        withClip("-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "125", "-sc_threshold", "0") { clip ->
            open(clip.absolutePath).use { reader ->
                assertNotNull(reader.read(0L))
                // Abandoned at any moment, also just as the frame arrives.
                repeat(60) { index ->
                    reader.readExact(19_000L) {
                        Thread.sleep(index.toLong())
                        true
                    }
                    assertColor(Color.GREEN, decode(reader.read(7_000L)), "after abandoned read $index")
                }
            }
        }
    }

    @Test
    fun keepsTheAspectRatio() {
        if (!available()) return
        withClip(*sdr, size = "640x960") { clip ->
            open(clip.absolutePath).use { reader ->
                val image = decode(reader.read(1_000L))
                assertEquals(120 to 180, image.width to image.height)
            }
        }
    }

    private val hdr = arrayOf(
        "-c:v", "libx265", "-pix_fmt", "yuv420p10le", "-g", "25",
        "-color_primaries", "bt2020", "-color_trc", "smpte2084", "-colorspace", "bt2020nc",
        "-x265-params", "log-level=error:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc",
    )

    @Test
    fun hdrFramesAreDecoded() {
        if (!available()) return
        withClip(*hdr) { clip ->
            open(clip.absolutePath).use { reader ->
                repeat(4) { index -> decode(reader.read(index * 5_000L + 2_000L)) }
            }
        }
    }

    @Test
    fun hdrFramesAreAsBrightAsSdrOnes() {
        if (!available()) return
        // Gray at about 100 nits: 130 of 255 when shown untouched, about 180 on an SDR screen.
        withClip(*hdr, filter = ",lutyuv=y=128:u=128:v=128") { clip ->
            open(clip.absolutePath).use { reader ->
                repeat(2) { index ->
                    val color = Color(decode(reader.read(index * 5_000L + 2_000L)).getRGB(160, 90))
                    assertTrue(color.red in 165..195 && abs(color.red - color.blue) < 8, "read $index: $color")
                }
            }
        }
    }

    /** Serves [clip] with range requests, or answers with the status that [refuse] gives. */
    private fun serve(clip: File, refuse: (HttpExchange) -> Int?, test: (url: String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/clip.mkv") { exchange ->
            exchange.use {
                refuse(exchange)?.let { status ->
                    exchange.sendResponseHeaders(status, -1)
                    return@use
                }
                val start = exchange.requestHeaders.getFirst("Range")
                    ?.removePrefix("bytes=")?.substringBefore('-')?.toLongOrNull() ?: 0L
                val length = clip.length()
                exchange.responseHeaders["Accept-Ranges"] = "bytes"
                exchange.responseHeaders["Content-Range"] = "bytes $start-${length - 1}/$length"
                exchange.sendResponseHeaders(206, length - start)
                RandomAccessFile(clip, "r").use { file ->
                    file.seek(start)
                    val bytes = ByteArray(65_536)
                    runCatching {
                        while (refuse(exchange) == null) {
                            val count = file.read(bytes)
                            if (count < 0) break
                            exchange.responseBody.write(bytes, 0, count)
                            // Past the frames being read, too slow for the whole clip to be buffered.
                            if (file.filePointer - start > 1_000_000L) Thread.sleep(50)
                        }
                    }
                }
            }
        }
        server.executor = Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        server.start()
        try {
            test("http://127.0.0.1:${server.address.port}/clip.mkv")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun readsOverHttpWithTheStreamHeaders() {
        if (!available()) return
        withClip(*sdr) { clip ->
            val rejected = AtomicInteger()
            val refuse = { exchange: HttpExchange ->
                if (exchange.requestHeaders.getFirst("X-Token") == "a,b") null else 403.also { rejected.incrementAndGet() }
            }
            serve(clip, refuse) { url ->
                open(url, mapOf("X-Token" to "a,b")).use { reader ->
                    assertColor(Color.BLUE, decode(reader.read(12_000L)), "http")
                    assertColor(Color.RED, decode(reader.read(1_000L)), "http")
                }
                assertEquals(0, rejected.get())
                open(url).use { reader -> assertNull(reader.read(1_000L)) }
            }
        }
    }

    @Test
    fun aDroppedConnectionGivesNoFrameInsteadOfThePreviousOne() {
        if (!available()) return
        // Large enough that the server is still sending the rest when the connection drops.
        withClip(*sdr, "-preset", "ultrafast", "-crf", "10", size = "320x180", filter = ",noise=alls=40:allf=t") { clip ->
            val online = AtomicBoolean(true)
            serve(clip, { if (online.get()) null else 503 }) { url ->
                open(url).use { reader ->
                    assertNotNull(reader.read(1_000L))
                    online.set(false)
                    assertNull(reader.read(17_000L))
                }
                // TimelinePreview opens a new reader after a failure.
                online.set(true)
                open(url).use { reader -> assertNotNull(reader.read(12_000L)) }
            }
        }
    }

    @Test
    fun aLivePlaylistGivesNoFrameBecauseItsStartMovesOn() {
        if (!available()) return
        withClip(*sdr) { clip ->
            val playlist = clip.resolveSibling("clip.m3u8")
            val process = ProcessBuilder(
                "ffmpeg", "-v", "error", "-i", clip.absolutePath, "-c", "copy",
                "-f", "hls", "-hls_time", "5", "-hls_list_size", "0", playlist.absolutePath,
            ).inheritIO().start()
            assertEquals(0, process.waitFor())
            for (firstMs in listOf(12_000L, 19_900L)) {
                open(playlist.absolutePath).use { reader ->
                    assertColor(colors[(firstMs / 5_000L).toInt()], decode(reader.read(firstMs)), "complete at $firstMs")
                    assertColor(Color.GREEN, decode(reader.read(7_000L)), "complete")
                }
            }
            playlist.writeText(playlist.readText().replace("#EXT-X-ENDLIST", ""))
            for (firstMs in listOf(1_000L, 5_000L, 12_000L)) {
                open(playlist.absolutePath).use { reader -> assertNull(reader.read(firstMs), "live at $firstMs") }
            }
        }
    }

    @Test
    fun anUnreadableSourceGivesNoFrame() {
        if (!available()) return
        open("/nonexistent/clip.mkv").use { reader -> assertNull(reader.read(1_000L)) }
    }
}
