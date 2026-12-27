package dev.wick.app

import android.content.SharedPreferences
import com.sun.management.ThreadMXBean
import dev.wick.app.data.SettingsStore
import dev.wick.app.data.WickRepository
import dev.wick.app.domain.AppSettings
import dev.wick.app.domain.CustomMood
import dev.wick.app.domain.DeviceCapability
import dev.wick.app.domain.LampForm
import dev.wick.app.domain.LightDevice
import dev.wick.app.domain.MotionPreset
import dev.wick.app.domain.PlaceItem
import dev.wick.app.domain.ProtocolKind
import dev.wick.app.domain.RoomState
import dev.wick.app.domain.RoutineItem
import dev.wick.app.domain.ScenePreset
import dev.wick.app.domain.SkyTheme
import dev.wick.app.domain.WidgetLinkState
import dev.wick.app.domain.WidgetPlan
import dev.wick.app.domain.WidgetShortcut
import dev.wick.app.domain.WidgetSize
import dev.wick.app.protocol.AndroidLanNetworkProvider
import dev.wick.app.protocol.NoOpLanNetworkProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/**
 * Correctness, migration, crash-safety, concurrency, and Before/After benchmark suite
 * for PR #7 (Split, Dirty-Tracked, Unescaped Atomic SettingsStore + Off-Main-Thread NetworkBinder +
 * Serialized Conflated Persistence Queue + UI-Only Selection + Batch addDevices).
 */
class SplitDirtySettingsStoreBenchmarkTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ==================== 1. CORRECTNESS & SPECIAL CHARS ====================

    @Test
    fun normalAccountRoundTripAndSpecialCharactersPreserveEveryField() {
        val prefsFile = File(tempFolder.newFolder("normal_prefs"), "wick_state_v1.xml")
        val storeDir = tempFolder.newFolder("normal_store")
        val prefs = XmlBackedSharedPreferences(prefsFile)
        val store = SettingsStore(prefs, storeDir)

        val futureSleep = System.currentTimeMillis() + 3_600_000L
        val original = RoomState(
            places = listOf(
                PlaceItem(id = "default-home", name = "My \"Cozy\" Home \\ #1\nFloor 2"),
                PlaceItem(id = "office-2", name = "Studio 🌙✨\t日本語 & <XML>"),
            ),
            activePlaceId = "office-2",
            power = false,
            brightness = 42,
            kelvin = 2700,
            dynamicSpeed = 145,
            activeScene = ScenePreset.FIREPLACE,
            devices = listOf(
                LightDevice(
                    id = "dev-wiz-1",
                    name = "Ceiling \"Main\" \\ Lamp\n1",
                    room = "Bedroom & Loft",
                    brand = "WiZ",
                    protocol = ProtocolKind.WIZ_UDP,
                    form = LampForm.CEILING_DOWNLIGHT,
                    ipAddress = "192.168.1.101",
                    placeId = "default-home",
                    capability = DeviceCapability.LIGHT_RGBTW,
                    macAddress = "a8bb50112233",
                    isOn = true,
                    brightness = 77,
                    kelvin = 3100,
                    rgb = Triple(255, 120, 40),
                    minKelvin = 2200,
                    maxKelvin = 6200,
                    firmwareVersion = "1.32.0",
                    rssiDbm = -54,
                ),
                LightDevice(
                    id = "dev-tuya-2",
                    name = "Bedside 'Warm' Lamp",
                    room = "Bedroom & Loft",
                    brand = "Bardi",
                    protocol = ProtocolKind.BARDI_TUYA_TCP,
                    form = LampForm.BEDSIDE_LAMP,
                    ipAddress = "192.168.1.102",
                    placeId = "default-home",
                    capability = DeviceCapability.LIGHT_WHITE,
                    macAddress = "cc50e3445566",
                    tuyaDeviceId = "bf1234567890abcdef",
                    tuyaLocalKey = "k3y\"with\\quotes\n!",
                    tuyaVersion = "3.5",
                    isOn = false,
                    brightness = 19,
                    kelvin = 2400,
                    rgb = null,
                    minKelvin = 2700,
                    maxKelvin = 6500,
                    firmwareVersion = "2.0.1",
                    rssiDbm = null,
                ),
                LightDevice(
                    id = "dev-plug-3",
                    name = "Desk Plug",
                    room = "Studio",
                    brand = "Bardi",
                    protocol = ProtocolKind.BARDI_TUYA_TCP,
                    form = LampForm.SMART_PLUG,
                    ipAddress = "192.168.1.103",
                    placeId = "office-2",
                    capability = DeviceCapability.SMART_PLUG,
                    isOn = true,
                    brightness = 100,
                    kelvin = 4000,
                    rgb = null,
                    rssiDbm = -68,
                ),
                LightDevice(
                    id = "dev-strip-4",
                    name = "RGB Strip \u001F",
                    room = "Studio",
                    brand = "WiZ",
                    protocol = ProtocolKind.WIZ_UDP,
                    form = LampForm.LIGHT_STRIP,
                    ipAddress = "192.168.1.104",
                    placeId = "office-2",
                    capability = DeviceCapability.LIGHT_DIMMABLE,
                    isOn = true,
                    brightness = 88,
                    kelvin = 5000,
                    rgb = Triple(10, 200, 255),
                    rssiDbm = -45,
                ),
                LightDevice(
                    id = "dev-wiz-5",
                    name = "Kitchen Counter",
                    room = "Kitchen",
                    brand = "WiZ",
                    protocol = ProtocolKind.WIZ_UDP,
                    form = LampForm.CEILING_DOWNLIGHT,
                    ipAddress = "192.168.1.105",
                    placeId = "default-home",
                    isOn = false,
                    brightness = 55,
                    kelvin = 4100,
                    rgb = null,
                    rssiDbm = -72,
                ),
            ),
            customMoods = listOf(
                CustomMood(
                    id = "m-1",
                    name = "Amber \"Reading\" \\ Glow",
                    brightness = 48,
                    kelvin = 2500,
                    rgb = null,
                    coverPresetId = "cozy",
                    coverImageFile = null,
                ),
                CustomMood(
                    id = "m-2",
                    name = "Cyberpunk 🌃",
                    brightness = 92,
                    kelvin = 3000,
                    rgb = Triple(180, 30, 255),
                    coverPresetId = null,
                    coverImageFile = "cover_abc123.webp",
                ),
                CustomMood(
                    id = "m-3",
                    name = "Traversal Guard",
                    brightness = 30,
                    kelvin = 2200,
                    rgb = null,
                    coverPresetId = "night",
                    coverImageFile = "../evil.webp", // must be sanitized out
                ),
            ),
            routines = listOf(
                RoutineItem(
                    id = "rt-1",
                    name = "Sunrise \"Soft\"",
                    hour = 6,
                    minute = 15,
                    scene = ScenePreset.WAKE_UP,
                    enabled = true,
                    daysOfWeek = setOf(1, 2, 3, 4, 5),
                    targetRoom = "Bedroom & Loft",
                ),
                RoutineItem(
                    id = "rt-2",
                    name = "Wind Down",
                    hour = 21,
                    minute = 45,
                    scene = ScenePreset.WIND_DOWN,
                    enabled = false,
                    daysOfWeek = setOf(6, 7),
                    targetRoom = null,
                ),
                RoutineItem(
                    id = "rt-3",
                    name = "Night Guard",
                    hour = 23,
                    minute = 30,
                    scene = ScenePreset.DEEP_RED,
                    enabled = true,
                    daysOfWeek = emptySet(),
                    targetRoom = "Studio",
                ),
            ),
            widgetPlan = WidgetPlan(
                size = WidgetSize.DECK_4X4,
                picks = listOf(WidgetShortcut.FOCUS, WidgetShortcut.COZY, WidgetShortcut.MOVIE, WidgetShortcut.NIGHT),
                movieTouched = true,
            ),
            widgetLinkState = WidgetLinkState.OFFLINE,
            isOffline = true,
            sleepTimerEndEpochMs = futureSleep,
            settings = AppSettings(
                skyTheme = SkyTheme.LIGHT,
                motionPreset = MotionPreset.JELLY,
                solidGlass = true,
                hapticsEnabled = false,
                awayCloudRelay = true,
                userName = "Hazim \"M\" \\ ITB",
                circadianEnabled = true,
                warmGlowEnabled = true,
                brighterColors = true,
            ),
        )

        store.save(original)

        // Verify all generated split files are valid RFC 8259 JSON via org.json
        assertTrue(JSONArray(File(storeDir, SettingsStore.FILE_PLACES).readText()).length() == 2)
        assertTrue(JSONObject(File(storeDir, SettingsStore.FILE_DEVICES).readText()).getJSONArray("d").length() == 5)
        assertTrue(JSONArray(File(storeDir, SettingsStore.FILE_CUSTOM_MOODS).readText()).length() == 3)
        assertTrue(JSONArray(File(storeDir, SettingsStore.FILE_ROUTINES).readText()).length() == 3)
        assertFalse(File(storeDir, SettingsStore.FILE_DEVICES_LIVE).exists())

        // Reload from brand-new SettingsStore + cold XmlBackedSharedPreferences
        val reloaded = SettingsStore(XmlBackedSharedPreferences(prefsFile), storeDir).load()
        val expectedSanitized = original.copy(
            customMoods = original.customMoods.map {
                if (it.id == "m-3") it.copy(coverImageFile = null) else it
            },
        )
        assertEquals(expectedSanitized, reloaded)

        // Now test live delta overlay transitions: RGB -> null, null -> RGB, rssi -> null, brightness/kelvin/isOn
        val liveEdited = reloaded.copy(
            devices = reloaded.devices.map { d ->
                when (d.id) {
                    "dev-wiz-1" -> d.copy(isOn = false, brightness = 12, kelvin = 2200, rgb = null, rssiDbm = null)
                    "dev-tuya-2" -> d.copy(isOn = true, brightness = 95, kelvin = 5000, rgb = Triple(5, 6, 7), rssiDbm = -41)
                    else -> d
                }
            },
        )
        val freshStore = SettingsStore(XmlBackedSharedPreferences(prefsFile), storeDir)
        assertEquals(expectedSanitized, freshStore.load())
        freshStore.save(liveEdited)
        assertTrue(File(storeDir, SettingsStore.FILE_DEVICES_LIVE).exists())
        // Validate live overlay JSON via org.json too
        assertEquals(2, JSONObject(File(storeDir, SettingsStore.FILE_DEVICES_LIVE).readText()).getJSONArray("d").length())

        val reloadedAfterLive = SettingsStore(XmlBackedSharedPreferences(prefsFile), storeDir).load()
        assertEquals(liveEdited, reloadedAfterLive)

        // Reverting live state back to base deletes devices_live.json
        freshStore.save(reloaded)
        assertFalse(File(storeDir, SettingsStore.FILE_DEVICES_LIVE).exists())
        assertEquals(reloaded, SettingsStore(XmlBackedSharedPreferences(prefsFile), storeDir).load())

        // Static edit bumps generation, clears live overlay, and stale live overlay from older gen is ignored
        freshStore.save(liveEdited)
        val staleLiveCopy = File(storeDir, SettingsStore.FILE_DEVICES_LIVE).readText()
        val renamed = liveEdited.copy(
            devices = liveEdited.devices.map { if (it.id == "dev-wiz-1") it.copy(name = "Ceiling Renamed", brightness = 88) else it },
        )
        freshStore.save(renamed)
        assertFalse(File(storeDir, SettingsStore.FILE_DEVICES_LIVE).exists())

        // Simulate crash leaving stale generation overlay behind on disk
        File(storeDir, SettingsStore.FILE_DEVICES_LIVE).writeText(staleLiveCopy)
        val afterCrashReload = SettingsStore(XmlBackedSharedPreferences(prefsFile), storeDir).load()
        assertEquals(renamed, afterCrashReload)
        assertEquals(88, afterCrashReload.devices.first { it.id == "dev-wiz-1" }.brightness)
    }

    // ==================== 2. LEGACY v0.2.8 MIGRATION ====================

    @Test
    fun legacyV028MigrationPreservesEveryFieldAndShrinksXmlOver100x() {
        val prefsFile = File(tempFolder.newFolder("mig_prefs"), "wick_state_v1.xml")
        val storeDir = tempFolder.newFolder("mig_store")
        val legacyPrefs = XmlBackedSharedPreferences(prefsFile)
        val legacyState = buildAccountState(deviceCount = 100, roomCount = 30, moodCount = 100, routineCount = 100)

        LegacyMonolithicStore(legacyPrefs).save(legacyState)
        val legacyXmlBytes = prefsFile.length()
        assertTrue("Expected bloated v0.2.8 XML > 100KB, got $legacyXmlBytes", legacyXmlBytes > 100_000L)
        assertFalse(File(storeDir, SettingsStore.FILE_DEVICES).exists())

        // Upgrade to new SettingsStore
        val upgradedPrefs = XmlBackedSharedPreferences(prefsFile)
        val store = SettingsStore(upgradedPrefs, storeDir)
        val loaded = store.load()
        assertEquals(legacyState, loaded)

        // First save migrates collections to split unescaped files and cleans legacy XML keys
        val toggled = loaded.copy(settings = loaded.settings.copy(hapticsEnabled = !loaded.settings.hapticsEnabled))
        store.save(toggled)

        val migratedXmlBytes = prefsFile.length()
        assertTrue("Expected migrated XML < 2KB, got $migratedXmlBytes", migratedXmlBytes < 2_000L)
        assertFalse(upgradedPrefs.contains(SettingsStore.LEGACY_KEY_PLACES))
        assertFalse(upgradedPrefs.contains(SettingsStore.LEGACY_KEY_DEVICES))
        assertFalse(upgradedPrefs.contains(SettingsStore.LEGACY_KEY_CUSTOM_MOODS))
        assertFalse(upgradedPrefs.contains(SettingsStore.LEGACY_KEY_ROUTINES))
        assertTrue(File(storeDir, SettingsStore.FILE_PLACES).isFile)
        assertTrue(File(storeDir, SettingsStore.FILE_DEVICES).isFile)
        assertTrue(File(storeDir, SettingsStore.FILE_CUSTOM_MOODS).isFile)
        assertTrue(File(storeDir, SettingsStore.FILE_ROUTINES).isFile)

        // Cold reload after migration matches 100%
        val reloadedAfterMigration = SettingsStore(XmlBackedSharedPreferences(prefsFile), storeDir).load()
        assertEquals(toggled, reloadedAfterMigration)
    }

    // ==================== 3. CRASH & CORRUPTION SAFETY ====================

    @Test
    fun corruptedFilesGracefullyFallbackWithoutCrashingAndNoTmpOrphansRemain() {
        val prefsFile = File(tempFolder.newFolder("corrupt_prefs"), "wick_state_v1.xml")
        val storeDir = tempFolder.newFolder("corrupt_store")
        val store = SettingsStore(XmlBackedSharedPreferences(prefsFile), storeDir)
        val valid = buildAccountState(deviceCount = 5, roomCount = 2, moodCount = 3, routineCount = 3)
        store.save(valid)

        // No .tmp orphans left behind
        val tmpFiles = storeDir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("Unexpected .tmp orphans: $tmpFiles", tmpFiles.isEmpty())

        // Corrupt ONLY devices_live.json -> base devices remain intact!
        File(storeDir, SettingsStore.FILE_DEVICES_LIVE).writeText("{\"g\":1,\"d\":[{\"id\":\"broken")
        val afterCorruptLive = SettingsStore(XmlBackedSharedPreferences(prefsFile), storeDir).load()
        assertEquals(valid.devices, afterCorruptLive.devices)

        // Corrupt ALL 4 split files -> graceful fallback to defaults, zero exceptions!
        File(storeDir, SettingsStore.FILE_PLACES).writeText("{corrupt!!!")
        File(storeDir, SettingsStore.FILE_DEVICES).writeText("[{\"id\":\"truncated")
        File(storeDir, SettingsStore.FILE_CUSTOM_MOODS).writeText("not-json-at-all")
        File(storeDir, SettingsStore.FILE_ROUTINES).writeText("[1, 2, 3")

        val recovered = SettingsStore(XmlBackedSharedPreferences(prefsFile), storeDir).load()
        assertEquals(listOf(PlaceItem.Default), recovered.places)
        assertEquals(emptyList<LightDevice>(), recovered.devices)
        assertEquals(emptyList<CustomMood>(), recovered.customMoods)
        assertEquals(RoomState.defaultRoutines(), recovered.routines)
    }

    // ==================== 4. UI-ONLY SELECTION & LOCAL NETWORK BINDER ====================

    @Test
    fun uiOnlySelectRoomAndSelectDeviceScopeDoZeroPersistenceAndZeroWidgetIpc() = runBlocking {
        val prefsFile = File(tempFolder.newFolder("ui_sel_prefs"), "wick_state_v1.xml")
        val storeDir = tempFolder.newFolder("ui_sel_store")
        val prefs = XmlBackedSharedPreferences(prefsFile)
        val store = SettingsStore(prefs, storeDir)
        val huge = buildAccountState(deviceCount = 100, roomCount = 30, moodCount = 100, routineCount = 100)
        store.save(huge)

        val widgetCalls = AtomicInteger(0)
        val repo = WickRepository(
            appContext = null,
            store = SettingsStore(prefs, storeDir),
            lanNetworkProvider = NoOpLanNetworkProvider,
            widgetUpdater = { widgetCalls.incrementAndGet() },
            ioDispatcher = Dispatchers.IO,
            persistCoalesceDelayMs = 10L,
        )
        try {
            prefs.resetCounters()
            val dirBytesBefore = totalFileWritesStamp(storeDir)

            val rooms = repo.state.value.availableRooms
            val devIds = repo.state.value.devices.take(10).map { it.id }
            repeat(10) { i ->
                repo.selectRoom(rooms[i % rooms.size])
                repo.selectDeviceScope(devIds[i % devIds.size])
            }
            repo.awaitPersistenceIdle()

            assertEquals("UI-only selection must trigger 0 SharedPreferences writes", 0, prefs.writeCount)
            assertEquals("UI-only selection must write 0 XML bytes", 0L, prefs.totalBytesWritten)
            assertEquals("UI-only selection must trigger 0 widget IPCs", 0, widgetCalls.get())
            assertEquals(dirBytesBefore, totalFileWritesStamp(storeDir))
            assertEquals(rooms[9 % rooms.size], repo.state.value.selectedRoom)
            assertEquals(devIds[9 % devIds.size], repo.state.value.selectedDeviceId)
        } finally {
            repo.closeForTest()
        }
    }

    @Test
    fun localNetworkBinderDefersRegistrationOffCallingThread() = runBlocking {
        val callingThread = Thread.currentThread()
        val providerCalledOnCallingThread = AtomicBoolean(false)
        val bgThread = AtomicReference<Thread?>(null)
        val bgRanLatch = CountDownLatch(1)
        val allowBgToStart = CountDownLatch(1)
        val singleIo = Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-network-binder-io").apply { isDaemon = true }
        }
        val dispatcher = singleIo.asCoroutineDispatcher()
        try {
            val provider = AndroidLanNetworkProvider(
                cmProvider = {
                    if (Thread.currentThread() === callingThread) {
                        providerCalledOnCallingThread.set(true)
                    } else {
                        allowBgToStart.await(2, TimeUnit.SECONDS)
                        bgThread.set(Thread.currentThread())
                        bgRanLatch.countDown()
                    }
                    null
                },
                callbackDispatcher = dispatcher,
            )
            // Constructor returned immediately without synchronously touching ConnectivityManager on calling thread
            assertFalse("ConnectivityManager must not be queried synchronously on calling thread", providerCalledOnCallingThread.get())
            allowBgToStart.countDown()
            assertTrue("Background registration coroutine should run off calling thread", bgRanLatch.await(3, TimeUnit.SECONDS))
            provider.registrationJob.join()
            assertNotNull(bgThread.get())
            assertTrue(bgThread.get() !== callingThread)
            // Safe fallback queries when cm is null
            assertNull(provider.wifiNetworkHandle())
            assertFalse(provider.isVpnActive())
        } finally {
            dispatcher.close()
            singleIo.shutdownNow()
        }
    }

    // ==================== 5. CONCURRENT MAIN + IO STRESS TEST ====================

    @Test
    fun concurrentMainAndIoMutationsNeverDropFinalStateOrCorruptDisk() = runBlocking {
        val prefsFile = File(tempFolder.newFolder("stress_prefs"), "wick_state_v1.xml")
        val storeDir = tempFolder.newFolder("stress_store")
        val prefs = XmlBackedSharedPreferences(prefsFile)
        val store = SettingsStore(prefs, storeDir)
        val seed = buildAccountState(deviceCount = 50, roomCount = 10, moodCount = 20, routineCount = 20)
        store.save(seed)

        val repo = WickRepository(
            appContext = null,
            store = SettingsStore(prefs, storeDir),
            lanNetworkProvider = NoOpLanNetworkProvider,
            widgetUpdater = {},
            ioDispatcher = Dispatchers.IO,
            persistCoalesceDelayMs = 15L,
        )
        try {
            // Fire 200 concurrent mutations across Main-like + IO-like threads (mix of immediate + coalesced)
            val jobs = listOf(
                async(Dispatchers.Default) {
                    repeat(60) { i ->
                        repo.setBrightness(10 + (i % 85)) // coalesced
                        if (i % 7 == 0) repo.toggleHaptics() // immediate
                    }
                },
                async(Dispatchers.IO) {
                    repeat(60) { i ->
                        repo.setKelvin(2200 + (i % 40) * 100) // coalesced
                        if (i % 10 == 0) repo.setUserName("User_$i") // immediate
                    }
                },
                async(Dispatchers.Default) {
                    repeat(40) { i ->
                        repo.toggleDevice("dev-${i % 50}") // immediate
                    }
                },
                async(Dispatchers.IO) {
                    repeat(20) { i ->
                        repo.addDevice(
                            LightDevice(
                                id = "stress-added-$i",
                                name = "Added $i",
                                room = "StressRoom",
                                brand = "WiZ",
                                protocol = ProtocolKind.WIZ_UDP,
                                form = LampForm.CEILING_DOWNLIGHT,
                                ipAddress = "192.168.10.${10 + i}",
                            ),
                        )
                    }
                },
            )
            jobs.awaitAll()
            // Final deterministic marker mutation
            repo.setUserName("FINAL_CONSISTENT_STATE")
            repo.awaitPersistenceIdle(timeoutMs = 10_000L)

            val expectedFinal = repo.state.value
            assertEquals(70, expectedFinal.devices.size)
            assertEquals("FINAL_CONSISTENT_STATE", expectedFinal.settings.userName)

            // Cold reload from disk via fresh SettingsStore must match final in-memory persisted fields 100%
            val reloaded = SettingsStore(XmlBackedSharedPreferences(prefsFile), storeDir).load()
            assertEquals(expectedFinal.settings, reloaded.settings)
            assertEquals(expectedFinal.power, reloaded.power)
            assertEquals(expectedFinal.brightness, reloaded.brightness)
            assertEquals(expectedFinal.kelvin, reloaded.kelvin)
            assertEquals(expectedFinal.activeScene, reloaded.activeScene)
            assertEquals(expectedFinal.devices, reloaded.devices)
            assertEquals(expectedFinal.places, reloaded.places)
            assertEquals(expectedFinal.customMoods, reloaded.customMoods)
            assertEquals(expectedFinal.routines, reloaded.routines)
            assertTrue(storeDir.listFiles()?.none { it.name.endsWith(".tmp") } == true)
        } finally {
            repo.closeForTest()
        }
    }

    // ==================== 6. BEFORE vs AFTER BENCHMARKS ====================

    @Test
    fun benchmarkBeforeVsAfterAcrossAllBadConditions() = runBlocking {
        val threadBean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        val allocSupported = threadBean?.isThreadAllocatedMemorySupported == true
        if (allocSupported) {
            threadBean?.isThreadAllocatedMemoryEnabled = true
        }

        fun measureOp(iterations: Int, warmup: Int = 5, block: (Int) -> Unit): BenchSample {
            repeat(warmup) { block(it) }
            val startAlloc = if (allocSupported) threadBean!!.currentThreadAllocatedBytes else 0L
            val startNs = System.nanoTime()
            repeat(iterations) { block(warmup + it) }
            val elapsedNs = System.nanoTime() - startNs
            val endAlloc = if (allocSupported) threadBean!!.currentThreadAllocatedBytes else 0L
            return BenchSample(
                avgMs = (elapsedNs.toDouble() / iterations) / 1_000_000.0,
                avgAllocKb = max(0L, endAlloc - startAlloc).toDouble() / iterations / 1024.0,
            )
        }

        val huge100 = buildAccountState(deviceCount = 100, roomCount = 30, moodCount = 100, routineCount = 100)
        val huge200 = buildAccountState(deviceCount = 200, roomCount = 50, moodCount = 100, routineCount = 100)

        // ---------- Benchmark A: 1-bit setting toggle (haptics) on 100d/30r/100m/100rt ----------
        val legacyHapticsPrefs = XmlBackedSharedPreferences(File(tempFolder.newFolder("b_lh"), "wick_state_v1.xml"))
        val legacyHapticsStore = LegacyMonolithicStore(legacyHapticsPrefs)
        legacyHapticsStore.save(huge100)
        val s100HapticsOn = huge100.copy(settings = huge100.settings.copy(hapticsEnabled = true))
        val s100HapticsOff = huge100.copy(settings = huge100.settings.copy(hapticsEnabled = false))

        legacyHapticsPrefs.resetCounters()
        val beforeHaptics = measureOp(iterations = 50, warmup = 25) { i ->
            legacyHapticsStore.save(if (i % 2 == 0) s100HapticsOff else s100HapticsOn)
        }
        val beforeHapticsBytesPerSave = legacyHapticsPrefs.totalBytesWritten / 75L

        val newHapticsDir = tempFolder.newFolder("b_nh_dir")
        val newHapticsPrefs = XmlBackedSharedPreferences(File(tempFolder.newFolder("b_nh"), "wick_state_v1.xml"))
        val newHapticsStore = SettingsStore(newHapticsPrefs, newHapticsDir)
        newHapticsStore.save(huge100)

        newHapticsPrefs.resetCounters()
        val afterHaptics = measureOp(iterations = 200, warmup = 40) { i ->
            newHapticsStore.save(if (i % 2 == 0) s100HapticsOff else s100HapticsOn)
        }
        val afterHapticsBytesPerSave = newHapticsPrefs.totalBytesWritten / 240L

        // ---------- Benchmark B: Brightness scrub / LAN poll (100 devices live update) ----------
        val legacyScrubPrefs = XmlBackedSharedPreferences(File(tempFolder.newFolder("b_ls"), "wick_state_v1.xml"))
        val legacyScrubStore = LegacyMonolithicStore(legacyScrubPrefs)
        legacyScrubStore.save(huge100)
        val scrubFrames = (1..25).map { step ->
            val b = 20 + (step * 3) % 75
            huge100.copy(
                brightness = b,
                devices = huge100.devices.map { d -> d.copy(brightness = b, kelvin = 2800 + step * 50) },
            )
        }

        legacyScrubPrefs.resetCounters()
        val beforeScrub = measureOp(iterations = 30, warmup = 15) { i ->
            legacyScrubStore.save(scrubFrames[i % scrubFrames.size])
        }
        val beforeScrubBytesPerSave = legacyScrubPrefs.totalBytesWritten / 45L

        val newScrubDir = tempFolder.newFolder("b_ns_dir")
        val newScrubPrefs = XmlBackedSharedPreferences(File(tempFolder.newFolder("b_ns"), "wick_state_v1.xml"))
        val newScrubStore = SettingsStore(newScrubPrefs, newScrubDir)
        newScrubStore.save(huge100)

        newScrubPrefs.resetCounters()
        val afterScrub = measureOp(iterations = 100, warmup = 30) { i ->
            newScrubStore.save(scrubFrames[i % scrubFrames.size])
        }
        val liveOverlaySize = File(newScrubDir, SettingsStore.FILE_DEVICES_LIVE).length()
        val afterScrubBytesPerSave = liveOverlaySize + (newScrubPrefs.totalBytesWritten / 130L)

        // Single-room scrub (4 of 100 devices)
        val room4Frames = (1..25).map { step ->
            val b = 25 + (step * 3) % 70
            huge100.copy(
                brightness = b,
                devices = huge100.devices.mapIndexed { idx, d -> if (idx < 4) d.copy(brightness = b) else d },
            )
        }
        newScrubPrefs.resetCounters()
        val afterRoomScrub = measureOp(iterations = 100, warmup = 30) { i ->
            newScrubStore.save(room4Frames[i % room4Frames.size])
        }
        val roomLiveOverlaySize = File(newScrubDir, SettingsStore.FILE_DEVICES_LIVE).length()
        val afterRoomScrubBytes = roomLiveOverlaySize + (newScrubPrefs.totalBytesWritten / 130L)

        // ---------- Benchmark C: 20 UI-only selectRoom / selectDeviceScope taps ----------
        val legacyTapPrefs = XmlBackedSharedPreferences(File(tempFolder.newFolder("b_ltap"), "wick_state_v1.xml"))
        val legacyTapStore = LegacyMonolithicStore(legacyTapPrefs)
        legacyTapStore.save(huge100)
        val rooms = huge100.availableRooms
        val devIds = huge100.devices.take(10).map { it.id }

        legacyTapPrefs.resetCounters()
        val before20Taps = measureOp(iterations = 10, warmup = 2) {
            var cur = huge100
            repeat(10) { t ->
                cur = cur.copy(selectedRoom = rooms[t % rooms.size], selectedDeviceId = null)
                legacyTapStore.save(cur)
                cur = cur.copy(selectedDeviceId = devIds[t % devIds.size])
                legacyTapStore.save(cur)
            }
        }
        val before20TapsBytes = legacyTapPrefs.totalBytesWritten / 12L

        val newTapDir = tempFolder.newFolder("b_ntap_dir")
        val newTapPrefs = XmlBackedSharedPreferences(File(tempFolder.newFolder("b_ntap"), "wick_state_v1.xml"))
        SettingsStore(newTapPrefs, newTapDir).save(huge100)
        val tapRepo = WickRepository(
            appContext = null,
            store = SettingsStore(newTapPrefs, newTapDir),
            lanNetworkProvider = NoOpLanNetworkProvider,
            widgetUpdater = {},
            ioDispatcher = Dispatchers.IO,
        )
        newTapPrefs.resetCounters()
        val after20Taps = measureOp(iterations = 100, warmup = 10) {
            repeat(10) { t ->
                tapRepo.selectRoom(rooms[t % rooms.size])
                tapRepo.selectDeviceScope(devIds[t % devIds.size])
            }
        }
        tapRepo.awaitPersistenceIdle()
        val after20TapsBytes = newTapPrefs.totalBytesWritten
        tapRepo.closeForTest()

        // ---------- Benchmark D: 100 sequential addDevice (Before) vs 1 batch addDevices (After) ----------
        val devicesToAdd = huge100.devices
        val emptyBase = huge100.copy(devices = emptyList())

        val legacyBulkPrefs = XmlBackedSharedPreferences(File(tempFolder.newFolder("b_lbulk"), "wick_state_v1.xml"))
        val legacyBulkStore = LegacyMonolithicStore(legacyBulkPrefs)
        val beforeBulk = measureOp(iterations = 3, warmup = 1) {
            legacyBulkPrefs.resetCounters()
            var cur = emptyBase
            for (d in devicesToAdd) {
                cur = cur.copy(devices = cur.devices + d)
                legacyBulkStore.save(cur)
            }
        }
        val beforeBulkBytes = legacyBulkPrefs.totalBytesWritten

        val newBulkDir = tempFolder.newFolder("b_nbulk_dir")
        val newBulkPrefs = XmlBackedSharedPreferences(File(tempFolder.newFolder("b_nbulk"), "wick_state_v1.xml"))
        val afterBulk = measureOp(iterations = 20, warmup = 3) {
            newBulkPrefs.resetCounters()
            val s = SettingsStore(newBulkPrefs, newBulkDir)
            s.save(emptyBase)
            newBulkPrefs.resetCounters()
            s.save(emptyBase.copy(devices = devicesToAdd))
        }
        val afterBulkBytes = File(newBulkDir, SettingsStore.FILE_DEVICES).length()

        // Verify WickRepository.addDevices(100) performs 1 single batch persistence
        val repoBulkDir = tempFolder.newFolder("b_rbulk_dir")
        val repoBulkPrefs = XmlBackedSharedPreferences(File(tempFolder.newFolder("b_rbulk"), "wick_state_v1.xml"))
        SettingsStore(repoBulkPrefs, repoBulkDir).save(emptyBase)
        val bulkRepo = WickRepository(
            appContext = null,
            store = SettingsStore(repoBulkPrefs, repoBulkDir),
            lanNetworkProvider = NoOpLanNetworkProvider,
            widgetUpdater = {},
            ioDispatcher = Dispatchers.IO,
        )
        bulkRepo.addDevices(devicesToAdd)
        bulkRepo.awaitPersistenceIdle()
        assertEquals(100, bulkRepo.state.value.devices.size)
        assertEquals(100, SettingsStore(XmlBackedSharedPreferences(File(repoBulkPrefs.file.absolutePath)), repoBulkDir).load().devices.size)
        bulkRepo.closeForTest()

        // ---------- Benchmark E: Cold load() & Disk Footprint (100d & 200d) ----------
        val legacyLoad100File = File(tempFolder.newFolder("b_ll100"), "wick_state_v1.xml")
        LegacyMonolithicStore(XmlBackedSharedPreferences(legacyLoad100File)).save(huge100)
        val beforeLoad100Disk = legacyLoad100File.length()
        val beforeLoad100 = measureOp(iterations = 30, warmup = 5) {
            LegacyMonolithicStore(XmlBackedSharedPreferences(legacyLoad100File)).load()
        }

        val newLoad100File = File(tempFolder.newFolder("b_nl100"), "wick_state_v1.xml")
        val newLoad100Dir = tempFolder.newFolder("b_nl100_dir")
        SettingsStore(XmlBackedSharedPreferences(newLoad100File), newLoad100Dir).save(huge100)
        val afterLoad100Disk = newLoad100File.length() + directoryBytes(newLoad100Dir)
        val afterLoad100 = measureOp(iterations = 100, warmup = 30) {
            SettingsStore(XmlBackedSharedPreferences(newLoad100File), newLoad100Dir).load()
        }

        val legacyLoad200File = File(tempFolder.newFolder("b_ll200"), "wick_state_v1.xml")
        LegacyMonolithicStore(XmlBackedSharedPreferences(legacyLoad200File)).save(huge200)
        val beforeLoad200Disk = legacyLoad200File.length()
        val beforeLoad200 = measureOp(iterations = 30, warmup = 10) {
            LegacyMonolithicStore(XmlBackedSharedPreferences(legacyLoad200File)).load()
        }

        val newLoad200File = File(tempFolder.newFolder("b_nl200"), "wick_state_v1.xml")
        val newLoad200Dir = tempFolder.newFolder("b_nl200_dir")
        SettingsStore(XmlBackedSharedPreferences(newLoad200File), newLoad200Dir).save(huge200)
        val afterLoad200Disk = newLoad200File.length() + directoryBytes(newLoad200Dir)
        val afterLoad200 = measureOp(iterations = 80, warmup = 25) {
            SettingsStore(XmlBackedSharedPreferences(newLoad200File), newLoad200Dir).load()
        }

        // ---------- Print Formatted Summary Table ----------
        println("=== PR #7 BEFORE vs AFTER BENCHMARKS ===")
        println(
            "1) 1-bit haptics toggle (100d): " +
                "Before=${"%.3f".format(beforeHaptics.avgMs)}ms / ${"%.1f".format(beforeHaptics.avgAllocKb)}KB alloc / ${beforeHapticsBytesPerSave}B disk | " +
                "After=${"%.3f".format(afterHaptics.avgMs)}ms / ${"%.1f".format(afterHaptics.avgAllocKb)}KB alloc / ${afterHapticsBytesPerSave}B disk | " +
                "Speedup=${"%.1f".format(beforeHaptics.avgMs / afterHaptics.avgMs)}x, " +
                "Alloc=${"%.1f".format(beforeHaptics.avgAllocKb / max(0.01, afterHaptics.avgAllocKb))}x, " +
                "Disk=${"%.1f".format(beforeHapticsBytesPerSave.toDouble() / afterHapticsBytesPerSave)}x",
        )
        println(
            "2a) Full-home 100d scrub/poll: " +
                "Before=${"%.3f".format(beforeScrub.avgMs)}ms / ${"%.1f".format(beforeScrub.avgAllocKb)}KB alloc / ${beforeScrubBytesPerSave}B disk | " +
                "After=${"%.3f".format(afterScrub.avgMs)}ms / ${"%.1f".format(afterScrub.avgAllocKb)}KB alloc / ${afterScrubBytesPerSave}B disk (live=${liveOverlaySize}B) | " +
                "Speedup=${"%.1f".format(beforeScrub.avgMs / afterScrub.avgMs)}x, " +
                "Alloc=${"%.1f".format(beforeScrub.avgAllocKb / max(0.01, afterScrub.avgAllocKb))}x, " +
                "Disk=${"%.1f".format(beforeScrubBytesPerSave.toDouble() / afterScrubBytesPerSave)}x",
        )
        println(
            "2b) Single-room 4/100d scrub:  " +
                "After=${"%.3f".format(afterRoomScrub.avgMs)}ms / ${"%.1f".format(afterRoomScrub.avgAllocKb)}KB alloc / ${afterRoomScrubBytes}B disk (live=${roomLiveOverlaySize}B) | " +
                "Speedup=${"%.1f".format(beforeScrub.avgMs / afterRoomScrub.avgMs)}x, " +
                "Disk=${"%.1f".format(beforeScrubBytesPerSave.toDouble() / afterRoomScrubBytes)}x",
        )
        println(
            "3) 20 UI-only scope taps (100d): " +
                "Before=${"%.3f".format(before20Taps.avgMs)}ms / ${"%.1f".format(before20Taps.avgAllocKb)}KB alloc / ${before20TapsBytes}B disk | " +
                "After=${"%.4f".format(after20Taps.avgMs)}ms / ${"%.2f".format(after20Taps.avgAllocKb)}KB alloc / ${after20TapsBytes}B disk | " +
                "Speedup=${"%.0f".format(before20Taps.avgMs / max(0.0001, after20Taps.avgMs))}x, Disk=inf (100% eliminated)",
        )
        println(
            "4) 100 bulk addDevices vs seq: " +
                "Before=${"%.2f".format(beforeBulk.avgMs)}ms / ${"%.1f".format(beforeBulk.avgAllocKb)}KB alloc / ${beforeBulkBytes}B disk | " +
                "After=${"%.3f".format(afterBulk.avgMs)}ms / ${"%.1f".format(afterBulk.avgAllocKb)}KB alloc / ${afterBulkBytes}B disk | " +
                "Speedup=${"%.1f".format(beforeBulk.avgMs / afterBulk.avgMs)}x, " +
                "Disk=${"%.1f".format(beforeBulkBytes.toDouble() / afterBulkBytes)}x",
        )
        println(
            "5a) Cold load 100d/30r/100m/100rt: " +
                "Before=${"%.3f".format(beforeLoad100.avgMs)}ms / ${"%.1f".format(beforeLoad100.avgAllocKb)}KB alloc / ${beforeLoad100Disk}B disk | " +
                "After=${"%.3f".format(afterLoad100.avgMs)}ms / ${"%.1f".format(afterLoad100.avgAllocKb)}KB alloc / ${afterLoad100Disk}B disk | " +
                "Speedup=${"%.1f".format(beforeLoad100.avgMs / afterLoad100.avgMs)}x, " +
                "Alloc=${"%.1f".format(beforeLoad100.avgAllocKb / max(0.01, afterLoad100.avgAllocKb))}x, " +
                "Disk=${"%.2f".format(beforeLoad100Disk.toDouble() / afterLoad100Disk)}x",
        )
        println(
            "5b) Cold load 200d/50r/100m/100rt: " +
                "Before=${"%.3f".format(beforeLoad200.avgMs)}ms / ${"%.1f".format(beforeLoad200.avgAllocKb)}KB alloc / ${beforeLoad200Disk}B disk | " +
                "After=${"%.3f".format(afterLoad200.avgMs)}ms / ${"%.1f".format(afterLoad200.avgAllocKb)}KB alloc / ${afterLoad200Disk}B disk | " +
                "Speedup=${"%.1f".format(beforeLoad200.avgMs / afterLoad200.avgMs)}x, " +
                "Alloc=${"%.1f".format(beforeLoad200.avgAllocKb / max(0.01, afterLoad200.avgAllocKb))}x, " +
                "Disk=${"%.2f".format(beforeLoad200Disk.toDouble() / afterLoad200Disk)}x",
        )

        // ---------- Hard Regression Assertions ----------
        // 1. Haptics toggle: >50x less disk write, >15x faster, >20x less alloc
        assertTrue(
            "Expected haptics disk reduction >50x (before=$beforeHapticsBytesPerSave, after=$afterHapticsBytesPerSave)",
            beforeHapticsBytesPerSave.toDouble() / afterHapticsBytesPerSave > 50.0,
        )
        assertTrue(
            "Expected haptics speedup >15x (before=${beforeHaptics.avgMs}ms, after=${afterHaptics.avgMs}ms)",
            beforeHaptics.avgMs / afterHaptics.avgMs > 15.0,
        )
        if (allocSupported) {
            assertTrue(
                "Expected haptics alloc reduction >20x (before=${beforeHaptics.avgAllocKb}KB, after=${afterHaptics.avgAllocKb}KB)",
                beforeHaptics.avgAllocKb / max(0.01, afterHaptics.avgAllocKb) > 20.0,
            )
        }

        // 2. Brightness scrub / LAN poll: >15x less disk write, >5x faster
        assertTrue(
            "Expected scrub disk reduction >15x (before=$beforeScrubBytesPerSave, after=$afterScrubBytesPerSave)",
            beforeScrubBytesPerSave.toDouble() / afterScrubBytesPerSave > 15.0,
        )
        assertTrue(
            "Expected scrub speedup >5x (before=${beforeScrub.avgMs}ms, after=${afterScrub.avgMs}ms)",
            beforeScrub.avgMs / afterScrub.avgMs > 5.0,
        )

        // 3. UI-only 20 taps: 0 B disk written
        assertEquals(0L, after20TapsBytes)
        assertTrue(before20TapsBytes > 1_000_000L)

        // 4. Bulk 100 addDevices vs sequential: >100x less disk write, >50x faster
        assertTrue(
            "Expected bulk disk reduction >100x (before=$beforeBulkBytes, after=$afterBulkBytes)",
            beforeBulkBytes.toDouble() / afterBulkBytes > 100.0,
        )
        assertTrue(
            "Expected bulk speedup >50x (before=${beforeBulk.avgMs}ms, after=${afterBulk.avgMs}ms)",
            beforeBulk.avgMs / afterBulk.avgMs > 50.0,
        )

        // 5. Cold load: faster & dramatically smaller on disk (zero &quot; XML bloat)
        assertTrue(
            "Expected cold load 100d speedup >3x (before=${beforeLoad100.avgMs}ms, after=${afterLoad100.avgMs}ms)",
            beforeLoad100.avgMs / afterLoad100.avgMs > 3.0,
        )
        assertTrue(
            "Expected disk footprint reduction >1.5x (before=$beforeLoad100Disk, after=$afterLoad100Disk)",
            beforeLoad100Disk.toDouble() / afterLoad100Disk > 1.5,
        )
    }

    // ==================== HELPERS & FAITHFUL BASELINE HARNESS ====================

    private data class BenchSample(val avgMs: Double, val avgAllocKb: Double)

    private fun directoryBytes(dir: File): Long =
        dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    private fun totalFileWritesStamp(dir: File): Map<String, Pair<Long, Long>> =
        dir.listFiles()?.associate { it.name to (it.length() to it.lastModified()) }.orEmpty()

    private fun buildAccountState(
        deviceCount: Int,
        roomCount: Int,
        moodCount: Int,
        routineCount: Int,
    ): RoomState {
        val places = listOf(
            PlaceItem(id = PlaceItem.DEFAULT_ID, name = "Main Residence"),
            PlaceItem(id = "studio-2", name = "Workshop Studio"),
        )
        val devices = (0 until deviceCount).map { i ->
            val room = "Room ${(i % roomCount) + 1}"
            val isTuya = i % 3 == 0
            LightDevice(
                id = "dev-$i",
                name = "Smart Light ${i + 1}",
                room = room,
                brand = if (isTuya) "Bardi" else "WiZ",
                protocol = if (isTuya) ProtocolKind.BARDI_TUYA_TCP else ProtocolKind.WIZ_UDP,
                form = LampForm.entries[i % LampForm.entries.size],
                ipAddress = "192.168.${1 + (i / 200)}.${10 + (i % 200)}",
                placeId = PlaceItem.DEFAULT_ID,
                capability = if (i % 4 == 3) DeviceCapability.SMART_PLUG else DeviceCapability.LIGHT_RGBTW,
                macAddress = "a8bb50%06x".format(i + 1),
                tuyaDeviceId = if (isTuya) "bf000000000000%04x".format(i) else "",
                tuyaLocalKey = if (isTuya) "localkey_%08x".format(i) else "",
                tuyaVersion = "3.4",
                isOn = i % 5 != 0,
                brightness = 20 + (i * 7) % 80,
                kelvin = 2200 + (i % 10) * 400,
                rgb = if (i % 4 == 0) Triple((i * 19) % 256, (i * 37) % 256, (i * 53) % 256) else null,
                minKelvin = 2200,
                maxKelvin = 6500,
                firmwareVersion = "1.32.0",
                rssiDbm = -45 - (i % 35),
            )
        }
        val moods = (0 until moodCount).map { i ->
            CustomMood(
                id = "mood-$i",
                name = "Custom Mood ${i + 1}",
                brightness = 15 + (i * 5) % 85,
                kelvin = 2200 + (i % 8) * 450,
                rgb = if (i % 2 == 0) Triple((i * 23) % 256, (i * 41) % 256, 200) else null,
                coverPresetId = if (i % 2 == 0) "cozy" else null,
                coverImageFile = if (i % 2 == 1) "cover_$i.webp" else null,
            )
        }
        val routines = (0 until routineCount).map { i ->
            RoutineItem(
                id = "routine-$i",
                name = "Schedule ${i + 1}",
                hour = i % 24,
                minute = (i * 7) % 60,
                scene = ScenePreset.entries[i % ScenePreset.entries.size],
                enabled = i % 3 != 0,
                daysOfWeek = setOf(1, 2, 3, 4, 5),
                targetRoom = if (i % 2 == 0) "Room ${(i % roomCount) + 1}" else null,
            )
        }
        return RoomState(
            places = places,
            activePlaceId = PlaceItem.DEFAULT_ID,
            power = true,
            brightness = 64,
            kelvin = 3000,
            dynamicSpeed = 100,
            activeScene = ScenePreset.EVENING,
            devices = devices,
            customMoods = moods,
            routines = routines,
            widgetPlan = WidgetPlan(),
            widgetLinkState = WidgetLinkState.SYNCED,
            isOffline = false,
            settings = AppSettings(userName = "Hazim", hapticsEnabled = true),
        )
    }

    /**
     * Exact replica of pre-PR #7 v0.2.8 monolithic SettingsStore (org.json + 25-key SharedPreferences)
     * used solely inside this test for faithful Before vs After comparisons.
     */
    private class LegacyMonolithicStore(private val prefs: SharedPreferences) {
        fun load(): RoomState {
            val power = prefs.getBoolean("power", true)
            val brightness = prefs.getInt("brightness", 64).coerceIn(1, 100)
            val kelvin = prefs.getInt("kelvin", 3000).coerceIn(2000, 6500)
            val dynamicSpeed = prefs.getInt("dynamic_speed", 100).coerceIn(10, 200)
            val scene = ScenePreset.byId(prefs.getString("scene", ScenePreset.EVENING.id))
            val sky = SkyTheme.byId(prefs.getString("sky", SkyTheme.DARK.id))
            val motion = MotionPreset.byId(prefs.getString("motion", MotionPreset.BOUNCY.id))
            val solidGlass = prefs.getBoolean("solid_glass", false)
            val haptics = prefs.getBoolean("haptics", true)
            val awayRelay = prefs.getBoolean("away_relay", false)
            val userName = prefs.getString("user_name", "") ?: ""
            val circadian = prefs.getBoolean("circadian_enabled", false)
            val warmGlow = prefs.getBoolean("warm_glow_enabled", false)
            val brighterColors = prefs.getBoolean("brighter_colors", false)
            val wSize = WidgetSize.byId(prefs.getString("widget_size", WidgetSize.COMMAND_4X2.id) ?: "4x2")
            val wMovieTouched = prefs.getBoolean("widget_movie_touched", false)
            val picks = prefs.getString("widget_picks", null)
                ?.split(',')
                ?.mapNotNull { WidgetShortcut.byId(it) }
                ?.takeIf { it.size >= 2 }
                ?: WidgetShortcut.DefaultPicks

            val places = runCatching {
                val arr = JSONArray(prefs.getString("places_json", null) ?: error("none"))
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    PlaceItem(id = o.getString("id"), name = o.getString("name"))
                }.takeIf { it.isNotEmpty() } ?: listOf(PlaceItem.Default)
            }.getOrDefault(listOf(PlaceItem.Default))

            val activePlaceId = prefs.getString("active_place_id", null)
                ?.takeIf { id -> places.any { it.id == id } }
                ?: places.first().id

            val devices = runCatching {
                val arr = JSONArray(prefs.getString("devices_json", null) ?: error("none"))
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    val form = runCatching { LampForm.valueOf(o.getString("form")) }.getOrDefault(LampForm.CEILING_DOWNLIGHT)
                    val cap = runCatching { DeviceCapability.valueOf(o.optString("capability")) }
                        .getOrDefault(if (form == LampForm.SMART_PLUG) DeviceCapability.SMART_PLUG else DeviceCapability.LIGHT_RGBTW)
                    val rgb = if (o.has("r") && o.has("g") && o.has("b")) Triple(o.optInt("r"), o.optInt("g"), o.optInt("b")) else null
                    val loadedMinK = o.optInt("minKelvin", 2000).coerceIn(2000, 6000)
                    val loadedMaxK = o.optInt("maxKelvin", 6500).coerceIn(loadedMinK + 200, 6500)
                    LightDevice(
                        id = o.getString("id"),
                        name = o.getString("name"),
                        room = o.optString("room", "Bedroom"),
                        placeId = o.optString("placeId", PlaceItem.DEFAULT_ID).ifBlank { PlaceItem.DEFAULT_ID },
                        brand = o.optString("brand", "WiZ"),
                        protocol = ProtocolKind.valueOf(o.getString("protocol")),
                        form = form,
                        capability = cap,
                        ipAddress = o.getString("ip"),
                        macAddress = o.optString("mac", ""),
                        tuyaDeviceId = o.optString("tuyaId", ""),
                        tuyaLocalKey = o.optString("tuyaKey", ""),
                        tuyaVersion = o.optString("tuyaVer", "3.4"),
                        isOn = o.optBoolean("on", true),
                        brightness = o.optInt("brightness", 64),
                        kelvin = o.optInt("kelvin", 3000),
                        rgb = rgb,
                        minKelvin = loadedMinK,
                        maxKelvin = loadedMaxK,
                        firmwareVersion = o.optString("fw", ""),
                        rssiDbm = if (o.has("rssi")) o.optInt("rssi") else null,
                    )
                }.filterNot { RoomState.isLegacyPlaceholder(it) }
            }.getOrDefault(emptyList())

            val customMoods = runCatching {
                val arr = JSONArray(prefs.getString("custom_moods_json", null) ?: error("none"))
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    val rgb = if (o.has("r") && o.has("g") && o.has("b")) Triple(o.optInt("r"), o.optInt("g"), o.optInt("b")) else null
                    CustomMood(
                        id = o.getString("id"),
                        name = o.getString("name"),
                        brightness = o.optInt("brightness", 64).coerceIn(1, 100),
                        kelvin = o.optInt("kelvin", 3000).coerceIn(2000, 6500),
                        rgb = rgb,
                        coverPresetId = o.optString("coverPreset", "").ifBlank { null },
                        coverImageFile = o.optString("coverFile", "").ifBlank { null },
                    )
                }
            }.getOrDefault(emptyList())

            val routines = runCatching {
                val arr = JSONArray(prefs.getString("routines_json", null) ?: error("none"))
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    val daysArr = o.optJSONArray("days")
                    val days = buildSet {
                        if (daysArr != null) {
                            for (d in 0 until daysArr.length()) add(daysArr.optInt(d))
                        }
                    }
                    RoutineItem(
                        id = o.getString("id"),
                        name = o.getString("name"),
                        hour = o.getInt("hour"),
                        minute = o.getInt("minute"),
                        scene = ScenePreset.byId(o.optString("scene")) ?: ScenePreset.EVENING,
                        enabled = o.optBoolean("enabled", true),
                        daysOfWeek = days,
                        targetRoom = o.optString("targetRoom", "").ifBlank { null },
                    )
                }
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: RoomState.defaultRoutines()

            val linkState = runCatching {
                WidgetLinkState.valueOf(prefs.getString("widget_link_state", WidgetLinkState.SYNCED.name) ?: "SYNCED")
            }.getOrDefault(WidgetLinkState.SYNCED)
            val sleepEnd = prefs.getLong("sleep_timer_end", 0L).takeIf { it > System.currentTimeMillis() }

            return RoomState(
                places = places,
                activePlaceId = activePlaceId,
                power = power,
                brightness = brightness,
                kelvin = kelvin,
                dynamicSpeed = dynamicSpeed,
                activeScene = scene,
                devices = devices,
                customMoods = customMoods,
                routines = routines,
                widgetPlan = WidgetPlan(size = wSize, picks = picks, movieTouched = wMovieTouched),
                widgetLinkState = linkState,
                isOffline = prefs.getBoolean("is_offline", false),
                sleepTimerEndEpochMs = sleepEnd,
                settings = AppSettings(
                    skyTheme = sky,
                    motionPreset = motion,
                    solidGlass = solidGlass,
                    hapticsEnabled = haptics,
                    awayCloudRelay = awayRelay,
                    userName = userName,
                    circadianEnabled = circadian,
                    warmGlowEnabled = warmGlow,
                    brighterColors = brighterColors,
                ),
            )
        }

        fun save(state: RoomState) {
            val placesArr = JSONArray()
            state.places.forEach { p -> placesArr.put(JSONObject().put("id", p.id).put("name", p.name)) }

            val devicesArr = JSONArray()
            state.devices.forEach { d ->
                val obj = JSONObject()
                    .put("id", d.id)
                    .put("name", d.name)
                    .put("room", d.room)
                    .put("placeId", d.placeId)
                    .put("brand", d.brand)
                    .put("protocol", d.protocol.name)
                    .put("form", d.form.name)
                    .put("capability", d.capability.name)
                    .put("ip", d.ipAddress)
                    .put("mac", d.macAddress)
                    .put("tuyaId", d.tuyaDeviceId)
                    .put("tuyaKey", d.tuyaLocalKey)
                    .put("tuyaVer", d.tuyaVersion)
                    .put("on", d.isOn)
                    .put("brightness", d.brightness)
                    .put("kelvin", d.kelvin)
                    .put("minKelvin", d.minKelvin)
                    .put("maxKelvin", d.maxKelvin)
                    .put("fw", d.firmwareVersion)
                d.rssiDbm?.let { obj.put("rssi", it) }
                d.rgb?.let { (r, g, b) -> obj.put("r", r).put("g", g).put("b", b) }
                devicesArr.put(obj)
            }

            val moodsArr = JSONArray()
            state.customMoods.forEach { m ->
                val obj = JSONObject()
                    .put("id", m.id)
                    .put("name", m.name)
                    .put("brightness", m.brightness)
                    .put("kelvin", m.kelvin)
                m.rgb?.let { (r, g, b) -> obj.put("r", r).put("g", g).put("b", b) }
                m.coverPresetId?.let { obj.put("coverPreset", it) }
                m.coverImageFile?.let { obj.put("coverFile", it) }
                moodsArr.put(obj)
            }

            val routinesArr = JSONArray()
            state.routines.forEach { r ->
                val days = JSONArray()
                r.daysOfWeek.sorted().forEach { days.put(it) }
                val obj = JSONObject()
                    .put("id", r.id)
                    .put("name", r.name)
                    .put("hour", r.hour)
                    .put("minute", r.minute)
                    .put("scene", r.scene.id)
                    .put("enabled", r.enabled)
                    .put("days", days)
                r.targetRoom?.takeIf { it.isNotBlank() }?.let { obj.put("targetRoom", it) }
                routinesArr.put(obj)
            }

            prefs.edit()
                .putString("places_json", placesArr.toString())
                .putString("active_place_id", state.activePlaceId)
                .putBoolean("power", state.power)
                .putInt("brightness", state.brightness)
                .putInt("kelvin", state.kelvin)
                .putInt("dynamic_speed", state.dynamicSpeed)
                .putString("scene", state.activeScene?.id)
                .putString("sky", state.settings.skyTheme.id)
                .putString("motion", state.settings.motionPreset.id)
                .putBoolean("solid_glass", state.settings.solidGlass)
                .putBoolean("haptics", state.settings.hapticsEnabled)
                .putBoolean("away_relay", state.settings.awayCloudRelay)
                .putString("user_name", state.settings.userName)
                .putBoolean("circadian_enabled", state.settings.circadianEnabled)
                .putBoolean("warm_glow_enabled", state.settings.warmGlowEnabled)
                .putBoolean("brighter_colors", state.settings.brighterColors)
                .putLong("sleep_timer_end", state.sleepTimerEndEpochMs ?: 0L)
                .putString("widget_size", state.widgetPlan.size.id)
                .putBoolean("widget_movie_touched", state.widgetPlan.movieTouched)
                .putString("widget_picks", state.widgetPlan.picks.joinToString(",") { it.id })
                .putString("widget_link_state", state.widgetLinkState.name)
                .putBoolean("is_offline", state.isOffline)
                .putString("devices_json", devicesArr.toString())
                .putString("custom_moods_json", moodsArr.toString())
                .putString("routines_json", routinesArr.toString())
                .apply()
        }
    }

    /**
     * Faithful Android SharedPreferences XML implementation writing real `&quot;`-escaped
     * `<map>...</map>` XML files to disk on every `apply()` / `commit()` and unescaping on load.
     */
    private class XmlBackedSharedPreferences(val file: File) : SharedPreferences {
        private val lock = Any()
        private val map = LinkedHashMap<String, Any?>()

        @Volatile
        var writeCount: Int = 0
            private set

        @Volatile
        var totalBytesWritten: Long = 0L
            private set

        init {
            if (file.isFile) {
                loadFromDisk()
            }
        }

        fun resetCounters() {
            writeCount = 0
            totalBytesWritten = 0L
        }

        private fun loadFromDisk() {
            val raw = file.readText(Charsets.UTF_8)
            val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(raw.byteInputStream(Charsets.UTF_8))
            val nodes = doc.documentElement.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                if (n.nodeType != org.w3c.dom.Node.ELEMENT_NODE) continue
                val attrs = n.attributes
                val name = attrs?.getNamedItem("name")?.nodeValue ?: continue
                when (n.nodeName) {
                    "string" -> map[name] = n.textContent
                    "boolean" -> map[name] = attrs.getNamedItem("value").nodeValue.toBoolean()
                    "int" -> map[name] = attrs.getNamedItem("value").nodeValue.toInt()
                    "long" -> map[name] = attrs.getNamedItem("value").nodeValue.toLong()
                    "float" -> map[name] = attrs.getNamedItem("value").nodeValue.toFloat()
                }
            }
        }

        private fun writeToDiskLocked() {
            val sb = StringBuilder(2048)
            sb.append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n")
            for ((k, v) in map) {
                if (v == null) continue
                val ek = escapeXmlAttr(k)
                when (v) {
                    is String -> {
                        sb.append("    <string name=\"").append(ek).append("\">")
                        sb.append(escapeXmlText(v))
                        sb.append("</string>\n")
                    }
                    is Boolean -> sb.append("    <boolean name=\"").append(ek).append("\" value=\"").append(v).append("\" />\n")
                    is Int -> sb.append("    <int name=\"").append(ek).append("\" value=\"").append(v).append("\" />\n")
                    is Long -> sb.append("    <long name=\"").append(ek).append("\" value=\"").append(v).append("\" />\n")
                    is Float -> sb.append("    <float name=\"").append(ek).append("\" value=\"").append(v).append("\" />\n")
                }
            }
            sb.append("</map>\n")
            val bytes = sb.toString().toByteArray(Charsets.UTF_8)
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { it.write(bytes) }
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
            writeCount++
            totalBytesWritten += bytes.size
        }

        private fun escapeXmlAttr(s: String): String = buildString(s.length + 8) {
            for (c in s) {
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(c)
                }
            }
        }

        // Mirrors Android's FastXmlSerializer / XmlUtils string escaping (`"` -> `&quot;`, `&` -> `&amp;`, `<` -> `&lt;`, `>` -> `&gt;`)
        private fun escapeXmlText(s: String): String = buildString((s.length * 1.8).toInt() + 16) {
            for (c in s) {
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    '\n' -> append("&#10;")
                    '\r' -> append("&#13;")
                    else -> append(c)
                }
            }
        }

        override fun getAll(): MutableMap<String, *> = synchronized(lock) { LinkedHashMap(map) }
        override fun getString(key: String?, defValue: String?): String? = synchronized(lock) {
            (map[key] as? String) ?: defValue
        }
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = synchronized(lock) { (map[key] as? Int) ?: defValue }
        override fun getLong(key: String?, defValue: Long): Long = synchronized(lock) { (map[key] as? Long) ?: defValue }
        override fun getFloat(key: String?, defValue: Float): Float = synchronized(lock) { (map[key] as? Float) ?: defValue }
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = synchronized(lock) {
            (map[key] as? Boolean) ?: defValue
        }
        override fun contains(key: String?): Boolean = synchronized(lock) { map.containsKey(key) }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = REMOVED
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                synchronized(lock) {
                    if (clearAll) map.clear()
                    for ((k, v) in updates) {
                        if (v === REMOVED || v == null) map.remove(k) else map[k] = v
                    }
                    writeToDiskLocked()
                }
            }
        }

        companion object {
            private val REMOVED = Any()
        }
    }
}
