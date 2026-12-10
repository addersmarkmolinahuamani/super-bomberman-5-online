package com.sb5online.app

import android.content.Context
import android.net.wifi.WifiManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

interface NetplaySession {
    val isHost: Boolean
    val localPort: Int
    val connectedPlayers: Int
    val pingMs: Int
    val isSynced: Boolean
    val statusLabel: String
    fun start()
    fun tickFrame(engine: SnesEngine, localInputMask: Int): Long
    fun requestResync()
    fun stop()
}

data class DiscoveredRoom(
    val hostIp: String,
    val roomName: String,
    val players: Int,
    val maxPlayers: Int,
    val romCrc: String,
    val lastSeenMs: Long
)

object LanUtils {
    const val NET_PORT = 55435
    const val DISCOVERY_PORT = 55436

    /** Finds all active local IPv4 addresses (including Android Hotspot AP interfaces like ap0/wlan0/swlan0). */
    fun getLocalIpv4Addresses(): List<String> {
        val result = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("127.") && !ip.startsWith("169.254.")) {
                            result.add(ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return result.sortedByDescending {
            it.startsWith("192.168.43.") || it.startsWith("192.168.") || it.startsWith("10.")
        }
    }

    /** Returns broadcast targets for all active IPv4 interfaces + global broadcast. */
    fun getBroadcastAddresses(): List<InetAddress> {
        val out = linkedSetOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                for (ni in interfaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (ia in ni.interfaceAddresses) {
                        val bcast = ia.broadcast
                        if (bcast is Inet4Address) out.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {}
        try {
            out.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {}
        return out.toList()
    }

    /** When connected to a Host phone's Hotspot, the Wi-Fi DHCP gateway IS the Host phone's IP! */
    @Suppress("DEPRECATION")
    fun getWifiGatewayIp(context: Context): String? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val gw = wm?.dhcpInfo?.gateway ?: 0
            if (gw == 0) null
            else "${gw and 0xff}.${(gw shr 8) and 0xff}.${(gw shr 16) and 0xff}.${(gw shr 24) and 0xff}"
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Listens on UDP port 55436 for Host LAN room announcements (works over Hotspot with Mobile Data OFF).
 */
class LanRoomDiscoverer(private val onRoomsUpdated: (List<DiscoveredRoom>) -> Unit) {
    private val running = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    private val rooms = ConcurrentHashMap<String, DiscoveredRoom>()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread(name = "SB5-DiscoveryListen", isDaemon = true) {
            try {
                val ds = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1000
                    bind(InetSocketAddress(LanUtils.DISCOVERY_PORT))
                }
                socket = ds
                val buf = ByteArray(512)
                while (running.get()) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        ds.receive(pkt)
                        val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                        val parts = msg.split("|")
                        if (parts.size >= 6 && parts[0] == "SB5LAN" && parts[1] == "v1") {
                            val hostIp = pkt.address.hostAddress ?: continue
                            rooms[hostIp] = DiscoveredRoom(
                                hostIp = hostIp,
                                roomName = parts[2],
                                players = parts[3].toIntOrNull() ?: 1,
                                maxPlayers = parts[4].toIntOrNull() ?: 5,
                                romCrc = parts[5],
                                lastSeenMs = System.currentTimeMillis()
                            )
                            emitPruned()
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        emitPruned()
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { socket?.close() } catch (_: Exception) {}
                socket = null
            }
        }
    }

    private fun emitPruned() {
        val now = System.currentTimeMillis()
        rooms.entries.removeIf { now - it.value.lastSeenMs > 4000 }
        onRoomsUpdated(rooms.values.sortedBy { it.roomName })
    }

    fun stop() {
        running.set(false)
        try { socket?.close() } catch (_: Exception) {}
        rooms.clear()
    }
}

/**
 * True 0-LAG Rollback + Input-Delay LAN Netplay Engine (GGPO-style over local Hotspot UDP + TCP).
 * - Host = Port 0 (Player 1)
 * - Guests = Ports 1..4 (Players 2..5 via SNES Super Multitap!)
 * - Zero internet / zero mobile data required!
 */
class LanNetplaySession(
    override val isHost: Boolean,
    private val roomName: String,
    private val romCrc: String,
    private val hostIp: String,
    private val onStatus: (String) -> Unit,
    private val onError: (String) -> Unit
) : NetplaySession {
    companion object {
        private const val TCP_HELLO: Byte = 1
        private const val TCP_WELCOME: Byte = 2
        private const val TCP_ERROR: Byte = 3
        private const val TCP_STATE_SYNC: Byte = 4
        private const val TCP_REQUEST_SYNC: Byte = 5
        private const val TCP_PLAYER_COUNT: Byte = 6

        private const val UDP_MAGIC_0: Byte = 'S'.code.toByte()
        private const val UDP_MAGIC_1: Byte = '5'.code.toByte()
        private const val UDP_INPUT: Byte = 1
        private const val UDP_PING: Byte = 2
        private const val UDP_PONG: Byte = 3

        const val INPUT_DELAY = 1
        const val MAX_ROLLBACK = 10
        private const val HISTORY_SIZE = 256
        private const val RING_SIZE = 16
        private const val REDUNDANCY = 8
    }

    private class PeerClient(
        val port: Int,
        val socket: Socket,
        val dos: DataOutputStream,
        val dis: DataInputStream,
        val ip: InetAddress,
        @Volatile var udpPort: Int = LanUtils.NET_PORT,
        @Volatile var alive: Boolean = true
    )

    private data class IncomingStateSync(
        val frame: Int,
        val playerCount: Int,
        val stateBytes: ByteArray
    )

    private val running = AtomicBoolean(false)
    private var tcpServer: ServerSocket? = null
    private var guestTcpSocket: Socket? = null
    private var guestDos: DataOutputStream? = null
    private var udpSocket: DatagramSocket? = null
    private var hostAddress: InetAddress? = null

    private val peers = ConcurrentHashMap<Int, PeerClient>() // port (1..4) -> PeerClient
    private val pendingSyncRequests = AtomicBoolean(false)
    private val incomingStates = ConcurrentLinkedQueue<IncomingStateSync>()

    @Volatile override var localPort: Int = if (isHost) 0 else -1
        private set
    @Volatile override var connectedPlayers: Int = 1
        private set
    @Volatile override var pingMs: Int = 0
        private set
    @Volatile override var isSynced: Boolean = isHost
        private set

    override val statusLabel: String
        get() = if (isHost) {
            "LAN Host P1 · $connectedPlayers/5"
        } else if (isSynced) {
            "LAN P${localPort + 1} · ${pingMs}ms · $connectedPlayers/5"
        } else {
            "Conectando LAN..."
        }

    // Deterministic Rollback State & Input History (accessed on emu thread + synced UDP writes)
    private val inputLock = Any()
    private val inputHistory = Array(5) { IntArray(HISTORY_SIZE) }
    private val inputFrameStamp = Array(5) { IntArray(HISTORY_SIZE) { -1 } }
    private val lastConfirmedFrame = IntArray(5) { -1 }
    private val stateRing = arrayOfNulls<ByteArray>(RING_SIZE)
    private val stateRingFrame = IntArray(RING_SIZE) { -1 }

    @Volatile private var pendingRollbackFrame: Int = Int.MAX_VALUE
    @Volatile private var remoteLatestFrame: Int = 0
    private val lastPingSentNs = AtomicLong(0L)
    private val udpSendSeq = AtomicInteger(0)

    var currentFrame: Int = 0
        private set

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        if (isHost) {
            startHost()
        } else {
            startGuest()
        }
    }

    private fun startHost() {
        onStatus("Host P1 · Esperando amigos...")
        // 1. UDP socket for low-latency inputs + ping/pong
        thread(name = "SB5-HostUdp", isDaemon = true) {
            try {
                val ds = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(LanUtils.NET_PORT))
                }
                udpSocket = ds
                val buf = ByteArray(256)
                while (running.get()) {
                    val pkt = DatagramPacket(buf, buf.size)
                    ds.receive(pkt)
                    handleUdpPacket(pkt)
                }
            } catch (_: Exception) {
                if (running.get()) onError("Error UDP en Host")
            }
        }

        // 2. UDP discovery broadcaster on port 55436
        thread(name = "SB5-HostBeacon", isDaemon = true) {
            try {
                val bcastSock = DatagramSocket().apply { broadcast = true }
                while (running.get()) {
                    val msg = "SB5LAN|v1|$roomName|$connectedPlayers|5|$romCrc".toByteArray(Charsets.UTF_8)
                    for (addr in LanUtils.getBroadcastAddresses()) {
                        try {
                            bcastSock.send(DatagramPacket(msg, msg.size, addr, LanUtils.DISCOVERY_PORT))
                        } catch (_: Exception) {}
                    }
                    Thread.sleep(650)
                }
                bcastSock.close()
            } catch (_: Exception) {}
        }

        // 3. TCP server for handshakes and save-state sync
        thread(name = "SB5-HostTcp", isDaemon = true) {
            try {
                val srv = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(LanUtils.NET_PORT))
                }
                tcpServer = srv
                while (running.get()) {
                    val sock = srv.accept()
                    sock.tcpNoDelay = true
                    handleNewGuestTcp(sock)
                }
            } catch (_: Exception) {
                if (running.get()) onError("Error TCP en Host")
            }
        }
    }

    private fun handleNewGuestTcp(sock: Socket) {
        thread(name = "SB5-PeerTcp", isDaemon = true) {
            var assignedPort = -1
            try {
                val dis = DataInputStream(BufferedInputStream(sock.getInputStream()))
                val dos = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))

                val msgType = dis.readByte()
                if (msgType != TCP_HELLO) {
                    sock.close()
                    return@thread
                }
                val guestCrc = dis.readUTF()
                val guestUdpPort = dis.readInt()

                if (guestCrc != romCrc) {
                    dos.writeByte(TCP_ERROR.toInt())
                    dos.writeUTF("Tu archivo ROM no coincide con el del anfitrión (usa el mismo BOMBER5.SMC)")
                    dos.flush()
                    sock.close()
                    return@thread
                }

                // Assign lowest free player slot (1..4 => Players 2..5)
                synchronized(peers) {
                    for (p in 1..4) {
                        if (!peers.containsKey(p)) {
                            assignedPort = p
                            break
                        }
                    }
                    if (assignedPort == -1) {
                        dos.writeByte(TCP_ERROR.toInt())
                        dos.writeUTF("Sala llena (máximo 5 jugadores)")
                        dos.flush()
                        sock.close()
                        return@thread
                    }
                    val client = PeerClient(assignedPort, sock, dos, dis, sock.inetAddress, guestUdpPort)
                    peers[assignedPort] = client
                    connectedPlayers = 1 + peers.size
                }

                dos.writeByte(TCP_WELCOME.toInt())
                dos.writeInt(assignedPort)
                dos.writeInt(connectedPlayers)
                dos.flush()

                broadcastPlayerCount()
                // Trigger an immediate full Snes9x save-state sync from the emulation thread!
                pendingSyncRequests.set(true)
                onStatus("Host P1 · $connectedPlayers/5 jugadores")

                // Keep reading control messages (manual resync requests)
                while (running.get() && !sock.isClosed) {
                    val type = dis.readByte()
                    if (type == TCP_REQUEST_SYNC) {
                        pendingSyncRequests.set(true)
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (assignedPort != -1) {
                    peers.remove(assignedPort)
                    synchronized(inputLock) {
                        inputHistory[assignedPort].fill(0)
                        inputFrameStamp[assignedPort].fill(-1)
                    }
                    connectedPlayers = 1 + peers.size
                    broadcastPlayerCount()
                    onStatus("Host P1 · $connectedPlayers/5 jugadores")
                }
                try { sock.close() } catch (_: Exception) {}
            }
        }
    }

    private fun broadcastPlayerCount() {
        val count = 1 + peers.size
        for (peer in peers.values) {
            try {
                synchronized(peer.dos) {
                    peer.dos.writeByte(TCP_PLAYER_COUNT.toInt())
                    peer.dos.writeInt(count)
                    peer.dos.flush()
                }
            } catch (_: Exception) {}
        }
    }

    private fun startGuest() {
        onStatus("Conectando a $hostIp...")
        thread(name = "SB5-GuestConnect", isDaemon = true) {
            try {
                val targetAddr = InetAddress.getByName(hostIp)
                hostAddress = targetAddr

                // Bind ephemeral UDP port first so Host knows where to send UDP inputs
                val ds = DatagramSocket(0).apply {
                    reuseAddress = true
                }
                udpSocket = ds
                val myUdpPort = ds.localPort

                // Start UDP receiver
                thread(name = "SB5-GuestUdp", isDaemon = true) {
                    val buf = ByteArray(256)
                    while (running.get()) {
                        try {
                            val pkt = DatagramPacket(buf, buf.size)
                            ds.receive(pkt)
                            handleUdpPacket(pkt)
                        } catch (_: Exception) {
                            if (!running.get()) break
                        }
                    }
                }

                // Connect TCP control channel
                val sock = Socket()
                sock.connect(InetSocketAddress(targetAddr, LanUtils.NET_PORT), 6000)
                sock.tcpNoDelay = true
                guestTcpSocket = sock

                val dis = DataInputStream(BufferedInputStream(sock.getInputStream()))
                val dos = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                guestDos = dos

                dos.writeByte(TCP_HELLO.toInt())
                dos.writeUTF(romCrc)
                dos.writeInt(myUdpPort)
                dos.flush()

                val resp = dis.readByte()
                if (resp == TCP_ERROR) {
                    val reason = dis.readUTF()
                    onError(reason)
                    stop()
                    return@thread
                }
                if (resp != TCP_WELCOME) {
                    onError("Respuesta inválida del anfitrión")
                    stop()
                    return@thread
                }

                localPort = dis.readInt()
                connectedPlayers = dis.readInt()
                onStatus("P${localPort + 1} · Sincronizando...")

                // Read state syncs & player count updates from Host
                while (running.get() && !sock.isClosed) {
                    val type = dis.readByte()
                    when (type) {
                        TCP_STATE_SYNC -> {
                            val frame = dis.readInt()
                            val count = dis.readInt()
                            val len = dis.readInt()
                            val bytes = ByteArray(len)
                            dis.readFully(bytes)
                            incomingStates.add(IncomingStateSync(frame, count, bytes))
                        }
                        TCP_PLAYER_COUNT -> {
                            connectedPlayers = dis.readInt()
                        }
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    onError("No se pudo conectar a $hostIp (${e.message ?: "revisa el Hotspot"})")
                }
            }
        }
    }

    override fun requestResync() {
        if (isHost) {
            pendingSyncRequests.set(true)
        } else {
            thread(isDaemon = true) {
                try {
                    guestDos?.let { dos ->
                        synchronized(dos) {
                            dos.writeByte(TCP_REQUEST_SYNC.toInt())
                            dos.flush()
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun handleUdpPacket(pkt: DatagramPacket) {
        val len = pkt.length
        if (len < 3) return
        val data = pkt.data
        if (data[0] != UDP_MAGIC_0 || data[1] != UDP_MAGIC_1) return

        when (data[2]) {
            UDP_INPUT -> {
                if (len < 9) return
                val bb = ByteBuffer.wrap(data, 3, len - 3)
                val senderPort = bb.get().toInt() and 0xFF
                val latestFrame = bb.int
                val count = bb.get().toInt() and 0xFF
                if (senderPort !in 0..4 || count <= 0 || count > 16) return

                if (isHost) {
                    peers[senderPort]?.udpPort = pkt.port
                    // Relay this guest's inputs immediately to all other guests!
                    for ((otherPort, peer) in peers) {
                        if (otherPort != senderPort) {
                            try {
                                udpSocket?.send(DatagramPacket(data, len, peer.ip, peer.udpPort))
                            } catch (_: Exception) {}
                        }
                    }
                }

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

                            // If we already simulated frame `f` with a wrong predicted input, trigger Rollback!
                            if (!alreadyConfirmed && f < currentFrame && f >= currentFrame - MAX_ROLLBACK && prevValue != mask) {
                                if (f < pendingRollbackFrame) pendingRollbackFrame = f
                            }
                        }
                    }
                }
            }
            UDP_PING -> {
                if (len < 11) return
                val reply = ByteArray(11)
                reply[0] = UDP_MAGIC_0
                reply[1] = UDP_MAGIC_1
                reply[2] = UDP_PONG
                System.arraycopy(data, 3, reply, 3, 8)
                try {
                    udpSocket?.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                } catch (_: Exception) {}
            }
            UDP_PONG -> {
                if (len < 11) return
                val sentNs = ByteBuffer.wrap(data, 3, 8).long
                if (sentNs == lastPingSentNs.get()) {
                    val rtt = ((System.nanoTime() - sentNs) / 1_000_000L).toInt().coerceIn(0, 999)
                    pingMs = rtt
                }
            }
        }
    }

    private fun sendLocalInputsUdp(targetFrame: Int) {
        val ds = udpSocket ?: return
        val port = localPort
        if (port !in 0..4) return

        val count = minOf(REDUNDANCY, targetFrame + 1)
        val bb = ByteBuffer.allocate(9 + count * 2)
        bb.put(UDP_MAGIC_0)
        bb.put(UDP_MAGIC_1)
        bb.put(UDP_INPUT)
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

        val packetBytes = bb.array()
        if (isHost) {
            for (peer in peers.values) {
                try {
                    ds.send(DatagramPacket(packetBytes, packetBytes.size, peer.ip, peer.udpPort))
                } catch (_: Exception) {}
            }
        } else {
            val addr = hostAddress ?: return
            try {
                ds.send(DatagramPacket(packetBytes, packetBytes.size, addr, LanUtils.NET_PORT))
            } catch (_: Exception) {}

            // Measure live LAN ping every 30 frames (~0.5s)
            if (udpSendSeq.incrementAndGet() % 30 == 0) {
                val now = System.nanoTime()
                lastPingSentNs.set(now)
                val pingBuf = ByteBuffer.allocate(11).apply {
                    put(UDP_MAGIC_0)
                    put(UDP_MAGIC_1)
                    put(UDP_PING)
                    putLong(now)
                }.array()
                try {
                    ds.send(DatagramPacket(pingBuf, pingBuf.size, addr, LanUtils.NET_PORT))
                } catch (_: Exception) {}
            }
        }
    }

    private fun getEffectiveInputLocked(port: Int, frame: Int): Int {
        if (frame < 0) return 0
        val idx = frame % HISTORY_SIZE
        if (inputFrameStamp[port][idx] == frame) {
            return inputHistory[port][idx]
        }
        // Predict: repeat last confirmed input (and store prediction so rollback can detect mismatch)
        val lastF = lastConfirmedFrame[port]
        val predicted = if (lastF >= 0 && frame - lastF <= 30) {
            inputHistory[port][lastF % HISTORY_SIZE]
        } else {
            0
        }
        inputHistory[port][idx] = predicted
        return predicted
    }

    /**
     * Called once per 60Hz tick on the emulation thread.
     * Returns extra pacing sleep in milliseconds (+2ms if slightly ahead of peer, 0 normally).
     */
    override fun tickFrame(engine: SnesEngine, localInputMask: Int): Long {
        // 1. GUEST: Apply any fresh full state snapshot from Host
        if (!isHost) {
            var latestSync: IncomingStateSync? = null
            while (true) {
                val next = incomingStates.poll() ?: break
                latestSync = next
            }
            if (latestSync != null) {
                engine.unserializeState(latestSync.stateBytes)
                synchronized(inputLock) {
                    currentFrame = latestSync.frame
                    remoteLatestFrame = latestSync.frame
                    pendingRollbackFrame = Int.MAX_VALUE
                    for (p in 0..4) {
                        inputHistory[p].fill(0)
                        inputFrameStamp[p].fill(-1)
                        lastConfirmedFrame[p] = -1
                    }
                    stateRing.fill(null)
                    stateRingFrame.fill(-1)
                }
                connectedPlayers = latestSync.playerCount
                isSynced = true
                onStatus("P${localPort + 1} · ${pingMs}ms · $connectedPlayers/5")
            }
            if (!isSynced) {
                return 8L // Waiting for initial Host state snapshot
            }
        }

        // 2. HOST: Send full state snapshot to all connected guests when requested (on join or Resync)
        if (isHost && pendingSyncRequests.compareAndSet(true, false) && peers.isNotEmpty()) {
            val snapshot = engine.serializeState()
            if (snapshot != null) {
                val frameNow = currentFrame
                val countNow = 1 + peers.size
                for (peer in peers.values) {
                    try {
                        synchronized(peer.dos) {
                            peer.dos.writeByte(TCP_STATE_SYNC.toInt())
                            peer.dos.writeInt(frameNow)
                            peer.dos.writeInt(countNow)
                            peer.dos.writeInt(snapshot.size)
                            peer.dos.write(snapshot)
                            peer.dos.flush()
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        // 3. Record local input for (currentFrame + INPUT_DELAY) and send over UDP
        val myPort = localPort
        if (myPort in 0..4) {
            val targetF = currentFrame + INPUT_DELAY
            synchronized(inputLock) {
                val idx = targetF % HISTORY_SIZE
                inputHistory[myPort][idx] = localInputMask
                inputFrameStamp[myPort][idx] = targetF
                if (targetF > lastConfirmedFrame[myPort]) lastConfirmedFrame[myPort] = targetF
            }
            if (!isHost || peers.isNotEmpty()) {
                sendLocalInputsUdp(targetF)
            }
        }

        // 4. Perform Rollback if a remote peer's confirmed input differed from our prediction!
        val rollbackTo = synchronized(inputLock) {
            val rb = pendingRollbackFrame
            pendingRollbackFrame = Int.MAX_VALUE
            rb
        }
        if (rollbackTo < currentFrame && rollbackTo >= currentFrame - MAX_ROLLBACK) {
            val slot = rollbackTo % RING_SIZE
            val saved = stateRing[slot]
            if (saved != null && stateRingFrame[slot] == rollbackTo && engine.unserializeState(saved)) {
                // Fast-forward silently from rollbackTo up to currentFrame - 1
                for (f in rollbackTo until currentFrame) {
                    val pInputs = IntArray(5)
                    synchronized(inputLock) {
                        for (p in 0..4) pInputs[p] = getEffectiveInputLocked(p, f)
                    }
                    // Refresh ring buffer with corrected state
                    val sSlot = f % RING_SIZE
                    stateRing[sSlot] = engine.serializeState()
                    stateRingFrame[sSlot] = f
                    engine.stepFrame(pInputs[0], pInputs[1], pInputs[2], pInputs[3], pInputs[4], false)
                }
            }
        }

        // 5. Save pre-frame state into rollback ring buffer (only when multiplayer is active)
        if (!isHost || peers.isNotEmpty()) {
            val slot = currentFrame % RING_SIZE
            stateRing[slot] = engine.serializeState()
            stateRingFrame[slot] = currentFrame
        }

        // 6. Step current frame with video & audio enabled!
        val frameInputs = IntArray(5)
        synchronized(inputLock) {
            for (p in 0..4) frameInputs[p] = getEffectiveInputLocked(p, currentFrame)
        }
        engine.stepFrame(frameInputs[0], frameInputs[1], frameInputs[2], frameInputs[3], frameInputs[4], true)
        currentFrame++

        // 7. Gentle drift-pacing on Guest so Host & Guest stay locked within +-1 frame!
        if (!isHost && remoteLatestFrame > 0) {
            val lead = currentFrame - remoteLatestFrame
            if (lead > 3) return 3L // Slightly ahead of Host -> slow down gently
            if (lead < -18) {
                // Fell far behind (e.g. backgrounded briefly) -> auto-request fresh snapshot!
                requestResync()
            } else if (lead < -3) {
                // Run 1 fast catch-up frame silently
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
        try { tcpServer?.close() } catch (_: Exception) {}
        try { guestTcpSocket?.close() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        for (peer in peers.values) {
            try { peer.socket.close() } catch (_: Exception) {}
        }
        peers.clear()
    }
}
