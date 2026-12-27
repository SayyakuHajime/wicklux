package dev.wick.app.protocol

import dev.wick.app.domain.CommandResult
import dev.wick.app.domain.LightAdapter
import dev.wick.app.domain.LightCommand
import dev.wick.app.domain.LightDevice
import dev.wick.app.domain.ProtocolKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

/**
 * Direct local-LAN adapter for Bardi / Tuya Wi-Fi lights over TCP port 6668 (v3.3 / v3.4).
 * Uses the device's one-time imported localKey for encrypted LAN control without cloud round-trips,
 * maintains a per-device persistent TCP connection pool with truly cancellable socket I/O,
 * and conflates high-frequency scrub updates so offline bulbs never starve Dispatchers.IO.
 */
class TuyaLanAdapter internal constructor(
    private val connectTimeoutMs: Int,
    private val networkProvider: LanNetworkProvider,
    private val portResolver: (String) -> Int,
    private val allowLoopback: Boolean,
) : LightAdapter {
    constructor(
        connectTimeoutMs: Int = 1100,
        networkProvider: LanNetworkProvider = NoOpLanNetworkProvider,
    ) : this(
        connectTimeoutMs = connectTimeoutMs,
        networkProvider = networkProvider,
        portResolver = { ProtocolCodec.TUYA_TCP_PORT },
        allowLoopback = false,
    )

    override val protocol: ProtocolKind = ProtocolKind.BARDI_TUYA_TCP
    private val sequence = AtomicInteger(1)
    private val devicePool = ConcurrentHashMap<String, DeviceConnectionState>()
    private val scrubDispatcher = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_SCRUB_DEVICES)
    private val scrubScope = CoroutineScope(SupervisorJob() + scrubDispatcher)

    private class DeviceConnectionState {
        val mutex = Mutex()
        var socket: Socket? = null
        var ip: String = ""
        var port: Int = 0
        var networkHandle: Long? = null
        var boundToWifi: Boolean = false
        var lastUsedMs: Long = 0L

        val pendingScrub = AtomicReference<Pair<LightDevice, LightCommand>?>(null)
        val scrubRunning = AtomicBoolean(false)
        @Volatile
        var activeScrubJob: Job? = null

        fun closeSocket() {
            val s = socket
            socket = null
            runCatching { s?.close() }
        }
    }

    private data class TcpAttemptResult(
        val delivered: Boolean,
        val socket: Socket? = null,
        val boundToWifi: Boolean = false,
        val error: Throwable? = null,
        val bindThrew: Boolean = false,
    )

    override suspend fun discover(timeoutMs: Int): List<LightDevice> = emptyList()

    override suspend fun sendCommand(device: LightDevice, command: LightCommand): CommandResult {
        val validationError = validateDevice(device)
        if (validationError != null) {
            return CommandResult(
                deviceId = device.id,
                delivered = false,
                latencyMs = 0L,
                error = validationError,
            )
        }
        val conn = devicePool.computeIfAbsent(device.id) { DeviceConnectionState() }
        // Explicit command supersedes any in-flight scrub for this bulb.
        conn.pendingScrub.set(null)
        conn.activeScrubJob?.cancel()
        return sendCommandWithConn(conn, device, command, ioDispatcher = Dispatchers.IO)
    }

    /**
     * Conflated fire-and-forget scrub enqueue for a single Tuya bulb.
     * Guarantees at most 1 in-flight socket/worker per bulb and bounded concurrency across bulbs
     * so scrubbing offline Tuya devices never starves Dispatchers.IO.
     */
    fun sendScrub(device: LightDevice, command: LightCommand) {
        if (validateDevice(device) != null) return
        val conn = devicePool.computeIfAbsent(device.id) { DeviceConnectionState() }
        conn.pendingScrub.set(device to command)
        ensureScrubWorker(conn)
    }

    /** Conflated scrub enqueue across a batch of Tuya devices without blocking the caller. */
    fun sendScrubBatch(devices: List<LightDevice>, command: LightCommand) {
        for (device in devices) {
            sendScrub(device, command)
        }
    }

    /** Closes and evicts the pooled socket and cancels any active scrub for a removed device. */
    fun closeDevice(deviceId: String) {
        val conn = devicePool.remove(deviceId) ?: return
        conn.pendingScrub.set(null)
        conn.activeScrubJob?.cancel()
        conn.closeSocket()
    }

    /** Closes all pooled TCP sockets and cancels all active scrub workers cleanly. */
    fun closeAll() {
        val entries = devicePool.values.toList()
        devicePool.clear()
        for (conn in entries) {
            conn.pendingScrub.set(null)
            conn.activeScrubJob?.cancel()
            conn.closeSocket()
        }
    }

    override suspend fun queryState(device: LightDevice): LightCommand? = null

    private fun ensureScrubWorker(conn: DeviceConnectionState) {
        if (!conn.scrubRunning.compareAndSet(false, true)) return
        var launched: Job? = null
        launched = scrubScope.launch(start = CoroutineStart.LAZY) {
            try {
                drainScrubLoop(conn)
            } finally {
                if (conn.activeScrubJob === launched) {
                    conn.activeScrubJob = null
                }
                conn.scrubRunning.set(false)
                if (conn.pendingScrub.get() != null) {
                    ensureScrubWorker(conn)
                }
            }
        }
        conn.activeScrubJob = launched
        launched.start()
    }

    private suspend fun drainScrubLoop(conn: DeviceConnectionState) {
        while (coroutineContext.isActive) {
            val next = conn.pendingScrub.getAndSet(null) ?: break
            val result = sendCommandWithConn(conn, next.first, next.second, ioDispatcher = scrubDispatcher)
            if (!result.delivered) {
                // Drop queued scrub ticks for a bulb that just failed/timed out so we don't double-hang.
                conn.pendingScrub.set(null)
                break
            }
        }
    }

    private suspend fun sendCommandWithConn(
        conn: DeviceConnectionState,
        device: LightDevice,
        command: LightCommand,
        ioDispatcher: CoroutineDispatcher,
    ): CommandResult {
        coroutineContext.ensureActive()
        val start = System.currentTimeMillis()
        return conn.mutex.withLock {
            coroutineContext.ensureActive()
            val payloadJson = ProtocolCodec.buildTuyaDpsJson(
                deviceId = device.tuyaDeviceId,
                command = command,
                epochSeconds = System.currentTimeMillis() / 1000L,
                isPlug = !device.isLight,
            )
            val frame = ProtocolCodec.encodeTuyaFrame(
                payloadJson = payloadJson,
                localKey = device.tuyaLocalKey.toByteArray(Charsets.UTF_8),
                sequence = sequence.getAndIncrement(),
                version = device.tuyaVersion,
            )

            val ip = device.ipAddress
            val port = portResolver(ip)
            val wifiHandle = networkProvider.wifiNetworkHandle()

            // Fast path: reuse existing persistent TCP socket if same IP/port/network and fresh.
            val existing = conn.socket
            val canReuse = existing != null &&
                !existing.isClosed &&
                existing.isConnected &&
                !existing.isInputShutdown &&
                !existing.isOutputShutdown &&
                conn.ip == ip &&
                conn.port == port &&
                conn.networkHandle == wifiHandle &&
                (System.currentTimeMillis() - conn.lastUsedMs) < IDLE_TTL_MS

            if (canReuse) {
                val reused = try {
                    sendOnExistingSocket(existing!!, frame, ioDispatcher)
                } catch (ce: CancellationException) {
                    conn.closeSocket()
                    throw ce
                }
                if (reused.delivered) {
                    conn.lastUsedMs = System.currentTimeMillis()
                    return@withLock CommandResult(
                        deviceId = device.id,
                        delivered = true,
                        latencyMs = System.currentTimeMillis() - start,
                    )
                }
                val wasBound = conn.boundToWifi
                conn.closeSocket()
                coroutineContext.ensureActive()
                if (reused.error is SocketTimeoutException) {
                    if (shouldRunUnboundFallback(wifiHandle, bindThrew = false) && wasBound) {
                        val fallback = connectAndStore(conn, ip, port, frame, bindWifi = false, wifiHandle, ioDispatcher)
                        return@withLock toCommandResult(device, start, fallback)
                    }
                    return@withLock toCommandResult(device, start, reused)
                }
            } else if (existing != null) {
                conn.closeSocket()
            }

            coroutineContext.ensureActive()
            val primary = connectAndStore(conn, ip, port, frame, bindWifi = true, wifiHandle, ioDispatcher)
            val finalAttempt = if (primary.delivered) {
                primary
            } else {
                coroutineContext.ensureActive()
                if (shouldRunUnboundFallback(wifiHandle, primary.bindThrew)) {
                    connectAndStore(conn, ip, port, frame, bindWifi = false, wifiHandle, ioDispatcher)
                } else {
                    primary
                }
            }
            toCommandResult(device, start, finalAttempt)
        }
    }

    private suspend fun connectAndStore(
        conn: DeviceConnectionState,
        ip: String,
        port: Int,
        frame: ByteArray,
        bindWifi: Boolean,
        wifiHandle: Long?,
        ioDispatcher: CoroutineDispatcher,
    ): TcpAttemptResult {
        val attempt = connectAndSend(ip, port, frame, bindWifi, ioDispatcher)
        if (attempt.delivered && attempt.socket != null) {
            if (!coroutineContext.isActive) {
                runCatching { attempt.socket.close() }
                coroutineContext.ensureActive()
            }
            conn.closeSocket()
            conn.socket = attempt.socket
            conn.ip = ip
            conn.port = port
            conn.networkHandle = wifiHandle
            conn.boundToWifi = attempt.boundToWifi
            conn.lastUsedMs = System.currentTimeMillis()
        }
        return attempt
    }

    private suspend fun sendOnExistingSocket(
        socket: Socket,
        frame: ByteArray,
        ioDispatcher: CoroutineDispatcher,
    ): TcpAttemptResult = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            runCatching { socket.close() }
        }
        if (!cont.isActive) {
            runCatching { socket.close() }
            return@suspendCancellableCoroutine
        }
        ioDispatcher.dispatch(EmptyCoroutineContext) {
            val result = try {
                socket.soTimeout = connectTimeoutMs
                val out = socket.getOutputStream()
                out.write(frame)
                out.flush()
                val rx = ByteArray(256)
                val read = socket.getInputStream().read(rx)
                if (read >= 16) {
                    TcpAttemptResult(delivered = true)
                } else {
                    TcpAttemptResult(delivered = false, error = IOException("TCP EOF ($read)"))
                }
            } catch (t: Throwable) {
                runCatching { socket.close() }
                TcpAttemptResult(delivered = false, error = t)
            }
            if (cont.isActive) {
                cont.resume(result)
            } else {
                runCatching { socket.close() }
            }
        }
    }

    private suspend fun connectAndSend(
        ip: String,
        port: Int,
        frame: ByteArray,
        bindWifi: Boolean,
        ioDispatcher: CoroutineDispatcher,
    ): TcpAttemptResult = suspendCancellableCoroutine { cont ->
        val socket = Socket()
        cont.invokeOnCancellation {
            runCatching { socket.close() }
        }
        if (!cont.isActive) {
            runCatching { socket.close() }
            return@suspendCancellableCoroutine
        }
        ioDispatcher.dispatch(EmptyCoroutineContext) {
            var bindThrew = false
            val result = try {
                if (!cont.isActive) {
                    runCatching { socket.close() }
                    return@dispatch
                }
                var bound = false
                if (bindWifi) {
                    try {
                        bound = networkProvider.bindToWifi(socket)
                    } catch (t: Throwable) {
                        bindThrew = true
                        throw t
                    }
                }
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.connect(InetSocketAddress(ip, port), connectTimeoutMs)
                if (!cont.isActive) {
                    runCatching { socket.close() }
                    return@dispatch
                }
                socket.soTimeout = connectTimeoutMs
                val out = socket.getOutputStream()
                out.write(frame)
                out.flush()
                val rx = ByteArray(256)
                val read = socket.getInputStream().read(rx)
                if (read >= 16) {
                    TcpAttemptResult(delivered = true, socket = socket, boundToWifi = bound)
                } else {
                    runCatching { socket.close() }
                    TcpAttemptResult(delivered = false, error = IOException("Short/EOF Tuya reply ($read)"))
                }
            } catch (t: Throwable) {
                runCatching { socket.close() }
                TcpAttemptResult(delivered = false, error = t, bindThrew = bindThrew)
            }
            if (cont.isActive) {
                cont.resume(result) { _, value, _ ->
                    runCatching { value.socket?.close() }
                }
            } else {
                runCatching { result.socket?.close() }
                runCatching { socket.close() }
            }
        }
    }

    private fun shouldRunUnboundFallback(wifiHandle: Long?, bindThrew: Boolean): Boolean =
        bindThrew || (wifiHandle != null && networkProvider.isVpnActive())

    private fun toCommandResult(
        device: LightDevice,
        startMs: Long,
        attempt: TcpAttemptResult,
    ): CommandResult {
        val elapsed = System.currentTimeMillis() - startMs
        return if (attempt.delivered) {
            CommandResult(device.id, delivered = true, latencyMs = elapsed)
        } else {
            CommandResult(
                deviceId = device.id,
                delivered = false,
                latencyMs = elapsed,
                error = attempt.error?.message ?: "TCP 6668 unreachable (${device.ipAddress})",
            )
        }
    }

    private fun validateDevice(device: LightDevice): String? {
        if (!isAllowedIp(device.ipAddress)) {
            return "Invalid local LAN IP (${device.ipAddress})"
        }
        if (device.tuyaLocalKey.isBlank() || device.tuyaDeviceId.isBlank()) {
            return "Add Tuya localKey and deviceId in Devices -> Local keys & IP"
        }
        return null
    }

    private fun isAllowedIp(ip: String): Boolean =
        ProtocolCodec.isValidLocalLanIp(ip) || (allowLoopback && isLoopbackIpv4(ip))

    private fun isLoopbackIpv4(ip: String): Boolean {
        val trimmed = ip.trim()
        if (!trimmed.startsWith("127.")) return false
        var octet = 0
        var digits = 0
        var dots = 0
        for (i in 0 until trimmed.length) {
            val ch = trimmed[i]
            when {
                ch == '.' -> {
                    if (digits == 0 || octet > 255) return false
                    dots++
                    if (dots > 3) return false
                    octet = 0
                    digits = 0
                }
                ch in '0'..'9' -> {
                    octet = octet * 10 + (ch - '0')
                    if (octet > 255) return false
                    digits++
                }
                else -> return false
            }
        }
        return dots == 3 && digits > 0 && octet <= 255
    }

    companion object {
        private const val IDLE_TTL_MS = 30_000L
        private const val MAX_CONCURRENT_SCRUB_DEVICES = 8
    }
}
