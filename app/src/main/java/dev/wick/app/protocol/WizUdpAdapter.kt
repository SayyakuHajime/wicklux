package dev.wick.app.protocol

import dev.wick.app.domain.CommandResult
import dev.wick.app.domain.LampForm
import dev.wick.app.domain.LightAdapter
import dev.wick.app.domain.LightCommand
import dev.wick.app.domain.LightDevice
import dev.wick.app.domain.ProtocolKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * Direct local-LAN adapter for Philips Smart Wi-Fi (WiZ) bulbs over UDP port 38899.
 * Reuses a dedicated fast-path UDP socket for zero-allocation scrub frames and sub-15 ms local response,
 * multiplexes multi-bulb state polling & metadata enrichment over a single socket, and supports
 * targeted MAC early-exit and adaptive idle-quiescence discovery.
 */
class WizUdpAdapter internal constructor(
    private val commandTimeoutMs: Int = 450,
    private val networkProvider: LanNetworkProvider = NoOpLanNetworkProvider,
    private val udpPort: Int = ProtocolCodec.WIZ_UDP_PORT,
    private val ipValidator: (String) -> Boolean = ProtocolCodec::isValidLocalLanIp,
    private val socketFactory: () -> DatagramSocket = { DatagramSocket() },
) : LightAdapter {
    constructor(
        commandTimeoutMs: Int = 450,
        networkProvider: LanNetworkProvider = NoOpLanNetworkProvider,
    ) : this(
        commandTimeoutMs = commandTimeoutMs,
        networkProvider = networkProvider,
        udpPort = ProtocolCodec.WIZ_UDP_PORT,
        ipValidator = ProtocolCodec::isValidLocalLanIp,
        socketFactory = { DatagramSocket() },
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

    /** Zero-DNS IPv4 parser so local LAN packets never touch Bionic/netd DNS lookup. */
    private fun parseIpv4Direct(ip: String): InetAddress? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
    }

    /** Ultra-fast fire-and-forget UDP send for continuous slider/dial scrubbing (zero socket allocation, zero wait). */
    suspend fun sendFast(device: LightDevice, command: LightCommand): Boolean = withContext(Dispatchers.IO) {
        if (!ipValidator(device.ipAddress)) return@withContext false
        val payload = ProtocolCodec.buildWizSetPilotJson(command).toByteArray(Charsets.UTF_8)
        val addr = parseIpv4Direct(device.ipAddress) ?: return@withContext false
        val packet = DatagramPacket(payload, payload.size, addr, udpPort)
        val primaryOk = runCatching {
            synchronized(fastSocketLock) {
                obtainFastSocket().send(packet)
            }
            true
        }.getOrDefault(false)
        if (primaryOk) return@withContext true

        // Fallback to default route (e.g. home WireGuard/Tailscale VPN when Wi-Fi bind isn't routable)
        runCatching {
            socketFactory().use { it.send(packet) }
            true
        }.getOrDefault(false)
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
    ): List<DiscoveredWiz> = withContext(Dispatchers.IO) {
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
        // targeted MAC early exit, and adaptive idle-quiescence exit.
        runCatching {
            socketFactory().use { socket ->
                networkProvider.bindToWifi(socket)
                socket.broadcast = true
                runCatching { socket.receiveBufferSize = maxOf(socket.receiveBufferSize, 65_536) }
                val bcastAddresses = networkProvider.broadcastAddresses()
                fun sendBroadcast() {
                    bcastAddresses.forEach { bcast ->
                        runCatching {
                            socket.send(DatagramPacket(probe, probe.size, bcast, udpPort))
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

                while (isActive) {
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
        }

        // Pass 2: /24 unicast subnet sweep fallback (for dorm/mesh routers that block broadcast)
        val prefix = networkProvider.localSubnetPrefix()
        val needPass2 = allowSubnetSweep && prefix != null && (
            (normalizedTargets.isEmpty() && found.isEmpty()) ||
                (normalizedTargets.isNotEmpty() && !allTargetsFound())
            )
        if (needPass2 && isActive) {
            runCatching {
                socketFactory().use { socket ->
                    networkProvider.bindToWifi(socket)
                    runCatching { socket.receiveBufferSize = maxOf(socket.receiveBufferSize, 65_536) }
                    val sweepStartMs = System.currentTimeMillis()
                    for (host in 1..254) {
                        val target = parseIpv4Direct("$prefix.$host") ?: continue
                        runCatching {
                            socket.send(DatagramPacket(probe, probe.size, target, udpPort))
                        }
                    }
                    val hardSweepDeadline = System.currentTimeMillis() + 650L
                    var lastNewSweepReplyMs = 0L
                    val buf = ByteArray(1024)
                    while (isActive) {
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
        }

        // Pass 3: Single-socket concurrent hardware metadata enrichment (only when requested)
        val baseList = found.values.toList()
        if (baseList.isEmpty() || !enrichMetadata) return@withContext baseList
        enrichHardwareMetadataBatch(baseList, maxObservedRttMs)
    }

    /**
     * Multiplexes `getPilot` state queries for N WiZ bulbs over a single shared DatagramSocket
     * (1 socket + 1 Wi-Fi bind IPC regardless of bulb count), demultiplexing replies by source IPv4
     * and invoking [onReply] immediately as each bulb responds.
     */
    suspend fun queryStates(
        devices: List<LightDevice>,
        timeoutMs: Int = commandTimeoutMs,
        onReply: (suspend (deviceId: String, state: LightCommand) -> Unit)? = null,
    ): Map<String, LightCommand?> = withContext(Dispatchers.IO) {
        val results = LinkedHashMap<String, LightCommand?>(devices.size)
        val ipToDevices = LinkedHashMap<String, MutableList<LightDevice>>(devices.size)
        val ipToAddr = HashMap<String, InetAddress>(devices.size)

        for (device in devices) {
            results[device.id] = null
            if (!ipValidator(device.ipAddress)) continue
            val addr = parseIpv4Direct(device.ipAddress) ?: continue
            ipToAddr.putIfAbsent(device.ipAddress, addr)
            ipToDevices.getOrPut(device.ipAddress) { mutableListOf() }.add(device)
        }
        if (ipToDevices.isEmpty()) return@withContext results

        val probe = ProtocolCodec.buildWizGetPilotJson().toByteArray(Charsets.UTF_8)
        val pendingIps = ipToDevices.keys.toMutableSet()
        val safeTimeoutMs = timeoutMs.coerceAtLeast(1)

        suspend fun runPass(bindWifi: Boolean) {
            if (pendingIps.isEmpty()) return
            runCatching {
                socketFactory().use { socket ->
                    if (bindWifi) networkProvider.bindToWifi(socket)
                    runCatching { socket.receiveBufferSize = maxOf(socket.receiveBufferSize, 65_536) }
                    for (ip in pendingIps) {
                        val addr = ipToAddr[ip] ?: continue
                        runCatching {
                            socket.send(DatagramPacket(probe, probe.size, addr, udpPort))
                        }
                    }
                    val deadline = System.currentTimeMillis() + safeTimeoutMs
                    val buf = ByteArray(1024)
                    while (pendingIps.isNotEmpty() && isActive) {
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
                            pendingIps.remove(ip)
                            val matched = ipToDevices[ip] ?: continue
                            for (d in matched) {
                                results[d.id] = parsed
                                onReply?.invoke(d.id, parsed)
                            }
                        } catch (_: SocketTimeoutException) {
                            // Loop re-evaluates clamped deadline
                        }
                    }
                }
            }
        }

        runPass(bindWifi = true)

        // Fallback to default route ONLY when VPN is active and Wi-Fi bind received zero replies
        // (e.g. remote WireGuard/Tailscale home LAN tunnel). Avoids doubling timeout/sockets on normal Wi-Fi!
        val anyReplied = pendingIps.size < ipToDevices.size
        if (pendingIps.isNotEmpty() && !anyReplied && networkProvider.wifiNetworkHandle() != null && networkProvider.isVpnActive()) {
            runPass(bindWifi = false)
        }

        results
    }

    override suspend fun pulse(device: LightDevice): Boolean = withContext(Dispatchers.IO) {
        if (!ipValidator(device.ipAddress)) return@withContext false
        val payload = ProtocolCodec.buildWizPulseJson().toByteArray(Charsets.UTF_8)
        val primary = sendAndReceiveReply(device.ipAddress, payload, bindWifi = true).getOrDefault(false)
        if (primary) return@withContext true
        if (networkProvider.wifiNetworkHandle() != null && networkProvider.isVpnActive()) {
            sendAndReceiveReply(device.ipAddress, payload, bindWifi = false).getOrDefault(false)
        } else {
            false
        }
    }

    /**
     * Queries `getSystemConfig` and `getModelConfig` concurrently for all discovered bulbs over
     * a single shared DatagramSocket, cutting Pass 3 from 2N sequential sockets down to 1 socket
     * and ~1 RTT while preserving all live `getPilot` fields.
     */
    private fun enrichHardwareMetadataBatch(
        entries: List<DiscoveredWiz>,
        observedRttMs: Long,
    ): List<DiscoveredWiz> {
        val sysProbe = ProtocolCodec.buildWizGetSystemConfigJson().toByteArray(Charsets.UTF_8)
        val modelProbe = ProtocolCodec.buildWizGetModelConfigJson().toByteArray(Charsets.UTF_8)

        val targetAddrs = LinkedHashMap<String, InetAddress>(entries.size)
        for (entry in entries) {
            val ip = entry.device.ipAddress
            val addr = parseIpv4Direct(ip) ?: continue
            targetAddrs[ip] = addr
        }
        if (targetAddrs.isEmpty()) return entries

        val sysByIp = HashMap<String, ProtocolCodec.WizSystemConfig>(targetAddrs.size)
        val kelvinByIp = HashMap<String, Pair<Int, Int>>(targetAddrs.size)
        val sysAnswered = HashSet<String>(targetAddrs.size * 2)
        val modelAnswered = HashSet<String>(targetAddrs.size * 2)

        val hardTimeoutMs = maxOf(260L, (observedRttMs * 2L + 80L).coerceAtMost(500L))
        val gen1SilenceAfterAllSysMs = maxOf(120L, observedRttMs * 2L)

        runCatching {
            socketFactory().use { socket ->
                networkProvider.bindToWifi(socket)
                runCatching { socket.receiveBufferSize = maxOf(socket.receiveBufferSize, 65_536) }
                for ((_, addr) in targetAddrs) {
                    runCatching { socket.send(DatagramPacket(sysProbe, sysProbe.size, addr, udpPort)) }
                    runCatching { socket.send(DatagramPacket(modelProbe, modelProbe.size, addr, udpPort)) }
                }

                val hardDeadline = System.currentTimeMillis() + hardTimeoutMs
                var lastReplyAtMs = 0L
                val buf = ByteArray(1536)
                while (sysAnswered.size < targetAddrs.size || modelAnswered.size < targetAddrs.size) {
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

    override suspend fun sendCommand(device: LightDevice, command: LightCommand): CommandResult =
        withContext(Dispatchers.IO) {
            if (!ipValidator(device.ipAddress)) {
                return@withContext CommandResult(device.id, delivered = false, error = "Invalid local LAN IP")
            }
            val addr = parseIpv4Direct(device.ipAddress)
                ?: return@withContext CommandResult(device.id, delivered = false, error = "Invalid local LAN IP")
            val start = System.currentTimeMillis()
            val payload = ProtocolCodec.buildWizSetPilotJson(command).toByteArray(Charsets.UTF_8)
            // Single-socket tight retransmit burst: 0ms extra when awake (~10ms reply),
            // 100ms fast retransmit if bulb is in Wi-Fi DTIM sleep, and catches late replies to earlier packets!
            val burstWindows = listOf(
                commandTimeoutMs.coerceAtMost(100),
                commandTimeoutMs.coerceAtMost(180),
                commandTimeoutMs.coerceAtMost(320),
                (commandTimeoutMs * 6 / 5).coerceAtMost(500),
            )
            var lastRes = sendBurstAndReceiveReply(addr, payload, bindWifi = true, waitWindowsMs = burstWindows)
            if (!lastRes.getOrDefault(false) && networkProvider.wifiNetworkHandle() != null) {
                // Fallback to default route (e.g. home WireGuard/Tailscale VPN when Wi-Fi bind isn't routable)
                lastRes = sendBurstAndReceiveReply(
                    addr,
                    payload,
                    bindWifi = false,
                    waitWindowsMs = listOf(commandTimeoutMs.coerceAtMost(150), commandTimeoutMs.coerceAtMost(300)),
                )
            }
            val elapsed = System.currentTimeMillis() - start
            if (lastRes.getOrDefault(false)) {
                CommandResult(device.id, delivered = true, latencyMs = elapsed)
            } else {
                CommandResult(
                    deviceId = device.id,
                    delivered = false,
                    latencyMs = elapsed,
                    error = lastRes.exceptionOrNull()?.message ?: "No UDP reply from ${device.ipAddress}",
                )
            }
        }

    override suspend fun queryState(device: LightDevice): LightCommand? =
        queryStates(listOf(device))[device.id]

    private fun sendBurstAndReceiveReply(
        addr: InetAddress,
        payload: ByteArray,
        bindWifi: Boolean,
        waitWindowsMs: List<Int>,
    ): Result<Boolean> =
        runCatching {
            socketFactory().use { socket ->
                if (bindWifi) networkProvider.bindToWifi(socket)
                val tx = DatagramPacket(payload, payload.size, addr, udpPort)
                val buf = ByteArray(512)
                val rx = DatagramPacket(buf, buf.size)
                for (windowMs in waitWindowsMs) {
                    val clampedWindow = windowMs.coerceAtLeast(25)
                    socket.send(tx)
                    val deadline = System.currentTimeMillis() + clampedWindow
                    while (true) {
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
                            return@runCatching true
                        }
                    }
                }
                false
            }
        }

    private fun sendAndReceiveReply(
        ip: String,
        payload: ByteArray,
        bindWifi: Boolean,
        timeoutMs: Int = commandTimeoutMs,
    ): Result<Boolean> =
        runCatching {
            val addr = parseIpv4Direct(ip) ?: InetAddress.getByName(ip)
            socketFactory().use { socket ->
                if (bindWifi) networkProvider.bindToWifi(socket)
                socket.soTimeout = timeoutMs
                socket.send(DatagramPacket(payload, payload.size, addr, udpPort))
                val buf = ByteArray(512)
                val rx = DatagramPacket(buf, buf.size)
                socket.receive(rx)
                val reply = String(rx.data, 0, rx.length, Charsets.UTF_8)
                reply.contains("\"success\":true") || reply.contains("\"result\"")
            }
        }
}
