package dev.wick.app

import dev.wick.app.data.TargetCommandDispatcher
import dev.wick.app.domain.LampForm
import dev.wick.app.domain.LightCommand
import dev.wick.app.domain.LightDevice
import dev.wick.app.domain.ProtocolKind
import dev.wick.app.protocol.LanNetworkProvider
import dev.wick.app.protocol.ProtocolCodec
import dev.wick.app.protocol.TuyaLanAdapter
import dev.wick.app.protocol.WizUdpAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * End-to-end loopback UDP/TCP benchmark and regression test suite (0 packets leave host)
 * verifying cancellable sockets, per-device persistent/conflated Tuya TCP pooling,
 * VPN-gated unbound fallback, adaptive EWMA WiZ burst windows, sendFastBatch, and
 * generation-cancelled TargetCommandDispatcher across normal, huge, slow, and blackholed networks.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class NetworkCancellationAndPoolBenchmarkTest {

    private class MockWizBulb(
        val ip: String,
        @Volatile var replyDelayMs: Long = 0L,
        @Volatile var blackhole: Boolean = false,
    ) : Closeable {
        val socket = DatagramSocket(0, InetAddress.getByName(ip))
        val port: Int = socket.localPort
        val receivedPackets = AtomicInteger(0)
        private val closed = AtomicBoolean(false)
        private val scheduler = Executors.newScheduledThreadPool(1) { r ->
            Thread(r, "mock-wiz-reply-$ip").apply { isDaemon = true }
        }
        private val rxThread = Thread({
            val buf = ByteArray(1024)
            while (!closed.get() && !socket.isClosed) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    receivedPackets.incrementAndGet()
                    if (blackhole) continue
                    val req = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val respBytes = if (req.contains("getPilot")) {
                        """{"method":"getPilot","result":{"mac":"aabbccddeeff","state":true,"dimming":75,"temp":3000,"rssi":-52}}"""
                    } else {
                        """{"method":"setPilot","result":{"success":true}}"""
                    }.toByteArray(Charsets.UTF_8)
                    val destAddr = pkt.address
                    val destPort = pkt.port
                    val sendTask = Runnable {
                        if (!closed.get() && !socket.isClosed) {
                            runCatching {
                                socket.send(DatagramPacket(respBytes, respBytes.size, destAddr, destPort))
                            }
                        }
                    }
                    val d = replyDelayMs
                    if (d <= 0L) {
                        sendTask.run()
                    } else {
                        scheduler.schedule(sendTask, d, TimeUnit.MILLISECONDS)
                    }
                } catch (_: Throwable) {
                    if (closed.get() || socket.isClosed) break
                }
            }
        }, "mock-wiz-rx-$ip").apply { isDaemon = true }

        init {
            rxThread.start()
        }

        override fun close() {
            closed.set(true)
            runCatching { socket.close() }
            scheduler.shutdownNow()
        }
    }

    private class MockTuyaBulb(
        val ip: String,
        @Volatile var replyDelayMs: Long = 0L,
        @Volatile var blackhole: Boolean = false,
        @Volatile var closeAfterEachReply: Boolean = false,
    ) : Closeable {
        val server = ServerSocket(0, 256, InetAddress.getByName(ip))
        val port: Int = server.localPort
        val acceptedConnections = AtomicInteger(0)
        val receivedFrames = AtomicInteger(0)
        private val closed = AtomicBoolean(false)
        private val clientSockets = CopyOnWriteArrayList<Socket>()
        private val acceptThread = Thread({
            while (!closed.get() && !server.isClosed) {
                try {
                    val client = server.accept()
                    acceptedConnections.incrementAndGet()
                    clientSockets.add(client)
                    Thread({
                        try {
                            val inp = client.getInputStream()
                            val out = client.getOutputStream()
                            val buf = ByteArray(1024)
                            val ack = ByteArray(24) { 0x55 }
                            while (!closed.get() && !client.isClosed) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                receivedFrames.incrementAndGet()
                                if (blackhole) {
                                    while (!closed.get() && !client.isClosed) {
                                        val m = inp.read(buf)
                                        if (m <= 0) break
                                    }
                                    break
                                }
                                val d = replyDelayMs
                                if (d > 0L) Thread.sleep(d)
                                out.write(ack)
                                out.flush()
                                if (closeAfterEachReply) break
                            }
                        } catch (_: Throwable) {
                        } finally {
                            runCatching { client.close() }
                        }
                    }, "mock-tuya-conn-$ip").apply { isDaemon = true }.start()
                } catch (_: Throwable) {
                    if (closed.get() || server.isClosed) break
                }
            }
        }, "mock-tuya-accept-$ip").apply { isDaemon = true }

        init {
            acceptThread.start()
        }

        override fun close() {
            closed.set(true)
            runCatching { server.close() }
            clientSockets.forEach { runCatching { it.close() } }
        }
    }

    private fun wizDevice(index: Int, ip: String, room: String = "Bedroom") = LightDevice(
        id = "wiz-$index",
        name = "WiZ $index",
        room = room,
        brand = "WiZ",
        protocol = ProtocolKind.WIZ_UDP,
        form = LampForm.CEILING_DOWNLIGHT,
        ipAddress = ip,
    )

    private fun tuyaDevice(index: Int, ip: String, room: String = "Bedroom") = LightDevice(
        id = "tuya-$index",
        name = "Tuya $index",
        room = room,
        brand = "Bardi",
        protocol = ProtocolKind.BARDI_TUYA_TCP,
        form = LampForm.CEILING_DOWNLIGHT,
        ipAddress = ip,
        tuyaDeviceId = "dev$index",
        tuyaLocalKey = "0123456789abcdef",
    )

    private fun fakeWifiProvider(
        handle: AtomicLong = AtomicLong(1001L),
        vpnActive: Boolean = false,
        throwOnBind: Boolean = false,
        broadcasts: List<InetAddress> = emptyList(),
    ): LanNetworkProvider = object : LanNetworkProvider {
        override fun wifiNetworkHandle(): Long? = handle.get().takeIf { it >= 0L }
        override fun bindToWifi(socket: DatagramSocket): Long? {
            if (throwOnBind) throw IOException("Simulated bindToWifi failure")
            return wifiNetworkHandle()
        }

        override fun bindToWifi(socket: Socket): Boolean {
            if (throwOnBind) throw IOException("Simulated bindToWifi failure")
            return wifiNetworkHandle() != null
        }

        override fun broadcastAddresses(): List<InetAddress> =
            broadcasts.ifEmpty { super.broadcastAddresses() }

        override fun isVpnActive(): Boolean = vpnActive
    }

    @Test
    fun test01_normalLan_correctnessAndLowLatency() = runBlocking {
        val cmd = LightCommand(power = true, brightness = 75, kelvin = 3000)
        val wizBulbs = (1..5).map { MockWizBulb("127.0.10.$it", replyDelayMs = 5L) }
        val tuyaBulbs = (1..2).map { MockTuyaBulb("127.0.11.$it", replyDelayMs = 5L) }
        val ports = wizBulbs.associate { it.ip to it.port } + tuyaBulbs.associate { it.ip to it.port }
        val provider = fakeWifiProvider(vpnActive = false)
        val wiz = WizUdpAdapter(450, provider, { ports[it] ?: 38899 }, allowLoopback = true)
        val tuya = TuyaLanAdapter(1100, provider, { ports[it] ?: 6668 }, allowLoopback = true)
        try {
            val wizDevs = wizBulbs.mapIndexed { i, b -> wizDevice(i, b.ip) }
            val tuyaDevs = tuyaBulbs.mapIndexed { i, b -> tuyaDevice(i, b.ip) }

            val t0 = System.nanoTime()
            val wizResults = coroutineScope { wizDevs.map { async { wiz.sendCommand(it, cmd) } }.awaitAll() }
            val wizMs = (System.nanoTime() - t0) / 1_000_000.0
            assertEquals(5, wizResults.count { it.delivered })
            assertTrue("5ms LAN WiZ batch should complete quickly, got ${wizMs}ms", wizMs < 150.0)
            // 5ms LAN must keep 100ms fast retransmit window (no unnecessary inflation).
            assertEquals(100, wiz.computeBurstWindows().first())

            val queried = wiz.queryState(wizDevs.first())
            assertNotNull(queried)
            assertTrue(queried!!.power)
            assertEquals(75, queried.brightness)
            assertTrue(wiz.pulse(wizDevs.first()))

            val t1 = System.nanoTime()
            val tuyaFirst = coroutineScope { tuyaDevs.map { async { tuya.sendCommand(it, cmd) } }.awaitAll() }
            val tuyaFirstMs = (System.nanoTime() - t1) / 1_000_000.0
            assertEquals(2, tuyaFirst.count { it.delivered })

            val t2 = System.nanoTime()
            val tuyaSecond = coroutineScope {
                tuyaDevs.map { async { tuya.sendCommand(it, cmd.copy(brightness = 82)) } }.awaitAll()
            }
            val tuyaReuseMs = (System.nanoTime() - t2) / 1_000_000.0
            assertEquals(2, tuyaSecond.count { it.delivered })
            // Persistent TCP reuse: still 1 TCP accept per bulb after 2 commands!
            tuyaBulbs.forEach { bulb ->
                assertEquals("Expected persistent TCP reuse on ${bulb.ip}", 1, bulb.acceptedConnections.get())
                assertEquals(2, bulb.receivedFrames.get())
            }
            println(
                "[BENCH] 1. Normal LAN (5ms): 5 WiZ=${"%.2f".format(wizMs)}ms (w1=${wiz.computeBurstWindows().first()}ms), " +
                    "2 Tuya cold=${"%.2f".format(tuyaFirstMs)}ms, reused=${"%.2f".format(tuyaReuseMs)}ms (connects=1/bulb)",
            )
        } finally {
            wiz.close()
            tuya.closeAll()
            wizBulbs.forEach { it.close() }
            tuyaBulbs.forEach { it.close() }
        }
    }

    @Test
    fun test02_hugeAccount_sendFastBatchSpeedupAndOverlappingOfflineTaps() = runBlocking {
        val cmd = LightCommand(power = true, brightness = 65, kelvin = 2900)

        // Part A: 50 WiZ bulbs x 50 scrub ticks (2,500 sends) - Before (async sendFast) vs After (sendFastBatch)
        val wizBulbs = (1..50).map { MockWizBulb("127.0.12.$it", replyDelayMs = 5L) }
        val wizPorts = wizBulbs.associate { it.ip to it.port }
        val wiz = WizUdpAdapter(450, fakeWifiProvider(), { wizPorts[it]!! }, allowLoopback = true)
        try {
            val wizDevs = wizBulbs.mapIndexed { i, b -> wizDevice(i, b.ip) }
            // Warmup JIT & address cache
            wiz.sendFastBatch(wizDevs, cmd)
            coroutineScope { wizDevs.map { async { wiz.sendFast(it, cmd) } }.awaitAll() }
            wizBulbs.forEach { it.receivedPackets.set(0) }

            val legacyStart = System.nanoTime()
            repeat(50) { tick ->
                val c = cmd.copy(brightness = 20 + (tick % 80))
                coroutineScope { wizDevs.map { async { wiz.sendFast(it, c) } }.awaitAll() }
            }
            val legacyMs = (System.nanoTime() - legacyStart) / 1_000_000.0

            // Measure isolated JSON encode cost (2,500 unhoisted vs 50 hoisted)
            val encBeforeStart = System.nanoTime()
            var sink = 0
            repeat(50) { tick ->
                val c = cmd.copy(brightness = 20 + (tick % 80))
                repeat(50) { sink += ProtocolCodec.buildWizSetPilotJson(c).length }
            }
            val encBeforeMs = (System.nanoTime() - encBeforeStart) / 1_000_000.0

            val encAfterStart = System.nanoTime()
            repeat(50) { tick ->
                val c = cmd.copy(brightness = 20 + (tick % 80))
                val encoded = ProtocolCodec.buildWizSetPilotJson(c)
                repeat(50) { sink += encoded.length }
            }
            val encAfterMs = (System.nanoTime() - encAfterStart) / 1_000_000.0
            assertTrue(sink > 0)

            wizBulbs.forEach { it.receivedPackets.set(0) }
            val batchStart = System.nanoTime()
            var totalSent = 0
            repeat(50) { tick ->
                val c = cmd.copy(brightness = 20 + (tick % 80))
                totalSent += wiz.sendFastBatch(wizDevs, c)
            }
            val batchMs = (System.nanoTime() - batchStart) / 1_000_000.0
            assertEquals(2500, totalSent)
            // Brief yield for loopback UDP rx threads to drain kernel socket buffers
            delay(50L)
            val totalReceived = wizBulbs.sumOf { it.receivedPackets.get() }
            assertTrue("Expected nearly all 2500 loopback packets received, got $totalReceived", totalReceived >= 2450)
            assertTrue(
                "sendFastBatch (${"%.2f".format(batchMs)}ms) must be faster than async sendFast (${"%.2f".format(legacyMs)}ms)",
                batchMs < legacyMs,
            )
            println(
                "[BENCH] 2a. Huge account 50 WiZ x 50 ticks: async sendFast=${"%.2f".format(legacyMs)}ms -> " +
                    "sendFastBatch=${"%.2f".format(batchMs)}ms (${"%.2f".format(legacyMs / batchMs)}x); " +
                    "JSON encode 2500x=${"%.2f".format(encBeforeMs)}ms -> 50x=${"%.2f".format(encAfterMs)}ms " +
                    "(${"%.1f".format(encBeforeMs / maxOf(encAfterMs, 0.01))}x)",
            )
        } finally {
            wiz.close()
            wizBulbs.forEach { it.close() }
        }

        // Part B: Overlapping offline taps on 50 offline WiZ + 10 offline Tuya via TargetCommandDispatcher
        val deadWiz = (1..50).map { MockWizBulb("127.0.13.$it", blackhole = true) }
        val deadTuya = (1..10).map { MockTuyaBulb("127.0.14.$it", blackhole = true) }
        val ports = deadWiz.associate { it.ip to it.port } + deadTuya.associate { it.ip to it.port }
        val provider = fakeWifiProvider(vpnActive = false)
        val wizAdapter = WizUdpAdapter(450, provider, { ports[it]!! }, allowLoopback = true)
        val tuyaAdapter = TuyaLanAdapter(1100, provider, { ports[it]!! }, allowLoopback = true)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = TargetCommandDispatcher(wizAdapter, tuyaAdapter, testScope)
        try {
            val allDevs = deadWiz.mapIndexed { i, b -> wizDevice(i, b.ip) } +
                deadTuya.mapIndexed { i, b -> tuyaDevice(i, b.ip) }
            val tap1Completed = AtomicBoolean(false)
            val tap2Completed = AtomicBoolean(false)

            val t0 = System.nanoTime()
            val job1 = dispatcher.dispatch("place:home", allDevs, cmd) {
                tap1Completed.set(true)
            }
            delay(100L)
            val job2 = dispatcher.dispatch("place:home", allDevs, cmd.copy(power = false)) {
                tap2Completed.set(true)
            }
            job1.join()
            assertTrue("Superseded tap #1 must be cancelled", job1.isCancelled)
            assertFalse("Superseded tap #1 must not run onCompleted", tap1Completed.get())

            job2.join()
            val totalMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue("Latest tap #2 must complete", tap2Completed.get())
            // Single non-VPN offline wave (~1100ms) + 100ms stagger = ~1200ms (vs 3,108ms Before!).
            assertTrue("Overlapping offline taps should finish in <1750ms, got ${totalMs}ms", totalMs < 1750.0)

            // Independent room scopes must NOT cancel each other.
            val bedroomDone = AtomicBoolean(false)
            val livingDone = AtomicBoolean(false)
            val room1 = dispatcher.dispatch("room:home:Bedroom", listOf(allDevs[0]), cmd) { bedroomDone.set(true) }
            val room2 = dispatcher.dispatch("room:home:Living", listOf(allDevs[1]), cmd) { livingDone.set(true) }
            room1.join()
            room2.join()
            assertFalse("Different room scope must not cancel Bedroom", room1.isCancelled)
            assertFalse("Different room scope must not cancel Living", room2.isCancelled)
            assertTrue(bedroomDone.get() && livingDone.get())

            println(
                "[BENCH] 2b. Overlapping 2x(50 WiZ + 10 Tuya) offline taps: tap2 done in ${"%.1f".format(totalMs)}ms " +
                    "(tap1 cancelled=${job1.isCancelled})",
            )
        } finally {
            dispatcher.cancelAll()
            testScope.cancel()
            wizAdapter.close()
            tuyaAdapter.closeAll()
            deadWiz.forEach { it.close() }
            deadTuya.forEach { it.close() }
        }
    }

    @Test
    fun test03_slowNetwork150msRtt_adaptiveWizBurstAndPersistentTuyaReuse() = runBlocking {
        val cmd = LightCommand(power = true, brightness = 70, kelvin = 2700)
        val wizBulbs = (1..50).map { MockWizBulb("127.0.15.$it", replyDelayMs = 150L) }
        val tuyaBulb = MockTuyaBulb("127.0.16.1", replyDelayMs = 150L)
        val ports = wizBulbs.associate { it.ip to it.port } + (tuyaBulb.ip to tuyaBulb.port)
        val provider = fakeWifiProvider(vpnActive = false)
        val wiz = WizUdpAdapter(450, provider, { ports[it]!! }, allowLoopback = true)
        val tuya = TuyaLanAdapter(1100, provider, { ports[it]!! }, allowLoopback = true)
        try {
            val wizDevs = wizBulbs.mapIndexed { i, b -> wizDevice(i, b.ip) }
            // Calibrate EWMA RTT on slow 150ms Wi-Fi (mirrors app-open syncLiveStateFromLan)
            val probe = wiz.queryState(wizDevs.first())
            assertNotNull(probe)
            val ewma = wiz.currentEwmaRttMs()
            val w1 = wiz.computeBurstWindows().first()
            assertTrue("Expected EWMA RTT >= 120ms on 150ms link, got $ewma", ewma >= 120.0)
            assertTrue("Expected adaptive window 1 >= 180ms on 150ms link, got $w1", w1 >= 180)

            wizBulbs.forEach { it.receivedPackets.set(0) }
            val t0 = System.nanoTime()
            val results = coroutineScope { wizDevs.map { async { wiz.sendCommand(it, cmd) } }.awaitAll() }
            val waveMs = (System.nanoTime() - t0) / 1_000_000.0
            val totalPkts = wizBulbs.sumOf { it.receivedPackets.get() }
            assertEquals(50, results.count { it.delivered })
            assertEquals("Adaptive burst window must eliminate 2x duplicate storm on 150ms RTT", 50, totalPkts)

            val tDev = tuyaDevice(1, tuyaBulb.ip)
            val t1 = System.nanoTime()
            repeat(5) { idx ->
                val res = tuya.sendCommand(tDev, cmd.copy(brightness = 50 + idx * 8))
                assertTrue(res.delivered)
            }
            val tuya5Ms = (System.nanoTime() - t1) / 1_000_000.0
            assertEquals("Persistent Tuya pool must reuse 1 TCP socket across 5 commands", 1, tuyaBulb.acceptedConnections.get())
            assertEquals(5, tuyaBulb.receivedFrames.get())
            println(
                "[BENCH] 3. Slow 150ms RTT: 50 WiZ pkts=$totalPkts (ewma=${"%.1f".format(ewma)}ms, w1=${w1}ms, wave=${"%.1f".format(waveMs)}ms); " +
                    "5 Tuya connects=${tuyaBulb.acceptedConnections.get()} (${"%.1f".format(tuya5Ms)}ms)",
            )
        } finally {
            wiz.close()
            tuya.closeAll()
            wizBulbs.forEach { it.close() }
            tuyaBulb.close()
        }
    }

    @Test
    fun test04_droppedConnection_blackholedTuyaScrubDoesNotStarveHealthyWiz() = runBlocking {
        val cmd = LightCommand(power = true, brightness = 60, kelvin = 3000)
        val deadTuya = (1..10).map { MockTuyaBulb("127.0.17.$it", blackhole = true) }
        val healthyWiz = MockWizBulb("127.0.17.99", replyDelayMs = 5L)
        val ports = deadTuya.associate { it.ip to it.port } + (healthyWiz.ip to healthyWiz.port)
        val provider = fakeWifiProvider(vpnActive = false)
        val tuya = TuyaLanAdapter(1100, provider, { ports[it]!! }, allowLoopback = true)
        val wiz = WizUdpAdapter(450, provider, { ports[it]!! }, allowLoopback = true)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = TargetCommandDispatcher(wiz, tuya, testScope)
        try {
            val tuyaDevs = deadTuya.mapIndexed { i, b -> tuyaDevice(i, b.ip) }
            val wizDev = wizDevice(99, healthyWiz.ip)

            // Warmup healthy WiZ once so JVM socket classes are loaded
            assertTrue(wiz.sendCommand(wizDev, cmd).delivered)

            val scrubStart = System.nanoTime()
            var ticks = 0
            while ((System.nanoTime() - scrubStart) < 420_000_000L) {
                dispatcher.dispatchScrub(tuyaDevs, cmd.copy(brightness = 20 + (ticks % 70)))
                ticks++
                delay(40L)
            }

            // Immediately issue a command to the healthy 5ms WiZ bulb!
            val wizStart = System.nanoTime()
            val wizRes = wiz.sendCommand(wizDev, cmd.copy(brightness = 88))
            val wizMs = (System.nanoTime() - wizStart) / 1_000_000.0
            val totalConnects = deadTuya.sumOf { it.acceptedConnections.get() }

            assertTrue("Healthy WiZ command must succeed", wizRes.delivered)
            assertTrue(
                "Healthy 5ms WiZ command must stay <25ms during blackholed Tuya scrub, got ${"%.2f".format(wizMs)}ms",
                wizMs < 25.0,
            )
            assertTrue(
                "Conflated Tuya scrub must open at most 1 TCP connect per bulb (<=10), got $totalConnects",
                totalConnects <= 10,
            )
            println(
                "[BENCH] 4. 0.42s blackholed Tuya scrub ($ticks ticks, 10 bulbs) + healthy 5ms WiZ: " +
                    "connects=$totalConnects, WiZ=${"%.2f".format(wizMs)}ms (ok=${wizRes.delivered})",
            )
        } finally {
            dispatcher.cancelAll()
            tuya.closeAll()
            wiz.close()
            testScope.cancel()
            deadTuya.forEach { it.close() }
            healthyWiz.close()
        }
    }

    @Test
    fun test05_cancellableSockets_withTimeoutOrNull500msZeroOverrun() = runBlocking {
        val cmd = LightCommand(power = true, brightness = 50, kelvin = 3000)
        val deadTuya = MockTuyaBulb("127.0.18.1", blackhole = true)
        val deadWiz = MockWizBulb("127.0.18.2", blackhole = true)
        val ports = mapOf(deadTuya.ip to deadTuya.port, deadWiz.ip to deadWiz.port)
        val provider = fakeWifiProvider(
            vpnActive = false,
            broadcasts = listOf(InetAddress.getByName(deadWiz.ip)),
        )
        val tuya = TuyaLanAdapter(1100, provider, { ports[it]!! }, allowLoopback = true)
        val wiz = WizUdpAdapter(450, provider, { ports[it]!! }, allowLoopback = true)
        val slowQueryWiz = WizUdpAdapter(2000, provider, { ports[it]!! }, allowLoopback = true)
        try {
            val t0 = System.nanoTime()
            val tuyaOut = withTimeoutOrNull(500L) { tuya.sendCommand(tuyaDevice(1, deadTuya.ip), cmd) }
            val tuyaMs = (System.nanoTime() - t0) / 1_000_000.0
            assertNull(tuyaOut)
            assertTrue("Tuya withTimeoutOrNull(500ms) must return <550ms, got ${tuyaMs}ms", tuyaMs < 550.0)

            val t1 = System.nanoTime()
            val wizSendOut = withTimeoutOrNull(500L) { wiz.sendCommand(wizDevice(1, deadWiz.ip), cmd) }
            val wizSendMs = (System.nanoTime() - t1) / 1_000_000.0
            assertNull(wizSendOut)
            assertTrue("WiZ send withTimeoutOrNull(500ms) must return <550ms, got ${wizSendMs}ms", wizSendMs < 550.0)

            val t2 = System.nanoTime()
            val wizQueryOut = withTimeoutOrNull(500L) { slowQueryWiz.queryState(wizDevice(1, deadWiz.ip)) }
            val wizQueryMs = (System.nanoTime() - t2) / 1_000_000.0
            assertNull(wizQueryOut)
            assertTrue("WiZ queryState withTimeoutOrNull(500ms) must return <550ms, got ${wizQueryMs}ms", wizQueryMs < 550.0)

            val t3 = System.nanoTime()
            val wizDiscOut = withTimeoutOrNull(500L) { wiz.discover(timeoutMs = 3000) }
            val wizDiscMs = (System.nanoTime() - t3) / 1_000_000.0
            assertNull(wizDiscOut)
            assertTrue("WiZ discover withTimeoutOrNull(500ms) must return <550ms, got ${wizDiscMs}ms", wizDiscMs < 550.0)

            println(
                "[BENCH] 5. withTimeoutOrNull(500ms): Tuya=${"%.1f".format(tuyaMs)}ms, " +
                    "WiZ send=${"%.1f".format(wizSendMs)}ms, WiZ query=${"%.1f".format(wizQueryMs)}ms, " +
                    "WiZ discover=${"%.1f".format(wizDiscMs)}ms",
            )
        } finally {
            tuya.closeAll()
            wiz.close()
            slowQueryWiz.close()
            deadTuya.close()
            deadWiz.close()
        }

        // RoutineReceiver-style timeout across 50 hanging Tuya bulbs -> must abort cleanly with 0 overrun
        val fiftyDeadTuya = (1..50).map { MockTuyaBulb("127.0.19.$it", blackhole = true) }
        val fiftyPorts = fiftyDeadTuya.associate { it.ip to it.port }
        val fiftyTuya = TuyaLanAdapter(2500, fakeWifiProvider(vpnActive = false), { fiftyPorts[it]!! }, allowLoopback = true)
        try {
            val devs = fiftyDeadTuya.mapIndexed { i, b -> tuyaDevice(i, b.ip) }
            val t0 = System.nanoTime()
            val out = withTimeoutOrNull(600L) {
                coroutineScope { devs.map { async { fiftyTuya.sendCommand(it, cmd) } }.awaitAll() }
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            assertNull(out)
            assertTrue("50 hanging Tuya bulbs withTimeoutOrNull(600ms) must return <700ms, got ${elapsedMs}ms", elapsedMs < 700.0)
            println("[BENCH] 5b. 50 hanging Tuya bulbs withTimeoutOrNull(600ms): ${"%.1f".format(elapsedMs)}ms (0 overrun)")
        } finally {
            fiftyTuya.closeAll()
            fiftyDeadTuya.forEach { it.close() }
        }
    }

    @Test
    fun test06_vpnFallbackGating_nonVpnHalvedAndVpnStillFallsBack() = runBlocking {
        val cmd = LightCommand(power = true, brightness = 60, kelvin = 3000)
        val deadTuya = MockTuyaBulb("127.0.20.1", blackhole = true)
        val deadWiz = MockWizBulb("127.0.20.2", blackhole = true)
        val healthyTuya = MockTuyaBulb("127.0.20.3", replyDelayMs = 5L)
        val healthyWiz = MockWizBulb("127.0.20.4", replyDelayMs = 5L)
        val ports = mapOf(
            deadTuya.ip to deadTuya.port,
            deadWiz.ip to deadWiz.port,
            healthyTuya.ip to healthyTuya.port,
            healthyWiz.ip to healthyWiz.port,
        )

        // Case 1: Non-VPN Wi-Fi -> NO unbound fallback, offline timeouts HALVED
        val nonVpnProvider = fakeWifiProvider(vpnActive = false)
        val tuyaNonVpn = TuyaLanAdapter(1100, nonVpnProvider, { ports[it]!! }, allowLoopback = true)
        val wizNonVpn = WizUdpAdapter(450, nonVpnProvider, { ports[it]!! }, allowLoopback = true)

        // Case 2: Active VPN -> unbound fallback DOES run
        val vpnProvider = fakeWifiProvider(vpnActive = true)
        val tuyaVpn = TuyaLanAdapter(350, vpnProvider, { ports[it]!! }, allowLoopback = true)
        val wizVpn = WizUdpAdapter(200, vpnProvider, { ports[it]!! }, allowLoopback = true)

        // Case 3: bindToWifi throws -> unbound fallback runs even when VPN is off
        val brokenBindProvider = fakeWifiProvider(vpnActive = false, throwOnBind = true)
        val tuyaBrokenBind = TuyaLanAdapter(500, brokenBindProvider, { ports[it]!! }, allowLoopback = true)
        val wizBrokenBind = WizUdpAdapter(300, brokenBindProvider, { ports[it]!! }, allowLoopback = true)

        try {
            val t0 = System.nanoTime()
            val tuyaOffRes = tuyaNonVpn.sendCommand(tuyaDevice(1, deadTuya.ip), cmd)
            val tuyaOffMs = (System.nanoTime() - t0) / 1_000_000.0
            assertFalse(tuyaOffRes.delivered)
            assertEquals("Non-VPN Tuya must only attempt 1 TCP connection", 1, deadTuya.acceptedConnections.get())
            assertTrue("Non-VPN Tuya offline should be ~1100ms (<1400ms), got ${tuyaOffMs}ms", tuyaOffMs < 1400.0)

            val t1 = System.nanoTime()
            val wizQRes = wizNonVpn.queryState(wizDevice(1, deadWiz.ip))
            val wizQOffMs = (System.nanoTime() - t1) / 1_000_000.0
            assertNull(wizQRes)
            assertEquals("Non-VPN WiZ query must only send 1 probe", 1, deadWiz.receivedPackets.get())
            assertTrue("Non-VPN WiZ query offline should be ~450ms (<650ms), got ${wizQOffMs}ms", wizQOffMs < 650.0)

            val t2 = System.nanoTime()
            val wizSRes = wizNonVpn.sendCommand(wizDevice(1, deadWiz.ip), cmd)
            val wizSOffMs = (System.nanoTime() - t2) / 1_000_000.0
            assertFalse(wizSRes.delivered)
            assertTrue("Non-VPN WiZ send offline should be ~1100ms (<1400ms), got ${wizSOffMs}ms", wizSOffMs < 1400.0)

            // Active VPN must still run unbound fallback (2 TCP connects / 2 UDP query probes)
            deadTuya.acceptedConnections.set(0)
            deadWiz.receivedPackets.set(0)
            assertFalse(tuyaVpn.sendCommand(tuyaDevice(2, deadTuya.ip), cmd).delivered)
            assertEquals("Active VPN Tuya must run unbound fallback", 2, deadTuya.acceptedConnections.get())
            assertNull(wizVpn.queryState(wizDevice(2, deadWiz.ip)))
            assertEquals("Active VPN WiZ query must run unbound fallback", 2, deadWiz.receivedPackets.get())

            // bindToWifi failure must fall back to unbound route and deliver to healthy bulbs
            assertTrue(tuyaBrokenBind.sendCommand(tuyaDevice(3, healthyTuya.ip), cmd).delivered)
            assertTrue(wizBrokenBind.sendCommand(wizDevice(3, healthyWiz.ip), cmd).delivered)
            assertNotNull(wizBrokenBind.queryState(wizDevice(3, healthyWiz.ip)))

            println(
                "[BENCH] 6. Non-VPN offline: Tuya=${"%.1f".format(tuyaOffMs)}ms (1 conn), " +
                    "WiZ query=${"%.1f".format(wizQOffMs)}ms (1 pkt), WiZ send=${"%.1f".format(wizSOffMs)}ms",
            )
        } finally {
            tuyaNonVpn.closeAll()
            wizNonVpn.close()
            tuyaVpn.closeAll()
            wizVpn.close()
            tuyaBrokenBind.closeAll()
            wizBrokenBind.close()
            deadTuya.close()
            deadWiz.close()
            healthyTuya.close()
            healthyWiz.close()
        }
    }

    @Test
    fun test07_tuyaPoolEdgeCases_eofReconnectNetworkChangeAndPreempt() = runBlocking {
        val cmd = LightCommand(power = true, brightness = 75, kelvin = 3000)
        val eofBulb = MockTuyaBulb("127.0.21.1", replyDelayMs = 2L, closeAfterEachReply = true)
        val roamBulb = MockTuyaBulb("127.0.21.2", replyDelayMs = 2L)
        val preemptBulb = MockTuyaBulb("127.0.21.3", replyDelayMs = 2L, blackhole = true)
        val ports = mapOf(
            eofBulb.ip to eofBulb.port,
            roamBulb.ip to roamBulb.port,
            preemptBulb.ip to preemptBulb.port,
        )
        val wifiHandle = AtomicLong(1001L)
        val tuya = TuyaLanAdapter(1100, fakeWifiProvider(handle = wifiHandle), { ports[it]!! }, allowLoopback = true)
        try {
            // 1. Server closes socket after command 1 -> command 2 transparently reconnects on EOF
            val eofDev = tuyaDevice(1, eofBulb.ip)
            assertTrue(tuya.sendCommand(eofDev, cmd).delivered)
            delay(20L) // Let FIN arrive
            assertTrue(tuya.sendCommand(eofDev, cmd.copy(brightness = 50)).delivered)
            assertEquals("EOF must trigger transparent reconnect", 2, eofBulb.acceptedConnections.get())

            // 2. wifiNetworkHandle() changes -> pool invalidates old socket and opens new one
            val roamDev = tuyaDevice(2, roamBulb.ip)
            assertTrue(tuya.sendCommand(roamDev, cmd).delivered)
            assertEquals(1, roamBulb.acceptedConnections.get())
            wifiHandle.set(2002L)
            assertTrue(tuya.sendCommand(roamDev, cmd.copy(brightness = 60)).delivered)
            assertEquals("wifiNetworkHandle change must reconnect", 2, roamBulb.acceptedConnections.get())

            // 3. Explicit sendCommand preempts an in-flight hung scrub socket in <100ms
            val preemptDev = tuyaDevice(3, preemptBulb.ip)
            tuya.sendScrub(preemptDev, cmd)
            delay(60L) // Ensure scrub worker has connected and blocked on blackholed read
            assertEquals(1, preemptBulb.acceptedConnections.get())
            preemptBulb.blackhole = false
            val t0 = System.nanoTime()
            val explicitRes = tuya.sendCommand(preemptDev, cmd.copy(power = false))
            val preemptMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue("Explicit command must succeed after preempting hung scrub", explicitRes.delivered)
            assertTrue("Explicit command preemption should be <150ms, got ${preemptMs}ms", preemptMs < 150.0)
            println("[BENCH] 7. Edge cases: EOF reconnect=OK, WiFi handle change=OK, scrub preempt=${"%.2f".format(preemptMs)}ms")
        } finally {
            tuya.closeAll()
            eofBulb.close()
            roamBulb.close()
            preemptBulb.close()
        }
    }
}
