package com.camandroid.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import kotlin.concurrent.thread

/**
 * Behaves like the phone's hardware encoder: replays an H.264 clip in real time and pads every frame
 * (filler NAL units, which decoders ignore) to the size it would have at the current bitrate.
 *
 * The clip is made of segments that each start with a key frame, so a requested key frame is served
 * by jumping to the next segment. Written by desktop/tests/stream_sim.py.
 */
class ReplaySource(clip: File, private val keyIntervalS: Int, private val onSent: (index: Int, timeUs: Long) -> Unit) :
    FrameSource {
    private class Clip(val keys: List<Int>, val frames: List<ByteArray>)

    private val clip: Clip = DataInputStream(clip.inputStream().buffered()).use { input ->
        val count = input.readInt()
        val keys = mutableListOf<Int>()
        val frames = List(count) { i ->
            if (input.readBoolean()) keys.add(i)
            ByteArray(input.readInt()).also(input::readFully)
        }
        Clip(keys, frames)
    }

    private val clockOffsetUs = System.currentTimeMillis() * 1000 - System.nanoTime() / 1000
    @Volatile private var bitrate = 0
    @Volatile private var keyRequested = false
    @Volatile private var worker: Thread? = null

    override fun cameras() = listOf(StreamConfig.CAMERA_BACK)
    override fun codecs() = listOf(StreamConfig.CODEC_H264, StreamConfig.CODEC_JPEG)
    override fun update(config: StreamConfig) { bitrate = config.bitrate }
    override fun requestKeyFrame() { keyRequested = true }

    override fun setBitrate(bitsPerSecond: Int) { bitrate = bitsPerSecond }

    override fun start(config: StreamConfig, sink: FrameSink) {
        bitrate = config.bitrate
        worker = thread(name = "sim-encoder", isDaemon = true) {
            try { encode(config, sink) } catch (_: InterruptedException) {}
        }
    }

    private fun encode(config: StreamConfig, sink: FrameSink) {
        var segment = 0
        var i = clip.keys[0]
        var sinceKey = 0
        var next = System.nanoTime()
        while (!Thread.currentThread().isInterrupted) {
            if (keyRequested || sinceKey >= keyIntervalS * config.fps || i >= clip.frames.size || (sinceKey > 0 && i in clip.keys)) {
                keyRequested = false
                segment = (segment + 1) % clip.keys.size
                i = clip.keys[segment]
                sinceKey = 0
            }
            val key = sinceKey == 0
            val now = clockOffsetUs + System.nanoTime() / 1000
            // A key frame is about 6 times as big as the others, as with real encoders.
            val size = bitrate / 8 / config.fps * (if (key) 6 else 1)
            onSent(i, now)
            sink.onFrame(pad(clip.frames[i], size), 0, if (key) Protocol.FLAG_KEY_FRAME else 0, now)
            i++
            sinceKey++
            next += 1_000_000_000L / config.fps
            // Sleeping is off by up to 15 ms on Windows, so spin.
            while (System.nanoTime() < next && !Thread.currentThread().isInterrupted) Thread.onSpinWait()
        }
    }

    override fun stop() {
        worker?.interrupt()
        worker = null
    }

    private fun pad(frame: ByteArray, size: Int): ByteArray {
        val extra = size - frame.size - 6
        if (extra <= 0) return frame
        return ByteArrayOutputStream(size).apply {
            write(frame)
            write(byteArrayOf(0, 0, 0, 1, 12)) // filler data NAL
            write(ByteArray(extra) { -1 })
            write(0x80)
        }.toByteArray()
    }
}

/** Usage: SimPhone port codeFile clip sentLog keyIntervalSeconds */
fun main(args: Array<String>) {
    val log = File(args[3]).bufferedWriter()
    val source = ReplaySource(File(args[2]), args[4].toInt()) { i, t -> synchronized(log) { log.write("$i $t\n"); log.flush() } }
    val pairing = PairingManager(ttlMs = 60 * 60 * 1000L)
    val server = CamServer(TlsIdentity.generate(), InMemoryClientStore(), pairing, source, "Sim Phone")
    server.start(args[0].toInt())
    File(args[1]).writeText(pairing.newCode().code)
    Thread.currentThread().join()
}
