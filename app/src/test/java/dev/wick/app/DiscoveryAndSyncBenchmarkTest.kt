package dev.wick.app

import dev.wick.app.data.WickRepository
import dev.wick.app.domain.CommandResult
import dev.wick.app.domain.DeviceCapability
import dev.wick.app.domain.LampForm
import dev.wick.app.domain.LightAdapter
import dev.wick.app.domain.LightCommand
import dev.wick.app.domain.LightDevice
import dev.wick.app.domain.PlaceItem
import dev.wick.app.domain.ProtocolKind
import dev.wick.app.domain.RoomState
import dev.wick.app.domain.WidgetLinkState
import dev.wick.app.protocol.LanNetworkProvider
import dev.wick.app.protocol.ProtocolCodec
import dev.wick.app.protocol.WizUdpAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Real loopback UDP test & Before/After benchmark suite for PR #2:
 * - Fast WizUdpAdapter.discover() (clamped timeouts, targeted MAC early exit, adaptive quiescence, single-socket parallel Pass 3)
 * - Single-socket multiplexed WizUdpAdapter.queryStates()
 * - Progressive non-blocking WickRepository LAN sync, decoupled MAC recovery, zero no-op mutate()
 * - O(N) HashMap/HashSet fixes for scanNearbyLights() and failedWizIds
 *
 * All packets stay strictly on 127.0.0.0/8 loopback (zero packets leave host).
 */
class DiscoveryAndSyncBenchmarkTest {

    // ==================== LOOPBACK MOCK WIZ BULB CLUSTER ====================

    private data class MockBulbSpec(
        val id: String,
        val ip: String,
        val mac: String,
        val isOn: Boolean = true,
        val brightness: Int? = 72,
        val kelvin: Int? = 2900,
        val rssi: Int = -54,
        val online: Boolean = true,
        val isGen1: Boolean = false,
        val dropBroadcast: Boolean = false,
        val rttMs: Long = 5L,
    )

    private class LoopbackWizCluster(
        val specs: List<MockBulbSpec>,
        val sweepSentinelIp: String? = null,
    ) : AutoCloseable {
        val port: Int
        val pilotQueryCount = AtomicInteger(0)
        val sysConfigQueryCount = AtomicInteger(0)
        val modelConfigQueryCount = AtomicInteger(0)
        val sweepSentinelPackets = AtomicInteger(0)

        private val running = AtomicBoolean(true)
        private val sockets = mutableListOf<DatagramSocket>()
        private val threads = mutableListOf<Thread>()
        private val scheduler = Executors.newScheduledThreadPool(4) { r ->
            Thread(r, "wiz-mock-rtt").apply { isDaemon = true }
        }

        init {
            // Find an ephemeral port free across all requested loopback IPs
            val allIps = specs.map { it.ip } + listOfNotNull(sweepSentinelIp)
            var chosenPort = 0
            var boundSockets: List<DatagramSocket> = emptyList()
            for (attempt in 0 until 20) {
                val probe = DatagramSocket(InetSocketAddress(InetAddress.getByName(allIps.first()), 0))
                val candidatePort = probe.localPort
                val list = mutableListOf(probe)
                var allOk = true
                for (i in 1 until allIps.size) {
                    try {
                        val s = DatagramSocket(InetSocketAddress(InetAddress.getByName(allIps[i]), candidatePort))
                        list.add(s)
                    } catch (_: Exception) {
                        allOk = false
                        break
                    }
                }
                if (allOk) {
                    chosenPort = candidatePort
                    boundSockets = list
                    break
                } else {
                    list.forEach { runCatching { it.close() } }
                }
            }
            require(chosenPort > 0) { "Failed to bind loopback UDP sockets" }
            port = chosenPort
            sockets.addAll(boundSockets)

            // Start responder loops for each simulated bulb
            specs.forEachIndexed { idx, spec ->
                val sock = sockets[idx]
                sock.soTimeout = 50
                val t = Thread({
                    val buf = ByteArray(1024)
                    while (running.get() && !sock.isClosed) {
                        try {
                            val rx = DatagramPacket(buf, buf.size)
                            sock.receive(rx)
                            if (!spec.online) continue
                            val body = String(rx.data, 0, rx.length, Charsets.UTF_8)
                            val method = runCatching { JSONObject(body).optString("method") }.getOrDefault("")
                            val replyBytes = when (method) {
                                "getPilot" -> {
                                    pilotQueryCount.incrementAndGet()
                                    val result = JSONObject()
                                        .put("mac", spec.mac)
                                        .put("state", spec.isOn)
                                        .put("rssi", spec.rssi)
                                    if (spec.isOn) {
                                        spec.brightness?.let { result.put("dimming", it) }
                                        spec.kelvin?.let { result.put("temp", it) }
                                    }
                                    JSONObject()
                                        .put("method", "getPilot")
                                        .put("env", "pro")
                                        .put("result", result)
                                        .toString()
                                        .toByteArray(Charsets.UTF_8)
                                }
                                "getSystemConfig" -> {
                                    sysConfigQueryCount.incrementAndGet()
                                    JSONObject()
                                        .put("method", "getSystemConfig")
                                        .put("env", "pro")
                                        .put(
                                            "result",
                                            JSONObject()
                                                .put("mac", spec.mac)
                                                .put("moduleName", "ESP25_SHRGB_01")
                                                .put("fwVersion", "1.38.0"),
                                        )
                                        .toString()
                                        .toByteArray(Charsets.UTF_8)
                                }
                                "getModelConfig" -> {
                                    modelConfigQueryCount.incrementAndGet()
                                    if (spec.isGen1) null
                                    else JSONObject()
                                        .put("method", "getModelConfig")
                                        .put("env", "pro")
                                        .put(
                                            "result",
                                            JSONObject().put("cctRange", org.json.JSONArray(listOf(2200, 2700, 6500, 6500))),
                                        )
                                        .toString()
                                        .toByteArray(Charsets.UTF_8)
                                }
                                else -> null
                            } ?: continue

                            val replyAddr = rx.address
                            val replyPort = rx.port
                            val sendAction = Runnable {
                                if (running.get() && !sock.isClosed) {
                                    runCatching {
                                        sock.send(DatagramPacket(replyBytes, replyBytes.size, replyAddr, replyPort))
                                    }
                                }
                            }
                            if (spec.rttMs <= 0L) {
                                sendAction.run()
                            } else {
                                scheduler.schedule(sendAction, spec.rttMs, TimeUnit.MILLISECONDS)
                            }
                        } catch (_: SocketTimeoutException) {
                            // Poll running flag
                        } catch (_: Exception) {
                            if (!running.get()) break
                        }
                    }
                }, "wiz-bulb-${spec.ip}").apply {
                    isDaemon = true
                    start()
                }
                threads.add(t)
            }

            // Optional sentinel socket to detect /24 sweep packets
            if (sweepSentinelIp != null) {
                val sentinelSock = sockets.last()
                sentinelSock.soTimeout = 50
                val t = Thread({
                    val buf = ByteArray(1024)
                    while (running.get() && !sentinelSock.isClosed) {
                        try {
                            val rx = DatagramPacket(buf, buf.size)
                            sentinelSock.receive(rx)
                            sweepSentinelPackets.incrementAndGet()
                        } catch (_: SocketTimeoutException) {
                            // Continue
                        } catch (_: Exception) {
                            if (!running.get()) break
                        }
                    }
                }, "wiz-sweep-sentinel").apply {
                    isDaemon = true
                    start()
                }
                threads.add(t)
            }
        }

        fun broadcastTargets(): List<InetAddress> =
            specs.filterNot { it.dropBroadcast }.map { InetAddress.getByName(it.ip) }

        fun toLightDevices(
            isOn: Boolean = true,
            brightness: Int = 64,
            kelvin: Int = 3000,
        ): List<LightDevice> = specs.map { spec ->
            LightDevice(
                id = spec.id,
                name = "Bulb ${spec.id}",
                room = "Living",
                brand = "WiZ",
                protocol = ProtocolKind.WIZ_UDP,
                form = LampForm.CEILING_DOWNLIGHT,
                ipAddress = spec.ip,
                macAddress = spec.mac,
                isOn = isOn,
                brightness = brightness,
                kelvin = kelvin,
            )
        }

        override fun close() {
            running.set(false)
            scheduler.shutdownNow()
            sockets.forEach { runCatching { it.close() } }
            threads.forEach { runCatching { it.join(200) } }
        }
    }

    private class CountingNetworkProvider(
        private val broadcasts: List<InetAddress>,
        private val subnetPrefix: String? = "127.0.0",
        private val wifiHandle: Long? = 42L,
        private val vpnActive: Boolean = false,
        private val failWifiBind: Boolean = false,
    ) : LanNetworkProvider {
        val bindCalls = AtomicInteger(0)
        override fun wifiNetworkHandle(): Long? = wifiHandle
        override fun bindToWifi(socket: DatagramSocket): Long? {
            bindCalls.incrementAndGet()
            if (failWifiBind) throw java.io.IOException("Simulated Wi-Fi bind failure under VPN")
            return wifiHandle
        }
        override fun broadcastAddresses(): List<InetAddress> = broadcasts
        override fun localSubnetPrefix(): String? = subnetPrefix
        override fun isVpnActive(): Boolean = vpnActive
    }

    private fun createAdapter(
        cluster: LoopbackWizCluster,
        provider: LanNetworkProvider,
        socketCounter: AtomicInteger,
        commandTimeoutMs: Int = 450,
    ): WizUdpAdapter = WizUdpAdapter(
        commandTimeoutMs = commandTimeoutMs,
        networkProvider = provider,
        udpPort = cluster.port,
        ipValidator = { it.startsWith("127.") || ProtocolCodec.isValidLocalLanIp(it) },
        socketFactory = {
            socketCounter.incrementAndGet()
            DatagramSocket()
        },
    )

    // ==================== LEGACY BASELINE (PRE-PR #2) FOR EXACT BEFORE VS AFTER ====================

    private suspend fun legacyDiscover(
        cluster: LoopbackWizCluster,
        provider: LanNetworkProvider,
        socketCounter: AtomicInteger,
        timeoutMs: Int,
    ): List<LightDevice> = withContext(Dispatchers.IO) {
        val found = linkedMapOf<String, LightDevice>()
        val probe = ProtocolCodec.buildWizGetPilotJson().toByteArray(Charsets.UTF_8)

        fun recordPacket(rx: DatagramPacket) {
            val body = String(rx.data, 0, rx.length, Charsets.UTF_8)
            val ip = rx.address?.hostAddress ?: return
            val parsed = ProtocolCodec.parseWizPilotResponse(body) ?: return
            val mac = runCatching { JSONObject(body).optJSONObject("result")?.optString("mac").orEmpty() }.getOrDefault("")
            if (ip !in found) {
                found[ip] = LightDevice(
                    id = "wiz-${mac.ifBlank { ip }}",
                    name = "WiZ",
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
            }
        }

        // Legacy Pass 1: unclamped soTimeout=180, waits full timeoutMs unconditionally
        runCatching {
            socketCounter.incrementAndGet()
            DatagramSocket().use { socket ->
                provider.bindToWifi(socket)
                socket.broadcast = true
                socket.soTimeout = 180
                provider.broadcastAddresses().forEach { bcast ->
                    runCatching { socket.send(DatagramPacket(probe, probe.size, bcast, cluster.port)) }
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val rx = DatagramPacket(buf, buf.size)
                        socket.receive(rx)
                        recordPacket(rx)
                    } catch (_: SocketTimeoutException) {
                    }
                }
            }
        }

        // Legacy Pass 2: unclamped soTimeout=140, always runs when found.isEmpty()
        val prefix = provider.localSubnetPrefix()
        if (found.isEmpty() && prefix != null) {
            runCatching {
                socketCounter.incrementAndGet()
                DatagramSocket().use { socket ->
                    provider.bindToWifi(socket)
                    socket.soTimeout = 140
                    for (host in 1..254) {
                        val target = InetAddress.getByName("$prefix.$host")
                        runCatching { socket.send(DatagramPacket(probe, probe.size, target, cluster.port)) }
                    }
                    val sweepDeadline = System.currentTimeMillis() + 650L
                    val buf = ByteArray(1024)
                    while (System.currentTimeMillis() < sweepDeadline) {
                        try {
                            val rx = DatagramPacket(buf, buf.size)
                            socket.receive(rx)
                            recordPacket(rx)
                        } catch (_: SocketTimeoutException) {
                        }
                    }
                }
            }
        }

        // Legacy Pass 3: 2 sequential sockets per bulb
        fun legacyQueryRaw(ip: String, json: String): String? = runCatching {
            val payload = json.toByteArray(Charsets.UTF_8)
            socketCounter.incrementAndGet()
            DatagramSocket().use { s ->
                provider.bindToWifi(s)
                s.soTimeout = 260
                s.send(DatagramPacket(payload, payload.size, InetAddress.getByName(ip), cluster.port))
                val buf = ByteArray(1536)
                val rx = DatagramPacket(buf, buf.size)
                s.receive(rx)
                String(rx.data, 0, rx.length, Charsets.UTF_8)
            }
        }.getOrNull()

        val baseList = found.values.toList()
        if (baseList.isEmpty()) return@withContext emptyList()
        coroutineScope {
            baseList.map { device ->
                async {
                    val sys = legacyQueryRaw(device.ipAddress, ProtocolCodec.buildWizGetSystemConfigJson())
                        ?.let { ProtocolCodec.parseWizSystemConfig(it) }
                    val kr = legacyQueryRaw(device.ipAddress, ProtocolCodec.buildWizGetModelConfigJson())
                        ?.let { ProtocolCodec.parseWizModelKelvinRange(it) }
                    device.copy(
                        macAddress = device.macAddress.ifBlank { sys?.mac.orEmpty() },
                        capability = sys?.capability ?: device.capability,
                        minKelvin = kr?.first ?: device.minKelvin,
                        maxKelvin = kr?.second ?: device.maxKelvin,
                        capabilityDetected = sys?.capability != null,
                        kelvinRangeDetected = kr != null,
                    )
                }
            }.awaitAll()
        }
    }

    private suspend fun legacyQueryState(
        cluster: LoopbackWizCluster,
        provider: LanNetworkProvider,
        socketCounter: AtomicInteger,
        device: LightDevice,
        timeoutMs: Int = 450,
    ): LightCommand? = withContext(Dispatchers.IO) {
        val probe = ProtocolCodec.buildWizGetPilotJson().toByteArray(Charsets.UTF_8)
        fun queryOnce(bindWifi: Boolean): LightCommand? = runCatching {
            socketCounter.incrementAndGet()
            DatagramSocket().use { socket ->
                if (bindWifi) provider.bindToWifi(socket)
                socket.soTimeout = timeoutMs
                socket.send(DatagramPacket(probe, probe.size, InetAddress.getByName(device.ipAddress), cluster.port))
                val buf = ByteArray(1024)
                val rx = DatagramPacket(buf, buf.size)
                socket.receive(rx)
                ProtocolCodec.parseWizPilotResponse(String(rx.data, 0, rx.length, Charsets.UTF_8))
            }
        }.getOrNull()
        queryOnce(bindWifi = true) ?: if (provider.wifiNetworkHandle() != null) queryOnce(bindWifi = false) else null
    }

    private suspend fun legacySyncBlocking(
        cluster: LoopbackWizCluster,
        provider: LanNetworkProvider,
        socketCounter: AtomicInteger,
        devices: List<LightDevice>,
        onUiUpdated: () -> Unit,
    ) = coroutineScope {
        var probed = devices.map { d -> async { d.id to legacyQueryState(cluster, provider, socketCounter, d) } }
            .awaitAll().toMap()
        val missingIds = probed.filterValues { it == null }.keys
        if (missingIds.isNotEmpty() && devices.any { it.id in missingIds && it.macAddress.isNotBlank() }) {
            val discovered = legacyDiscover(cluster, provider, socketCounter, timeoutMs = 900)
            val byMac = discovered.filter { it.macAddress.isNotBlank() }.associateBy { it.macAddress.lowercase() }
            val recovered = devices.mapNotNull { d ->
                val match = if (d.id in missingIds) byMac[d.macAddress.lowercase()] else null
                if (match != null && match.ipAddress != d.ipAddress) d.copy(ipAddress = match.ipAddress) else null
            }
            if (recovered.isNotEmpty()) {
                val reProbed = recovered.map { d -> async { d.id to legacyQueryState(cluster, provider, socketCounter, d) } }
                    .awaitAll().toMap()
                probed = probed + reProbed
            }
        }
        onUiUpdated()
    }

    // ==================== 1. NORMAL LAN (1-3 BULBS, 5ms RTT) ====================

    @Test
    fun benchmark01_normalLan_discoverScanAndTargetedMacRecovery() = runBlocking {
        val specs = listOf(
            MockBulbSpec("b1", "127.0.0.10", "a8bb50000001", isOn = true, brightness = 80, kelvin = 2700, rttMs = 5),
            MockBulbSpec("b2", "127.0.0.11", "a8bb50000002", isOn = true, brightness = 55, kelvin = 4200, rttMs = 5),
            MockBulbSpec("b3", "127.0.0.12", "a8bb50000003", isOn = false, brightness = null, kelvin = null, rttMs = 5),
        )
        LoopbackWizCluster(specs).use { cluster ->
            val providerBefore = CountingNetworkProvider(cluster.broadcastTargets())
            val socketsBefore = AtomicInteger(0)
            val t0 = System.nanoTime()
            val legacyFound = legacyDiscover(cluster, providerBefore, socketsBefore, timeoutMs = 1200)
            val beforeScanMs = (System.nanoTime() - t0) / 1_000_000.0

            val providerAfter = CountingNetworkProvider(cluster.broadcastTargets())
            val socketsAfter = AtomicInteger(0)
            val adapter = createAdapter(cluster, providerAfter, socketsAfter)
            val t1 = System.nanoTime()
            val afterFound = adapter.discover(timeoutMs = 1200)
            val afterScanMs = (System.nanoTime() - t1) / 1_000_000.0
            val afterScanSockets = socketsAfter.get()

            assertEquals(3, legacyFound.size)
            assertEquals(3, afterFound.size)
            assertTrue("Expected all bulbs enriched", afterFound.all { it.capabilityDetected && it.kelvinRangeDetected })
            assertEquals(DeviceCapability.LIGHT_RGBTW, afterFound[0].capability)
            assertEquals(2200, afterFound[0].minKelvin)
            assertEquals(6500, afterFound[0].maxKelvin)
            // Verify live getPilot fields preserved
            val b1 = afterFound.first { it.macAddress == "a8bb50000001" }
            assertEquals(true, b1.isOn)
            assertEquals(80, b1.brightness)
            assertEquals(2700, b1.kelvin)
            assertEquals(-54, b1.rssiDbm)
            val b3 = afterFound.first { it.macAddress == "a8bb50000003" }
            assertEquals(false, b3.isOn)

            // Targeted MAC recovery (1 bulb): Before vs After
            val recSocketsBefore = AtomicInteger(0)
            val tRec0 = System.nanoTime()
            legacyDiscover(cluster, CountingNetworkProvider(cluster.broadcastTargets()), recSocketsBefore, timeoutMs = 900)
            val beforeMacRecMs = (System.nanoTime() - tRec0) / 1_000_000.0

            val recSocketsAfter = AtomicInteger(0)
            val recAdapter = createAdapter(cluster, CountingNetworkProvider(cluster.broadcastTargets()), recSocketsAfter)
            val tRec1 = System.nanoTime()
            val recFound = recAdapter.discover(
                timeoutMs = 900,
                targetMacs = setOf("A8BB50000001"),
                enrichMetadata = false,
                allowSubnetSweep = false,
            )
            val afterMacRecMs = (System.nanoTime() - tRec1) / 1_000_000.0

            assertTrue("Expected target MAC recovered", recFound.any { it.macAddress == "a8bb50000001" })
            assertEquals("Targeted recovery without metadata must open only 1 socket", 1, recSocketsAfter.get())
            assertTrue("Manual scan should beat 400ms (was %.1fms)".format(afterScanMs), afterScanMs < 400.0)
            assertTrue("Targeted MAC recovery should beat 50ms (was %.1fms)".format(afterMacRecMs), afterMacRecMs < 50.0)

            // Verify LightAdapter interface & default parameter backward compatibility
            val viaInterface: LightAdapter = adapter
            assertEquals(3, viaInterface.discover().size)
            assertEquals(3, adapter.discover().size)
            assertEquals(3, adapter.discover(900).size)

            println(
                (
                    "[BENCH][Normal LAN 3 bulbs @ 5ms] " +
                        "discover(1200): %.1fms -> %.1fms (%.1fx, sockets %d -> %d) | " +
                        "MAC recovery(900): %.1fms -> %.1fms (%.1fx, sockets %d -> %d)"
                    ).format(
                    beforeScanMs,
                    afterScanMs,
                    beforeScanMs / afterScanMs,
                    socketsBefore.get(),
                    afterScanSockets,
                    beforeMacRecMs,
                    afterMacRecMs,
                    beforeMacRecMs / afterMacRecMs,
                    recSocketsBefore.get(),
                    recSocketsAfter.get(),
                ),
            )
        }
    }

    // ==================== 2. HUGE ACCOUNT (50 BULBS: 49 ONLINE + 1 WALL-SWITCHED DEAD) ====================

    @Test
    fun benchmark02_hugeAccount_50Bulbs_49Online1Dead_progressiveSyncAndSockets() = runBlocking {
        val specs = (1..50).map { i ->
            MockBulbSpec(
                id = "wiz-$i",
                ip = "127.0.0.${10 + i}",
                mac = "a8bb5000%04x".format(i),
                isOn = true,
                brightness = 70,
                kelvin = 3200,
                online = i != 50, // Bulb #50 is wall-switched off (dead)
                isGen1 = true,
                rttMs = 5,
            )
        }
        LoopbackWizCluster(specs).use { cluster ->
            val devices = cluster.toLightDevices(isOn = false, brightness = 40, kelvin = 2700)

            // BEFORE: 50 parallel queryState sockets (100+ with unbound retry + discover) + blocking awaitAll + sync recovery
            val beforeSockets = AtomicInteger(0)
            val beforeProvider = CountingNetworkProvider(cluster.broadcastTargets())
            val tBeforeStart = System.nanoTime()
            var beforeUiMs = 0.0
            legacySyncBlocking(cluster, beforeProvider, beforeSockets, devices) {
                beforeUiMs = (System.nanoTime() - tBeforeStart) / 1_000_000.0
            }

            // AFTER: 1 multiplexed socket + progressive UI flush + decoupled recovery
            val afterSockets = AtomicInteger(0)
            val afterProvider = CountingNetworkProvider(cluster.broadcastTargets())
            val adapter = createAdapter(cluster, afterProvider, afterSockets)
            val firstUiMs = AtomicLong(-1L)
            var flushedCount = 0
            val mutateCount = AtomicInteger(0)
            var state = RoomState(devices = devices, isOffline = true)

            val tAfterStart = System.nanoTime()
            WickRepository.runProgressiveLanSync(
                wizDevices = devices,
                wizAdapter = adapter,
                lanNetworkProvider = afterProvider,
                allowSubnetSweep = false,
                onFlushProbed = { probed, vpnOn ->
                    val next = WickRepository.applyProbedLiveState(state, probed, vpnOn)
                    if (next != null) {
                        state = next
                        mutateCount.incrementAndGet()
                        flushedCount = probed.size
                        firstUiMs.compareAndSet(-1L, (System.nanoTime() - tAfterStart) / 1_000_000L)
                    }
                },
                onAllOffline = { error("Should not report all offline when 49 bulbs are online") },
                onRecoverMissing = { missingIds, allowSweep ->
                    val targetMacs = devices
                        .filter { it.id in missingIds && it.macAddress.isNotBlank() }
                        .map { it.macAddress.lowercase() }
                        .toSet()
                    val disc = adapter.discoverWithPilots(
                        timeoutMs = 300,
                        targetMacs = targetMacs,
                        enrichMetadata = false,
                        allowSubnetSweep = allowSweep,
                    )
                    val byMac = disc.associateBy { it.device.macAddress.lowercase() }
                    val (nextState, rec) = WickRepository.applyRecoveredWizDevices(state, missingIds, byMac)
                    if (nextState != null) {
                        state = nextState
                        mutateCount.incrementAndGet()
                    }
                    rec
                },
                onApplyRecovered = { _, _ -> },
            )
            val afterFirstUiMs = firstUiMs.get().toDouble()

            assertEquals("All 49 online bulbs should be flushed progressively", 49, flushedCount)
            assertFalse("Room should be online", state.isOffline)
            assertEquals("Only 1 mutate() for the 49 online bulbs (0 for unrecovered dead bulb)", 1, mutateCount.get())
            assertTrue("First fresh UI update should be < 80ms (was %.1fms)".format(afterFirstUiMs), afterFirstUiMs < 80.0)
            assertTrue("Total sockets should be <= 2 (was %d)".format(afterSockets.get()), afterSockets.get() <= 2)
            assertEquals("Wi-Fi bind IPC calls should equal sockets (<=2)", afterSockets.get(), afterProvider.bindCalls.get())

            // Also verify 50 Gen1 bulbs Pass 3 enrichment sockets: Before (100) vs After (1)
            val gen1BeforeSockets = AtomicInteger(0)
            val tGen1Before = System.nanoTime()
            legacyDiscover(cluster, CountingNetworkProvider(cluster.broadcastTargets()), gen1BeforeSockets, timeoutMs = 400)
            val gen1BeforeMs = (System.nanoTime() - tGen1Before) / 1_000_000.0

            val gen1AfterSockets = AtomicInteger(0)
            val gen1Adapter = createAdapter(cluster, CountingNetworkProvider(cluster.broadcastTargets()), gen1AfterSockets)
            val tGen1After = System.nanoTime()
            val gen1Found = gen1Adapter.discover(timeoutMs = 400, enrichMetadata = true, allowSubnetSweep = false)
            val gen1AfterMs = (System.nanoTime() - tGen1After) / 1_000_000.0

            assertEquals(49, gen1Found.size)
            assertTrue(gen1Found.all { it.capabilityDetected })
            assertEquals("Discover + Pass 3 for 49 Gen1 bulbs must use only 2 sockets total", 2, gen1AfterSockets.get())

            // Also benchmark 49-online-bulb queryStates directly vs 49 parallel queryState (apples-to-apples)
            val onlineOnly = devices.take(49)
            val pollBeforeSockets = AtomicInteger(0)
            val pollBeforeProvider = CountingNetworkProvider(cluster.broadcastTargets())
            val tPollB = System.nanoTime()
            coroutineScope {
                onlineOnly.map { d -> async { d.id to legacyQueryState(cluster, pollBeforeProvider, pollBeforeSockets, d) } }.awaitAll()
            }
            val pollBeforeMs = (System.nanoTime() - tPollB) / 1_000_000.0

            val pollAfterSockets = AtomicInteger(0)
            val pollAfterProvider = CountingNetworkProvider(cluster.broadcastTargets())
            val pollAdapter = createAdapter(cluster, pollAfterProvider, pollAfterSockets)
            val tPollA = System.nanoTime()
            val pollRes = pollAdapter.queryStates(onlineOnly)
            val pollAfterMs = (System.nanoTime() - tPollA) / 1_000_000.0
            assertEquals(49, pollRes.values.count { it != null })
            assertEquals("Single-socket queryStates for 49 bulbs must open 1 socket", 1, pollAfterSockets.get())
            assertEquals("Single-socket queryStates for 49 bulbs must call bindToWifi once", 1, pollAfterProvider.bindCalls.get())

            println(
                (
                    "[BENCH][Huge 50 bulbs (49 online + 1 dead) @ 5ms] " +
                        "UI first update: %.1fms -> %.1fms (%.1fx) | " +
                        "sync sockets: %d -> %d (%.1fx fewer) | " +
                        "queryStates(49 online): %.1fms (%d sockets) -> %.1fms (%d socket) | " +
                        "50-Gen1 discover+Pass3: %.1fms (%d sockets) -> %.1fms (%d sockets, %.1fx)"
                    ).format(
                    beforeUiMs,
                    afterFirstUiMs,
                    beforeUiMs / afterFirstUiMs.coerceAtLeast(1.0),
                    beforeSockets.get(),
                    afterSockets.get(),
                    beforeSockets.get().toDouble() / afterSockets.get(),
                    pollBeforeMs,
                    pollBeforeSockets.get(),
                    pollAfterMs,
                    pollAfterSockets.get(),
                    gen1BeforeMs,
                    gen1BeforeSockets.get(),
                    gen1AfterMs,
                    gen1AfterSockets.get(),
                    gen1BeforeMs / gen1AfterMs,
                ),
            )
        }
    }

    // ==================== 3. SLOW NETWORK (20 BULBS @ 150ms RTT) ====================

    @Test
    fun benchmark03_slowNetwork_150msRtt_noPrematureDropParallelPass3AndProgressiveSync() = runBlocking {
        val specs = (1..20).map { i ->
            MockBulbSpec(
                id = "slow-$i",
                ip = "127.0.0.${70 + i}",
                mac = "a8bb50aa%04x".format(i),
                isOn = true,
                brightness = 65,
                kelvin = 3000,
                online = true,
                isGen1 = false,
                rttMs = 150,
            )
        }
        LoopbackWizCluster(specs).use { cluster ->
            // Full discover(1200) + Pass 3 on 20 bulbs @ 150ms RTT
            val beforeSockets = AtomicInteger(0)
            val tB0 = System.nanoTime()
            val beforeFound = legacyDiscover(cluster, CountingNetworkProvider(cluster.broadcastTargets()), beforeSockets, timeoutMs = 1200)
            val beforeDiscoverMs = (System.nanoTime() - tB0) / 1_000_000.0

            val afterSockets = AtomicInteger(0)
            val adapter = createAdapter(cluster, CountingNetworkProvider(cluster.broadcastTargets()), afterSockets)
            val tA0 = System.nanoTime()
            val afterFound = adapter.discover(timeoutMs = 1200, enrichMetadata = true, allowSubnetSweep = false)
            val afterDiscoverMs = (System.nanoTime() - tA0) / 1_000_000.0

            assertEquals(20, beforeFound.size)
            assertEquals("Must NOT prematurely drop any 150ms RTT bulb!", 20, afterFound.size)
            assertTrue("All 20 slow bulbs must have capability & kelvin range enriched", afterFound.all { it.capabilityDetected && it.kelvinRangeDetected })
            assertEquals("Discover + parallel Pass 3 must use only 2 sockets total", 2, afterSockets.get())
            assertTrue("Slow LAN discover should be much faster than legacy %.1fms (was %.1fms)".format(beforeDiscoverMs, afterDiscoverMs), afterDiscoverMs < beforeDiscoverMs * 0.65)

            println(
                (
                    "[BENCH][Slow LAN 20 bulbs @ 150ms RTT] " +
                        "discover(1200)+Pass3: %.1fms (%d sockets) -> %.1fms (%d sockets, %.2fx, 20/20 bulbs preserved)"
                    ).format(
                    beforeDiscoverMs,
                    beforeSockets.get(),
                    afterDiscoverMs,
                    afterSockets.get(),
                    beforeDiscoverMs / afterDiscoverMs,
                ),
            )
        }

        // Progressive sync on slow network: 19 online @ 150ms RTT + 1 wall-switched dead bulb
        val mixedSpecs = (1..20).map { i ->
            MockBulbSpec(
                id = "slow-sync-$i",
                ip = "127.0.0.${100 + i}",
                mac = "a8bb50bb%04x".format(i),
                isOn = true,
                brightness = 82,
                kelvin = 3500,
                online = i != 20,
                rttMs = 150,
            )
        }
        LoopbackWizCluster(mixedSpecs).use { cluster ->
            val devices = cluster.toLightDevices(isOn = false, brightness = 40, kelvin = 2700)

            val beforeSockets = AtomicInteger(0)
            val tB0 = System.nanoTime()
            var beforeUiMs = 0.0
            legacySyncBlocking(cluster, CountingNetworkProvider(cluster.broadcastTargets()), beforeSockets, devices) {
                beforeUiMs = (System.nanoTime() - tB0) / 1_000_000.0
            }

            val afterSockets = AtomicInteger(0)
            val provider = CountingNetworkProvider(cluster.broadcastTargets())
            val adapter = createAdapter(cluster, provider, afterSockets)
            val firstUiMs = AtomicLong(-1L)
            var state = RoomState(devices = devices, isOffline = true)
            var flushed = 0
            val tA0 = System.nanoTime()
            WickRepository.runProgressiveLanSync(
                wizDevices = devices,
                wizAdapter = adapter,
                lanNetworkProvider = provider,
                allowSubnetSweep = false,
                onFlushProbed = { probed, vpnOn ->
                    val next = WickRepository.applyProbedLiveState(state, probed, vpnOn)
                    if (next != null) {
                        state = next
                        flushed = probed.size
                        firstUiMs.compareAndSet(-1L, (System.nanoTime() - tA0) / 1_000_000L)
                    }
                },
                onAllOffline = { error("Should not be all offline") },
                onRecoverMissing = { missingIds, allowSweep ->
                    adapter.discoverWithPilots(
                        timeoutMs = 300,
                        targetMacs = devices.filter { it.id in missingIds }.map { it.macAddress }.toSet(),
                        enrichMetadata = false,
                        allowSubnetSweep = allowSweep,
                    )
                    emptyList()
                },
                onApplyRecovered = { _, _ -> },
            )
            val afterUiMs = firstUiMs.get().toDouble()

            assertEquals(19, flushed)
            assertTrue("Slow LAN progressive UI update should be < 260ms (was %.1fms)".format(afterUiMs), afterUiMs < 260.0)
            println(
                (
                    "[BENCH][Slow LAN Sync 19 online + 1 dead @ 150ms RTT] " +
                        "UI first update: %.1fms (%d sockets) -> %.1fms (%d sockets, %.1fx)"
                    ).format(
                    beforeUiMs,
                    beforeSockets.get(),
                    afterUiMs,
                    afterSockets.get(),
                    beforeUiMs / afterUiMs,
                ),
            )
        }
    }

    // ==================== 4. DROPPED CONNECTION / ALL-OFFLINE FOREIGN WI-FI ====================

    @Test
    fun benchmark04_allOfflineForeignWifi_fastOfflineZeroSweepAndZeroNoOpMutates() = runBlocking {
        val specs = (1..10).map { i ->
            MockBulbSpec(
                id = "off-$i",
                ip = "127.0.0.${140 + i}",
                mac = "a8bb50cc%04x".format(i),
                online = false, // All offline / foreign Wi-Fi
                rttMs = 5,
            )
        }
        val sentinelIp = "127.0.0.220"
        LoopbackWizCluster(specs, sweepSentinelIp = sentinelIp).use { cluster ->
            val devices = cluster.toLightDevices()

            // BEFORE: 2x450ms per bulb + 900ms discover + 650ms /24 sweep (~2,500ms) + 254 sweep packets!
            val beforeSockets = AtomicInteger(0)
            val tB0 = System.nanoTime()
            var beforeOfflineMs = 0.0
            legacySyncBlocking(cluster, CountingNetworkProvider(cluster.broadcastTargets(), subnetPrefix = "127.0.0"), beforeSockets, devices) {
                beforeOfflineMs = (System.nanoTime() - tB0) / 1_000_000.0
            }
            val beforeSweepPackets = cluster.sweepSentinelPackets.get()
            assertTrue("Legacy baseline should have sprayed /24 sweep to sentinel", beforeSweepPackets > 0)
            cluster.sweepSentinelPackets.set(0)

            // AFTER: 1 socket probe (~380ms) -> immediate offline detection (<500ms), 0 /24 sweep packets!
            val afterSockets = AtomicInteger(0)
            val provider = CountingNetworkProvider(cluster.broadcastTargets(), subnetPrefix = "127.0.0")
            val adapter = createAdapter(cluster, provider, afterSockets)
            val offlineDetectedMs = AtomicLong(-1L)
            val mutateCount = AtomicInteger(0)
            var state = RoomState(devices = devices, isOffline = false)

            val tA0 = System.nanoTime()
            WickRepository.runProgressiveLanSync(
                wizDevices = devices,
                wizAdapter = adapter,
                lanNetworkProvider = provider,
                allowSubnetSweep = false,
                onFlushProbed = { _, _ -> mutateCount.incrementAndGet() },
                onAllOffline = { vpnOn ->
                    state = state.copy(isOffline = true, isVpnActive = vpnOn)
                    offlineDetectedMs.compareAndSet(-1L, (System.nanoTime() - tA0) / 1_000_000L)
                },
                onRecoverMissing = { missingIds, allowSweep ->
                    assertFalse("Silent startup sync MUST pass allowSubnetSweep=false", allowSweep)
                    val disc = adapter.discoverWithPilots(
                        timeoutMs = 250,
                        targetMacs = devices.filter { it.id in missingIds }.map { it.macAddress }.toSet(),
                        enrichMetadata = false,
                        allowSubnetSweep = allowSweep,
                    )
                    val byMac = disc.associateBy { it.device.macAddress.lowercase() }
                    val (nextState, rec) = WickRepository.applyRecoveredWizDevices(state, missingIds, byMac)
                    if (nextState != null) mutateCount.incrementAndGet()
                    rec
                },
                onApplyRecovered = { _, _ -> mutateCount.incrementAndGet() },
            )
            val afterOfflineMs = offlineDetectedMs.get().toDouble()

            assertTrue("Should detect offline state", state.isOffline)
            assertTrue("Cold-start offline detection MUST be < 500ms (was %.1fms)".format(afterOfflineMs), afterOfflineMs < 500.0)
            assertEquals("Zero /24 unsolicited sweep packets on silent startup sync", 0, cluster.sweepSentinelPackets.get())
            assertEquals("Zero mutate() writes when all offline & nothing recovered", 0, mutateCount.get())

            println(
                (
                    "[BENCH][All-Offline Foreign Wi-Fi 10 bulbs] " +
                        "offline detection: %.1fms (%d sockets, sweep=%d) -> %.1fms (%d sockets, sweep=%d, %.1fx)"
                    ).format(
                    beforeOfflineMs,
                    beforeSockets.get(),
                    beforeSweepPackets,
                    afterOfflineMs,
                    afterSockets.get(),
                    cluster.sweepSentinelPackets.get(),
                    beforeOfflineMs / afterOfflineMs,
                ),
            )
        }
    }

    // ==================== 5. CORRECTNESS & EDGE CASES (ZERO NO-OP MUTATE, DHCP PILOT REUSE, PASS 2 SWEEP, VPN FALLBACK) ====================

    @Test
    fun verifyEdgeCases_noOpMutateSkip_dhcpPilotReuse_subnetSweep_andVpnFallback() = runBlocking {
        // (a) Zero no-op mutate() on unchanged poll (even with minor RSSI jitter)
        val device = LightDevice(
            id = "d1",
            name = "Ceiling",
            room = "Bedroom",
            brand = "WiZ",
            protocol = ProtocolKind.WIZ_UDP,
            form = LampForm.CEILING_DOWNLIGHT,
            ipAddress = "127.0.0.10",
            macAddress = "a8bb50112233",
            isOn = true,
            brightness = 70,
            kelvin = 3000,
            rgb = null,
            isReachable = true,
            rssiDbm = -55,
        )
        val syncedState = RoomState(
            devices = listOf(device),
            power = true,
            brightness = 70,
            kelvin = 3000,
            activeRgb = null,
            isOffline = false,
            isVpnActive = false,
            widgetLinkState = WidgetLinkState.SYNCED,
        )
        val unchangedReply = mapOf("d1" to LightCommand(power = true, brightness = 70, kelvin = 3000, rssiDbm = -56))
        assertNull(
            "Unchanged poll must return null to skip mutate()",
            WickRepository.applyProbedLiveState(syncedState, unchangedReply, vpnOn = false),
        )
        val changedBrightness = mapOf("d1" to LightCommand(power = true, brightness = 45, kelvin = 3000))
        val updated = WickRepository.applyProbedLiveState(syncedState, changedBrightness, vpnOn = false)
        assertNotNull("Brightness change must produce updated RoomState", updated)
        assertEquals(45, updated!!.brightness)
        assertEquals(45, updated.devices.first().brightness)

        // (b) DHCP recovery reuses live getPilot directly (0 follow-up queryState calls!) and preserves brightness/kelvin when OFF
        val newIpBulb = MockBulbSpec(
            id = "d-dhcp",
            ip = "127.0.0.161",
            mac = "a8bb50dd0001",
            isOn = false, // OFF -> getPilot omits dimming & temp
            brightness = null,
            kelvin = null,
            rssi = -61,
            rttMs = 3,
        )
        LoopbackWizCluster(listOf(newIpBulb)).use { cluster ->
            val staleDevice = LightDevice(
                id = "d-dhcp",
                name = "Desk",
                room = "Bedroom",
                brand = "WiZ",
                protocol = ProtocolKind.WIZ_UDP,
                form = LampForm.BEDSIDE_LAMP,
                ipAddress = "127.0.0.160", // Stale old DHCP IP
                macAddress = "a8bb50dd0001",
                isOn = true,
                brightness = 84,
                kelvin = 2600,
            )
            var state = RoomState(devices = listOf(staleDevice), power = true, brightness = 84, kelvin = 2600)
            val provider = CountingNetworkProvider(cluster.broadcastTargets())
            val adapter = createAdapter(cluster, provider, AtomicInteger(0))

            val discovered = adapter.discoverWithPilots(
                timeoutMs = 900,
                targetMacs = setOf("a8bb50dd0001"),
                enrichMetadata = false,
                allowSubnetSweep = false,
            )
            val pilotQueriesAfterDiscover = cluster.pilotQueryCount.get()
            val (nextState, recovered) = WickRepository.applyRecoveredWizDevices(
                current = state,
                failedDeviceIds = setOf("d-dhcp"),
                discoveredByMac = discovered.associateBy { it.device.macAddress.lowercase() },
            )
            assertNotNull(nextState)
            assertEquals(1, recovered.size)
            val healed = nextState!!.devices.first()
            assertEquals("127.0.0.161", healed.ipAddress)
            assertEquals(false, healed.isOn)
            assertEquals("Saved brightness must be preserved when recovered bulb is OFF", 84, healed.brightness)
            assertEquals("Saved kelvin must be preserved when recovered bulb is OFF", 2600, healed.kelvin)
            assertEquals(-61, healed.rssiDbm)
            assertEquals("No extra queryState RPC after discover()", pilotQueriesAfterDiscover, cluster.pilotQueryCount.get())
            assertEquals("Zero Pass 3 RPCs when enrichMetadata=false", 0, cluster.sysConfigQueryCount.get())
            assertEquals("Zero Pass 3 RPCs when enrichMetadata=false", 0, cluster.modelConfigQueryCount.get())
        }

        // (c) Explicit allowSubnetSweep=true finds broadcast-blocked bulb via Pass 2 with targeted early exit
        val unicastOnlyBulb = MockBulbSpec(
            id = "d-unicast",
            ip = "127.0.0.165",
            mac = "a8bb50ee0001",
            dropBroadcast = true,
            rttMs = 3,
        )
        LoopbackWizCluster(listOf(unicastOnlyBulb)).use { cluster ->
            val provider = CountingNetworkProvider(broadcasts = emptyList(), subnetPrefix = "127.0.0")
            val adapter = createAdapter(cluster, provider, AtomicInteger(0))
            val t0 = System.nanoTime()
            val found = adapter.discover(
                timeoutMs = 150,
                targetMacs = setOf("a8bb50ee0001"),
                enrichMetadata = false,
                allowSubnetSweep = true,
            )
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            assertEquals(1, found.size)
            assertEquals("127.0.0.165", found.first().ipAddress)
            // Pass 1 (150ms clamped) + Pass 2 early exit (~5-30ms) should be well under 350ms (vs legacy 150+650+140=940ms)
            assertTrue("Pass 2 targeted exit should beat 350ms (was %.1fms)".format(elapsedMs), elapsedMs < 350.0)
        }

        // (d) VPN fallback works cleanly when isVpnActive=true and Wi-Fi bind fails, and is skipped when isVpnActive=false
        val vpnBulb = MockBulbSpec(id = "d-vpn", ip = "127.0.0.170", mac = "a8bb50ff0001", rttMs = 3)
        LoopbackWizCluster(listOf(vpnBulb)).use { cluster ->
            val devices = cluster.toLightDevices()
            val vpnSockets = AtomicInteger(0)
            val vpnProvider = CountingNetworkProvider(
                broadcasts = cluster.broadcastTargets(),
                wifiHandle = 99L,
                vpnActive = true,
                failWifiBind = true,
            )
            val vpnAdapter = createAdapter(cluster, vpnProvider, vpnSockets, commandTimeoutMs = 200)
            val res = vpnAdapter.queryStates(devices)
            assertNotNull("VPN unbound fallback should succeed", res["d-vpn"])
            assertEquals("Primary failed + 1 unbound fallback = 2 sockets", 2, vpnSockets.get())

            // When isVpnActive=false and bulb is offline, must NOT open a second unbound fallback socket
            val noVpnSockets = AtomicInteger(0)
            val noVpnProvider = CountingNetworkProvider(
                broadcasts = emptyList(),
                wifiHandle = 99L,
                vpnActive = false,
            )
            val noVpnAdapter = createAdapter(cluster, noVpnProvider, noVpnSockets, commandTimeoutMs = 120)
            val offlineRes = noVpnAdapter.queryStates(listOf(devices.first().copy(ipAddress = "127.0.0.171")))
            assertNull(offlineRes["d-vpn"])
            assertEquals("Non-VPN offline poll must use only 1 socket (no blind fallback)", 1, noVpnSockets.get())
        }
    }

    // ==================== 6. O(N^2) VS O(N) MICROBENCHMARKS (N = 100 & N = 200) ====================

    @Test
    fun benchmark05_onMergeAndFailedWizIds_vsLegacyQuadratic() {
        fun legacyMerge(currentDevices: List<LightDevice>, discovered: List<LightDevice>, activePlaceId: String): List<LightDevice> {
            val merged = currentDevices.filterNot { RoomState.isLegacyPlaceholder(it) }.toMutableList()
            discovered.forEach { rawFound ->
                val found = rawFound.copy(placeId = activePlaceId)
                val existingIdx = merged.indexOfFirst {
                    (found.macAddress.isNotBlank() && it.macAddress.equals(found.macAddress, ignoreCase = true)) ||
                        (it.placeId == activePlaceId && it.ipAddress == found.ipAddress)
                }
                if (existingIdx >= 0) {
                    val existing = merged[existingIdx]
                    merged[existingIdx] = existing.copy(
                        ipAddress = found.ipAddress,
                        macAddress = found.macAddress.ifBlank { existing.macAddress },
                        capability = if (found.capabilityDetected) found.capability else existing.capability,
                        minKelvin = if (found.kelvinRangeDetected) found.minKelvin else existing.minKelvin,
                        maxKelvin = if (found.kelvinRangeDetected) found.maxKelvin else existing.maxKelvin,
                        firmwareVersion = found.firmwareVersion.ifBlank { existing.firmwareVersion },
                        rssiDbm = found.rssiDbm ?: existing.rssiDbm,
                        isReachable = true,
                    )
                } else {
                    merged.add(found)
                }
            }
            return merged
        }

        fun legacyFailedWizIds(results: List<CommandResult>, targets: List<LightDevice>): Set<String> =
            results
                .filterNot { it.delivered }
                .map { it.deviceId }
                .filter { id ->
                    targets.any { it.id == id && it.protocol == ProtocolKind.WIZ_UDP && it.macAddress.isNotBlank() }
                }
                .toSet()

        for (n in listOf(100, 200)) {
            val existing = (1..n).map { i ->
                LightDevice(
                    id = "wiz-$i",
                    name = "Bulb $i",
                    room = "Room ${i % 10}",
                    brand = "WiZ",
                    protocol = ProtocolKind.WIZ_UDP,
                    form = LampForm.CEILING_DOWNLIGHT,
                    ipAddress = "192.168.${i / 200}.${(i % 200) + 1}",
                    placeId = PlaceItem.DEFAULT_ID,
                    macAddress = "a8bb50%06x".format(i),
                )
            }
            val discovered = (1..n).reversed().map { i ->
                LightDevice(
                    id = "wiz-disc-$i",
                    name = "WiZ Light $i",
                    room = "Bedroom",
                    brand = "WiZ",
                    protocol = ProtocolKind.WIZ_UDP,
                    form = LampForm.CEILING_DOWNLIGHT,
                    ipAddress = "192.168.${i / 200}.${(i % 200) + 1}",
                    placeId = PlaceItem.DEFAULT_ID,
                    macAddress = "A8BB50%06X".format(i),
                    rssiDbm = -50,
                )
            }
            val cmdResults = existing.mapIndexed { idx, d ->
                CommandResult(deviceId = d.id, delivered = idx % 2 == 0)
            }

            // Correctness equivalence check
            assertEquals(
                legacyMerge(existing, discovered, PlaceItem.DEFAULT_ID),
                WickRepository.mergeDiscoveredDevices(existing, discovered, PlaceItem.DEFAULT_ID),
            )
            assertEquals(
                legacyFailedWizIds(cmdResults, existing),
                WickRepository.findRecoverableWizIds(cmdResults, existing),
            )

            // Warmup JIT
            repeat(50) {
                legacyMerge(existing, discovered, PlaceItem.DEFAULT_ID)
                WickRepository.mergeDiscoveredDevices(existing, discovered, PlaceItem.DEFAULT_ID)
                legacyFailedWizIds(cmdResults, existing)
                WickRepository.findRecoverableWizIds(cmdResults, existing)
            }

            val iters = 200
            val tMergeBefore = System.nanoTime()
            repeat(iters) { legacyMerge(existing, discovered, PlaceItem.DEFAULT_ID) }
            val mergeBeforeUs = (System.nanoTime() - tMergeBefore) / (iters * 1_000.0)

            val tMergeAfter = System.nanoTime()
            repeat(iters) { WickRepository.mergeDiscoveredDevices(existing, discovered, PlaceItem.DEFAULT_ID) }
            val mergeAfterUs = (System.nanoTime() - tMergeAfter) / (iters * 1_000.0)

            val tFailBefore = System.nanoTime()
            repeat(iters) { legacyFailedWizIds(cmdResults, existing) }
            val failBeforeUs = (System.nanoTime() - tFailBefore) / (iters * 1_000.0)

            val tFailAfter = System.nanoTime()
            repeat(iters) { WickRepository.findRecoverableWizIds(cmdResults, existing) }
            val failAfterUs = (System.nanoTime() - tFailAfter) / (iters * 1_000.0)

            assertTrue("O(N) merge must beat O(N^2) at N=$n", mergeAfterUs < mergeBeforeUs)
            assertTrue("O(N) failedWizIds must beat O(N^2) at N=$n", failAfterUs < failBeforeUs)

            println(
                (
                    "[BENCH][O(N^2) -> O(N) at N=$n] " +
                        "mergeDiscoveredDevices: %.1fus -> %.1fus (%.1fx) | " +
                        "findRecoverableWizIds: %.1fus -> %.1fus (%.1fx)"
                    ).format(
                    mergeBeforeUs,
                    mergeAfterUs,
                    mergeBeforeUs / mergeAfterUs,
                    failBeforeUs,
                    failAfterUs,
                    failBeforeUs / failAfterUs,
                ),
            )
        }
    }
}
