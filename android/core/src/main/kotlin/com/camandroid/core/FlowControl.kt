package com.camandroid.core

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Keeps the video live on a slow or uneven network.
 *
 * The computer acknowledges the frames it receives, so the phone knows how much video is still on
 * its way (kernel and Wi-Fi buffers can hide seconds of it). From that this class
 * - holds new frames back while too much is on its way ([awaitRoom]), so a backlog is dropped here
 *   instead of being shown late;
 * - lowers the encoder's bitrate when frames start taking longer, and raises it again afterwards.
 *
 * Older desktop apps don't acknowledge; then only blocked writes and dropped frames count.
 */
internal class FlowControl(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onBitrate: (Int) -> Unit,
) {
    private class Sent(val timestampUs: Long, val atMs: Long, val bytes: Int)
    private class Acked(val atMs: Long, val delayMs: Long, val bytes: Int)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val inFlight = ArrayDeque<Sent>()
    private val acked = ArrayDeque<Acked>() // the last HISTORY_MS
    private var closed = false
    private var acks = false
    private var maxBitrate = 0
    private var lastCutMs = 0L
    private var lastRaiseMs = 0L
    private var starting = true // still finding out what the network can carry

    var bitrate = 0
        private set

    /** A stream starts at half the bitrate and gets to full quality within 2 s. [acks]: the computer will acknowledge frames. */
    fun start(maxBitrate: Int, acks: Boolean) = lock.withLock {
        this.acks = acks
        this.maxBitrate = maxBitrate
        inFlight.clear()
        acked.clear()
        lastCutMs = clockMs()
        lastRaiseMs = lastCutMs
        starting = true
        bitrate = maxOf(maxBitrate / 2, minOf(MIN_BITRATE, maxBitrate))
        changed.signalAll()
        onBitrate(bitrate)
    }

    /** The user changed the quality: keep the same share of the new maximum. */
    fun setMaxBitrate(value: Int) = lock.withLock {
        if (value == maxBitrate || maxBitrate == 0) return@withLock
        val share = bitrate.toDouble() / maxBitrate
        maxBitrate = value
        setBitrate(value * share)
    }

    /** Waits until the frames on their way are recent enough to send another one. */
    fun awaitRoom(): Unit = lock.withLock {
        while (!closed) {
            val oldest = inFlight.firstOrNull()
            val age = if (acks && oldest != null) clockMs() - oldest.atMs else 0
            // A computer that fell asleep or left the network never says goodbye.
            if (age > DEAD_MS) throw IOException("the computer stopped answering")
            if (age < MAX_IN_FLIGHT_MS + baseDelay()) return@withLock
            congested()
            changed.await(50, TimeUnit.MILLISECONDS)
        }
    }

    /** Call right before writing a frame, then [onWritten]. */
    fun onSending(timestampUs: Long, bytes: Int) = lock.withLock {
        if (acks) inFlight.addLast(Sent(timestampUs, clockMs(), bytes))
    }

    fun onWritten(tookMs: Long) = lock.withLock {
        if (!acks) {
            if (tookMs > SLOW_WRITE_MS) congested() else maybeRaise()
        }
    }

    /** The computer received the frame with this timestamp, and so every frame before it. */
    fun onAck(timestampUs: Long) = lock.withLock {
        if (inFlight.none { it.timestampUs == timestampUs }) return@withLock
        val now = clockMs()
        var delay = 0L
        while (true) {
            val f = inFlight.removeFirst()
            delay = now - f.atMs
            acked.addLast(Acked(now, delay, f.bytes))
            if (f.timestampUs == timestampUs) break
        }
        while (acked.first().atMs < now - HISTORY_MS) acked.removeFirst()
        if (delay > baseDelay() + SLOW_ACK_MS) congested() else maybeRaise()
        changed.signalAll()
    }

    /** The send queue overflowed and frames were dropped. */
    fun onDropped() = lock.withLock { congested(dropped = true) }

    fun close() = lock.withLock {
        closed = true
        changed.signalAll()
    }

    /** The usual time from sending to acknowledgement when nothing queues up. */
    private fun baseDelay(): Long = acked.minOfOrNull { it.delayMs } ?: 0

    private fun congested(dropped: Boolean = false) {
        val now = clockMs()
        // After a drop comes a key frame, which is big: it must be encoded at a bitrate that fits.
        if (!dropped && now - lastCutMs < CUT_INTERVAL_MS) return
        lastCutMs = now
        starting = false
        // What got through recently is what the network can carry: aim a little below it. A short
        // dead moment makes that look like nothing, so never cut too deep at once.
        val recent = acked.filter { it.atMs > now - GOODPUT_MS }
        val goodput = if (recent.isEmpty()) 0.0 else recent.sumOf { it.bytes } * 8000.0 / GOODPUT_MS
        setBitrate((goodput * 0.8).coerceIn(bitrate * (if (dropped) 0.3 else 0.5), bitrate * 0.9))
    }

    private fun maybeRaise() {
        val now = clockMs()
        if (bitrate >= maxBitrate || (!starting && now - lastCutMs < CALM_MS) || now - lastRaiseMs < RAISE_INTERVAL_MS) return
        lastRaiseMs = now
        // Careful right after a slowdown, then faster.
        setBitrate(bitrate * if (starting || now - lastCutMs > LONG_CALM_MS) 1.25 else 1.1)
    }

    private fun setBitrate(value: Double) {
        val b = value.toInt().coerceAtMost(maxBitrate).coerceAtLeast(minOf(MIN_BITRATE, maxBitrate))
        if (b == bitrate) return
        bitrate = b
        onBitrate(b)
    }

    companion object {
        const val MIN_BITRATE = 400_000
        const val MAX_IN_FLIGHT_MS = 180L
        const val SLOW_ACK_MS = 110L // more than Wi-Fi power saving causes by itself (about 100 ms)
        const val SLOW_WRITE_MS = 100L
        const val CUT_INTERVAL_MS = 250L
        const val CALM_MS = 1500L
        const val LONG_CALM_MS = 3500L
        const val RAISE_INTERVAL_MS = 500L
        const val GOODPUT_MS = 500L
        const val HISTORY_MS = 10_000L
        const val DEAD_MS = 10_000L
    }
}
