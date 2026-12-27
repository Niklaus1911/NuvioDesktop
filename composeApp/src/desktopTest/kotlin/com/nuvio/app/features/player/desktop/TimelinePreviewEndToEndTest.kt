package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.PlayerControlsState
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.Robot
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Drives the real Linux player on an X server: 60 s clip, red, green, blue, yellow for 15 s each.
 * Runs only when NUVIO_PREVIEW_E2E names a directory for the clip and screenshots.
 */
class TimelinePreviewEndToEndTest {
    @Test
    fun hoveringTheTimelineShowsThatFrameWhilePlaybackContinues() {
        val directory = System.getenv("NUVIO_PREVIEW_E2E")?.let(::File) ?: return
        directory.mkdirs()
        NativePlayerBridge.initGtkEarly()
        val clip = directory.resolve("clip.mkv").also(::encodeClip)

        val playbackError = AtomicReference<String?>()
        lateinit var frame: JFrame
        lateinit var controller: NativePlayerController
        SwingUtilities.invokeAndWait {
            val host = NativePlayerHost().apply { preferredSize = Dimension(1280, 720) }
            controller = NativePlayerController(host)
            frame = JFrame("preview").apply {
                isUndecorated = true
                add(host)
                pack()
                setLocation(0, 0)
                isVisible = true
            }
            controller.attach(
                sourceUrl = clip.toURI().toString(),
                sourceHeaders = emptyMap(),
                playWhenReady = true,
                initialPositionMs = 0L,
                decoderPriority = 1,
                nvidiaRtxSuperResolutionEnabled = false,
                onError = playbackError::set,
            )
            controller.updateControls(PlayerControlsState(title = "Preview", controlsVisible = true))
        }
        try {
            val robot = Robot()
            await("playback") {
                assertNull(playbackError.get())
                controller.snapshot().let { it.isPlaying && it.positionMs > 500L && it.durationMs > 0L }
            }
            robot.capture(directory.resolve("1-playing.png"))

            // The bar is 10 px high; the display can lag the pointer, so never leave it.
            val y = 627
            var nudge = 0
            await("a blue frame above the timeline") {
                robot.mouseMove(760 + nudge++ % 3, y)
                Thread.sleep(400)
                bluePixels(robot.capture(directory.resolve("2-hover.png"))) > 10_000
            }

            val startedAt = System.nanoTime()
            val startPosition = controller.snapshot().positionMs
            repeat(40) { index ->
                robot.mouseMove(200 + index * 20, y)
                Thread.sleep(75)
            }
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            val playedMs = controller.snapshot().positionMs - startPosition
            println("timeline preview e2e: played ${playedMs}ms in ${elapsedMs}ms while scrubbing the pointer")
            assertTrue(abs(playedMs - elapsedMs) < 700L, "played $playedMs ms in $elapsedMs ms")
            // The page must have kept up with the pointer, which is now over the yellow part.
            await("a yellow frame after the sweep") {
                yellowPixels(robot.capture(directory.resolve("3-after-sweep.png"))) > 10_000
            }

            robot.mouseMove(640, 300)
            await("the frame to go away") {
                yellowPixels(robot.capture(directory.resolve("4-left.png"))) < 1_000
            }
            assertTrue(controller.snapshot().positionMs < RED_MS, "the video itself has left its red part")
        } finally {
            runCatching { Robot().capture(directory.resolve("5-end.png")) }
            SwingUtilities.invokeAndWait {
                controller.dispose()
            }
            Thread.sleep(1_500)
            SwingUtilities.invokeAndWait { frame.dispose() }
        }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 60_000_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(100)
        }
        error("timed out waiting for $what")
    }

    private fun Robot.capture(file: File): BufferedImage =
        createScreenCapture(Rectangle(0, 0, 1280, 720)).also { ImageIO.write(it, "png", file) }

    private fun bluePixels(image: BufferedImage): Int =
        image.countPixels { red, green, blue -> blue > 150 && green < 90 && red < 90 }

    private fun yellowPixels(image: BufferedImage): Int =
        image.countPixels { red, green, blue -> red > 150 && green > 150 && blue < 90 }

    private fun BufferedImage.countPixels(matches: (red: Int, green: Int, blue: Int) -> Boolean): Int {
        var count = 0
        for (y in 0 until height) for (x in 0 until width) {
            val rgb = getRGB(x, y)
            if (matches(rgb shr 16 and 0xff, rgb shr 8 and 0xff, rgb and 0xff)) count++
        }
        return count
    }

    /** The video stays red for the whole test, however slow the display is; other colors are preview frames. */
    private fun encodeClip(clip: File) {
        val command = listOf("ffmpeg", "-v", "error", "-y") +
            listOf("0xff0000", "0x00ff00", "0x0000ff", "0xffff00")
                .flatMap { listOf("-f", "lavfi", "-i", "color=c=$it:s=640x360:r=10:d=${RED_MS / 1_000}") } +
            listOf("-filter_complex", "concat=n=4:v=1:a=0", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "20", clip.path)
        assertEquals(0, ProcessBuilder(command).inheritIO().start().waitFor())
    }

    private companion object {
        const val RED_MS = 200_000L
    }
}
