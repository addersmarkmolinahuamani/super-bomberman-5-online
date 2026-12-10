package com.sb5online.app

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

data class OnlineRoomInfo(
    val code: String,
    val roomName: String,
    val players: Int,
    val maxPlayers: Int,
    val romCrc: String
)

object OnlineApi {
    const val DEFAULT_SERVER_URL = "https://super-bomberman-5-online.onrender.com"

    fun normalizeHttpUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return DEFAULT_SERVER_URL
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
    }

    fun toWebSocketUrl(httpUrl: String): String {
        val clean = normalizeHttpUrl(httpUrl)
        val wsBase = when {
            clean.startsWith("https://") -> "wss://" + clean.removePrefix("https://")
            clean.startsWith("http://") -> "ws://" + clean.removePrefix("http://")
            else -> "wss://$clean"
        }
        return "$wsBase/online"
    }

    fun fetchRoomsAsync(
        serverUrl: String,
        onResult: (List<OnlineRoomInfo>, String?) -> Unit
    ) {
        thread(name = "SB5-FetchOnlineRooms", isDaemon = true) {
            try {
                val client = OkHttpClient.Builder()
                    .connectTimeout(40, TimeUnit.SECONDS)
                    .readTimeout(40, TimeUnit.SECONDS)
                    .build()
                val req = Request.Builder()
                    .url("${normalizeHttpUrl(serverUrl)}/online/rooms")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        onResult(emptyList(), "El servidor respondió ${resp.code}")
                        return@thread
                    }
                    val body = resp.body?.string().orEmpty()
                    val json = JSONObject(body)
                    val arr = json.optJSONArray("rooms")
                    val out = mutableListOf<OnlineRoomInfo>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            out.add(
                                OnlineRoomInfo(
                                    code = o.optString("code"),
                                    roomName = o.optString("roomName", "Sala"),
                                    players = o.optInt("players", 1),
                                    maxPlayers = o.optInt("maxPlayers", 5),
                                    romCrc = o.optString("romCrc", "")
                                )
                            )
                        }
                    }
                    onResult(out, null)
                }
            } catch (e: Exception) {
                onResult(emptyList(), "No se pudo conectar (${e.message ?: "revisa internet"})")
            }
        }
    }
}

/**
 * Native 60 FPS Internet Rollback Netplay over WSS (Render /online relay).
 * - NO video streaming! Both phones run Snes9x natively at 60 FPS and exchange only 2-byte inputs + GZIP state snapshots!
 * - Works over any 4G/5G/Wi-Fi anywhere in the world (HTTPS port 443).
 */
class OnlineNetplaySession(
    override val isHost: Boolean,
    private val serverUrl: String,
    private val roomName: String,
    private val joinCode: String,
    private val romCrc: String,
    private val onStatus: (String) -> Unit,
    private val onError: (String) -> Unit
) : NetplaySession {

    companion object {
        private const val BIN_INPUT: Byte = 1
        private const val BIN_PING: Byte = 2
        private const val BIN_PONG: Byte = 3
        private const val BIN_STATE_SYNC: Byte = 4
        private const val BIN_REQUEST_SYNC: Byte = 5

        private const val INPUT_DELAY = 3
        private const val MAX_ROLLBACK = 16
        private const val HISTORY_SIZE = 512
        private const val RING_SIZE = 24
        private const val REDUNDANCY = 10
    }

    private data class IncomingState(
        val frame: Int,
        val playerCount: Int,
        val rawState: ByteArray
    )

    private val running = AtomicBoolean(false)
    private var client: OkHttpClient? = null
    @Volatile private var ws: WebSocket? = null

    @Volatile override var localPort: Int = if (isHost) 0 else -1
        private set
    @Volatile override var connectedPlayers: Int = 1
        private set
    @Volatile override var pingMs: Int = 0
        private set
    @Volatile override var isSynced: Boolean = isHost
        private set
    @Volatile var roomCode: String = joinCode
        private set

    override val statusLabel: String
        get() {
            val codeTag = if (roomCode.isNotEmpty()) "#$roomCode" else "Online"
            return if (isHost) {
                if (roomCode.isEmpty()) "Despertando servidor..."
                else "$codeTag · Host · $connectedPlayers/5"
            } else if (isSynced) {
                "$codeTag · P${localPort + 1} · ${pingMs}ms · $connectedPlayers/5"
            } else {
                "Conectando $codeTag..."
            }
        }

    private val pendingSyncRequests = AtomicBoolean(false)
    private val incomingStates = ConcurrentLinkedQueue<IncomingState>()

    private val inputLock = Any()
    private val inputHistory = Array(5) { IntArray(HISTORY_SIZE) }
    private val inputFrameStamp = Array(5) { IntArray(HISTORY_SIZE) { -1 } }
    private val lastConfirmedFrame = IntArray(5) { -1 }
    private val stateRing = arrayOfNulls<ByteArray>(RING_SIZE)
    private val stateRingFrame = IntArray(RING_SIZE) { -1 }

    @Volatile private var pendingRollbackFrame: Int = Int.MAX_VALUE
    @Volatile private var remoteLatestFrame: Int = 0
    private val lastPingSentNs = AtomicLong(0L)
    private val sendCounter = AtomicInteger(0)

    private var currentFrame: Int = 0

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        onStatus("Conectando al servidor Online...")

        val okClient = OkHttpClient.Builder()
            .connectTimeout(45, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // Keep WebSocket open indefinitely
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
        client = okClient

        val req = Request.Builder()
            .url(OnlineApi.toWebSocketUrl(serverUrl))
            .build()

        ws = okClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!running.get()) {
                    webSocket.close(1000, "closed")
                    return
                }
                val hello = JSONObject().apply {
                    if (isHost) {
                        put("type", "create")
                        put("roomName", roomName)
                        if (joinCode.isNotBlank()) put("code", joinCode)
                    } else {
                        put("type", "join")
                        put("code", joinCode)
                    }
                    put("romCrc", romCrc)
                }
                webSocket.send(hello.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleJsonMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleBinaryMessage(bytes.toByteArray())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (running.get()) {
                    onError("Desconectado del servidor Online (${t.message ?: "revisa internet"})")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (running.get() && !isHost) {
                    onStatus("Sala cerrada")
                }
            }
        })
    }

    private fun handleJsonMessage(text: String) {
        try {
            val msg = JSONObject(text)
            when (msg.optString("type")) {
                "welcome" -> {
                    localPort = msg.optInt("port", if (isHost) 0 else 1)
                    roomCode = msg.optString("code", roomCode)
                    connectedPlayers = msg.optInt("count", 1)
                    onStatus(statusLabel)
                }
                "players" -> {
                    connectedPlayers = msg.optInt("count", connectedPlayers)
                    onStatus(statusLabel)
                }
                "guest_joined" -> {
                    connectedPlayers = msg.optInt("count", connectedPlayers)
                    pendingSyncRequests.set(true)
                    onStatus(statusLabel)
                }
                "guest_left" -> {
                    val leftPort = msg.optInt("port", -1)
                    connectedPlayers = msg.optInt("count", connectedPlayers)
                    if (leftPort in 1..4) {
                        synchronized(inputLock) {
                            inputHistory[leftPort].fill(0)
                            inputFrameStamp[leftPort].fill(-1)
                        }
                    }
                    onStatus(statusLabel)
                }
                "error" -> {
                    val err = msg.optString("message", "Error en sala Online")
                    onError(err)
                }
            }
        } catch (_: Exception) {}
    }

    private fun handleBinaryMessage(data: ByteArray) {
        if (data.isEmpty()) return
        when (data[0]) {
            BIN_INPUT -> {
                if (data.size < 7) return
                val bb = ByteBuffer.wrap(data, 1, data.size - 1)
                val senderPort = bb.get().toInt() and 0xFF
                val latestFrame = bb.int
                val count = bb.get().toInt() and 0xFF
                if (senderPort !in 0..4 || count <= 0 || count > 16) return

                synchronized(inputLock) {
                    if (senderPort != localPort) {
                        if (latestFrame > remoteLatestFrame) remoteLatestFrame = latestFrame
                        for (i in 0 until count) {
                            if (bb.remaining() < 2) break
                            val f = latestFrame - i
                            val mask = bb.short.toInt() and 0xFFFF
                            if (f < 0) continue
                            val idx = f % HISTORY_SIZE
                            val alreadyConfirmed = inputFrameStamp[senderPort][idx] == f
                            val prevValue = inputHistory[senderPort][idx]
                            inputHistory[senderPort][idx] = mask
                            inputFrameStamp[senderPort][idx] = f
                            if (f > lastConfirmedFrame[senderPort]) lastConfirmedFrame[senderPort] = f

                            if (!alreadyConfirmed && f < currentFrame && f >= currentFrame - MAX_ROLLBACK && prevValue != mask) {
                                if (f < pendingRollbackFrame) pendingRollbackFrame = f
                            }
                        }
                    }
                }
            }
            BIN_PONG -> {
                if (data.size < 9) return
                val sentNs = ByteBuffer.wrap(data, 1, 8).long
                if (sentNs == lastPingSentNs.get()) {
                    pingMs = ((System.nanoTime() - sentNs) / 1_000_000L).toInt().coerceIn(0, 999)
                }
            }
            BIN_STATE_SYNC -> {
                if (isHost || data.size < 10) return
                val bb = ByteBuffer.wrap(data, 1, data.size - 1)
                val frame = bb.int
                val count = bb.int
                val gzBytes = ByteArray(bb.remaining())
                bb.get(gzBytes)
                val raw = gzipDecompress(gzBytes)
                if (raw != null) {
                    incomingStates.add(IncomingState(frame, count, raw))
                }
            }
            BIN_REQUEST_SYNC -> {
                if (isHost) pendingSyncRequests.set(true)
            }
        }
    }

    private fun gzipCompress(raw: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(raw.size / 3)
        GZIPOutputStream(baos).use { it.write(raw) }
        return baos.toByteArray()
    }

    private fun gzipDecompress(gz: ByteArray): ByteArray? {
        return try {
            GZIPInputStream(ByteArrayInputStream(gz)).use { it.readBytes() }
        } catch (_: Exception) {
            null
        }
    }

    override fun requestResync() {
        if (isHost) {
            pendingSyncRequests.set(true)
        } else {
            ws?.send(byteArrayOf(BIN_REQUEST_SYNC).toByteString())
        }
    }

    private fun sendLocalInputs(targetFrame: Int) {
        val socket = ws ?: return
        val port = localPort
        if (port !in 0..4) return

        val count = minOf(REDUNDANCY, targetFrame + 1)
        val bb = ByteBuffer.allocate(7 + count * 2)
        bb.put(BIN_INPUT)
        bb.put(port.toByte())
        bb.putInt(targetFrame)
        bb.put(count.toByte())

        synchronized(inputLock) {
            for (i in 0 until count) {
                val f = targetFrame - i
                val idx = f % HISTORY_SIZE
                val mask = if (inputFrameStamp[port][idx] == f) inputHistory[port][idx] else 0
                bb.putShort(mask.toShort())
            }
        }

        socket.send(bb.array().toByteString())

        if (sendCounter.incrementAndGet() % 45 == 0) {
            val now = System.nanoTime()
            lastPingSentNs.set(now)
            val pingBytes = ByteBuffer.allocate(9).apply {
                put(BIN_PING)
                putLong(now)
            }.array()
            socket.send(pingBytes.toByteString())
        }
    }

    private fun getEffectiveInputLocked(port: Int, frame: Int): Int {
        if (frame < 0) return 0
        val idx = frame % HISTORY_SIZE
        if (inputFrameStamp[port][idx] == frame) {
            return inputHistory[port][idx]
        }
        val lastF = lastConfirmedFrame[port]
        val predicted = if (lastF >= 0 && frame - lastF <= 45) {
            inputHistory[port][lastF % HISTORY_SIZE]
        } else {
            0
        }
        inputHistory[port][idx] = predicted
        return predicted
    }

    override fun tickFrame(engine: SnesEngine, localInputMask: Int): Long {
        // 1. GUEST: Apply latest GZIP save-state snapshot from Host
        if (!isHost) {
            var latest: IncomingState? = null
            while (true) {
                val next = incomingStates.poll() ?: break
                latest = next
            }
            if (latest != null) {
                engine.unserializeState(latest.rawState)
                synchronized(inputLock) {
                    currentFrame = latest.frame
                    remoteLatestFrame = latest.frame
                    pendingRollbackFrame = Int.MAX_VALUE
                    for (p in 0..4) {
                        inputHistory[p].fill(0)
                        inputFrameStamp[p].fill(-1)
                        lastConfirmedFrame[p] = -1
                    }
                    stateRing.fill(null)
                    stateRingFrame.fill(-1)
                }
                connectedPlayers = latest.playerCount
                isSynced = true
                onStatus(statusLabel)
            }
            if (!isSynced) return 10L
        }

        // 2. HOST: Send GZIP save-state snapshot when a guest joins or requests resync
        if (isHost && pendingSyncRequests.compareAndSet(true, false) && connectedPlayers > 1) {
            val raw = engine.serializeState()
            val socket = ws
            if (raw != null && socket != null) {
                val gz = gzipCompress(raw)
                val payload = ByteBuffer.allocate(9 + gz.size).apply {
                    put(BIN_STATE_SYNC)
                    putInt(currentFrame)
                    putInt(connectedPlayers)
                    put(gz)
                }.array()
                socket.send(payload.toByteString())
            }
        }

        // 3. Record local input for (currentFrame + INPUT_DELAY) and send tiny binary packet
        val myPort = localPort
        if (myPort in 0..4) {
            val targetF = currentFrame + INPUT_DELAY
            synchronized(inputLock) {
                val idx = targetF % HISTORY_SIZE
                inputHistory[myPort][idx] = localInputMask
                inputFrameStamp[myPort][idx] = targetF
                if (targetF > lastConfirmedFrame[myPort]) lastConfirmedFrame[myPort] = targetF
            }
            if (!isHost || connectedPlayers > 1) {
                sendLocalInputs(targetF)
            }
        }

        // 4. Rollback & silent fast-forward if remote input arrived late and differed from prediction
        val rollbackTo = synchronized(inputLock) {
            val rb = pendingRollbackFrame
            pendingRollbackFrame = Int.MAX_VALUE
            rb
        }
        if (rollbackTo < currentFrame && rollbackTo >= currentFrame - MAX_ROLLBACK) {
            val slot = rollbackTo % RING_SIZE
            val saved = stateRing[slot]
            if (saved != null && stateRingFrame[slot] == rollbackTo && engine.unserializeState(saved)) {
                for (f in rollbackTo until currentFrame) {
                    val pInputs = IntArray(5)
                    synchronized(inputLock) {
                        for (p in 0..4) pInputs[p] = getEffectiveInputLocked(p, f)
                    }
                    val sSlot = f % RING_SIZE
                    stateRing[sSlot] = engine.serializeState()
                    stateRingFrame[sSlot] = f
                    engine.stepFrame(pInputs[0], pInputs[1], pInputs[2], pInputs[3], pInputs[4], false)
                }
            }
        }

        // 5. Save pre-frame state into rollback ring buffer
        if (!isHost || connectedPlayers > 1) {
            val slot = currentFrame % RING_SIZE
            stateRing[slot] = engine.serializeState()
            stateRingFrame[slot] = currentFrame
        }

        // 6. Step current frame with native 60 FPS video & audio!
        val frameInputs = IntArray(5)
        synchronized(inputLock) {
            for (p in 0..4) frameInputs[p] = getEffectiveInputLocked(p, currentFrame)
        }
        engine.stepFrame(frameInputs[0], frameInputs[1], frameInputs[2], frameInputs[3], frameInputs[4], true)
        currentFrame++

        // 7. Gentle drift pacing for Internet latency
        if (!isHost && remoteLatestFrame > 0) {
            val lead = currentFrame - remoteLatestFrame
            if (lead > 4) return 3L
            if (lead < -24) {
                requestResync()
            } else if (lead < -5) {
                val catchInputs = IntArray(5)
                synchronized(inputLock) {
                    for (p in 0..4) catchInputs[p] = getEffectiveInputLocked(p, currentFrame)
                }
                engine.stepFrame(catchInputs[0], catchInputs[1], catchInputs[2], catchInputs[3], catchInputs[4], false)
                currentFrame++
            }
        }

        return 0L
    }

    override fun stop() {
        running.set(false)
        try { ws?.close(1000, "exit") } catch (_: Exception) {}
        ws = null
        try { client?.dispatcher?.executorService?.shutdown() } catch (_: Exception) {}
        client = null
    }
}
