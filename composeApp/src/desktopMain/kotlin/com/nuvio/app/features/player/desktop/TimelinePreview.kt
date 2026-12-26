package com.nuvio.app.features.player.desktop

import co.touchlab.kermit.Logger
import java.util.Base64

internal interface TimelineFrameReader : AutoCloseable {
    /** Blocking. Returns a small JPEG near [positionMs], or null when none could be read. */
    fun read(positionMs: Long): ByteArray?
}

/**
 * Serves hovered-timeline frames from a reader of its own, so the playing instance is never
 * touched. One frame is read at a time and only the newest request waits; the reader is opened on
 * the first request and closed again after [idleMs] without one.
 */
internal class TimelinePreview(
    private val openReader: (isCancelled: () -> Boolean) -> TimelineFrameReader?,
    private val mayRead: () -> Boolean,
    private val deliver: (positionMs: Long, jpeg: ByteArray?) -> Unit,
    private val idleMs: Long = 15_000L,
    private val retryAfterMs: Long = 30_000L,
) {
    private companion object {
        const val MAX_CACHED_FRAMES = 80
        const val MAX_CONSECUTIVE_FAILURES = 2
        val log = Logger.withTag("TimelinePreview")
    }

    private val lock = Object()
    private var pendingMs: Long? = null
    private var worker: Thread? = null
    private var failures = 0
    private var hasReadFrames = false
    private var lastFailureNanos = 0L

    @Volatile
    private var closed = false

    private val frames = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Long, ByteArray>): Boolean = size > MAX_CACHED_FRAMES
    }

    /** Never blocks: [mayRead], the reader and [deliver] all run on the worker. */
    fun request(positionMs: Long) {
        synchronized(lock) {
            if (closed) return
            pendingMs = positionMs
            if (worker == null) {
                worker = Thread(::run, "nuvio-timeline-preview").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                    start()
                }
            }
            lock.notifyAll()
        }
    }

    /** Returns at once; an open reader is torn down on its own thread. */
    fun close() {
        synchronized(lock) {
            closed = true
            pendingMs = null
            frames.clear()
            lock.notifyAll()
        }
    }

    private fun run() {
        var reader: TimelineFrameReader? = null
        try {
            while (true) {
                val positionMs = nextRequest() ?: return
                val (cached, gaveUp) = synchronized(lock) {
                    frames[positionMs] to hasGivenUp()
                }
                if (cached != null || gaveUp) {
                    deliverIfOpen(positionMs, cached)
                    continue
                }
                if (!runCatching(mayRead).getOrDefault(false)) {
                    // Playback is short of data: hand its bandwidth and connection back.
                    runCatching { reader?.close() }
                    reader = null
                    deliverIfOpen(positionMs, null)
                    continue
                }
                val frame = runCatching {
                    val current = reader ?: openReader { closed }.also { reader = it }
                    current?.read(positionMs)
                }.onFailure { error -> log.w(error) { "timeline preview read failed" } }.getOrNull()
                if (frame == null) {
                    runCatching { reader?.close() }
                    reader = null
                }
                synchronized(lock) {
                    if (closed) return
                    if (frame == null) {
                        failures++
                        lastFailureNanos = System.nanoTime()
                    } else {
                        failures = 0
                        hasReadFrames = true
                        frames[positionMs] = frame
                    }
                }
                deliverIfOpen(positionMs, frame)
            }
        } finally {
            runCatching { reader?.close() }
        }
    }

    /** For good on a source that never gave a frame; one that did, such as after a network drop, is tried again. */
    private fun hasGivenUp(): Boolean =
        failures >= MAX_CONSECUTIVE_FAILURES &&
            (!hasReadFrames || System.nanoTime() - lastFailureNanos < retryAfterMs * 1_000_000L)

    private fun nextRequest(): Long? = synchronized(lock) {
        val deadline = System.nanoTime() + idleMs * 1_000_000L
        while (!closed && pendingMs == null) {
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) break
            lock.wait(remainingMs)
        }
        val next = pendingMs.takeUnless { closed }
        pendingMs = null
        if (next == null) worker = null
        next
    }

    private fun deliverIfOpen(positionMs: Long, frame: ByteArray?) {
        if (!closed) runCatching { deliver(positionMs, frame) }
    }
}

/**
 * Loopback streams come from a local torrent or usenet engine (or a proxy in front of one). A second
 * reader there moves the download away from what is being watched, so those get no frames.
 */
internal fun supportsTimelinePreview(url: String): Boolean =
    url.isNotBlank() &&
        !url.startsWith("magnet:", ignoreCase = true) &&
        !DesktopPlaybackUserAgent.isLoopbackUrl(url)

private const val PREVIEW_HEADROOM_MS = 5_000L

/** Remote frames share the connection with playback, so they wait until it has a buffer to live on. */
internal fun hasTimelinePreviewHeadroom(positionMs: Long, bufferedPositionMs: Long, durationMs: Long): Boolean =
    durationMs > 0L &&
        (bufferedPositionMs - positionMs >= PREVIEW_HEADROOM_MS || bufferedPositionMs >= durationMs - PREVIEW_HEADROOM_MS)

internal fun timelinePreviewJson(positionMs: Long, jpeg: ByteArray?): String {
    val image = jpeg?.let { "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(it) }.orEmpty()
    return "{\"positionMs\":$positionMs,\"image\":\"$image\"}"
}
