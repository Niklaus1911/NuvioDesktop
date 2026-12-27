package com.nuvio.app.features.player.desktop

import co.touchlab.kermit.Logger
import java.util.Base64

internal interface TimelineFrameReader : AutoCloseable {
    /** Blocking. Returns a small JPEG of the keyframe before [positionMs], or null when none could be read. */
    fun read(positionMs: Long): ByteArray?

    /**
     * Blocking. Returns a small JPEG of the frame at [positionMs] itself, for which everything since its
     * keyframe is decoded. Null when that failed or [isAbandoned].
     */
    fun readExact(positionMs: Long, isAbandoned: () -> Boolean): ByteArray?
}

/**
 * Serves hovered-timeline frames from a reader of its own, so the playing instance is never
 * touched. One frame is read at a time and only the newest request waits; the reader is opened on
 * the first request and closed again after [idleMs] without one.
 *
 * A request is first answered with the keyframe before it, which is quick. Once no other request has
 * come for [restMs], the frame at the requested position itself is read and delivered as well.
 */
internal class TimelinePreview(
    private val openReader: (isCancelled: () -> Boolean) -> TimelineFrameReader?,
    private val mayRead: () -> Boolean,
    private val deliver: (positionMs: Long, jpeg: ByteArray?) -> Unit,
    private val idleMs: Long = 15_000L,
    private val retryAfterMs: Long = 30_000L,
    private val restMs: Long = 100L,
    private val exactTimeoutMs: Long = 20_000L,
    private val retryMs: Long = 1_000L,
    private val mayStartExact: () -> Boolean = mayRead,
    private val droppedFrames: () -> Long = { 0L },
) {
    private companion object {
        const val MAX_CACHED_FRAMES = 80
        const val MAX_CONSECUTIVE_FAILURES = 2
        const val PLAYBACK_CHECK_MS = 250L

        /** The graphics card may be busy enough with playback alone. */
        const val MAX_DROPPED_FRAMES = 5
        val log = Logger.withTag("TimelinePreview")
    }

    private class Request(val positionMs: Long)
    private class Frame(val jpeg: ByteArray, val isExact: Boolean)

    private val lock = Object()
    private var pending: Request? = null
    private var worker: Thread? = null
    private var failures = 0
    private var hasReadFrames = false
    private var lastFailureNanos = 0L

    /** The position being hovered, or null once the pointer has left the timeline. */
    @Volatile
    private var newest: Request? = null

    @Volatile
    private var closed = false

    // Used by the worker only.
    private var reader: TimelineFrameReader? = null
    private var exactFailures = 0
    private var lastExactFailureNanos = 0L

    private val frames = object : LinkedHashMap<Long, Frame>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Long, Frame>): Boolean = size > MAX_CACHED_FRAMES
    }

    /** Never blocks: [mayRead], the reader and [deliver] all run on the worker. */
    fun request(positionMs: Long) {
        synchronized(lock) {
            if (closed) return
            pending = Request(positionMs)
            newest = pending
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

    /** The pointer has left the timeline, so no frame is needed any more. */
    fun abandon() {
        synchronized(lock) {
            pending = null
            newest = null
            lock.notifyAll()
        }
    }

    /** Returns at once; an open reader is torn down on its own thread. */
    fun close() {
        synchronized(lock) {
            closed = true
            pending = null
            frames.clear()
            lock.notifyAll()
        }
    }

    private fun run() {
        while (true) {
            val request = nextRequest()
            if (request == null) {
                closeReader()
                if (retire()) return
                continue
            }
            val frame = synchronized(lock) { frames[request.positionMs] } ?: readKeyframe(request.positionMs)
            deliverIfOpen(request.positionMs, frame?.jpeg)
            if (frame?.isExact != true) awaitExact(request, hasKeyframe = frame != null)
        }
    }

    private fun readKeyframe(positionMs: Long): Frame? {
        if (hasGivenUp() || !canRead()) return null
        val frame = read { it.read(positionMs) }?.let { Frame(it, isExact = false) }
        if (frame == null) {
            closeReader()
            failures++
            lastFailureNanos = System.nanoTime()
        } else {
            failures = 0
            hasReadFrames = true
            store(positionMs, frame)
        }
        return frame
    }

    /**
     * Tries for as long as the pointer rests: right after a start or a seek, playback may not have
     * enough of a buffer yet for any read.
     */
    private fun awaitExact(request: Request, hasKeyframe: Boolean) {
        var hasFrame = hasKeyframe
        var waitMs = if (hasFrame) restMs else retryMs
        while (staysAt(request, waitMs)) {
            if (!hasFrame) {
                readKeyframe(request.positionMs)?.let {
                    hasFrame = true
                    deliverIfOpen(request.positionMs, it.jpeg)
                }
            }
            val isPaused = exactFailures >= MAX_CONSECUTIVE_FAILURES && !hasPassed(lastExactFailureNanos, retryAfterMs)
            if (hasFrame && !isPaused && canRead() && runCatching(mayStartExact).getOrDefault(false) && readExact(request)) return
            waitMs = retryMs
        }
    }

    /** False when the frame takes too long, disturbs playback, fails or is no longer hovered. */
    private fun readExact(request: Request): Boolean {
        val startedNanos = System.nanoTime()
        val droppedBefore = droppedFrames()
        var checkedNanos = startedNanos
        val jpeg = read { reader ->
            reader.readExact(request.positionMs) {
                val needsCheck = hasPassed(checkedNanos, PLAYBACK_CHECK_MS)
                if (needsCheck) checkedNanos = System.nanoTime()
                !isHovered(request) || hasPassed(startedNanos, exactTimeoutMs) ||
                    (needsCheck && (!mayRead() || droppedFrames() - droppedBefore >= MAX_DROPPED_FRAMES))
            }
        }
        if (jpeg != null) {
            exactFailures = 0
            store(request.positionMs, Frame(jpeg, isExact = true))
            deliverIfOpen(request.positionMs, jpeg)
        } else if (isHovered(request)) {
            exactFailures++
            lastExactFailureNanos = System.nanoTime()
            closeReader()
        } else if (newest == null) {
            // Without a next read to replace it, the reader would go on decoding.
            closeReader()
        }
        return jpeg != null
    }

    private fun read(block: (TimelineFrameReader) -> ByteArray?): ByteArray? = runCatching {
        (reader ?: openReader { closed }.also { reader = it })?.let(block)
    }.onFailure { error -> log.w(error) { "timeline preview read failed" } }.getOrNull()

    /** When playback is short of data, its bandwidth and connection are handed back. */
    private fun canRead(): Boolean = runCatching(mayRead).getOrDefault(false).also { if (!it) closeReader() }

    private fun closeReader() {
        runCatching { reader?.close() }
        reader = null
    }

    private fun store(positionMs: Long, frame: Frame) {
        synchronized(lock) { if (!closed) frames[positionMs] = frame }
    }

    /** For good on a source that never gave a frame; one that did, such as after a network drop, is tried again. */
    private fun hasGivenUp(): Boolean =
        failures >= MAX_CONSECUTIVE_FAILURES && !(hasReadFrames && hasPassed(lastFailureNanos, retryAfterMs))

    private fun hasPassed(sinceNanos: Long, ms: Long): Boolean = System.nanoTime() - sinceNanos >= ms * 1_000_000L

    private fun isHovered(request: Request): Boolean = !closed && newest === request

    private fun staysAt(request: Request, durationMs: Long): Boolean = synchronized(lock) {
        val startedNanos = System.nanoTime()
        while (isHovered(request)) {
            val remainingMs = durationMs - (System.nanoTime() - startedNanos) / 1_000_000L
            if (remainingMs <= 0L) return true
            lock.wait(remainingMs)
        }
        false
    }

    private fun nextRequest(): Request? = synchronized(lock) {
        val deadline = System.nanoTime() + idleMs * 1_000_000L
        while (!closed && pending == null) {
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) break
            lock.wait(remainingMs)
        }
        pending.takeUnless { closed }.also { pending = null }
    }

    /** False when a request has come in the meantime. The next worker starts only after this one is done. */
    private fun retire(): Boolean = synchronized(lock) {
        (closed || pending == null).also { if (it) worker = null }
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

internal const val PREVIEW_HEADROOM_MS = 5_000L

/** An exact frame can take many seconds of video, so there must be some to spare before the reads stop. */
internal const val EXACT_PREVIEW_HEADROOM_MS = 10_000L

/** Remote frames share the connection with playback, so they wait until it has a buffer to live on. */
internal fun hasTimelinePreviewHeadroom(
    positionMs: Long,
    bufferedPositionMs: Long,
    durationMs: Long,
    headroomMs: Long = PREVIEW_HEADROOM_MS,
): Boolean =
    durationMs > 0L &&
        (bufferedPositionMs - positionMs >= headroomMs || bufferedPositionMs >= durationMs - PREVIEW_HEADROOM_MS)

internal fun timelinePreviewJson(positionMs: Long, jpeg: ByteArray?): String {
    val image = jpeg?.let { "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(it) }.orEmpty()
    return "{\"positionMs\":$positionMs,\"image\":\"$image\"}"
}
