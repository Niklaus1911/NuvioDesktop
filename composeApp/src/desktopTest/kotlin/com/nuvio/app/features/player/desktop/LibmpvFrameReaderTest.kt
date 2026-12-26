package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.audiosync.LibmpvSpotReader
import com.sun.net.httpserver.HttpServer
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.nio.file.Files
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
        if (System.getenv("NUVIO_REQUIRE_LIBMPV_TESTS") != null) assertTrue(ready, "libmpv and ffmpeg are required")
        return ready
    }

    private fun withClip(vararg encode: String, size: String = "1280x720", test: (File) -> Unit) {
        val directory = Files.createTempDirectory("timeline-preview-test").toFile()
        try {
            val clip = directory.resolve("clip.mkv")
            val command = buildList {
                addAll(listOf("ffmpeg", "-v", "error", "-y"))
                listOf("0xff0000", "0x00ff00", "0x0000ff", "0xffff00").forEach { color ->
                    addAll(listOf("-f", "lavfi", "-i", "color=c=$color:s=$size:r=25:d=5"))
                }
                addAll(listOf("-filter_complex", "concat=n=4:v=1:a=0"))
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
    fun keepsTheAspectRatio() {
        if (!available()) return
        withClip(*sdr, size = "640x960") { clip ->
            open(clip.absolutePath).use { reader ->
                val image = decode(reader.read(1_000L))
                assertEquals(120 to 180, image.width to image.height)
            }
        }
    }

    @Test
    fun hdrFramesAreToneMapped() {
        if (!available()) return
        withClip(
            "-c:v", "libx265", "-pix_fmt", "yuv420p10le", "-g", "25",
            "-color_primaries", "bt2020", "-color_trc", "smpte2084", "-colorspace", "bt2020nc",
            "-x265-params", "log-level=error:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc",
        ) { clip ->
            open(clip.absolutePath).use { reader ->
                repeat(4) { index -> decode(reader.read(index * 5_000L + 2_000L)) }
            }
        }
    }

    @Test
    fun readsOverHttpWithTheStreamHeaders() {
        if (!available()) return
        withClip(*sdr) { clip ->
            val rejected = AtomicInteger()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/clip.mkv") { exchange ->
                exchange.use {
                    if (exchange.requestHeaders.getFirst("X-Token") != "a,b") {
                        rejected.incrementAndGet()
                        exchange.sendResponseHeaders(403, -1)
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
                        val bytes = ByteArray((length - start).toInt())
                        file.readFully(bytes)
                        runCatching { exchange.responseBody.write(bytes) }
                    }
                }
            }
            server.start()
            try {
                val url = "http://127.0.0.1:${server.address.port}/clip.mkv"
                open(url, mapOf("X-Token" to "a,b")).use { reader ->
                    assertColor(Color.BLUE, decode(reader.read(12_000L)), "http")
                    assertColor(Color.RED, decode(reader.read(1_000L)), "http")
                }
                assertEquals(0, rejected.get())
                open(url).use { reader -> assertNull(reader.read(1_000L)) }
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun anUnreadableSourceGivesNoFrame() {
        if (!available()) return
        open("/nonexistent/clip.mkv").use { reader -> assertNull(reader.read(1_000L)) }
    }
}
