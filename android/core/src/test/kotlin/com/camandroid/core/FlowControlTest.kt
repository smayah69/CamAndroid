package com.camandroid.core

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FlowControlTest {
    private var now = 0L
    private val bitrates = mutableListOf<Int>()
    private val flow = FlowControl({ now }) { bitrates += it }

    /** Sends 60 fps video over a link of [linkBps] for [seconds]; the link queues what doesn't fit. */
    private fun run(seconds: Int, linkBps: Int, start: Long = now) {
        var linkFreeAt = now.toDouble()
        val arrivals = ArrayDeque<Pair<Long, Long>>() // arrival time, timestamp
        var nextFrame = now
        while (now < start + seconds * 1000) {
            if (now >= nextFrame) {
                nextFrame += 16
                val bytes = flow.bitrate / 8 / 60
                flow.onSending(now, bytes)
                linkFreeAt = maxOf(linkFreeAt, now.toDouble()) + bytes * 8000.0 / linkBps
                arrivals.addLast(linkFreeAt.toLong() + 3 to now)
            }
            while (arrivals.isNotEmpty() && arrivals.first().first <= now) flow.onAck(arrivals.removeFirst().second)
            now++
        }
        while (arrivals.isNotEmpty()) { // let the link run empty
            now = maxOf(now, arrivals.first().first)
            flow.onAck(arrivals.removeFirst().second)
        }
    }

    @Test
    fun goodNetworkGetsFullQuality() {
        flow.start(6_000_000, acks = true)
        run(3, linkBps = 40_000_000)
        assertEquals(6_000_000, flow.bitrate)
        assertEquals(bitrates.sorted(), bitrates, "never lowered")
    }

    @Test
    fun slowNetworkLowersTheBitrateAndRecovers() {
        flow.start(6_000_000, acks = true)
        run(3, linkBps = 40_000_000)
        run(6, linkBps = 2_000_000)
        assertTrue(flow.bitrate in 1_000_000..2_400_000, "bitrate ${flow.bitrate} on a 2 Mbit/s link")
        run(12, linkBps = 40_000_000)
        assertEquals(6_000_000, flow.bitrate)
    }

    @Test
    fun olderDesktopAppsCountSlowWrites() {
        flow.start(6_000_000, acks = false)
        val start = flow.bitrate
        repeat(4) {
            now += 300
            flow.onWritten(tookMs = 200)
        }
        assertTrue(flow.bitrate < start / 2)
        flow.awaitRoom() // nothing to wait for without acknowledgements
    }

    @Test
    fun qualityChangeKeepsTheShareTheNetworkCanCarry() {
        flow.start(6_000_000, acks = true) // at half of it
        flow.setMaxBitrate(3_000_000)
        assertEquals(1_500_000, flow.bitrate)
    }

    @Test
    fun silentComputerEndsTheSession() {
        flow.start(6_000_000, acks = true)
        flow.onSending(1, 1000)
        now = FlowControl.DEAD_MS + 1
        assertFailsWith<IOException> { flow.awaitRoom() }
    }
}
