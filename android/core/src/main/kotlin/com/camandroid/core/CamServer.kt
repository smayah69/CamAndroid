package com.camandroid.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * TLS server that authenticates desktop clients (pairing code or stored token) and streams frames
 * from a [FrameSource] to at most one client at a time.
 */
class CamServer(
    private val identity: TlsIdentity,
    private val clients: ClientStore,
    private val pairing: PairingManager,
    private val source: FrameSource,
    private val deviceName: String,
    private val listener: Listener = object : Listener {},
    private val random: SecureRandom = SecureRandom(),
) : Closeable {

    interface Listener {
        fun onPaired(client: PairedClient) {}
        fun onPairingFailed(reason: String) {}
        fun onSessionStarted(clientName: String) {}
        fun onStreaming(clientName: String, config: StreamConfig) {}
        fun onStreamStopped(clientName: String) {}
        fun onSessionEnded(clientName: String) {}
    }

    @Volatile private var serverSocket: SSLServerSocket? = null
    private val active = AtomicReference<Session?>(null)
    private val handshakeSlots = Semaphore(MAX_PENDING_CONNECTIONS)

    val port: Int get() = serverSocket?.localPort ?: -1

    /** Binds and starts accepting connections. Returns the bound port (useful when [port] is 0). */
    fun start(port: Int = Protocol.DEFAULT_PORT, bindAddress: InetAddress? = null): Int {
        val socket = identity.sslContext().serverSocketFactory.createServerSocket() as SSLServerSocket
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(bindAddress, port), 8)
        socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        serverSocket = socket
        thread(name = "camserver-accept", isDaemon = true) { acceptLoop(socket) }
        return socket.localPort
    }

    override fun close() {
        serverSocket?.close()
        serverSocket = null
        active.get()?.close()
    }

    /** Drops the currently connected client, if any. */
    fun disconnectClient() {
        active.get()?.close()
    }

    private fun acceptLoop(server: SSLServerSocket) {
        while (!server.isClosed) {
            val socket = try {
                server.accept() as SSLSocket
            } catch (e: IOException) {
                break
            }
            if (!handshakeSlots.tryAcquire()) {
                socket.close()
                continue
            }
            thread(name = "camserver-session", isDaemon = true) {
                Session(socket).run()
            }
        }
    }

    private inner class Session(private val socket: SSLSocket) : Closeable {
        private val flow = FlowControl { source.setBitrate(it) }
        private val queue = FrameQueue(onOverflow = { flow.onDropped() }, requestKeyFrame = { source.requestKeyFrame() })
        private var clientName = "unknown"
        private var streaming = false
        private var config = StreamConfig()

        fun run() {
            var authenticated = false
            var registered = false
            try {
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                socket.tcpNoDelay = true
                socket.startHandshake()
                val reader = MessageReader(socket.inputStream)
                val writer = MessageWriter(socket.outputStream)
                authenticated = authenticate(reader, writer)
                handshakeSlots.release()
                if (!authenticated) return

                if (!active.compareAndSet(null, this)) {
                    writer.writeControl(error("busy", "another computer is already connected"))
                    return
                }
                registered = true
                socket.soTimeout = 0
                // A small kernel buffer makes a slow network push back on the frame queue within
                // ~0.1 s, so frames get dropped there. Android's default can hold seconds of video.
                socket.sendBufferSize = SEND_BUFFER_BYTES
                writer.writeControl(buildJsonObject {
                    put("op", "auth_ok")
                    putJsonArray("cameras") { source.cameras().forEach { add(it) } }
                    putJsonArray("codecs") { source.codecs().forEach { add(it) } }
                })
                listener.onSessionStarted(clientName)
                val sender = thread(name = "camserver-sender", isDaemon = true) { sendLoop(writer) }
                controlLoop(reader, writer)
                sender.interrupt()
            } catch (e: ProtocolException) {
                tryWrite { MessageWriter(socket.outputStream).writeControl(error(e.code, e.message ?: "")) }
            } catch (e: IOException) {
                // Disconnects and TLS failures end the session; nothing else to do.
            } finally {
                if (!authenticated) handshakeSlots.release()
                if (registered) {
                    if (streaming) source.stop()
                    active.compareAndSet(this, null)
                    listener.onSessionEnded(clientName)
                }
                close()
            }
        }

        private fun authenticate(reader: MessageReader, writer: MessageWriter): Boolean {
            val hello = reader.readControl()
            if (hello.op != "hello") throw ProtocolException("protocol", "expected hello")
            if (hello.body.int("v") != Protocol.VERSION) throw ProtocolException("version", "unsupported protocol version")
            val clientId = hello.body.string("client_id")?.takeIf { it.length in 8..64 }
                ?: throw ProtocolException("protocol", "invalid client_id")
            clientName = sanitizeName(hello.body.string("client_name"))

            val serverNonce = Protocol.randomHex(random, Protocol.NONCE_BYTES)
            writer.writeControl(buildJsonObject {
                put("op", "hello")
                put("v", Protocol.VERSION)
                put("device_name", deviceName)
                put("device_id", identity.deviceId)
                put("nonce", serverNonce)
                put("pairing", pairing.current() != null)
            })

            val request = reader.readControl()
            val clientNonce = request.body.string("client_nonce")?.takeIf { Hex.isHex(it, Protocol.NONCE_BYTES) }
                ?: throw ProtocolException("protocol", "invalid client_nonce")
            val proof = request.body.string("proof") ?: throw ProtocolException("protocol", "missing proof")
            val fp = identity.fingerprint

            when (request.op) {
                "pair" -> {
                    val code = pairing.consume()
                    if (code == null) {
                        listener.onPairingFailed("no active pairing code")
                        throw ProtocolException("no_pairing", "pairing is not enabled on the phone")
                    }
                    val expected = Protocol.pairProof(code, fp, serverNonce, clientNonce, clientId)
                    if (!Protocol.constantTimeEquals(expected, proof)) {
                        listener.onPairingFailed("wrong code from $clientName")
                        throw ProtocolException("bad_code", "wrong pairing code; generate a new one on the phone")
                    }
                    val client = PairedClient(clientId, clientName, Protocol.randomHex(random, Protocol.TOKEN_BYTES), System.currentTimeMillis())
                    clients.put(client)
                    writer.writeControl(buildJsonObject {
                        put("op", "paired")
                        put("token", client.token)
                        put("proof", Protocol.pairAck(code, fp, serverNonce, clientNonce))
                    })
                    listener.onPaired(client)
                    return true
                }
                "auth" -> {
                    val client = clients.get(clientId)
                        ?: throw ProtocolException("unknown_client", "this computer is not paired")
                    val expected = Protocol.authProof(client.token, fp, serverNonce, clientNonce, clientId)
                    if (!Protocol.constantTimeEquals(expected, proof)) throw ProtocolException("bad_proof", "authentication failed")
                    clientName = client.name
                    return true
                }
                else -> throw ProtocolException("protocol", "expected pair or auth")
            }
        }

        private fun controlLoop(reader: MessageReader, writer: MessageWriter) {
            while (true) {
                val msg = reader.read() ?: return
                if (msg !is Message.Control) throw ProtocolException("protocol", "unexpected frame from client")
                when (msg.op) {
                    "start" -> {
                        config = parseConfig(msg.body, StreamConfig()).copy(codec = negotiateCodec(msg.body, source.codecs()))
                        queue.maxBacklog = backlogFor(config.fps)
                        val jpeg = config.codec == StreamConfig.CODEC_JPEG
                        if (streaming) source.stop()
                        val acks = msg.body.bool("acks") == true
                        flow.start(config.bitrate, acks)
                        source.start(config) { data, rotation, flags, ts ->
                            val f = if (jpeg) flags or Protocol.FLAG_KEY_FRAME else flags
                            queue.offer(PendingFrame(data, rotation, f, ts))
                        }
                        streaming = true
                        writer.writeControl(configMessage("started", acks))
                        listener.onStreaming(clientName, config)
                    }
                    "update" -> {
                        config = parseConfig(msg.body, config)
                        if (streaming) {
                            source.update(config)
                            flow.setMaxBitrate(config.bitrate)
                        }
                        writer.writeControl(configMessage("updated"))
                        if (streaming) listener.onStreaming(clientName, config)
                    }
                    "stop" -> {
                        if (streaming) source.stop()
                        streaming = false
                        writer.writeControl(buildJsonObject { put("op", "stopped") })
                        listener.onStreamStopped(clientName)
                    }
                    "ack" -> msg.body.long("ts")?.let(flow::onAck)
                    "keyframe" -> if (streaming) source.requestKeyFrame()
                    "ping" -> writer.writeControl(buildJsonObject { put("op", "pong") })
                    else -> writer.writeControl(error("protocol", "unknown op"))
                }
            }
        }

        private fun sendLoop(writer: MessageWriter) {
            try {
                while (true) {
                    flow.awaitRoom() // first, so that frames that must wait can still be dropped
                    val f = queue.take() ?: return
                    flow.onSending(f.timestampUs, f.data.size)
                    val start = System.nanoTime()
                    writer.writeFrame(f.timestampUs, f.rotation, f.flags, f.data)
                    flow.onWritten((System.nanoTime() - start) / 1_000_000)
                }
            } catch (e: InterruptedException) {
                // session ended
            } catch (e: IOException) {
                close()
            }
        }

        private fun configMessage(op: String, acks: Boolean = false) = buildJsonObject {
            put("op", op)
            put("width", config.width)
            put("height", config.height)
            put("fps", config.fps)
            put("quality", config.quality)
            put("camera", config.camera)
            put("torch", config.torch)
            put("codec", config.codec)
            if (acks) put("acks", true)
        }

        override fun close() {
            queue.close()
            flow.close()
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }

        private inline fun tryWrite(block: () -> Unit) {
            try {
                block()
            } catch (_: IOException) {
            }
        }
    }

    internal class PendingFrame(val data: ByteArray, val rotation: Int, val flags: Int, val timestampUs: Long) {
        val isKey: Boolean get() = flags and Protocol.FLAG_KEY_FRAME != 0
    }

    /**
     * Frames waiting for the network. A slow network must cost frames, not latency: a JPEG
     * replaces the one still queued, an H.264 key frame replaces a long backlog (a short one is
     * sent, skipping it would show as a hiccup), and when the backlog grows too long it is dropped
     * and a key frame is requested. Encoders may ignore a request, so it is repeated until one comes.
     */
    internal class FrameQueue(
        private val onOverflow: () -> Unit = {},
        private val clockNs: () -> Long = System::nanoTime,
        private val requestKeyFrame: () -> Unit,
    ) {
        private val lock = ReentrantLock()
        private val available = lock.newCondition()
        private val frames = ArrayDeque<PendingFrame>()
        private var closed = false
        private var waitingForKey = false
        private var requestedAtNs = 0L
        private var recoverUntilNs = clockNs() // a while after the key frame that follows a drop
        @Volatile var maxBacklog = 8

        fun offer(f: PendingFrame) {
            var overflow = false
            var request = false
            lock.withLock {
                if (closed) return
                when {
                    f.isKey -> {
                        if (frames.size > maxBacklog / 2 || frames.any { it.isKey }) frames.clear()
                        if (waitingForKey) recoverUntilNs = clockNs() + RECOVERY_NS
                        waitingForKey = false
                    }
                    waitingForKey -> request = clockNs() - requestedAtNs > KEY_FRAME_RETRY_NS
                    // Sending that key frame can take longer than a normal backlog may last. Dropping
                    // again before it is through would ask for the next one, and so on forever.
                    frames.size >= (if (clockNs() < recoverUntilNs) maxBacklog * 6 else maxBacklog) -> {
                        frames.clear()
                        waitingForKey = true
                        overflow = true
                        request = true
                    }
                }
                if (!waitingForKey) {
                    frames.addLast(f)
                    available.signal()
                }
                if (request) requestedAtNs = clockNs()
            }
            if (overflow) onOverflow()
            if (request) requestKeyFrame()
        }

        fun take(): PendingFrame? = lock.withLock {
            while (frames.isEmpty() && !closed) available.await()
            if (closed) null else frames.removeFirst()
        }

        fun close() = lock.withLock {
            closed = true
            available.signalAll()
        }
    }

    companion object {
        const val HANDSHAKE_TIMEOUT_MS = 15_000
        const val MAX_PENDING_CONNECTIONS = 4
        const val SEND_BUFFER_BYTES = 128 * 1024
        private const val RECOVERY_NS = 2_000_000_000L
        private const val KEY_FRAME_RETRY_NS = 300_000_000L

        /** About a quarter of a second of frames may queue up before they are dropped. */
        fun backlogFor(fps: Int) = maxOf(2, fps / 4)

        /** Picks the client's most preferred codec that [supported] contains; JPEG for old clients. */
        fun negotiateCodec(body: JsonObject, supported: List<String>): String {
            val wanted = (body["codecs"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            return wanted?.firstOrNull { it in supported } ?: StreamConfig.CODEC_JPEG
        }

        fun parseConfig(body: JsonObject, base: StreamConfig) = StreamConfig(
            width = body.int("width")?.coerceIn(160, 3840) ?: base.width,
            height = body.int("height")?.coerceIn(120, 2160) ?: base.height,
            fps = body.int("fps")?.coerceIn(1, 60) ?: base.fps,
            quality = body.int("quality")?.coerceIn(30, 100) ?: base.quality,
            camera = body.string("camera")?.takeIf { it == StreamConfig.CAMERA_BACK || it == StreamConfig.CAMERA_FRONT } ?: base.camera,
            torch = body.bool("torch") ?: base.torch,
            codec = base.codec,
        )

        private fun sanitizeName(name: String?): String =
            name?.filter { !it.isISOControl() }?.trim()?.take(64)?.ifEmpty { null } ?: "Computer"

        private fun error(code: String, message: String) = buildJsonObject {
            put("op", "error")
            put("code", code)
            put("message", message)
        }
    }
}
