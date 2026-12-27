package com.nuvio.app.features.player.desktop

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.audiosync.LibMpv
import com.nuvio.app.features.audiosync.LibmpvSpotReader
import com.nuvio.app.features.audiosync.buildLibmpvHeaderConfig
import com.sun.jna.Function
import com.sun.jna.NativeLong
import com.sun.jna.Platform
import com.sun.jna.Pointer
import java.io.File
import java.util.Locale

/** A paused, windowless, silent libmpv instance that decodes single frames. */
internal class LibmpvFrameReader private constructor(
    private val mpv: LibMpv,
    private val handle: Pointer,
    private val url: String,
    private val isCancelled: () -> Boolean,
) : TimelineFrameReader {
    private var loaded = false

    override fun read(positionMs: Long): ByteArray? {
        if (!loaded) {
            if (!load(positionMs)) return null
            loaded = true
        } else if (!seek(positionMs)) {
            return null
        }
        // After a failed seek (such as a dropped connection) mpv "reaches the end" and keeps the last frame.
        return if (property("eof-reached") == "yes") null else capture()
    }

    override fun readExact(positionMs: Long, isAbandoned: () -> Boolean): ByteArray? {
        if (!loaded) loaded = load(positionMs)
        if (!loaded || !seek(positionMs, "exact", Long.MAX_VALUE, EXACT_WAIT_SECONDS, isAbandoned)) return null
        return if (property("eof-reached") == "yes") null else capture()
    }

    override fun close() {
        mpv.mpv_terminate_destroy(handle)
        // glibc would keep the memory of the decoded frames, more with every reader.
        if (Platform.isLinux()) {
            runCatching { Function.getFunction(Platform.C_LIBRARY_NAME, "malloc_trim").invokeInt(arrayOf<Any>(NativeLong(0L))) }
        }
    }

    private fun load(positionMs: Long): Boolean {
        if (command("set", "start", seconds(positionMs)) < 0) return false
        if (command("loadfile", url) < 0 || !awaitFrame(LOAD_TIMEOUT_MS)) return false
        // Profile 5 has no HDR10/SDR base layer; decoded without its metadata it is green and purple.
        if (property("current-tracks/video/dolby-vision-profile") == "5") return false
        if (isLivePlaylist()) return false
        val toneMap = timelinePreviewToneMap(property("video-params/gamma")) ?: return true
        // FFmpeg builds without zimg reject this; the frame is then only a little flat.
        if (command("vf", "set", toneMap) < 0) {
            log.d { "HDR tone mapping is not available for timeline previews" }
            return true
        }
        return seek(positionMs)
    }

    /**
     * The start of a live playlist moves on, so positions here would not match the ones of a player
     * that opened it earlier. It has no length of its own: mpv then reports how far it has read.
     */
    private fun isLivePlaylist(): Boolean {
        if (property("file-format") !in setOf("hls", "dash")) return false
        val readTo = property("demuxer-cache-time")?.toDoubleOrNull() ?: return false
        val length = property("duration")?.toDoubleOrNull() ?: return true
        return length - readTo < 1.0
    }

    private fun seek(
        positionMs: Long,
        precision: String = "keyframes",
        timeoutMs: Long = SEEK_TIMEOUT_MS,
        waitSeconds: Double = WAIT_SECONDS,
        isAbandoned: () -> Boolean = { false },
    ): Boolean {
        while (mpv.mpv_wait_event(handle, 0.0).getInt(0) != EVENT_NONE) Unit
        return command("seek", seconds(positionMs), "absolute+$precision") >= 0 &&
            awaitFrame(timeoutMs, waitSeconds, isSeek = true, isAbandoned)
    }

    /**
     * mpv reports PLAYBACK_RESTART after the first frame at the new position has been shown. It may also
     * report the one of an abandoned seek, which is told apart by coming before the SEEK of the new one.
     */
    private fun awaitFrame(
        timeoutMs: Long,
        waitSeconds: Double = WAIT_SECONDS,
        isSeek: Boolean = false,
        isAbandoned: () -> Boolean = { false },
    ): Boolean {
        val startedNanos = System.nanoTime()
        var hasStarted = !isSeek
        while (!isCancelled() && !isAbandoned() && (System.nanoTime() - startedNanos) / 1_000_000L < timeoutMs) {
            when (mpv.mpv_wait_event(handle, waitSeconds).getInt(0)) {
                EVENT_SEEK -> hasStarted = true
                EVENT_PLAYBACK_RESTART -> if (hasStarted) return true
                EVENT_FILE_LOADED -> if (property("seekable") == "no") return false
                EVENT_END_FILE, EVENT_SHUTDOWN -> return false
            }
        }
        return false
    }

    private fun capture(): ByteArray? {
        val directory = DesktopStorage.cacheDir.resolve("timeline-preview").toFile().also { it.mkdirs() }
        val file = File.createTempFile("frame", ".jpg", directory)
        return try {
            if (command("screenshot-to-file", file.absolutePath, "video") < 0) return null
            file.readBytes().takeIf { it.isNotEmpty() }
        } finally {
            file.delete()
        }
    }

    private fun command(vararg args: String): Int = mpv.mpv_command(handle, arrayOf(*args, null))

    private fun property(name: String): String? {
        val value = mpv.mpv_get_property_string(handle, name) ?: return null
        return try {
            value.getString(0, "UTF-8")
        } finally {
            mpv.mpv_free(value)
        }
    }

    companion object {
        private const val LOAD_TIMEOUT_MS = 15_000L
        private const val SEEK_TIMEOUT_MS = 8_000L
        private const val WAIT_SECONDS = 0.1

        /** Short, so that a pointer that moves on does not wait for a frame it has left. */
        private const val EXACT_WAIT_SECONDS = 0.02

        private const val EVENT_NONE = 0
        private const val EVENT_SHUTDOWN = 1
        private const val EVENT_END_FILE = 7
        private const val EVENT_FILE_LOADED = 8
        private const val EVENT_SEEK = 20
        private const val EVENT_PLAYBACK_RESTART = 21

        private val log = Logger.withTag("TimelinePreview")

        fun open(
            url: String,
            headers: Map<String, String>,
            lavfOptions: String,
            useHardwareDecoding: Boolean = true,
            isCancelled: () -> Boolean,
        ): LibmpvFrameReader? {
            val mpv = LibmpvSpotReader.mpv ?: return null
            val handle = mpv.mpv_create() ?: return null
            val headerConfig = buildLibmpvHeaderConfig(headers)
            val options = buildList {
                add("config" to "no")
                add("terminal" to "no")
                add("idle" to "yes")
                add("pause" to "yes")
                add("keep-open" to "yes")
                add("load-scripts" to "no")
                add("ytdl" to "no")
                add("input-default-bindings" to "no")
                add("vo" to "null")
                add("ao" to "null")
                add("aid" to "no")
                add("sid" to "no")
                add("audio-file-auto" to "no")
                add("sub-auto" to "no")
                // An exact frame can take decoding seconds of video. mpv falls back to software by itself.
                add("hwdec" to if (useHardwareDecoding) "auto-copy-safe" else "no")
                add("vd-lavc-threads" to "2")
                add("vd-lavc-skiploopfilter" to "all")
                add("hr-seek" to "no")
                add("hls-bitrate" to "min")
                add("cache" to "no")
                add("demuxer-readahead-secs" to "0")
                add("network-timeout" to "10")
                add("screenshot-jpeg-quality" to "75")
                add("vf" to timelinePreviewScale)
                if (lavfOptions.isNotEmpty()) add("demuxer-lavf-o" to lavfOptions)
                addAll(headerConfig.options)
            }
            options.forEach { (name, value) ->
                val status = mpv.mpv_set_option_string(handle, name, value)
                // The value may hold stream credentials or keys.
                if (status < 0) log.w { "libmpv option failed: $name status=$status" }
            }
            val ready = mpv.mpv_initialize(handle) >= 0 && headerConfig.httpHeaderFields.all { field ->
                mpv.mpv_command(handle, arrayOf("change-list", "http-header-fields", "append", field, null)) >= 0
            }
            if (!ready) {
                mpv.mpv_terminate_destroy(handle)
                return null
            }
            return LibmpvFrameReader(mpv, handle, url, isCancelled)
        }

        private fun seconds(ms: Long): String = String.format(Locale.ROOT, "%.3f", ms / 1_000.0)
    }
}

private const val SCALE_FILTERS =
    "scale=w='trunc(min(320,180*dar)/2)*2':h='trunc(min(180,320/dar)/2)*2':flags=bilinear,setsar=1"

internal const val timelinePreviewScale = "lavfi=[$SCALE_FILTERS]"

/**
 * The scaled filter chain with HDR brought down to SDR, or null when [gamma] is not an HDR curve.
 * Mobius leaves everything but highlights as bright as an SDR master; hable darkens the whole frame.
 */
internal fun timelinePreviewToneMap(gamma: String?): String? {
    val transfer = when (gamma) {
        "pq" -> "smpte2084"
        "hlg" -> "arib-std-b67"
        else -> return null
    }
    return "lavfi=[$SCALE_FILTERS," +
        "zscale=tin=$transfer:pin=bt2020:min=bt2020nc:rin=tv:t=linear:npl=203,format=gbrpf32le," +
        "zscale=p=bt709,tonemap=tonemap=mobius:desat=0,zscale=t=bt709:m=bt709:r=tv,format=yuv420p]"
}
