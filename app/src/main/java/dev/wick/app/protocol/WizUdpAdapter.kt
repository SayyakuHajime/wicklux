package dev.wick.app.protocol

import dev.wick.app.domain.CommandResult
import dev.wick.app.domain.LampForm
import dev.wick.app.domain.LightAdapter
import dev.wick.app.domain.LightCommand
import dev.wick.app.domain.LightDevice
import dev.wick.app.domain.ProtocolKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

/**
 * Direct local-LAN adapter for Philips Smart Wi-Fi (WiZ) bulbs over UDP port 38899.
 * Combines:
 * - Truly cancellable UDP socket I/O with immediate `invokeOnCancellation { socket.close() }`.
 * - Single-encode, single-lock batched `sendFastBatch()` for 60–120 Hz scrubbing.
 * - Live EWMA RTT-adaptive burst retransmit windows & VPN-gated unbound fallbacks.
 * - Single-socket multiplexed `queryStates()` and single-socket parallel Pass-3 enrichment.
 * - Targeted MAC early-exit and RTT-adaptive idle-quiescence `discover()`.
 */
class WizUdpAdapter internal constructor(
    private val commandTimeoutMs: Int = 450,
    private val networkProvider: LanNetworkProvider = NoOpLanNetworkProvider,
    private val portResolver: (String) -> Int = { ProtocolCodec.WIZ_UDP_PORT },
    private val ipValidator: (String) -> Boolean = ProtocolCodec::isValidLocalLanIp,
    private val socketFactory: () -> DatagramSocket = { DatagramSocket() },
) : LightAdapter {
    constructor(
        commandTimeoutMs: Int = 450,
        networkProvider: LanNetworkProvider = NoOpLanNetworkProvider,
    ) : this(
        commandTimeoutMs = commandTimeoutMs,
        networkProvider = networkProvider,
        portResolver = { ProtocolCodec.WIZ_UDP_PORT },
        ipValidator = ProtocolCodec::isValidLocalLanIp,
        socketFactory = { DatagramSocket() },
    )

    internal constructor(
        commandTimeoutMs: Int,
        networkProvider: LanNetworkProvider,
        portResolver: (String) -> Int,
        allowLoopback: Boolean,
    ) : this(
        commandTimeoutMs = commandTimeoutMs,
        networkProvider = networkProvider,
        portResolver = portResolver,
        ipValidator = if (allowLoopback) {
            { ip -> ProtocolCodec.isValidLocalLanIp(ip) || isLoopbackIpv4(ip) }
        } else {
            ProtocolCodec::isValidLocalLanIp
        },
        socketFactory = { DatagramSocket() },
    )

    internal constructor(
        commandTimeoutMs: Int = 450,
        networkProvider: LanNetworkProvider = NoOpLanNetworkProvider,
        udpPort: Int,
        ipValidator: (String) -> Boolean = ProtocolCodec::isValidLocalLanIp,
        socketFactory: () -> DatagramSocket = { DatagramSocket() },
    ) : this(
        commandTimeoutMs = commandTimeoutMs,
        networkProvider = networkProvider,
        portResolver = { udpPort },
        ipValidator = ipValidator,
        socketFactory = socketFactory,
    )

    override val protocol: ProtocolKind = ProtocolKind.WIZ_UDP

    internal data class DiscoveredWiz(
        val device: LightDevice,
        val pilot: LightCommand,
    )

    private val fastSocketLock = Any()
    @Volatile
    private var fastSocket: DatagramSocket? = null
    @Volatile
    private var fastSocketNetworkHandle: Long? = null

    private val validatedAddressCache = ConcurrentHashMap<String, InetAddress>()
    private val rttLock = Any()
    @Volatile
    private var ewmaRttMs: Double = -1.0

    private data class UdpAttemptResult(
        val delivered: Boolean,
        val error: Throwable? = null,
        val bindThrew: Boolean = false,
    )

    private fun obtainFastSocket(): DatagramSocket {
        val desiredHandle = networkProvider.wifiNetworkHandle()
        val current = fastSocket
        if (current != null && !current.isClosed && fastSocketNetworkHandle == desiredHandle) {
            return current
        }
        runCatching { current?.close() }
        val fresh = socketFactory()
        fastSocketNetworkHandle = networkProvider.bindToWifi(fresh)
        fastSocket = fresh
        return fresh
    }

    /** Closes the cached fast-path UDP socket cleanly. */
    fun close() {
        synchronized(fastSocketLock) {
            runCatching { fastSocket?.close() }
            fastSocket = null
            fastSocketNetworkHandle = null
        }
    }

    internal fun currentEwmaRttMs(): Double = ewmaRttMs.let { if (it < 0.0) 0.0 else it }

    internal fun computeBurstWindows(): List<Int> {
        val adaptiveFirst = maxOf(100L, (currentEwmaRttMs() * 1.5).toLong().coerceAtMost(300L)).toInt()
        val w1 = commandTimeoutMs.coerceAtMost(adaptiveFirst)
        val w2 = commandTimeoutMs.coerceAtMost(maxOf(180, adaptiveFirst))
        val w3 = commandTimeoutMs.coerceAtMost(320)
        val baseW4 = (commandTimeoutMs * 6 / 5).coerceAtMost(500)
        val extraUsed = (w1 - commandTimeoutMs.coerceAtMost(100)).coerceAtLeast(0) +
            (w2 - commandTimeoutMs.coerceAtMost(180)).coerceAtLeast(0)
        val w4 = (baseW4 - extraUsed).coerceAtLeast(commandTimeoutMs.coerceAtMost(150))
        return listOf(w1, w2, w3, w4)
    }

    private fun recordRttMs(sampleMs: Long) {
        val clamped = sampleMs.coerceIn(1L, 1000L).toDouble()
        synchronized(rttLock) {
            val prev = ewmaRttMs
            ewmaRttMs = if (prev < 0.0) clamped else (prev * 0.7 + clamped * 0.3)
        }
    }

    private fun shouldRunUnboundFallback(wifiHandle: Long?, bindThrew: Boolean): Boolean =
        bindThrew || (wifiHandle != null && networkProvider.isVpnActive())

    /**
     * Runs a blocking UDP socket operation on [Dispatchers.IO] with an immediate
     * [CancellableContinuation.invokeOnCancellation] socket-close hook so timeouts and
     * coroutine cancellations abort blocked `receive()` calls in <10 ms with zero FD leaks.
     */
    private suspend fun <T> withCancellableDatagramSocket(
        fallbackOnError: (Throwable) -> T,
        block: (socket: DatagramSocket, isStillActive: () -> Boolean) -> T,
    ): T = suspendCancellableCoroutine { cont ->
        val socket = try {
            socketFactory()
        } catch (t: Throwable) {
            if (cont.isActive) cont.resume(fallbackOnError(t))
            return@suspendCancellableCoroutine
        }
        cont.invokeOnCancellation {
            runCatching { socket.close() }
        }
        if (!cont.isActive) {
            runCatching { socket.close() }
            return@suspendCancellableCoroutine
        }
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            val result = try {
                socket.use { s ->
                    block(s) { cont.isActive }
                }
            } catch (t: Throwable) {
                runCatching { socket.close() }
                fallbackOnError(t)
            }
            if (cont.isActive) {
                cont.resume(result)
            }
        }
    }

    private fun resolveAllowedIpv4(ip: String): InetAddress? {
        validatedAddressCache[ip]?.let { return it }
        if (!ipValidator(ip)) return null
        val addr = parseIpv4ZeroAlloc(ip) ?: return null
        if (validatedAddressCache.size < ADDRESS_CACHE_LIMIT) {
            validatedAddressCache.putIfAbsent(ip, addr)
        }
        return addr
    }

    /** Ultra-fast fire-and-forget UDP send for continuous slider/dial scrubbing (zero socket allocation, zero wait). */
    suspend fun sendFast(device: LightDevice, command: LightCommand): Boolean = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        val addr = resolveAllowedIpv4(device.ipAddress) ?: return@withContext false
        val payload = ProtocolCodec.buildWizSetPilotJson(command).toByteArray(Charsets.UTF_8)
        val packet = DatagramPacket(payload, payload.size, addr, portResolver(device.ipAddress))
        val wifiHandle = networkProvider.wifiNetworkHandle()
        var bindThrew = false
        val primaryOk = try {
            synchronized(fastSocketLock) {
                val sock = try {
                    obtainFastSocket()
                } catch (t: Throwable) {
                    bindThrew = true
                    throw t
                }
                sock.send(packet)
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
        if (primaryOk) return@withContext true

        coroutineContext.ensureActive()
        if (!shouldRunUnboundFallback(wifiHandle, bindThrew)) return@withContext false

        // Fallback to default route (e.g. home WireGuard/Tailscale VPN when Wi-Fi bind isn't routable)
        try {
            socketFactory().use { it.send(packet) }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * High-throughput batched fire-and-forget UDP send for continuous scrubbing across many WiZ bulbs.
     * Encodes JSON once, uses cached InetAddress lookup, acquires fastSocketLock once, and sends in one coroutine.
     */
    suspend fun sendFastBatch(devices: List<LightDevice>, command: LightCommand): Int = withContext(Dispatchers.IO) {
        if (devices.isEmpty()) return@withContext 0
        coroutineContext.ensureActive()

        val payload = ProtocolCodec.buildWizSetPilotJson(command).toByteArray(Charsets.UTF_8)
        val targets = ArrayList<Pair<InetAddress, Int>>(devices.size)
        for (i in devices.indices) {
            val ip = devices[i].ipAddress
            val addr = resolveAllowedIpv4(ip) ?: continue
            targets.add(addr to portResolver(ip))
        }
        if (targets.isEmpty()) return@withContext 0

        val wifiHandle = networkProvider.wifiNetworkHandle()
        val packet = DatagramPacket(payload, payload.size)
        var sent = 0
        var bindThrew = false
        var failedTargets: ArrayList<Pair<InetAddress, Int>>? = null

        synchronized(fastSocketLock) {
            val socket = try {
                obtainFastSocket()
            } catch (_: Throwable) {
                bindThrew = true
                null
            }
            if (socket != null) {
                for (i in targets.indices) {
                    if (!coroutineContext.isActive) break
                    val (addr, port) = targets[i]
                    packet.address = addr
                    packet.port = port
                    try {
                        socket.send(packet)
                        sent++
                    } catch (_: Throwable) {
                        val list = failedTargets ?: ArrayList<Pair<InetAddress, Int>>().also { failedTargets = it }
                        list.add(addr to port)
                    }
                }
            } else {
                failedTargets = targets
            }
        }

        coroutineContext.ensureActive()
        val retries = failedTargets
        if (retries != null && retries.isNotEmpty() && shouldRunUnboundFallback(wifiHandle, bindThrew)) {
            try {
                socketFactory().use { fallbackSocket ->
                    for (i in retries.indices) {
                        if (!coroutineContext.isActive) break
                        val (addr, port) = retries[i]
                        packet.address = addr
                        packet.port = port
                        runCatching {
                            fallbackSocket.send(packet)
                            sent++
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Best-effort scrub fallback
            }
        }
        sent
    }

    override suspend fun discover(timeoutMs: Int): List<LightDevice> =
        discover(
            timeoutMs = timeoutMs,
            targetMacs = emptySet(),
            enrichMetadata = true,
            allowSubnetSweep = true,
            quiescenceMs = 140L,
        )

    suspend fun discover(
        timeoutMs: Int = 1200,
        targetMacs: Set<String> = emptySet(),
        enrichMetadata: Boolean = true,
        allowSubnetSweep: Boolean = true,
        quiescenceMs: Long = 140L,
    ): List<LightDevice> = discoverWithPilots(
        timeoutMs = timeoutMs,
        targetMacs = targetMacs,
        enrichMetadata = enrichMetadata,
        allowSubnetSweep = allowSubnetSweep,
        quiescenceMs = quiescenceMs,
    ).map { it.device }

    internal suspend fun discoverWithPilots(
        timeoutMs: Int = 1200,
        targetMacs: Set<String> = emptySet(),
        enrichMetadata: Boolean = true,
        allowSubnetSweep: Boolean = true,
        quiescenceMs: Long = 140L,
    ): List<DiscoveredWiz> {
        coroutineContext.ensureActive()
        val safeTimeoutMs = timeoutMs.coerceAtLeast(1)
        val safeQuiescenceMs = quiescenceMs.coerceAtLeast(20L)
        val normalizedTargets = targetMacs
            .mapNotNull { it.trim().lowercase().ifBlank { null } }
            .toSet()
        val foundTargetMacs = HashSet<String>(normalizedTargets.size * 2)
        val found = linkedMapOf<String, DiscoveredWiz>()
        val probe = ProtocolCodec.buildWizGetPilotJson().toByteArray(Charsets.UTF_8)

        var maxObservedRttMs = 0L

        fun allTargetsFound(): Boolean =
            normalizedTargets.isNotEmpty() && foundTargetMacs.size >= normalizedTargets.size

        fun recordPacket(rx: DatagramPacket, rttOriginMs: Long): Boolean {
            val body = String(rx.data, 0, rx.length, Charsets.UTF_8)
            val ip = rx.address?.hostAddress ?: return false
            if (!ipValidator(ip)) return false
            val parsed = ProtocolCodec.parseWizPilotResponse(body) ?: return false
            val mac = runCatching {
                JSONObject(body).optJSONObject("result")?.optString("mac").orEmpty()
            }.getOrDefault("")
            if (mac.isNotBlank()) {
                val normMac = mac.lowercase()
                if (normMac in normalizedTargets) {
                    foundTargetMacs.add(normMac)
                }
            }
            val isNew = ip !in found
            if (isNew) {
                val rtt = (System.currentTimeMillis() - rttOriginMs).coerceAtLeast(1L)
                if (rtt > maxObservedRttMs) maxObservedRttMs = rtt
                val device = LightDevice(
                    id = "wiz-${mac.ifBlank { ip }}",
                    name = if (found.isEmpty()) "Ceiling" else "WiZ Light ${found.size + 1}",
                    room = "Bedroom",
                    brand = "WiZ",
                    protocol = ProtocolKind.WIZ_UDP,
                    form = LampForm.CEILING_DOWNLIGHT,
                    ipAddress = ip,
                    macAddress = mac,
                    isOn = parsed.power,
                    brightness = parsed.brightness ?: 64,
                    kelvin = parsed.kelvin ?: 3000,
                    rgb = parsed.rgb,
                    isReachable = true,
                    rssiDbm = parsed.rssiDbm,
                )
                found[ip] = DiscoveredWiz(device = device, pilot = parsed)
            }
            return isNew
        }

        // Pass 1: Fast Wi-Fi subnet + global UDP broadcast with clamped timeout,
        // targeted MAC early exit, adaptive idle-quiescence exit, and immediate cancellation.
        withCancellableDatagramSocket(fallbackOnError = {}) { socket, isStillActive ->
            networkProvider.bindToWifi(socket)
            socket.broadcast = true
            runCatching { socket.receiveBufferSize = maxOf(socket.receiveBufferSize, 65_536) }
            val bcastAddresses = networkProvider.broadcastAddresses()
            fun sendBroadcast() {
                bcastAddresses.forEach { bcast ->
                    if (!isStillActive()) return@forEach
                    val bcastIp = bcast.hostAddress ?: ""
                    runCatching {
                        socket.send(DatagramPacket(probe, probe.size, bcast, portResolver(bcastIp)))
                    }
                }
            }

            val passStartMs = System.currentTimeMillis()
            val hardDeadline = passStartMs + safeTimeoutMs
            val earlyFollowUpAtMs = passStartMs + minOf(40L, safeQuiescenceMs / 3L)
            val emptyFollowUpAtMs = passStartMs + (safeTimeoutMs / 2L).coerceAtLeast(150L)
            val targetFollowUpAtMs = passStartMs + minOf(safeTimeoutMs / 3L, 220L)

            sendBroadcast()
            var followUpSent = false
            var followUpSentAtMs = 0L
            var lastNewReplyAtMs = 0L
            val buf = ByteArray(1024)

            while (isStillActive()) {
                val now = System.currentTimeMillis()
                if (now >= hardDeadline || allTargetsFound()) break

                if (!followUpSent) {
                    val shouldSendFollowUp = when {
                        normalizedTargets.isNotEmpty() -> now >= targetFollowUpAtMs
                        found.isNotEmpty() -> now >= earlyFollowUpAtMs
                        else -> now >= emptyFollowUpAtMs
                    }
                    if (shouldSendFollowUp && now + 15L < hardDeadline) {
                        sendBroadcast()
                        followUpSent = true
                        followUpSentAtMs = System.currentTimeMillis()
                    }
                }

                val effectiveDeadline = if (normalizedTargets.isEmpty() && found.isNotEmpty() && lastNewReplyAtMs > 0L) {
                    val effectiveQuiescence = maxOf(safeQuiescenceMs, (maxObservedRttMs * 3L) / 2L)
                    var quietDeadline = lastNewReplyAtMs + effectiveQuiescence
                    if (followUpSent) {
                        val followUpWait = maxOf(40L, (maxObservedRttMs * 3L) / 2L)
                        quietDeadline = maxOf(quietDeadline, followUpSentAtMs + followUpWait)
                    }
                    minOf(hardDeadline, quietDeadline)
                } else {
                    hardDeadline
                }

                var remaining = effectiveDeadline - System.currentTimeMillis()
                if (remaining <= 0L) break

                if (!followUpSent) {
                    val nextFollowUpAt = when {
                        normalizedTargets.isNotEmpty() -> targetFollowUpAtMs
                        found.isNotEmpty() -> earlyFollowUpAtMs
                        else -> emptyFollowUpAtMs
                    }
                    val untilFollowUp = nextFollowUpAt - System.currentTimeMillis()
                    if (untilFollowUp in 1L until remaining) {
                        remaining = untilFollowUp
                    }
                }

                socket.soTimeout = minOf(120L, remaining).toInt().coerceAtLeast(1)
                try {
                    val rx = DatagramPacket(buf, buf.size)
                    socket.receive(rx)
                    val rxNow = System.currentTimeMillis()
                    val rttOrigin = if (followUpSent && (rxNow - followUpSentAtMs) >= (maxObservedRttMs / 2L).coerceAtLeast(1L)) {
                        followUpSentAtMs
                    } else {
                        passStartMs
                    }
                    if (recordPacket(rx, rttOrigin)) {
                        lastNewReplyAtMs = rxNow
                    }
                    if (allTargetsFound()) break
                } catch (_: SocketTimeoutException) {
                    // Loop re-evaluates deadline, follow-up, and quiescence
                }
            }
        }

        coroutineContext.ensureActive()

        // Pass 2: /24 unicast subnet sweep fallback (for dorm/mesh routers that block broadcast)
        val prefix = networkProvider.localSubnetPrefix()
        val needPass2 = allowSubnetSweep && prefix != null && (
            (normalizedTargets.isEmpty() && found.isEmpty()) ||
                (normalizedTargets.isNotEmpty() && !allTargetsFound())
            )
        if (needPass2) {
            withCancellableDatagramSocket(fallbackOnError = {}) { socket, isStillActive ->
                networkProvider.bindToWifi(socket)
                runCatching { socket.receiveBufferSize = maxOf(socket.receiveBufferSize, 65_536) }
                val sweepStartMs = System.currentTimeMillis()
                for (host in 1..254) {
                    if (!isStillActive()) break
                    val hostIp = "$prefix.$host"
                    val target = parseIpv4ZeroAlloc(hostIp) ?: continue
                    runCatching {
                        socket.send(DatagramPacket(probe, probe.size, target, portResolver(hostIp)))
                    }
                }
                val hardSweepDeadline = System.currentTimeMillis() + 650L
                var lastNewSweepReplyMs = 0L
                val buf = ByteArray(1024)
                while (isStillActive()) {
                    if (allTargetsFound()) break
                    val effectiveDeadline = if (normalizedTargets.isEmpty() && lastNewSweepReplyMs > 0L) {
                        val effectiveQuiescence = maxOf(safeQuiescenceMs, (maxObservedRttMs * 3L) / 2L)
                        minOf(hardSweepDeadline, lastNewSweepReplyMs + effectiveQuiescence)
                    } else {
                        hardSweepDeadline
                    }
                    val remaining = effectiveDeadline - System.currentTimeMillis()
                    if (remaining <= 0L) break
                    socket.soTimeout = minOf(100L, remaining).toInt().coerceAtLeast(1)
                    try {
                        val rx = DatagramPacket(buf, buf.size)
                        socket.receive(rx)
                        if (recordPacket(rx, sweepStartMs)) {
                            lastNewSweepReplyMs = System.currentTimeMillis()
                        }
                        if (allTargetsFound()) break
                    } catch (_: SocketTimeoutException) {
                        // Loop re-evaluates clamped deadline
                    }
                }
            }
        }

        coroutineContext.ensureActive()

        // Pass 3: Single-socket concurrent hardware metadata enrichment (only when requested)
        val baseList = found.values.toList()
        if (baseList.isEmpty() || !enrichMetadata) return baseList
        return enrichHardwareMetadataBatch(baseList, maxObservedRttMs)
    }

    /**
     * Multiplexes `getPilot` state queries for N WiZ bulbs over a single shared DatagramSocket
     * (1 socket + 1 Wi-Fi bind IPC regardless of bulb count), demultiplexing replies by source IPv4
     * and invoking [onReply] immediately as each bulb responds, with full coroutine cancellation support.
     */
    suspend fun queryStates(
        devices: List<LightDevice>,
        timeoutMs: Int = commandTimeoutMs,
        onReply: (suspend (deviceId: String, state: LightCommand) -> Unit)? = null,
    ): Map<String, LightCommand?> {
        coroutineContext.ensureActive()
        val results = LinkedHashMap<String, LightCommand?>(devices.size)
        val ipToDevices = LinkedHashMap<String, MutableList<LightDevice>>(devices.size)
        val ipToAddr = HashMap<String, InetAddress>(devices.size)

        for (device in devices) {
            results[device.id] = null
            val addr = resolveAllowedIpv4(device.ipAddress) ?: continue
            ipToAddr.putIfAbsent(device.ipAddress, addr)
            ipToDevices.getOrPut(device.ipAddress) { mutableListOf() }.add(device)
        }
        if (ipToDevices.isEmpty()) return results

        val probe = ProtocolCodec.buildWizGetPilotJson().toByteArray(Charsets.UTF_8)
        val pendingIps = ipToDevices.keys.toMutableSet()
        val safeTimeoutMs = timeoutMs.coerceAtLeast(1)
        val wifiHandle = networkProvider.wifiNetworkHandle()

        suspend fun runPass(bindWifi: Boolean): Boolean {
            if (pendingIps.isEmpty()) return false
            var bindThrew = false
            // Collect per-reply callbacks to invoke on the caller coroutine context cleanly
            val repliedBatch = ArrayList<Pair<String, LightCommand>>()
            withCancellableDatagramSocket(fallbackOnError = {}) { socket, isStillActive ->
                if (!isStillActive()) return@withCancellableDatagramSocket
                if (bindWifi) {
                    try {
                        networkProvider.bindToWifi(socket)
                    } catch (t: Throwable) {
                        bindThrew = true
                        throw t
                    }
                }
                runCatching { socket.receiveBufferSize = maxOf(socket.receiveBufferSize, 65_536) }
                val sendStartMs = System.currentTimeMillis()
                for (ip in pendingIps) {
                    if (!isStillActive()) return@withCancellableDatagramSocket
                    val addr = ipToAddr[ip] ?: continue
                    runCatching {
                        socket.send(DatagramPacket(probe, probe.size, addr, portResolver(ip)))
                    }
                }
                val deadline = System.currentTimeMillis() + safeTimeoutMs
                val buf = ByteArray(1024)
                while (pendingIps.isNotEmpty() && isStillActive()) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) break
                    socket.soTimeout = minOf(100L, remaining).toInt().coerceAtLeast(1)
                    try {
                        val rx = DatagramPacket(buf, buf.size)
                        socket.receive(rx)
                        val ip = rx.address?.hostAddress ?: continue
                        if (ip !in pendingIps) continue
                        val parsed = ProtocolCodec.parseWizPilotResponse(
                            String(rx.data, 0, rx.length, Charsets.UTF_8),
                        ) ?: continue
                        recordRttMs(System.currentTimeMillis() - sendStartMs)
                        pendingIps.remove(ip)
                        val matched = ipToDevices[ip] ?: continue
                        for (d in matched) {
                            results[d.id] = parsed
                            if (onReply != null) {
                                repliedBatch.add(d.id to parsed)
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        // Loop re-evaluates clamped deadline
                    }
                }
            }
            if (onReply != null && repliedBatch.isNotEmpty()) {
                for ((id, state) in repliedBatch) {
                    onReply.invoke(id, state)
                }
            }
            return bindThrew
        }

        // If caller wants streaming onReply while still receiving stragglers, dispatch via
        // suspending channel/direct callback inside withContext(Dispatchers.IO) + cancellation hook
        if (onReply != null) {
            suspend fun runStreamingPass(bindWifi: Boolean): Boolean {
                if (pendingIps.isEmpty()) return false
                var bindThrew = false
                withContext(Dispatchers.IO) {
                    val socket = try {
                        socketFactory()
                    } catch (_: Throwable) {
                        return@withContext
                    }
                    val handle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion {
                        if (it != null) runCatching { socket.close() }
                    }
                    try {
                        socket.use { s ->
                            if (bindWifi) {
                                try {
                                    networkProvider.bindToWifi(s)
                                } catch (t: Throwable) {
                                    bindThrew = true
                                    throw t
                                }
                            }
                            runCatching { s.receiveBufferSize = maxOf(s.receiveBufferSize, 65_536) }
                            val sendStartMs = System.currentTimeMillis()
                            for (ip in pendingIps) {
                                if (!isActive) return@use
                                val addr = ipToAddr[ip] ?: continue
                                runCatching {
                                    s.send(DatagramPacket(probe, probe.size, addr, portResolver(ip)))
                                }
                            }
                            val deadline = System.currentTimeMillis() + safeTimeoutMs
                            val buf = ByteArray(1024)
                            while (pendingIps.isNotEmpty() && isActive) {
                                val remaining = deadline - System.currentTimeMillis()
                                if (remaining <= 0L) break
                                s.soTimeout = minOf(100L, remaining).toInt().coerceAtLeast(1)
                                try {
                                    val rx = DatagramPacket(buf, buf.size)
                                    s.receive(rx)
                                    val ip = rx.address?.hostAddress ?: continue
                                    if (ip !in pendingIps) continue
                                    val parsed = ProtocolCodec.parseWizPilotResponse(
                                        String(rx.data, 0, rx.length, Charsets.UTF_8),
                                    ) ?: continue
                                    recordRttMs(System.currentTimeMillis() - sendStartMs)
                                    pendingIps.remove(ip)
                                    val matched = ipToDevices[ip] ?: continue
                                    for (d in matched) {
                                        results[d.id] = parsed
                                        onReply.invoke(d.id, parsed)
                                    }
                                } catch (_: SocketTimeoutException) {
                                    // Loop re-evaluates clamped deadline
                                }
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Best-effort poll
                    } finally {
                        handle?.dispose()
                    }
                }
                return bindThrew
            }

            val bindThrew = runStreamingPass(bindWifi = true)
            coroutineContext.ensureActive()
            val anyReplied = pendingIps.size < ipToDevices.size
            if (pendingIps.isNotEmpty() && !anyReplied && shouldRunUnboundFallback(wifiHandle, bindThrew)) {
                runStreamingPass(bindWifi = false)
            }
            return results
        }

        val bindThrew = runPass(bindWifi = true)
        coroutineContext.ensureActive()
        val anyReplied = pendingIps.size < ipToDevices.size
        if (pendingIps.isNotEmpty() && !anyReplied && shouldRunUnboundFallback(wifiHandle, bindThrew)) {
            runPass(bindWifi = false)
        }
        return results
    }

    override suspend fun pulse(device: LightDevice): Boolean {
        coroutineContext.ensureActive()
        val addr = resolveAllowedIpv4(device.ipAddress) ?: return false
        val payload = ProtocolCodec.buildWizPulseJson().toByteArray(Charsets.UTF_8)
        val wifiHandle = networkProvider.wifiNetworkHandle()
        val primary = sendAndReceiveReply(addr, device.ipAddress, payload, bindWifi = true)
        if (primary.delivered) return true
        coroutineContext.ensureActive()
        return if (shouldRunUnboundFallback(wifiHandle, primary.bindThrew)) {
            sendAndReceiveReply(addr, device.ipAddress, payload, bindWifi = false).delivered
        } else {
            false
        }
    }

    /**
     * Queries `getSystemConfig` and `getModelConfig` concurrently for all discovered bulbs over
     * a single shared cancellable DatagramSocket, cutting Pass 3 from 2N sequential sockets down
     * to 1 socket and ~1 RTT while preserving all live `getPilot` fields.
     */
    private suspend fun enrichHardwareMetadataBatch(
        entries: List<DiscoveredWiz>,
        observedRttMs: Long,
    ): List<DiscoveredWiz> {
        val sysProbe = ProtocolCodec.buildWizGetSystemConfigJson().toByteArray(Charsets.UTF_8)
        val modelProbe = ProtocolCodec.buildWizGetModelConfigJson().toByteArray(Charsets.UTF_8)

        val targetAddrs = LinkedHashMap<String, InetAddress>(entries.size)
        for (entry in entries) {
            val ip = entry.device.ipAddress
            val addr = parseIpv4ZeroAlloc(ip) ?: continue
            targetAddrs[ip] = addr
        }
        if (targetAddrs.isEmpty()) return entries

        val sysByIp = HashMap<String, ProtocolCodec.WizSystemConfig>(targetAddrs.size)
        val kelvinByIp = HashMap<String, Pair<Int, Int>>(targetAddrs.size)
        val sysAnswered = HashSet<String>(targetAddrs.size * 2)
        val modelAnswered = HashSet<String>(targetAddrs.size * 2)

        val hardTimeoutMs = maxOf(260L, (observedRttMs * 2L + 80L).coerceAtMost(500L))
        val gen1SilenceAfterAllSysMs = maxOf(120L, observedRttMs * 2L)

        withCancellableDatagramSocket(fallbackOnError = {}) { socket, isStillActive ->
            networkProvider.bindToWifi(socket)
            runCatching { socket.receiveBufferSize = maxOf(socket.receiveBufferSize, 65_536) }
            for ((ip, addr) in targetAddrs) {
                if (!isStillActive()) break
                val port = portResolver(ip)
                runCatching { socket.send(DatagramPacket(sysProbe, sysProbe.size, addr, port)) }
                runCatching { socket.send(DatagramPacket(modelProbe, modelProbe.size, addr, port)) }
            }

            val hardDeadline = System.currentTimeMillis() + hardTimeoutMs
            var lastReplyAtMs = 0L
            val buf = ByteArray(1536)
            while (isStillActive() && (sysAnswered.size < targetAddrs.size || modelAnswered.size < targetAddrs.size)) {
                val effectiveDeadline = if (sysAnswered.size >= targetAddrs.size && lastReplyAtMs > 0L) {
                    minOf(hardDeadline, lastReplyAtMs + gen1SilenceAfterAllSysMs)
                } else {
                    hardDeadline
                }
                val remaining = effectiveDeadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                socket.soTimeout = minOf(80L, remaining).toInt().coerceAtLeast(1)
                try {
                    val rx = DatagramPacket(buf, buf.size)
                    socket.receive(rx)
                    val ip = rx.address?.hostAddress ?: continue
                    if (ip !in targetAddrs) continue
                    val body = String(rx.data, 0, rx.length, Charsets.UTF_8)
                    val root = runCatching { JSONObject(body) }.getOrNull() ?: continue
                    val method = root.optString("method", "")
                    var matchedAny = false

                    if (method == "getSystemConfig" || (method.isBlank() && ip !in sysAnswered)) {
                        val parsedSys = ProtocolCodec.parseWizSystemConfig(body)
                        if (method == "getSystemConfig") {
                            sysAnswered.add(ip)
                            if (parsedSys != null) sysByIp[ip] = parsedSys
                            matchedAny = true
                        } else if (parsedSys != null && (parsedSys.moduleName.isNotBlank() || parsedSys.firmwareVersion.isNotBlank() || parsedSys.mac.isNotBlank())) {
                            sysAnswered.add(ip)
                            sysByIp[ip] = parsedSys
                            matchedAny = true
                        }
                    }
                    if (method == "getModelConfig" || (method.isBlank() && ip !in modelAnswered)) {
                        val parsedRange = ProtocolCodec.parseWizModelKelvinRange(body)
                        if (method == "getModelConfig") {
                            modelAnswered.add(ip)
                            if (parsedRange != null) kelvinByIp[ip] = parsedRange
                            matchedAny = true
                        } else if (parsedRange != null) {
                            modelAnswered.add(ip)
                            kelvinByIp[ip] = parsedRange
                            matchedAny = true
                        }
                    }
                    if (matchedAny) {
                        lastReplyAtMs = System.currentTimeMillis()
                    }
                } catch (_: SocketTimeoutException) {
                    // Loop re-evaluates clamped deadline
                }
            }
        }

        return entries.map { entry ->
            val device = entry.device
            val sys = sysByIp[device.ipAddress]
            val kelvinRange = kelvinByIp[device.ipAddress]
            val enriched = device.copy(
                macAddress = device.macAddress.ifBlank { sys?.mac.orEmpty() },
                capability = sys?.capability ?: device.capability,
                form = sys?.form ?: device.form,
                firmwareVersion = sys?.firmwareVersion?.ifBlank { device.firmwareVersion } ?: device.firmwareVersion,
                minKelvin = kelvinRange?.first ?: device.minKelvin,
                maxKelvin = kelvinRange?.second ?: device.maxKelvin,
                capabilityDetected = sys?.capability != null,
                kelvinRangeDetected = kelvinRange != null,
            )
            entry.copy(device = enriched)
        }
    }

    override suspend fun sendCommand(device: LightDevice, command: LightCommand): CommandResult {
        coroutineContext.ensureActive()
        val addr = resolveAllowedIpv4(device.ipAddress)
            ?: return CommandResult(device.id, delivered = false, error = "Invalid local LAN IP")
        val start = System.currentTimeMillis()
        val payload = ProtocolCodec.buildWizSetPilotJson(command).toByteArray(Charsets.UTF_8)
        val wifiHandle = networkProvider.wifiNetworkHandle()
        val burstWindows = computeBurstWindows()

        var lastRes = sendBurstAndReceiveReply(
            addr = addr,
            ip = device.ipAddress,
            payload = payload,
            bindWifi = true,
            waitWindowsMs = burstWindows,
        )
        if (!lastRes.delivered) {
            coroutineContext.ensureActive()
            if (shouldRunUnboundFallback(wifiHandle, lastRes.bindThrew)) {
                // Fallback to default route (e.g. home WireGuard/Tailscale VPN when Wi-Fi bind isn't routable)
                lastRes = sendBurstAndReceiveReply(
                    addr = addr,
                    ip = device.ipAddress,
                    payload = payload,
                    bindWifi = false,
                    waitWindowsMs = listOf(commandTimeoutMs.coerceAtMost(150), commandTimeoutMs.coerceAtMost(300)),
                )
            }
        }
        val elapsed = System.currentTimeMillis() - start
        return if (lastRes.delivered) {
            CommandResult(device.id, delivered = true, latencyMs = elapsed)
        } else {
            CommandResult(
                deviceId = device.id,
                delivered = false,
                latencyMs = elapsed,
                error = lastRes.error?.message ?: "No UDP reply from ${device.ipAddress}",
            )
        }
    }

    override suspend fun queryState(device: LightDevice): LightCommand? =
        queryStates(listOf(device))[device.id]

    private suspend fun sendBurstAndReceiveReply(
        addr: InetAddress,
        ip: String,
        payload: ByteArray,
        bindWifi: Boolean,
        waitWindowsMs: List<Int>,
    ): UdpAttemptResult {
        var bindThrew = false
        return withCancellableDatagramSocket(
            fallbackOnError = { t -> UdpAttemptResult(delivered = false, error = t, bindThrew = bindThrew) },
        ) { socket, isStillActive ->
            if (!isStillActive()) return@withCancellableDatagramSocket UdpAttemptResult(delivered = false)
            if (bindWifi) {
                try {
                    networkProvider.bindToWifi(socket)
                } catch (t: Throwable) {
                    bindThrew = true
                    throw t
                }
            }
            val tx = DatagramPacket(payload, payload.size, addr, portResolver(ip))
            val buf = ByteArray(512)
            val rx = DatagramPacket(buf, buf.size)
            val burstStartMs = System.currentTimeMillis()
            for (windowMs in waitWindowsMs) {
                if (!isStillActive()) return@withCancellableDatagramSocket UdpAttemptResult(delivered = false)
                val clampedWindow = windowMs.coerceAtLeast(25)
                socket.send(tx)
                val deadline = System.currentTimeMillis() + clampedWindow
                while (isStillActive()) {
                    val remaining = (deadline - System.currentTimeMillis()).toInt()
                    if (remaining <= 0) break
                    socket.soTimeout = remaining
                    try {
                        socket.receive(rx)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    if (rx.address != addr) continue
                    val reply = String(rx.data, 0, rx.length, Charsets.UTF_8)
                    if (reply.contains("\"success\":true") || reply.contains("\"result\"")) {
                        recordRttMs(System.currentTimeMillis() - burstStartMs)
                        return@withCancellableDatagramSocket UdpAttemptResult(delivered = true)
                    }
                }
            }
            UdpAttemptResult(delivered = false)
        }
    }

    private suspend fun sendAndReceiveReply(
        addr: InetAddress,
        ip: String,
        payload: ByteArray,
        bindWifi: Boolean,
        timeoutMs: Int = commandTimeoutMs,
    ): UdpAttemptResult {
        var bindThrew = false
        return withCancellableDatagramSocket(
            fallbackOnError = { t -> UdpAttemptResult(delivered = false, error = t, bindThrew = bindThrew) },
        ) { socket, isStillActive ->
            if (!isStillActive()) return@withCancellableDatagramSocket UdpAttemptResult(delivered = false)
            if (bindWifi) {
                try {
                    networkProvider.bindToWifi(socket)
                } catch (t: Throwable) {
                    bindThrew = true
                    throw t
                }
            }
            val startMs = System.currentTimeMillis()
            socket.soTimeout = timeoutMs
            socket.send(DatagramPacket(payload, payload.size, addr, portResolver(ip)))
            val buf = ByteArray(512)
            val rx = DatagramPacket(buf, buf.size)
            socket.receive(rx)
            val reply = String(rx.data, 0, rx.length, Charsets.UTF_8)
            val ok = reply.contains("\"success\":true") || reply.contains("\"result\"")
            if (ok) recordRttMs(System.currentTimeMillis() - startMs)
            UdpAttemptResult(delivered = ok)
        }
    }

    companion object {
        private const val ADDRESS_CACHE_LIMIT = 512

        /** Zero-DNS, zero-split IPv4 parser so local LAN packets never touch Bionic/netd DNS or allocate lists. */
        internal fun parseIpv4ZeroAlloc(ip: String): InetAddress? {
            val trimmed = ip.trim()
            val len = trimmed.length
            if (len < 7 || len > 15) return null
            val bytes = ByteArray(4)
            var octetIdx = 0
            var acc = 0
            var digits = 0
            for (i in 0 until len) {
                val ch = trimmed[i]
                when {
                    ch == '.' -> {
                        if (digits == 0 || octetIdx >= 3) return null
                        bytes[octetIdx++] = acc.toByte()
                        acc = 0
                        digits = 0
                    }
                    ch in '0'..'9' -> {
                        acc = acc * 10 + (ch - '0')
                        if (acc > 255) return null
                        digits++
                    }
                    else -> return null
                }
            }
            if (octetIdx != 3 || digits == 0) return null
            bytes[3] = acc.toByte()
            return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
        }

        private fun isLoopbackIpv4(ip: String): Boolean {
            val addr = parseIpv4ZeroAlloc(ip) ?: return false
            return (addr.address[0].toInt() and 0xFF) == 127
        }
    }
}
