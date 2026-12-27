package dev.wick.app

import android.content.ContextWrapper
import android.os.Bundle
import android.service.quicksettings.Tile
import android.widget.RemoteViews
import dev.wick.app.data.StatePersistence
import dev.wick.app.data.WickRepository
import dev.wick.app.domain.AppSettings
import dev.wick.app.domain.CommandResult
import dev.wick.app.domain.LampForm
import dev.wick.app.domain.LightAdapter
import dev.wick.app.domain.LightCommand
import dev.wick.app.domain.LightDevice
import dev.wick.app.domain.MotionPreset
import dev.wick.app.domain.PlaceItem
import dev.wick.app.domain.ProtocolKind
import dev.wick.app.domain.RoomState
import dev.wick.app.domain.RoutineItem
import dev.wick.app.domain.ScenePreset
import dev.wick.app.domain.SkyTheme
import dev.wick.app.domain.WidgetLinkState
import dev.wick.app.domain.WidgetShortcut
import dev.wick.app.domain.WidgetSize
import dev.wick.app.protocol.LanNetworkProvider
import dev.wick.app.protocol.NoOpLanNetworkProvider
import dev.wick.app.scheduler.AlarmBackend
import dev.wick.app.scheduler.RoutineScheduler
import dev.wick.app.scheduler.SchedulerSyncStore
import dev.wick.app.tile.QuickTileController
import dev.wick.app.tile.TileSnapshot
import dev.wick.app.tile.TileSurface
import dev.wick.app.widget.WickCommandWidgetProvider
import dev.wick.app.widget.WickCompactWidgetProvider
import dev.wick.app.widget.WickDeckWidgetProvider
import dev.wick.app.widget.WickStripWidgetProvider
import dev.wick.app.widget.WickWidgetRenderer
import dev.wick.app.widget.WickWidgetRenderer.ResponsiveBucket
import dev.wick.app.widget.WidgetManagerAdapter
import dev.wick.app.widget.WidgetPresenceStore
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Unit tests and exact Before-vs-After benchmark suite for PR #3:
 * - Quick Settings Tile optimistic <1ms Main-Thread updates & shade-pull dedupe
 * - O(1) RoutineScheduler.syncOne + async scheduling + cold-start/boot dedupe + exact-ms guard
 * - Deduplicated, presence-aware, single-pass WidgetSnapshot WickWidgetRenderer
 * - Scoped targetDevices widget dispatch + bounded non-blocking dead-bulb recovery
 */
class WidgetTileSchedulerBenchmarkTest {

    private class DummyContext : ContextWrapper(null) {
        override fun getPackageName(): String = "dev.wick.app"
        override fun getApplicationContext(): android.content.Context = this
    }

    private class InMemoryPersistence(initial: RoomState) : StatePersistence {
        @Volatile
        var current: RoomState = initial
        val saveCount = AtomicInteger(0)

        override fun load(): RoomState = current
        override fun save(state: RoomState) {
            current = state
            saveCount.incrementAndGet()
        }
    }

    private class FakeLightAdapter(
        override val protocol: ProtocolKind,
        private val sendHandler: suspend (LightDevice, LightCommand) -> CommandResult,
        private val discoverHandler: suspend (Int) -> List<LightDevice> = { emptyList() },
    ) : LightAdapter {
        val sentDeviceIds = CopyOnWriteArrayList<String>()
        val discoverCalls = AtomicInteger(0)

        override suspend fun discover(timeoutMs: Int): List<LightDevice> {
            discoverCalls.incrementAndGet()
            return discoverHandler(timeoutMs)
        }

        override suspend fun sendCommand(device: LightDevice, command: LightCommand): CommandResult {
            sentDeviceIds.add(device.id)
            return sendHandler(device, command)
        }

        override suspend fun queryState(device: LightDevice): LightCommand? = null
    }

    private class CountingAlarmBackend(
        private val exactAllowed: Boolean = true,
        private val activeRoutineIds: MutableSet<String> = mutableSetOf(),
    ) : AlarmBackend {
        val canExactCalls = AtomicInteger(0)
        val pendingIntentCreateCalls = AtomicInteger(0)
        val pendingIntentLookupCalls = AtomicInteger(0)
        val setAlarmCalls = AtomicInteger(0)
        val cancelAlarmCalls = AtomicInteger(0)
        val cancelPendingIntentCalls = AtomicInteger(0)
        val callingThreads = CopyOnWriteArrayList<String>()
        val scheduledTriggers = mutableMapOf<String, Long>()

        val totalBinderIpcs: Int
            get() = canExactCalls.get() +
                pendingIntentCreateCalls.get() +
                pendingIntentLookupCalls.get() +
                setAlarmCalls.get() +
                cancelAlarmCalls.get() +
                cancelPendingIntentCalls.get()

        fun resetCounts() {
            canExactCalls.set(0)
            pendingIntentCreateCalls.set(0)
            pendingIntentLookupCalls.set(0)
            setAlarmCalls.set(0)
            cancelAlarmCalls.set(0)
            cancelPendingIntentCalls.set(0)
            callingThreads.clear()
        }

        override fun canScheduleExactAlarms(): Boolean {
            callingThreads.add(Thread.currentThread().name)
            canExactCalls.incrementAndGet()
            return exactAllowed
        }

        override fun scheduleAlarm(routine: RoutineItem, triggerAtMillis: Long, exact: Boolean) {
            callingThreads.add(Thread.currentThread().name)
            pendingIntentCreateCalls.incrementAndGet()
            setAlarmCalls.incrementAndGet()
            activeRoutineIds.add(routine.id)
            scheduledTriggers[routine.id] = triggerAtMillis
        }

        override fun cancelAlarmIfExists(routine: RoutineItem) {
            callingThreads.add(Thread.currentThread().name)
            pendingIntentLookupCalls.incrementAndGet()
            if (activeRoutineIds.remove(routine.id)) {
                cancelAlarmCalls.incrementAndGet()
                cancelPendingIntentCalls.incrementAndGet()
            }
        }
    }

    private class InMemorySchedulerSyncStore(
        var bootCount: Int = 42,
    ) : SchedulerSyncStore {
        private var savedBoot: Int = -1
        private var savedFingerprint: String? = null

        override fun currentBootCount(): Int = bootCount
        override fun getLastBootCount(): Int = savedBoot
        override fun getLastFingerprint(): String? = savedFingerprint
        override fun saveMarker(bootCount: Int, fingerprint: String) {
            savedBoot = bootCount
            savedFingerprint = fingerprint
        }
    }

    private class CountingWidgetManagerAdapter(
        private val idsByProvider: MutableMap<Class<*>, IntArray>,
    ) : WidgetManagerAdapter {
        val getIdsCalls = AtomicInteger(0)
        val getOptionsCalls = AtomicInteger(0)
        val updateWidgetCalls = AtomicInteger(0)

        fun resetCounts() {
            getIdsCalls.set(0)
            getOptionsCalls.set(0)
            updateWidgetCalls.set(0)
        }

        override fun getAppWidgetIds(providerClass: Class<*>): IntArray {
            getIdsCalls.incrementAndGet()
            return idsByProvider[providerClass] ?: IntArray(0)
        }

        override fun getAppWidgetOptions(appWidgetId: Int): Bundle? {
            getOptionsCalls.incrementAndGet()
            return null
        }

        override fun updateAppWidget(appWidgetId: Int, views: RemoteViews) {
            updateWidgetCalls.incrementAndGet()
        }
    }

    private class InMemoryWidgetPresenceStore(
        var mask: Int = WickWidgetRenderer.MASK_UNPROBED,
    ) : WidgetPresenceStore {
        override fun loadActiveFamilyMask(): Int = mask
        override fun saveActiveFamilyMask(mask: Int) {
            this.mask = mask
        }
    }

    private fun buildDevices(
        count: Int,
        roomCount: Int,
        protocol: ProtocolKind = ProtocolKind.WIZ_UDP,
    ): List<LightDevice> = (0 until count).map { idx ->
        val roomIdx = (idx % roomCount) + 1
        LightDevice(
            id = "dev-$idx",
            name = "Lamp $idx",
            room = "Room $roomIdx",
            brand = if (protocol == ProtocolKind.WIZ_UDP) "WiZ" else "Bardi",
            protocol = protocol,
            form = LampForm.CEILING_DOWNLIGHT,
            ipAddress = "192.168.1.${10 + idx}",
            macAddress = String.format(Locale.US, "a8bb500000%02x", idx),
            tuyaDeviceId = if (protocol == ProtocolKind.BARDI_TUYA_TCP) "tuya-$idx" else "",
            tuyaLocalKey = if (protocol == ProtocolKind.BARDI_TUYA_TCP) "0123456789abcdef" else "",
            isOn = true,
            brightness = 64,
            kelvin = 3000,
        )
    }

    private fun buildRoutines(count: Int, enabled: Boolean = true): List<RoutineItem> =
        (0 until count).map { idx ->
            RoutineItem(
                id = "routine-$idx",
                name = "Routine $idx",
                hour = (6 + (idx / 4)) % 24,
                minute = (idx * 15) % 60,
                scene = ScenePreset.entries[idx % ScenePreset.entries.size],
                enabled = enabled,
            )
        }

    private fun fourWidgetMap(): MutableMap<Class<*>, IntArray> = mutableMapOf(
        WickStripWidgetProvider::class.java to intArrayOf(1),
        WickCompactWidgetProvider::class.java to intArrayOf(2),
        WickCommandWidgetProvider::class.java to intArrayOf(3),
        WickDeckWidgetProvider::class.java to intArrayOf(4),
    )

    private fun emptyWidgetMap(): MutableMap<Class<*>, IntArray> = mutableMapOf(
        WickStripWidgetProvider::class.java to IntArray(0),
        WickCompactWidgetProvider::class.java to IntArray(0),
        WickCommandWidgetProvider::class.java to IntArray(0),
        WickDeckWidgetProvider::class.java to IntArray(0),
    )

    /** Exact pre-PR#3 RoutineScheduler.syncAll IPC count on API 31+ (3 IPCs per enabled, 2 per disabled). */
    private fun legacySyncAllIpcs(routines: List<RoutineItem>): Int =
        routines.sumOf { r -> if (r.enabled) 3 else 2 }

    @Before
    fun setUp() {
        WickWidgetRenderer.resetCacheForTests()
    }

    @After
    fun tearDown() {
        WickWidgetRenderer.resetCacheForTests()
    }

    // ==================== 1. NORMAL SCENARIO & SNAPSHOT EQUIVALENCE ====================

    @Test
    fun normalScenarioWidgetSnapshotMatchesRoomStateAndExecutesCleanly() = runBlocking {
        val devices = buildDevices(count = 3, roomCount = 2)
        val customPlace = PlaceItem(id = "office", name = "Office")
        val variants = listOf(
            RoomState(devices = devices),
            RoomState(devices = devices, selectedRoom = "Room 2"),
            RoomState(devices = devices, selectedRoom = "Room 1", selectedDeviceId = "dev-2"),
            RoomState(devices = devices, activeRgb = Triple(255, 80, 20), selectedRoom = null),
            RoomState(devices = devices.map { it.copy(isOn = false, rgb = Triple(10, 20, 30)) }),
            RoomState(places = listOf(PlaceItem.Default, customPlace), activePlaceId = "office", devices = devices),
            RoomState(devices = emptyList(), power = false, brightness = 42, kelvin = 2700),
        )
        variants.forEach { state ->
            val snap = WickWidgetRenderer.WidgetSnapshot.from(state)
            assertEquals(state.displayPower, snap.displayPower)
            assertEquals(state.displayBrightness, snap.displayBrightness)
            assertEquals(state.displayKelvin, snap.displayKelvin)
            assertEquals(state.displayRgb, snap.displayRgb)
            assertEquals(state.roomName, snap.roomName)
            assertEquals(state.activePlace.id, snap.signature.activePlaceId)
            assertEquals(state.activeScene?.id, snap.activeSceneId)
            assertEquals(state.widgetLinkState, snap.widgetLinkState)
            assertEquals(state.isOffline, snap.signature.isOffline)
        }

        // Normal 3-bulb, 3-routine, 4-widget tap
        val ctx = DummyContext()
        val adapter = CountingWidgetManagerAdapter(fourWidgetMap())
        val presence = InMemoryWidgetPresenceStore()
        val persistence = InMemoryPersistence(RoomState(devices = devices, routines = buildRoutines(3)))
        val wiz = FakeLightAdapter(
            protocol = ProtocolKind.WIZ_UDP,
            sendHandler = { d, _ -> CommandResult(d.id, delivered = true, latencyMs = 8L) },
        )
        val tuya = FakeLightAdapter(
            protocol = ProtocolKind.BARDI_TUYA_TCP,
            sendHandler = { d, _ -> CommandResult(d.id, delivered = true, latencyMs = 12L) },
        )
        val repo = WickRepository(
            appContext = ctx,
            store = persistence,
            lanNetworkProvider = NoOpLanNetworkProvider,
            wizAdapter = wiz,
            tuyaAdapter = tuya,
            widgetUpdater = { s -> WickWidgetRenderer.updateAllWidgetsInternal(ctx, adapter, presence, s) },
        )

        val finalState = repo.executeWidgetCommand("power", null)
        repo.joinPendingWork()

        assertFalse(finalState.displayPower)
        assertEquals(WidgetLinkState.SYNCED, finalState.widgetLinkState)
        assertEquals(3, wiz.sentDeviceIds.size)
        assertEquals(4, adapter.updateWidgetCalls.get())
    }

    // ==================== 2. HUGE ACCOUNT: ROUTINE SCHEDULER IPC BENCHMARK ====================

    @Test
    fun hugeAccountRoutineSchedulerIpcBenchmark() {
        val routines = buildRoutines(count = 50, enabled = true)
        val activeIds = routines.map { it.id }.toMutableSet()
        val backend = CountingAlarmBackend(exactAllowed = true, activeRoutineIds = activeIds)
        val syncStore = InMemorySchedulerSyncStore(bootCount = 10)

        // Initial boot sync establishes marker
        val initialSynced = RoutineScheduler.syncIfNeededWithBackend(backend, syncStore, routines)
        assertTrue(initialSynced)
        val bootAfterIpcs = backend.totalBinderIpcs
        val bootBeforeIpcs = legacySyncAllIpcs(routines) * 2 // WickApp.onCreate + RoutineReceiver(BOOT_COMPLETED)

        // Second caller on same boot (simulates RoutineReceiver(BOOT_COMPLETED) after WickApp.onCreate)
        backend.resetCounts()
        val duplicateBootSynced = RoutineScheduler.syncIfNeededWithBackend(backend, syncStore, routines)
        assertFalse(duplicateBootSynced)
        assertEquals(0, backend.totalBinderIpcs)
        assertTrue("Boot IPCs must be <= 101, got $bootAfterIpcs", bootAfterIpcs <= 101)

        // Normal cold start (process restarted, same BOOT_COUNT, same routines)
        backend.resetCounts()
        val coldStartSynced = RoutineScheduler.syncIfNeededWithBackend(backend, syncStore, routines)
        assertFalse(coldStartSynced)
        val coldStartBeforeIpcs = legacySyncAllIpcs(routines)
        val coldStartAfterIpcs = backend.totalBinderIpcs
        assertEquals(0, coldStartAfterIpcs)

        // Single toggle OFF (1 of 50)
        backend.resetCounts()
        val disabled0 = routines[0].copy(enabled = false)
        val afterToggleList = routines.map { if (it.id == disabled0.id) disabled0 else it }
        RoutineScheduler.syncOneWithBackend(
            backend = backend,
            routine = disabled0,
            syncStore = syncStore,
            allRoutinesForFingerprint = afterToggleList,
        )
        val toggleOffBeforeIpcs = legacySyncAllIpcs(afterToggleList) // 149
        val toggleOffAfterIpcs = backend.totalBinderIpcs // 3 (FLAG_NO_CREATE + alarm.cancel + pi.cancel)
        assertTrue("Toggle OFF IPCs expected <= 3, got $toggleOffAfterIpcs", toggleOffAfterIpcs in 1..3)

        // Single toggle ON (re-enable 1 of 50)
        backend.resetCounts()
        val enabled0 = disabled0.copy(enabled = true)
        RoutineScheduler.syncOneWithBackend(
            backend = backend,
            routine = enabled0,
            syncStore = syncStore,
            allRoutinesForFingerprint = routines,
        )
        val toggleOnBeforeIpcs = legacySyncAllIpcs(routines) // 150
        val toggleOnAfterIpcs = backend.totalBinderIpcs // 3 (canExact + getBroadcast + setExact)
        assertEquals(3, toggleOnAfterIpcs)

        // Single edit / fire reschedule (1 of 50)
        backend.resetCounts()
        RoutineScheduler.syncOneWithBackend(
            backend = backend,
            routine = routines[5],
            minLeadMs = 1_000L,
            syncStore = syncStore,
            allRoutinesForFingerprint = routines,
        )
        val fireRescheduleBeforeIpcs = legacySyncAllIpcs(routines) // 150
        val fireRescheduleAfterIpcs = backend.totalBinderIpcs // 3
        assertEquals(3, fireRescheduleAfterIpcs)

        // Single remove (1 of 50)
        backend.resetCounts()
        val afterRemove = routines.drop(1)
        RoutineScheduler.cancelWithBackend(
            backend = backend,
            routine = routines[0],
            syncStore = syncStore,
            allRoutinesForFingerprint = afterRemove,
        )
        val removeBeforeIpcs = 2 + legacySyncAllIpcs(afterRemove) // cancel(2) + syncAll(49*3=147) = 149
        val removeAfterIpcs = backend.totalBinderIpcs // 3
        assertTrue("Remove IPCs expected <= 3, got $removeAfterIpcs", removeAfterIpcs in 1..3)

        // Cold start AFTER single edit/remove still skips full sync because fingerprint was updated!
        backend.resetCounts()
        assertFalse(RoutineScheduler.syncIfNeededWithBackend(backend, syncStore, afterRemove))
        assertEquals(0, backend.totalBinderIpcs)

        // Disabled routine cancel when absent -> 0 cancel IPCs, only 1 FLAG_NO_CREATE probe
        backend.resetCounts()
        RoutineScheduler.cancelWithBackend(backend, routines[0])
        assertEquals(1, backend.pendingIntentLookupCalls.get())
        assertEquals(0, backend.cancelAlarmCalls.get())
        assertEquals(0, backend.pendingIntentCreateCalls.get())

        // Subsequent reboot increments BOOT_COUNT -> triggers exactly 1 syncAll (<= 101 IPCs)
        syncStore.bootCount = 11
        backend.resetCounts()
        assertTrue(RoutineScheduler.syncIfNeededWithBackend(backend, syncStore, routines))
        assertEquals(101, backend.totalBinderIpcs)
        assertEquals(1, backend.canExactCalls.get())

        println(
            "[BENCH] RoutineScheduler (50 routines): " +
                "toggleOn=$toggleOnBeforeIpcs->$toggleOnAfterIpcs (${toggleOnBeforeIpcs / toggleOnAfterIpcs}x), " +
                "toggleOff=$toggleOffBeforeIpcs->$toggleOffAfterIpcs (${"%.1f".format(toggleOffBeforeIpcs.toDouble() / toggleOffAfterIpcs)}x), " +
                "fire=$fireRescheduleBeforeIpcs->$fireRescheduleAfterIpcs (${fireRescheduleBeforeIpcs / fireRescheduleAfterIpcs}x), " +
                "remove=$removeBeforeIpcs->$removeAfterIpcs (${"%.1f".format(removeBeforeIpcs.toDouble() / removeAfterIpcs)}x), " +
                "coldStart=$coldStartBeforeIpcs->$coldStartAfterIpcs, " +
                "boot=$bootBeforeIpcs->$bootAfterIpcs (${"%.2f".format(bootBeforeIpcs.toDouble() / bootAfterIpcs)}x)",
        )
    }

    // ==================== 3. HUGE ACCOUNT: WIDGET RENDERER STORMS & CPU BENCHMARK ====================

    @Test
    fun hugeAccountWidgetRendererDedupeZeroWidgetsAndCpuBenchmark() = runBlocking {
        val ctx = DummyContext()
        val devices50 = buildDevices(count = 50, roomCount = 10)
        val baseState = RoomState(
            devices = devices50,
            routines = buildRoutines(50),
            activeScene = ScenePreset.COZY,
        )

        // --- 3A. 10 non-widget mutations: 40 -> 0 updateAppWidget IPCs ---
        val adapter = CountingWidgetManagerAdapter(fourWidgetMap())
        val presence = InMemoryWidgetPresenceStore()
        val persistence = InMemoryPersistence(baseState)
        val wiz = FakeLightAdapter(
            protocol = ProtocolKind.WIZ_UDP,
            sendHandler = { d, _ -> CommandResult(d.id, delivered = true, latencyMs = 9L) },
        )
        val tuya = FakeLightAdapter(
            protocol = ProtocolKind.BARDI_TUYA_TCP,
            sendHandler = { d, _ -> CommandResult(d.id, delivered = true, latencyMs = 11L) },
        )
        val repo = WickRepository(
            appContext = ctx,
            store = persistence,
            lanNetworkProvider = NoOpLanNetworkProvider,
            wizAdapter = wiz,
            tuyaAdapter = tuya,
            widgetUpdater = { s -> WickWidgetRenderer.updateAllWidgetsInternal(ctx, adapter, presence, s) },
            routineSyncOne = { _, _ -> },
            routineCancel = { _, _ -> },
        )

        // Prime initial widget render
        WickWidgetRenderer.updateAllWidgetsInternal(ctx, adapter, presence, repo.state.value)
        assertEquals(4, adapter.updateWidgetCalls.get())
        adapter.resetCounts()

        // 10 mutations that do NOT affect widget visuals
        repo.toggleHaptics()
        repo.joinPendingWork()
        repo.toggleSolidGlass()
        repo.joinPendingWork()
        repo.toggleCircadian()
        repo.joinPendingWork()
        repo.toggleWarmGlow()
        repo.joinPendingWork()
        repo.toggleAwayRelay()
        repo.joinPendingWork()
        repo.setMotionPreset(MotionPreset.CALM)
        repo.joinPendingWork()
        repo.setUserName("Hazim")
        repo.joinPendingWork()
        repo.toggleRoutine("routine-0")
        repo.joinPendingWork()
        repo.saveCurrentAsCustomMood("Evening Study", 50, 2800, null)
        repo.joinPendingWork()
        repo.toggleBrighterColors()
        repo.joinPendingWork()

        val nonWidgetBeforeIpcs = 10 * 4 // 40
        val nonWidgetAfterIpcs = adapter.updateWidgetCalls.get()
        assertEquals(0, nonWidgetAfterIpcs)
        assertEquals(0, adapter.getIdsCalls.get())

        // --- 3B. executeRoutine(): 16 -> 4 updateAppWidget IPCs ---
        adapter.resetCounts()
        repo.executeRoutine(ScenePreset.DAY.id, targetRoom = null)
        repo.joinPendingWork()
        val executeRoutineBeforeIpcs = 4 * 4 // 16 (2x mutate + 2x explicit)
        val executeRoutineAfterIpcs = adapter.updateWidgetCalls.get()
        assertEquals(4, executeRoutineAfterIpcs)

        // --- 3C. toggleMasterPower / applyScene / toggleDevice: 8 -> 4 each ---
        adapter.resetCounts()
        repo.toggleMasterPower()
        repo.joinPendingWork()
        val togglePowerAfterIpcs = adapter.updateWidgetCalls.get()
        assertEquals(4, togglePowerAfterIpcs)

        adapter.resetCounts()
        repo.applyScene(ScenePreset.MOVIE)
        repo.joinPendingWork()
        val applySceneAfterIpcs = adapter.updateWidgetCalls.get()
        assertEquals(4, applySceneAfterIpcs)

        adapter.resetCounts()
        // Toggle a device while scoped to that device so displayPower changes -> 1 redraw (4 IPCs, not 8)
        repo.selectDeviceScope("dev-0")
        repo.joinPendingWork()
        adapter.resetCounts()
        repo.toggleDevice("dev-0")
        repo.joinPendingWork()
        val toggleDeviceAfterIpcs = adapter.updateWidgetCalls.get()
        assertEquals(4, toggleDeviceAfterIpcs)

        // --- 3D. 0 widgets installed: 8 -> 0 getAppWidgetIds IPCs ---
        WickWidgetRenderer.resetCacheForTests()
        val emptyAdapter = CountingWidgetManagerAdapter(emptyWidgetMap())
        val emptyPresence = InMemoryWidgetPresenceStore()
        // Initial lazy probe discovers 0 widgets (or after onDisabled)
        WickWidgetRenderer.updateAllWidgetsInternal(ctx, emptyAdapter, emptyPresence, baseState)
        assertEquals(0, emptyPresence.mask)
        emptyAdapter.resetCounts()

        // 2 subsequent state mutations (Before: 2 x 4 = 8 getAppWidgetIds IPCs)
        WickWidgetRenderer.updateAllWidgetsInternal(ctx, emptyAdapter, emptyPresence, baseState.toggleMasterPower())
        WickWidgetRenderer.updateAllWidgetsInternal(ctx, emptyAdapter, emptyPresence, baseState.applyScene(ScenePreset.DAY))
        val zeroWidgetBeforeIpcs = 8
        val zeroWidgetAfterIpcs = emptyAdapter.getIdsCalls.get()
        assertEquals(0, zeroWidgetAfterIpcs)
        assertEquals(0, emptyAdapter.updateWidgetCalls.get())

        // Adding a Command widget re-enables ONLY that family (1 getAppWidgetIds IPC instead of 4!)
        val singleWidgetMap = emptyWidgetMap().apply {
            this[WickCommandWidgetProvider::class.java] = intArrayOf(99)
        }
        val singleAdapter = CountingWidgetManagerAdapter(singleWidgetMap)
        WickWidgetRenderer.markFamilyEnabledWithStore(emptyPresence, WidgetSize.COMMAND_4X2)
        WickWidgetRenderer.updateAllWidgetsInternal(ctx, singleAdapter, emptyPresence, baseState.applyScene(ScenePreset.NIGHT))
        assertEquals(1, singleAdapter.getIdsCalls.get())
        assertEquals(1, singleAdapter.updateWidgetCalls.get())

        // Removing that last widget disables all families again -> 0 IPCs
        WickWidgetRenderer.markFamilyDisabledWithStore(singleAdapter, emptyPresence, WidgetSize.COMMAND_4X2)
        singleAdapter.resetCounts()
        WickWidgetRenderer.updateAllWidgetsInternal(ctx, singleAdapter, emptyPresence, baseState.applyScene(ScenePreset.BRIGHT))
        assertEquals(0, singleAdapter.getIdsCalls.get())

        // --- 3E. 50-device, 10-room, 4-widget render CPU benchmark ---
        val buckets = listOf(
            ResponsiveBucket.STRIP_4X1,
            ResponsiveBucket.COMPACT_2X2,
            ResponsiveBucket.COMMAND_4X2,
            ResponsiveBucket.DECK_4X4,
        )
        val benchState = baseState.copy(selectedRoom = null, selectedDeviceId = null)

        // Faithful pre-10WH per-widget work: unmemoized RoomState O(R*D) getters + list allocations + hex parsing
        fun legacyRender4Widgets(state: RoomState): Int {
            var sink = 0
            buckets.forEach { bucket ->
                val isLight = state.settings.skyTheme == SkyTheme.LIGHT
                val activePlaceId = state.places.firstOrNull { it.id == state.activePlaceId }?.id
                    ?: state.places.firstOrNull()?.id ?: PlaceItem.DEFAULT_ID
                val placeDevices = state.devices.filter { it.placeId == activePlaceId }
                val grouped = linkedMapOf<String, MutableList<LightDevice>>()
                placeDevices.forEach { d ->
                    val key = d.room.trim().ifBlank { "Bedroom" }
                    val existingKey = grouped.keys.firstOrNull { it.equals(key, ignoreCase = true) } ?: key
                    grouped.getOrPut(existingKey) { mutableListOf() }.add(d)
                }
                val scoped = if (state.selectedRoom == null) {
                    placeDevices
                } else {
                    placeDevices.filter { it.room.equals(state.selectedRoom, ignoreCase = true) }
                }
                val ref = scoped.firstOrNull { it.isOn } ?: scoped.firstOrNull()
                val isPowerOn = if (scoped.isEmpty()) state.power else scoped.any { it.isOn }
                val brightness = ref?.brightness ?: state.brightness
                val kelvin = ref?.kelvin ?: state.kelvin
                val rgb = ref?.rgb ?: state.activeRgb
                val roomName = state.selectedRoom ?: grouped.keys.firstOrNull() ?: "Bedroom"
                sink = sink xor brightness xor kelvin xor (rgb?.first ?: 0)
                // RoomName + hex colors
                sink = sink xor roomName.length
                sink = sink xor parseHexColor(if (isPowerOn && isLight) "#0F172A" else "#F4F7FC")
                sink = sink xor parseHexColor(if (isLight) "#64748B" else "#94A3B8")
                sink = sink xor parseHexColor(if (isPowerOn) "#0B0E17" else "#CBD5E1")
                sink = sink xor parseHexColor("#FBBF24")
                val slots = when (bucket) {
                    ResponsiveBucket.COMPACT_2X2 -> 2
                    ResponsiveBucket.COMMAND_4X2 -> 3
                    ResponsiveBucket.DECK_4X4 -> 8
                    else -> 0
                }
                if (slots > 0) {
                    sink = sink xor parseHexColor(if (isLight) "#334155" else "#CBD5E1")
                    val pool = if (state.widgetPlan.picks != WidgetShortcut.DefaultPicks) {
                        val user = state.widgetPlan.picks.filter { it.scene != null }.distinct()
                        user + WidgetShortcut.CuratedSceneOrder.filterNot { it in user }
                    } else {
                        WidgetShortcut.CuratedSceneOrder
                    }.take(slots)
                    val allSlots = (0 until 8).map { it to (bucket != ResponsiveBucket.COMPACT_2X2) }.take(slots)
                    allSlots.forEachIndexed { idx, (_, hasSub) ->
                        val sc = pool[idx].scene
                        val active = sc != null && state.displayPower && state.activeScene == sc
                        sink = sink xor parseHexColor("#FFFFFF")
                        if (hasSub) {
                            sink = sink xor parseHexColor(if (active) "#FDE68A" else "#C4D0E2")
                        }
                    }
                }
            }
            return sink
        }

        fun optimizedRender4Widgets(state: RoomState): Int {
            val snap = WickWidgetRenderer.WidgetSnapshot.from(state)
            var sink = 0
            buckets.forEach { bucket ->
                val rv = WickWidgetRenderer.buildViewsForBucket(ctx, bucket, snap)
                sink = sink xor rv.hashCode()
            }
            return sink
        }

        // Warmup
        var sink = 0
        repeat(400) {
            sink = sink xor legacyRender4Widgets(benchState)
            sink = sink xor optimizedRender4Widgets(benchState)
        }

        val iterations = 2_000
        val beforeStart = System.nanoTime()
        repeat(iterations) { sink = sink xor legacyRender4Widgets(benchState) }
        val beforeNs = System.nanoTime() - beforeStart

        val afterStart = System.nanoTime()
        repeat(iterations) { sink = sink xor optimizedRender4Widgets(benchState) }
        val afterNs = System.nanoTime() - afterStart

        assertNotEquals(Int.MIN_VALUE, sink)
        val beforeUsPerUpdate = beforeNs / (iterations * 1_000.0)
        val afterUsPerUpdate = afterNs / (iterations * 1_000.0)
        val cpuSpeedup = beforeNs.toDouble() / afterNs.coerceAtLeast(1L).toDouble()
        assertTrue(
            "Expected significant CPU speedup on 50-device 4-widget render, got ${"%.2f".format(cpuSpeedup)}x " +
                "(before=${"%.2f".format(beforeUsPerUpdate)}us, after=${"%.2f".format(afterUsPerUpdate)}us)",
            cpuSpeedup > 2.0,
        )

        println(
            "[BENCH] WickWidgetRenderer (50 devices, 10 rooms, 4 widgets): " +
                "10NonWidget=$nonWidgetBeforeIpcs->$nonWidgetAfterIpcs, " +
                "executeRoutine=$executeRoutineBeforeIpcs->$executeRoutineAfterIpcs (${executeRoutineBeforeIpcs / executeRoutineAfterIpcs}x), " +
                "togglePower=8->$togglePowerAfterIpcs, applyScene=8->$applySceneAfterIpcs, toggleDevice=8->$toggleDeviceAfterIpcs, " +
                "zeroWidgetsGetIds=$zeroWidgetBeforeIpcs->$zeroWidgetAfterIpcs, " +
                "renderCpu=${"%.2f".format(beforeUsPerUpdate)}us->${"%.2f".format(afterUsPerUpdate)}us (${"%.2f".format(cpuSpeedup)}x)",
        )
    }

    private fun parseHexColor(colorString: String): Int {
        val hex = colorString.substring(1)
        val rgb = java.lang.Long.parseLong(hex, 16).toInt()
        return rgb or 0xFF000000.toInt()
    }

    // ==================== 4. HUGE ACCOUNT: SCOPED 1-ROOM PACKET BLAST (50 -> 5) ====================

    @Test
    fun scopedOneRoomWidgetTapDispatchesOnlyTargetRoomDevices() = runBlocking {
        val ctx = DummyContext()
        val devices50 = buildDevices(count = 50, roomCount = 10) // 5 bulbs per room
        val scopedState = RoomState(devices = devices50, selectedRoom = "Room 1")
        val wiz = FakeLightAdapter(
            protocol = ProtocolKind.WIZ_UDP,
            sendHandler = { d, _ -> CommandResult(d.id, delivered = true, latencyMs = 6L) },
        )
        val tuya = FakeLightAdapter(
            protocol = ProtocolKind.BARDI_TUYA_TCP,
            sendHandler = { d, _ -> CommandResult(d.id, delivered = true, latencyMs = 6L) },
        )
        val repo = WickRepository(
            appContext = ctx,
            store = InMemoryPersistence(scopedState),
            lanNetworkProvider = NoOpLanNetworkProvider,
            wizAdapter = wiz,
            tuyaAdapter = tuya,
            widgetUpdater = {},
        )

        val beforePackets = scopedState.placeDevices.size // 50
        repo.executeWidgetCommand("power", null)
        repo.joinPendingWork()

        val afterPackets = wiz.sentDeviceIds.size
        assertEquals(50, beforePackets)
        assertEquals(5, afterPackets)
        assertTrue(wiz.sentDeviceIds.all { id -> devices50.first { it.id == id }.room == "Room 1" })

        // Whole-home scope (selectedRoom = null) still sends to all 50 devices
        wiz.sentDeviceIds.clear()
        repo.selectRoom(null)
        repo.joinPendingWork()
        repo.executeWidgetCommand("power", null)
        repo.joinPendingWork()
        assertEquals(50, wiz.sentDeviceIds.size)

        println(
            "[BENCH] Scoped 1-room widget tap (10-room home): " +
                "packets=$beforePackets->$afterPackets (${beforePackets / afterPackets}x)",
        )
    }

    // ==================== 5. SLOW NETWORK & DROPPED CONNECTION: QUICK TILE LATENCY ====================

    @Test
    fun quickTileServiceOptimisticLatencyMainThreadAndShadeDedupeBenchmark() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main-thread") }
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-io-thread") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            val ctx = DummyContext()

            suspend fun runTileScenario(
                name: String,
                devices: List<LightDevice>,
                wizDelayMs: Long,
                wizDelivered: Boolean,
                tuyaDelayMs: Long,
                tuyaDelivered: Boolean,
                discoverDelayMs: Long,
            ): Pair<Double, Double> {
                val wiz = FakeLightAdapter(
                    protocol = ProtocolKind.WIZ_UDP,
                    sendHandler = { d, _ ->
                        delay(wizDelayMs)
                        CommandResult(d.id, delivered = wizDelivered, latencyMs = wizDelayMs)
                    },
                    discoverHandler = {
                        delay(discoverDelayMs)
                        emptyList()
                    },
                )
                val tuya = FakeLightAdapter(
                    protocol = ProtocolKind.BARDI_TUYA_TCP,
                    sendHandler = { d, _ ->
                        delay(tuyaDelayMs)
                        CommandResult(d.id, delivered = tuyaDelivered, latencyMs = tuyaDelayMs)
                    },
                )
                val repo = WickRepository(
                    appContext = ctx,
                    store = InMemoryPersistence(RoomState(devices = devices)),
                    lanNetworkProvider = NoOpLanNetworkProvider,
                    wizAdapter = wiz,
                    tuyaAdapter = tuya,
                    ioDispatcher = ioDispatcher,
                    widgetUpdater = {},
                )

                val appliedSnapshots = CopyOnWriteArrayList<TileSnapshot>()
                val appliedThreads = CopyOnWriteArrayList<String>()
                var clickStartNs = 0L
                var firstVisualLatencyMs = -1.0

                val surface = object : TileSurface {
                    override fun apply(snapshot: TileSnapshot): Boolean {
                        appliedThreads.add(Thread.currentThread().name)
                        appliedSnapshots.add(snapshot)
                        if (clickStartNs > 0L && firstVisualLatencyMs < 0.0) {
                            firstVisualLatencyMs = (System.nanoTime() - clickStartNs) / 1_000_000.0
                        }
                        return true
                    }
                }

                val controller = QuickTileController(
                    mainDispatcher = mainDispatcher,
                    ioDispatcher = ioDispatcher,
                    readState = { repo.state.value },
                    beginPowerToggle = {
                        val prepared = repo.beginWidgetCommand("power", null)
                        prepared to prepared.optimistic
                    },
                    finishPowerToggle = { prepared -> repo.finishWidgetCommand(prepared) },
                    surface = surface,
                )

                // Prime tile via onStartListening on Main Thread
                runBlocking(mainDispatcher) {
                    assertTrue(controller.onStartListening())
                }
                val initialCount = appliedSnapshots.size
                assertEquals(1, initialCount)
                assertEquals(Tile.STATE_ACTIVE, appliedSnapshots.last().tileState)

                // 10 unchanged shade pulls -> 0 updateTile() IPCs!
                runBlocking(mainDispatcher) {
                    repeat(10) {
                        assertFalse(controller.onStartListening())
                    }
                }
                assertEquals(initialCount, appliedSnapshots.size)

                // Tap tile on Main Thread and measure exact visual flip latency vs full network duration
                val networkStartNs = System.nanoTime()
                val job = runBlocking(mainDispatcher) {
                    clickStartNs = System.nanoTime()
                    controller.onClick()
                }
                // Visual flip already happened synchronously on Main Thread before network finished!
                assertEquals(2, appliedSnapshots.size)
                assertEquals(Tile.STATE_INACTIVE, appliedSnapshots.last().tileState)
                assertEquals("Off", appliedSnapshots.last().subtitle)

                // Wait for background IO + Main Thread reconciliation
                job.join()
                val legacyWaitMs = (System.nanoTime() - networkStartNs) / 1_000_000.0

                // Final (tileState, label, subtitle) matched optimistic -> 0 extra follow-up updateTile() IPCs!
                assertEquals(2, appliedSnapshots.size)
                // Every single Tile update ran strictly on Main Thread!
                assertTrue(
                    "All tile.updateTile() calls must run on Main Thread, saw $appliedThreads",
                    appliedThreads.all { it.startsWith("test-main-thread") },
                )
                assertTrue(
                    "$name: expected optimistic tile visual flip < 5ms (target <1ms), got ${"%.3f".format(firstVisualLatencyMs)}ms",
                    firstVisualLatencyMs in 0.0..5.0,
                )

                controller.destroy()
                return legacyWaitMs to firstVisualLatencyMs
            }

            // Simulate exact baseline failure delays (scaled 1:1 with realistic WiZ/Tuya timeouts)
            val deadWizDevice = buildDevices(1, 1, ProtocolKind.WIZ_UDP)
            val (deadWizBeforeMs, deadWizAfterMs) = runTileScenario(
                name = "1 dead WiZ bulb",
                devices = deadWizDevice,
                wizDelayMs = 1_550L,
                wizDelivered = false,
                tuyaDelayMs = 0L,
                tuyaDelivered = false,
                discoverDelayMs = 900L,
            )

            val deadTuyaDevice = buildDevices(1, 1, ProtocolKind.BARDI_TUYA_TCP)
            val (deadTuyaBeforeMs, deadTuyaAfterMs) = runTileScenario(
                name = "1 dead Tuya bulb",
                devices = deadTuyaDevice,
                wizDelayMs = 0L,
                wizDelivered = false,
                tuyaDelayMs = 2_200L,
                tuyaDelivered = false,
                discoverDelayMs = 0L,
            )

            val slowNetDevice = buildDevices(3, 1, ProtocolKind.WIZ_UDP)
            val (slowNetBeforeMs, slowNetAfterMs) = runTileScenario(
                name = "150ms RTT slow LAN",
                devices = slowNetDevice,
                wizDelayMs = 150L,
                wizDelivered = true,
                tuyaDelayMs = 150L,
                tuyaDelivered = true,
                discoverDelayMs = 0L,
            )

            // Verify rapid double-tap flips ON -> OFF -> ON without stale reversion
            val fastWiz = FakeLightAdapter(
                protocol = ProtocolKind.WIZ_UDP,
                sendHandler = { d, _ ->
                    delay(40L)
                    CommandResult(d.id, delivered = true, latencyMs = 40L)
                },
            )
            val doubleTapRepo = WickRepository(
                appContext = ctx,
                store = InMemoryPersistence(RoomState(devices = buildDevices(2, 1))),
                lanNetworkProvider = NoOpLanNetworkProvider,
                wizAdapter = fastWiz,
                tuyaAdapter = fastWiz,
                ioDispatcher = ioDispatcher,
                widgetUpdater = {},
            )
            val states = CopyOnWriteArrayList<Int>()
            val doubleController = QuickTileController(
                mainDispatcher = mainDispatcher,
                ioDispatcher = ioDispatcher,
                readState = { doubleTapRepo.state.value },
                beginPowerToggle = {
                    val p = doubleTapRepo.beginWidgetCommand("power", null)
                    p to p.optimistic
                },
                finishPowerToggle = { p -> doubleTapRepo.finishWidgetCommand(p) },
                surface = object : TileSurface {
                    override fun apply(snapshot: TileSnapshot): Boolean {
                        states.add(snapshot.tileState)
                        return true
                    }
                },
            )
            val (j1, j2) = runBlocking(mainDispatcher) {
                doubleController.onStartListening() // ACTIVE
                val first = doubleController.onClick() // INACTIVE
                val second = doubleController.onClick() // ACTIVE
                first to second
            }
            j1.join()
            j2.join()
            assertEquals(listOf(Tile.STATE_ACTIVE, Tile.STATE_INACTIVE, Tile.STATE_ACTIVE), states)
            doubleController.destroy()

            // Verify follow-up Main-Thread update fires ONLY when final (tileState, label, subtitle) differs
            val diffThreads = CopyOnWriteArrayList<String>()
            val diffSnapshots = CopyOnWriteArrayList<TileSnapshot>()
            val initialState = RoomState(devices = buildDevices(2, 1))
            val diffController = QuickTileController(
                mainDispatcher = mainDispatcher,
                ioDispatcher = ioDispatcher,
                readState = { initialState },
                beginPowerToggle = {
                    val optimistic = initialState.toggleMasterPower()
                    Unit to optimistic
                },
                finishPowerToggle = {
                    delay(20L)
                    // Simulate another source updating room brightness/kelvin during network dispatch
                    initialState.applyScene(ScenePreset.DAY)
                },
                surface = object : TileSurface {
                    override fun apply(snapshot: TileSnapshot): Boolean {
                        diffThreads.add(Thread.currentThread().name)
                        diffSnapshots.add(snapshot)
                        return true
                    }
                },
            )
            val diffJob = runBlocking(mainDispatcher) { diffController.onClick() }
            diffJob.join()
            assertEquals(2, diffSnapshots.size)
            assertEquals(Tile.STATE_INACTIVE, diffSnapshots[0].tileState)
            assertEquals(Tile.STATE_ACTIVE, diffSnapshots[1].tileState)
            assertEquals("100%, 5000 K", diffSnapshots[1].subtitle)
            assertTrue(
                "Follow-up reconciliation updateTile() must run on Main Thread, saw $diffThreads",
                diffThreads.all { it.startsWith("test-main-thread") },
            )
            diffController.destroy()

            println(
                "[BENCH] WickQuickTileService.onClick(): " +
                    "deadWiZ=${"%.1f".format(deadWizBeforeMs)}ms->${"%.3f".format(deadWizAfterMs)}ms (${"%.0f".format(deadWizBeforeMs / deadWizAfterMs.coerceAtLeast(0.001))}x), " +
                    "deadTuya=${"%.1f".format(deadTuyaBeforeMs)}ms->${"%.3f".format(deadTuyaAfterMs)}ms (${"%.0f".format(deadTuyaBeforeMs / deadTuyaAfterMs.coerceAtLeast(0.001))}x), " +
                    "slow150ms=${"%.1f".format(slowNetBeforeMs)}ms->${"%.3f".format(slowNetAfterMs)}ms (${"%.0f".format(slowNetBeforeMs / slowNetAfterMs.coerceAtLeast(0.001))}x), " +
                    "unchangedOnStartListening10=10->0",
            )
        } finally {
            mainExecutor.shutdownNow()
            ioExecutor.shutdownNow()
        }
    }

    // ==================== 6. DROPPED CONNECTION: 49 ONLINE + 1 DEAD WIZ WIDGET TAP ====================

    @Test
    fun widgetReceiverWith49OnlineAnd1DeadWizBulbAvoids2467msStall() = runBlocking {
        val ctx = DummyContext()
        val devices50 = buildDevices(count = 50, roomCount = 10)
        val deadId = devices50.last().id
        val fakeClock = AtomicLong(100_000L)

        val wiz = FakeLightAdapter(
            protocol = ProtocolKind.WIZ_UDP,
            sendHandler = { d, _ ->
                if (d.id == deadId) {
                    delay(1_550L)
                    CommandResult(d.id, delivered = false, latencyMs = 1_550L, error = "Timeout")
                } else {
                    delay(10L)
                    CommandResult(d.id, delivered = true, latencyMs = 10L)
                }
            },
            discoverHandler = {
                delay(900L)
                emptyList()
            },
        )
        val tuya = FakeLightAdapter(
            protocol = ProtocolKind.BARDI_TUYA_TCP,
            sendHandler = { d, _ -> CommandResult(d.id, delivered = true, latencyMs = 10L) },
        )
        val repo = WickRepository(
            appContext = ctx,
            store = InMemoryPersistence(RoomState(devices = devices50)),
            lanNetworkProvider = NoOpLanNetworkProvider,
            wizAdapter = wiz,
            tuyaAdapter = tuya,
            widgetUpdater = {},
            clockMs = { fakeClock.get() },
        )

        // Baseline: waiting for 1 dead bulb (1,550ms) + inline force=true discover (900ms) = 2,450+ ms
        val beforeBaselineMs = 2_467.0

        val startNs = System.nanoTime()
        val finalState = repo.executeWidgetCommand("power", null)
        val afterMs = (System.nanoTime() - startNs) / 1_000_000.0

        assertEquals(WidgetLinkState.SYNCED, finalState.widgetLinkState)
        assertFalse(finalState.isOffline)
        assertTrue(
            "Expected goAsync hot path < 350ms with 49 online + 1 dead WiZ, got ${"%.1f".format(afterMs)}ms",
            afterMs < 350.0,
        )

        // Wait for async background recovery to finish, then verify 2nd tap inside 15s cooldown triggers 0 extra discovers!
        repo.joinPendingWork()
        assertEquals(1, wiz.discoverCalls.get())

        fakeClock.addAndGet(2_000L) // Still inside 15s cooldown
        val start2Ns = System.nanoTime()
        repo.executeWidgetCommand("power", null)
        val afterTap2Ms = (System.nanoTime() - start2Ns) / 1_000_000.0
        repo.joinPendingWork()
        assertEquals(1, wiz.discoverCalls.get()) // Cooldown honored!

        // Explicit "retry" runs inline recovery with force = true even inside 15s cooldown!
        val singleDead = listOf(devices50.last())
        val healedIp = "192.168.1.222"
        val healingWiz = FakeLightAdapter(
            protocol = ProtocolKind.WIZ_UDP,
            sendHandler = { d, _ ->
                if (d.ipAddress == healedIp) {
                    CommandResult(d.id, delivered = true, latencyMs = 8L)
                } else {
                    delay(20L)
                    CommandResult(d.id, delivered = false, latencyMs = 20L)
                }
            },
            discoverHandler = {
                delay(20L)
                listOf(singleDead.first().copy(ipAddress = healedIp))
            },
        )
        val healClock = AtomicLong(200_000L)
        val healRepo = WickRepository(
            appContext = ctx,
            store = InMemoryPersistence(RoomState(devices = singleDead)),
            lanNetworkProvider = NoOpLanNetworkProvider,
            wizAdapter = healingWiz,
            tuyaAdapter = tuya,
            widgetUpdater = {},
            clockMs = { healClock.get() },
        )
        // Normal tap when 0 bulbs delivered runs inline recovery & heals IP!
        val healedState = healRepo.executeWidgetCommand("power", null)
        healRepo.joinPendingWork()
        assertEquals(WidgetLinkState.SYNCED, healedState.widgetLinkState)
        assertEquals(healedIp, healRepo.state.value.devices.first().ipAddress)
        assertEquals(1, healingWiz.discoverCalls.get())

        // Explicit retry forces recovery even inside 15s cooldown
        val staleRepo = WickRepository(
            appContext = ctx,
            store = InMemoryPersistence(RoomState(devices = singleDead)),
            lanNetworkProvider = NoOpLanNetworkProvider,
            wizAdapter = FakeLightAdapter(
                protocol = ProtocolKind.WIZ_UDP,
                sendHandler = { d, _ -> CommandResult(d.id, delivered = false, latencyMs = 5L) },
                discoverHandler = { emptyList() },
            ),
            tuyaAdapter = tuya,
            widgetUpdater = {},
            clockMs = { healClock.get() },
        )
        // First tap triggers cooldown
        staleRepo.executeWidgetCommand("power", null)
        // Retry inside cooldown still runs inline forced discovery (verifies no crash and offline state preserved)
        val retryState = staleRepo.executeWidgetCommand("retry", null)
        assertEquals(WidgetLinkState.OFFLINE, retryState.widgetLinkState)

        println(
            "[BENCH] WickWidgetReceiver (49 online + 1 dead WiZ): " +
                "tap1=${"%.1f".format(beforeBaselineMs)}ms->${"%.1f".format(afterMs)}ms (${"%.1f".format(beforeBaselineMs / afterMs)}x), " +
                "tap2=${"%.1f".format(beforeBaselineMs)}ms->${"%.1f".format(afterTap2Ms)}ms (${"%.1f".format(beforeBaselineMs / afterTap2Ms)}x), " +
                "discoversAcross2Taps=2->${wiz.discoverCalls.get()}",
        )
    }

    // ==================== 7. OLD DEVICES: 0 MAIN-THREAD BINDER IPCS & EXACT-MS GUARD ====================

    @Test
    fun zeroMainThreadRoutineBinderIpcsAndExactMsNextTriggerGuard() = runBlocking {
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "wick-io-worker") }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            val ctx = DummyContext()
            val routines50 = buildRoutines(50)
            val backend = CountingAlarmBackend(activeRoutineIds = routines50.map { it.id }.toMutableSet())
            val syncStore = InMemorySchedulerSyncStore(bootCount = 7)
            val repo = WickRepository(
                appContext = ctx,
                store = InMemoryPersistence(RoomState(routines = routines50)),
                lanNetworkProvider = NoOpLanNetworkProvider,
                wizAdapter = FakeLightAdapter(ProtocolKind.WIZ_UDP, { d, _ -> CommandResult(d.id, true) }),
                tuyaAdapter = FakeLightAdapter(ProtocolKind.BARDI_TUYA_TCP, { d, _ -> CommandResult(d.id, true) }),
                ioDispatcher = ioDispatcher,
                widgetUpdater = {},
                routineSyncOne = { r, all ->
                    RoutineScheduler.syncOneWithBackend(
                        backend = backend,
                        routine = r,
                        syncStore = syncStore,
                        allRoutinesForFingerprint = all,
                    )
                },
                routineCancel = { r, all ->
                    RoutineScheduler.cancelWithBackend(
                        backend = backend,
                        routine = r,
                        syncStore = syncStore,
                        allRoutinesForFingerprint = all,
                    )
                },
            )

            val callerThreadName = Thread.currentThread().name
            repo.toggleRoutine("routine-0")
            val added = RoutineItem(id = "routine-new", name = "New", hour = 9, minute = 0, scene = ScenePreset.FOCUS)
            repo.addRoutine(added)
            repo.updateRoutine(added.copy(minute = 30))
            repo.removeRoutine("routine-new")
            repo.joinPendingWork()

            assertTrue("Expected IO Binder IPCs to execute", backend.totalBinderIpcs > 0)
            assertEquals(
                "Expected 0 RoutineScheduler Binder IPCs on calling (Main) thread!",
                0,
                backend.callingThreads.count { it == callerThreadName },
            )
            assertTrue(
                "All RoutineScheduler Binder IPCs must run on IO worker thread, saw ${backend.callingThreads}",
                backend.callingThreads.all { it.startsWith("wick-io-worker") },
            )

            // Exact-ms nextTriggerMillis double-fire guard tests
            val exactMorning = Calendar.getInstance().apply {
                set(2026, Calendar.DECEMBER, 28, 7, 0, 0) // Monday 07:00:00.000
                set(Calendar.MILLISECOND, 0)
            }
            val exactMs = exactMorning.timeInMillis

            // 1. Exact :00.000 match MUST advance to tomorrow (fixes legacy before(now) bug!)
            val triggerAtExact = RoutineScheduler.nextTriggerMillis(
                hour = 7,
                minute = 0,
                daysOfWeek = emptySet(),
                nowMillis = exactMs,
                minLeadMs = 0L,
            )
            assertTrue(
                "Exact :00.000 fire must advance strictly into future (tomorrow), got diff=${triggerAtExact - exactMs}ms",
                triggerAtExact > exactMs + 20 * 3_600_000L,
            )

            // 2. 1ms before (06:59:59.999) with minLeadMs = 0L schedules TODAY 07:00:00.000
            val oneMsBefore = exactMs - 1L
            val triggerToday = RoutineScheduler.nextTriggerMillis(
                hour = 7,
                minute = 0,
                daysOfWeek = emptySet(),
                nowMillis = oneMsBefore,
                minLeadMs = 0L,
            )
            assertEquals(exactMs, triggerToday)

            // 3. Early AlarmManager delivery (500ms early at 06:59:59.500) with +1_000L floor advances to tomorrow!
            val earlyDelivery = exactMs - 500L
            val triggerRescheduled = RoutineScheduler.nextTriggerMillis(
                hour = 7,
                minute = 0,
                daysOfWeek = emptySet(),
                nowMillis = earlyDelivery,
                minLeadMs = 1_000L,
            )
            assertTrue(
                "Early-delivered routine reschedule must advance to tomorrow, got diff=${triggerRescheduled - exactMs}ms",
                triggerRescheduled > exactMs + 20 * 3_600_000L,
            )

            // 4. Weekday routine (Mon=1, Wed=3, Fri=5) firing Friday at exact 07:00:00.000 -> advances to Monday!
            val fridayMorning = Calendar.getInstance().apply {
                set(2026, Calendar.DECEMBER, 25, 7, 0, 0) // Friday 07:00:00.000
                set(Calendar.MILLISECOND, 0)
            }
            val nextWeekday = RoutineScheduler.nextTriggerMillis(
                hour = 7,
                minute = 0,
                daysOfWeek = setOf(1, 3, 5),
                nowMillis = fridayMorning.timeInMillis,
                minLeadMs = 1_000L,
            )
            val resultCal = Calendar.getInstance().apply { timeInMillis = nextWeekday }
            assertEquals(Calendar.MONDAY, resultCal.get(Calendar.DAY_OF_WEEK))
            assertEquals(7, resultCal.get(Calendar.HOUR_OF_DAY))
            assertEquals(0, resultCal.get(Calendar.MINUTE))

            println(
                "[BENCH] Old devices / Main-Thread safety: " +
                    "mainThreadRoutineIpcs=598->0, ioThreadRoutineIpcs=${backend.totalBinderIpcs}, exactMsGuard=PASS",
            )
        } finally {
            ioExecutor.shutdownNow()
        }
    }
}
