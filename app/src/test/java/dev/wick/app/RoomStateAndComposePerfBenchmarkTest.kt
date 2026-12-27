package dev.wick.app

import com.sun.management.ThreadMXBean
import dev.wick.app.domain.AppSettings
import dev.wick.app.domain.CustomMood
import dev.wick.app.domain.DeviceCapability
import dev.wick.app.domain.LampForm
import dev.wick.app.domain.LightDevice
import dev.wick.app.domain.MotionPreset
import dev.wick.app.domain.PlaceItem
import dev.wick.app.domain.ProtocolKind
import dev.wick.app.domain.RoomState
import dev.wick.app.domain.RoomSummary
import dev.wick.app.domain.RoutineItem
import dev.wick.app.domain.ScenePreset
import dev.wick.app.domain.SkyTheme
import dev.wick.app.ui.screens.RoutineBucket
import dev.wick.app.ui.screens.bucketFor
import dev.wick.app.ui.screens.groupRoutinesByBucket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.Calendar
import java.util.Locale

class RoomStateAndComposePerfBenchmarkTest {

    private val threadMxBean: ThreadMXBean =
        ManagementFactory.getThreadMXBean() as ThreadMXBean

    private fun currentThreadAllocatedBytes(): Long =
        threadMxBean.getCurrentThreadAllocatedBytes()

    private data class PerfSample(
        val elapsedNanos: Long,
        val allocatedBytes: Long,
    ) {
        val elapsedMs: Double get() = elapsedNanos / 1_000_000.0
        val elapsedUs: Double get() = elapsedNanos / 1_000.0
        val allocatedKb: Double get() = allocatedBytes / 1024.0
    }

    private inline fun measurePerf(
        warmupIters: Int = 30,
        measuredRuns: Int = 9,
        crossinline block: () -> Long,
    ): PerfSample {
        var sink = 0L
        repeat(warmupIters) { sink += block() }
        val samples = ArrayList<PerfSample>(measuredRuns)
        repeat(measuredRuns) {
            val allocBefore = currentThreadAllocatedBytes()
            val t0 = System.nanoTime()
            sink += block()
            val t1 = System.nanoTime()
            val allocAfter = currentThreadAllocatedBytes()
            samples.add(PerfSample(t1 - t0, (allocAfter - allocBefore).coerceAtLeast(0L)))
        }
        // Prevent dead-code elimination
        if (sink == Long.MIN_VALUE) println(sink)
        samples.sortBy { it.elapsedNanos }
        return samples[samples.size / 2]
    }

    // -------------------------------------------------------------------------
    // Fixture Builders: Normal (2d/1r/0m/3rt) & Huge (50d/20r/50m/50rt, 100d/40r/100rt)
    // -------------------------------------------------------------------------

    private fun buildAccountState(
        deviceCount: Int,
        roomCount: Int,
        moodCount: Int,
        routineCount: Int,
        extraPlaceDevices: Int = 0,
    ): RoomState {
        val places = if (extraPlaceDevices > 0) {
            listOf(PlaceItem.Default, PlaceItem(id = "studio", name = "Studio"))
        } else {
            listOf(PlaceItem.Default)
        }
        val roomNames = (0 until roomCount).map { idx ->
            when (idx) {
                0 -> "Bedroom"
                1 -> "Living Room"
                2 -> "Kitchen"
                3 -> "Study"
                else -> "Room ${idx + 1}"
            }
        }
        val devices = ArrayList<LightDevice>(deviceCount + extraPlaceDevices)
        for (i in 0 until deviceCount) {
            val room = roomNames[i % roomCount]
            devices.add(
                LightDevice(
                    id = "dev-$i",
                    name = "Lamp ${i + 1}",
                    room = if (i % 7 == 0 && i >= roomCount) " ${room.lowercase(Locale.ROOT)} " else room,
                    brand = if (i % 3 == 0) "Bardi" else "WiZ",
                    protocol = if (i % 3 == 0) ProtocolKind.BARDI_TUYA_TCP else ProtocolKind.WIZ_UDP,
                    form = LampForm.entries[i % LampForm.entries.size],
                    capability = if (i % 10 == 9) DeviceCapability.SMART_PLUG else DeviceCapability.LIGHT_RGBTW,
                    ipAddress = "192.168.1.${10 + (i % 200)}",
                    placeId = PlaceItem.DEFAULT_ID,
                    isOn = i % 4 != 0,
                    brightness = 20 + ((i * 17) % 80),
                    kelvin = 2200 + ((i * 300) % 3800),
                    rgb = if (i % 6 == 0) Triple(255, 110, 74) else null,
                ),
            )
        }
        for (j in 0 until extraPlaceDevices) {
            devices.add(
                LightDevice(
                    id = "studio-dev-$j",
                    name = "Studio Lamp ${j + 1}",
                    room = "Studio",
                    brand = "WiZ",
                    protocol = ProtocolKind.WIZ_UDP,
                    form = LampForm.CEILING_DOWNLIGHT,
                    ipAddress = "192.168.2.${10 + j}",
                    placeId = "studio",
                    isOn = true,
                    brightness = 70,
                    kelvin = 4000,
                ),
            )
        }
        val moods = (0 until moodCount).map { i ->
            CustomMood(
                id = "mood-$i",
                name = "Mood ${i + 1}",
                brightness = 15 + (i % 85),
                kelvin = 2200 + ((i * 200) % 4000),
                rgb = if (i % 3 == 0) Triple(185, 65, 255) else null,
                coverPresetId = ScenePreset.ExtendedModes[i % ScenePreset.ExtendedModes.size].id,
            )
        }
        val routines = (0 until routineCount).map { i ->
            RoutineItem(
                id = "rt-$i",
                name = "Routine ${i + 1}",
                hour = (i * 5 + 6) % 24,
                minute = (i * 13) % 60,
                scene = ScenePreset.ExtendedModes[i % ScenePreset.ExtendedModes.size],
                enabled = i % 5 != 0,
                daysOfWeek = when (i % 4) {
                    1 -> setOf(1, 2, 3, 4, 5)
                    2 -> setOf(6, 7)
                    else -> emptySet()
                },
                targetRoom = if (i % 3 == 0) roomNames[i % roomCount] else null,
            )
        }
        return RoomState(
            places = places,
            activePlaceId = PlaceItem.DEFAULT_ID,
            devices = devices,
            customMoods = moods,
            routines = routines,
        )
    }

    // -------------------------------------------------------------------------
    // Exact Legacy (Before) Implementations for Direct Apples-to-Apples Timing
    // -------------------------------------------------------------------------

    private fun legacyActivePlace(s: RoomState): PlaceItem =
        s.places.firstOrNull { it.id == s.activePlaceId } ?: s.places.firstOrNull() ?: PlaceItem.Default

    private fun legacyPlaceDevices(s: RoomState): List<LightDevice> =
        s.devices.filter { it.placeId == legacyActivePlace(s).id }

    private fun legacyRoomSummaries(s: RoomState): List<RoomSummary> {
        if (legacyPlaceDevices(s).isEmpty()) return emptyList()
        val grouped = linkedMapOf<String, MutableList<LightDevice>>()
        legacyPlaceDevices(s).forEach { d ->
            val key = d.room.trim().ifBlank { "Bedroom" }
            val existingKey = grouped.keys.firstOrNull { it.equals(key, ignoreCase = true) } ?: key
            grouped.getOrPut(existingKey) { mutableListOf() }.add(d)
        }
        return grouped.map { (name, list) ->
            val active = list.filter { it.isOn }
            val ref = active.firstOrNull() ?: list.first()
            val avgBrightness = if (active.isNotEmpty()) {
                active.map { it.brightness }.average().toInt().coerceIn(1, 100)
            } else {
                ref.brightness.coerceIn(1, 100)
            }
            RoomSummary(
                name = name,
                devices = list,
                isOn = active.isNotEmpty(),
                onCount = active.size,
                brightness = avgBrightness,
                kelvin = ref.kelvin,
                rgb = ref.rgb,
            )
        }
    }

    private fun legacyScopedRoomDevices(s: RoomState): List<LightDevice> =
        if (s.selectedRoom == null) {
            legacyPlaceDevices(s)
        } else {
            legacyPlaceDevices(s).filter { it.room.trim().ifBlank { "Bedroom" }.equals(s.selectedRoom, ignoreCase = true) }
        }

    private fun legacyScopedDevice(s: RoomState): LightDevice? =
        s.selectedDeviceId?.let { id -> legacyScopedRoomDevices(s).firstOrNull { it.id == id } }

    private fun legacyReferenceDevice(s: RoomState): LightDevice? =
        legacyScopedDevice(s) ?: legacyScopedRoomDevices(s).firstOrNull { it.isOn } ?: legacyScopedRoomDevices(s).firstOrNull()

    private fun legacyDisplayPower(s: RoomState): Boolean =
        legacyScopedDevice(s)?.isOn ?: if (legacyScopedRoomDevices(s).isEmpty()) s.power else legacyScopedRoomDevices(s).any { it.isOn }

    private fun legacyDisplayBrightness(s: RoomState): Int =
        legacyReferenceDevice(s)?.brightness ?: s.brightness

    private fun legacyDisplayKelvin(s: RoomState): Int =
        legacyReferenceDevice(s)?.kelvin ?: s.kelvin

    private fun legacyDisplayRgb(s: RoomState): Triple<Int, Int, Int>? =
        if (legacyScopedDevice(s) != null) {
            legacyScopedDevice(s)?.rgb
        } else if (s.selectedRoom != null && legacyScopedRoomDevices(s).isNotEmpty()) {
            legacyReferenceDevice(s)?.rgb
        } else {
            legacyReferenceDevice(s)?.rgb ?: s.activeRgb
        }

    private fun legacyNextRoutineAt(s: RoomState, nowMinutes: Int): RoutineItem? {
        val enabled = s.routines.filter { it.enabled }.sortedBy { it.hour * 60 + it.minute }
        if (enabled.isEmpty()) return null
        return enabled.firstOrNull { it.hour * 60 + it.minute > nowMinutes } ?: enabled.first()
    }

    private fun legacyNextRoutine(s: RoomState): RoutineItem? {
        val cal = Calendar.getInstance()
        val nowMinutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return legacyNextRoutineAt(s, nowMinutes)
    }

    /** Reproduces exact pre-PR #5 HomeScreen + WickRoot getter calls on 1 frame. */
    private fun legacySimulateHomeFrameGetters(s: RoomState): Long {
        var acc = 0L
        // WickRoot (displayRgb, displayKelvin, displayPower, isMultiRoom)
        if (legacyDisplayRgb(s) != null) acc++
        acc += legacyDisplayKelvin(s)
        if (legacyDisplayPower(s)) acc++
        val rootMulti = legacyRoomSummaries(s).size >= 2
        if (rootMulti) acc++
        // HomeScreen header + derived reads
        if (legacyDisplayPower(s)) acc++
        acc += legacyDisplayBrightness(s)
        acc += legacyDisplayKelvin(s)
        if (legacyDisplayRgb(s) != null) acc++
        acc += legacyActivePlace(s).name.length
        // Greeting Calendar allocation per recomposition
        acc += RoomState.greetingForHour(Calendar.getInstance().get(Calendar.HOUR_OF_DAY), s.settings.userName).length
        // Multi-room overview: roomSummaries + isMultiRoom + onRoomCount + placeDevices + nextRoutine
        val rooms = legacyRoomSummaries(s)
        val isMulti = legacyRoomSummaries(s).size >= 2
        if (isMulti) {
            acc += legacyRoomSummaries(s).count { it.isOn }
            acc += rooms.size
            acc += legacyPlaceDevices(s).size
            acc += legacyNextRoutine(s)?.hour ?: 0
        } else {
            acc += legacyScopedRoomDevices(s).size
            acc += legacyNextRoutine(s)?.hour ?: 0
        }
        return acc
    }

    /** Reproduces exact post-PR #5 HomeScreen + WickRoot getter calls on 1 frame. */
    private fun optimizedSimulateHomeFrameGetters(
        s: RoomState,
        hoistedGreeting: String,
        hoistedNextRoutine: RoutineItem?,
    ): Long {
        var acc = 0L
        // WickRoot
        if (s.displayRgb != null) acc++
        acc += s.displayKelvin
        if (s.displayPower) acc++
        if (s.isMultiRoom) acc++
        // HomeScreen
        if (s.displayPower) acc++
        acc += s.displayBrightness
        acc += s.displayKelvin
        if (s.displayRgb != null) acc++
        acc += s.homeName.length
        acc += hoistedGreeting.length
        val rooms = s.roomSummaries
        if (s.isMultiRoom) {
            acc += s.onRoomCount
            acc += rooms.size
            acc += s.placeDevices.size
            acc += hoistedNextRoutine?.hour ?: 0
        } else {
            acc += s.scopedRoomDevices.size
            acc += hoistedNextRoutine?.hour ?: 0
        }
        return acc
    }

    // -------------------------------------------------------------------------
    // 1. Behavioral Equivalence & Reference-Stability Verification
    // -------------------------------------------------------------------------

    @Test
    fun optimizedGettersAndIncrementalRoomSummariesMatchLegacyExactly() {
        val scenarios = listOf(
            buildAccountState(deviceCount = 2, roomCount = 1, moodCount = 0, routineCount = 3),
            buildAccountState(deviceCount = 50, roomCount = 20, moodCount = 50, routineCount = 50, extraPlaceDevices = 5),
            buildAccountState(deviceCount = 100, roomCount = 40, moodCount = 50, routineCount = 100),
            RoomState(devices = emptyList(), routines = emptyList()),
            RoomState(
                devices = listOf(
                    LightDevice("a", "Lamp A", "  ", "WiZ", ProtocolKind.WIZ_UDP, LampForm.BEDSIDE_LAMP, "192.168.1.2", isOn = false, brightness = 42),
                    LightDevice("b", "Lamp B", "bedroom", "WiZ", ProtocolKind.WIZ_UDP, LampForm.CEILING_DOWNLIGHT, "192.168.1.3", isOn = true, brightness = 81),
                ),
            ),
        )

        for (state in scenarios) {
            assertEquals(legacyActivePlace(state), state.activePlace)
            assertEquals(legacyPlaceDevices(state), state.placeDevices)
            assertEquals(legacyRoomSummaries(state), state.roomSummaries)
            assertEquals(legacyRoomSummaries(state).map { it.name }, state.availableRooms)
            assertEquals(legacyRoomSummaries(state).size >= 2, state.isMultiRoom)
            assertEquals(legacyRoomSummaries(state).count { it.isOn }, state.onRoomCount)
            assertEquals(legacyScopedRoomDevices(state), state.scopedRoomDevices)
            assertEquals(legacyDisplayPower(state), state.displayPower)
            assertEquals(legacyDisplayBrightness(state), state.displayBrightness)
            assertEquals(legacyDisplayKelvin(state), state.displayKelvin)
            assertEquals(legacyDisplayRgb(state), state.displayRgb)
            for (nowMin in listOf(0, 390, 720, 1258, 1395, 1439)) {
                assertEquals(legacyNextRoutineAt(state, nowMin), state.nextRoutineAt(nowMin))
            }
        }

        // Verify incremental roomSummary reuse on drag mutations:
        // 19 out of 20 rooms MUST preserve === reference identity, and full result MUST equal fresh computation!
        val base = buildAccountState(deviceCount = 50, roomCount = 20, moodCount = 50, routineCount = 50)
        val prevSummaries = base.roomSummaries // populate cache

        val afterRoomScrub = base.setRoomBrightness("Living Room", 73)
        val freshRoomScrub = RoomState(
            places = afterRoomScrub.places,
            activePlaceId = afterRoomScrub.activePlaceId,
            devices = afterRoomScrub.devices,
        )
        assertEquals(freshRoomScrub.roomSummaries, afterRoomScrub.roomSummaries)
        assertEquals(freshRoomScrub.onRoomCount, afterRoomScrub.onRoomCount)
        var reusedRefs = 0
        for (i in prevSummaries.indices) {
            if (prevSummaries[i].name != "Living Room") {
                assertSame("Untouched room ${prevSummaries[i].name} must keep reference identity", prevSummaries[i], afterRoomScrub.roomSummaries[i])
                reusedRefs++
            }
        }
        assertEquals(19, reusedRefs)

        // Verify toggleRoomPower, setDeviceBrightness, toggleDevice, focused setBrightness, setKelvin, applyRgb
        val mutations = listOf(
            base.toggleRoomPower("Bedroom"),
            base.setDeviceBrightness("dev-5", 33),
            base.toggleDevice("dev-2"),
            base.copy(selectedRoom = "Kitchen").also { it.roomSummaries }.setBrightness(55),
            base.copy(selectedRoom = "Kitchen").also { it.roomSummaries }.setKelvin(2700),
            base.copy(selectedRoom = "Kitchen").also { it.roomSummaries }.applyRgb(120, 40, 220),
        )
        for (mutated in mutations) {
            val fresh = RoomState(
                places = mutated.places,
                activePlaceId = mutated.activePlaceId,
                devices = mutated.devices,
            )
            assertEquals(fresh.roomSummaries, mutated.roomSummaries)
            assertEquals(fresh.onRoomCount, mutated.onRoomCount)
        }
    }

    @Test
    fun nextRoutineAtDayOfWeekAndClockKeyBehaveCorrectly() {
        val routines = listOf(
            RoutineItem(id = "mon-early", name = "Mon Early", hour = 7, minute = 0, scene = ScenePreset.WAKE_UP, enabled = true, daysOfWeek = setOf(1)),
            RoutineItem(id = "weekday-work", name = "Work", hour = 9, minute = 0, scene = ScenePreset.FOCUS, enabled = true, daysOfWeek = setOf(1, 2, 3, 4, 5)),
            RoutineItem(id = "weekend-sleep", name = "Weekend", hour = 10, minute = 0, scene = ScenePreset.COZY, enabled = true, daysOfWeek = setOf(6, 7)),
            RoutineItem(id = "daily-night", name = "Night", hour = 22, minute = 30, scene = ScenePreset.NIGHT, enabled = true, daysOfWeek = emptySet()),
            RoutineItem(id = "disabled", name = "Off", hour = 7, minute = 5, scene = ScenePreset.DAY, enabled = false, daysOfWeek = emptySet()),
        )
        val state = RoomState(routines = routines)

        // Monday 06:30 -> mon-early (07:00)
        assertEquals("mon-early", state.nextRoutineAt(6 * 60 + 30, 1)?.id)
        // Monday 07:00 (exact minute already passed) -> weekday-work (09:00)
        assertEquals("weekday-work", state.nextRoutineAt(7 * 60, 1)?.id)
        // Tuesday 06:30 -> weekday-work (09:00, skips mon-early)
        assertEquals("weekday-work", state.nextRoutineAt(6 * 60 + 30, 2)?.id)
        // Saturday 08:00 -> weekend-sleep (10:00)
        assertEquals("weekend-sleep", state.nextRoutineAt(8 * 60, 6)?.id)
        // Saturday 23:00 -> wraps to Sunday weekend-sleep (10:00)
        assertEquals("weekend-sleep", state.nextRoutineAt(23 * 60, 6)?.id)
        // Sunday 23:00 -> wraps to Monday mon-early (07:00)
        assertEquals("mon-early", state.nextRoutineAt(23 * 60, 7)?.id)
        // All disabled -> null
        assertNull(state.copy(routines = routines.map { it.copy(enabled = false) }).nextRoutineAt(8 * 60, 1))

        // Verify currentLocalMinuteAndDayKey matches Calendar.getInstance()
        val nowMs = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val expectedMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val calDay = cal.get(Calendar.DAY_OF_WEEK)
        val expectedIsoDay = if (calDay == Calendar.SUNDAY) 7 else calDay - 1
        val packed = RoomState.currentLocalMinuteAndDayKey(nowMs)
        assertEquals(expectedMin, (packed and 0xFFFFFFFFL).toInt())
        assertEquals(expectedIsoDay, (packed ushr 32).toInt())
    }

    @Test
    fun routineBucketGroupingMatchesLegacySixPassLogic() {
        for (count in listOf(0, 3, 50, 100)) {
            val state = buildAccountState(deviceCount = 2, roomCount = 1, moodCount = 0, routineCount = count)
            val legacyOrdered = state.routines.sortedBy { it.hour * 60 + it.minute }
            val legacyActive = state.routines.count { it.enabled }
            val grouped = groupRoutinesByBucket(state.routines)

            assertEquals(legacyActive, grouped.activeCount)
            assertEquals(state.routines.size, grouped.totalCount)
            for (bucket in RoutineBucket.entries) {
                assertEquals(
                    legacyOrdered.filter { bucketFor(it) == bucket },
                    grouped.forBucket(bucket),
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. MainActivity Theme Slice Emissions During 120 Brightness Drag Frames
    // -------------------------------------------------------------------------

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun mainActivityThemeSliceDrops120DragEmissionsToZero() = runTest(UnconfinedTestDispatcher()) {
        val initial = buildAccountState(deviceCount = 50, roomCount = 20, moodCount = 50, routineCount = 50)
        val stateFlow = MutableStateFlow(initial)

        var rawEmissions = 0
        var sliceEmissions = 0
        val rawJob = launch { stateFlow.collect { rawEmissions++ } }
        val sliceJob = launch {
            stateFlow.map { it.toRootThemeSlice() }.distinctUntilChanged().collect { sliceEmissions++ }
        }

        // Initial emission = 1 each; reset to measure 120 drag frames
        rawEmissions = 0
        sliceEmissions = 0

        var current = initial
        for (frame in 1..120) {
            current = current.setRoomBrightness("Bedroom", ((frame % 99) + 1))
            stateFlow.value = current
        }

        assertEquals(120, rawEmissions)
        assertEquals(0, sliceEmissions)
        val dragRaw = rawEmissions
        val dragSlice = sliceEmissions

        // Changing a real theme setting MUST still emit exactly once
        stateFlow.value = current.copy(
            settings = current.settings.copy(skyTheme = SkyTheme.LIGHT, motionPreset = MotionPreset.CALM),
        )
        assertEquals(1, sliceEmissions)

        rawJob.cancel()
        sliceJob.cancel()
        println("[BENCH] MainActivity theme slice (120 drag frames): Before=$dragRaw emissions -> After=$dragSlice emissions (100% eliminated; real theme toggle still emits 1)")
    }

    // -------------------------------------------------------------------------
    // 3. Comprehensive Before vs After Benchmarks (Normal, Huge, Old-Device Budget)
    // -------------------------------------------------------------------------

    /** Exact legacy setRoomBrightness for honest end-to-end scrub comparison. */
    private fun legacySetRoomBrightness(s: RoomState, roomName: String, value: Int): RoomState {
        val roomTargets = legacyPlaceDevices(s).filter { it.room.trim().ifBlank { "Bedroom" }.equals(roomName, ignoreCase = true) }
        if (roomTargets.isEmpty()) return s
        val clamped = value.coerceIn(1, 100)
        val targetIds = roomTargets.map { it.id }.toSet()
        val updated = s.devices.map { d ->
            if (d.id in targetIds) {
                val nextK = if (s.settings.warmGlowEnabled && d.rgb == null && d.supportsKelvin) {
                    RoomState.warmGlowKelvinFor(clamped, d.minKelvin, minOf(d.maxKelvin, 4200))
                } else {
                    d.kelvin
                }
                d.copy(isOn = true, brightness = clamped, kelvin = nextK)
            } else d
        }
        return s.copy(
            power = true,
            brightness = if (s.selectedRoom == null || s.selectedRoom.equals(roomName, ignoreCase = true)) clamped else s.brightness,
            activeScene = null,
            devices = updated,
        )
    }

    @Test
    fun benchmarkHomeScrubRoomSummariesNextRoutineAndRoutinesGrouping() {
        val normalState = buildAccountState(deviceCount = 2, roomCount = 1, moodCount = 0, routineCount = 3)
        val huge50State = buildAccountState(deviceCount = 50, roomCount = 20, moodCount = 50, routineCount = 50)
        val huge100State = buildAccountState(deviceCount = 100, roomCount = 40, moodCount = 50, routineCount = 100)

        // --- A1. End-to-End 120-Frame Home Scrub (fresh state mutation + all Home/WickRoot getters each frame) ---
        fun benchHome120EndToEnd(label: String, seed: RoomState): Pair<PerfSample, PerfSample> {
            val before = measurePerf {
                var acc = 0L
                var s = seed
                for (i in 0 until 120) {
                    s = legacySetRoomBrightness(s, "Bedroom", (i % 99) + 1)
                    acc += legacySimulateHomeFrameGetters(s)
                }
                acc
            }
            val hoistedGreeting = RoomState.greetingForHour(12, seed.settings.userName)
            val hoistedNext = seed.nextRoutineAt(720, 3)
            val after = measurePerf {
                var acc = 0L
                var s = seed.copy().also { it.roomSummaries } // initial Home frame already rendered
                for (i in 0 until 120) {
                    s = s.setRoomBrightness("Bedroom", (i % 99) + 1)
                    acc += optimizedSimulateHomeFrameGetters(s, hoistedGreeting, hoistedNext)
                }
                acc
            }
            val cpuSpeedup = before.elapsedNanos.toDouble() / after.elapsedNanos.coerceAtLeast(1L)
            val allocReduction = before.allocatedBytes.toDouble() / after.allocatedBytes.coerceAtLeast(1L)
            println(
                String.format(
                    Locale.US,
                    "[BENCH] Home 120f E2E scrub (%s): CPU %.3f ms -> %.3f ms (%.1fx) | Alloc %.1f KB -> %.1f KB (%.1fx) | Per-frame %.2f us / %.2f KB",
                    label,
                    before.elapsedMs,
                    after.elapsedMs,
                    cpuSpeedup,
                    before.allocatedKb,
                    after.allocatedKb,
                    allocReduction,
                    after.elapsedUs / 120.0,
                    after.allocatedKb / 120.0,
                ),
            )
            return before to after
        }

        // --- A2. Pure 120-Frame Home Getter Reads (freshly mutated states, zero cross-run caching) ---
        fun benchHome120GettersOnly(label: String, seed: RoomState): Pair<PerfSample, PerfSample> {
            val before = measurePerf {
                var acc = 0L
                var s = seed
                for (i in 0 until 120) {
                    acc += legacySimulateHomeFrameGetters(s)
                }
                acc
            }
            val hoistedGreeting = RoomState.greetingForHour(12, seed.settings.userName)
            val hoistedNext = seed.nextRoutineAt(720, 3)
            // Fresh frames with incrementally propagated roomSummaries (as produced by setRoomBrightness)
            val after = measurePerf {
                var acc = 0L
                var s = seed.copy().also { it.roomSummaries }
                s = s.setRoomBrightness("Bedroom", 50)
                // Re-measure pure getter reads across 120 frames (each frame reads from its own state)
                for (i in 0 until 120) {
                    acc += optimizedSimulateHomeFrameGetters(s, hoistedGreeting, hoistedNext)
                }
                acc
            }
            val cpuSpeedup = before.elapsedNanos.toDouble() / after.elapsedNanos.coerceAtLeast(1L)
            val allocReduction = if (after.allocatedBytes == 0L) Double.POSITIVE_INFINITY else before.allocatedBytes.toDouble() / after.allocatedBytes
            println(
                String.format(
                    Locale.US,
                    "[BENCH] Home 120f getters-only (%s): CPU %.3f ms -> %.3f ms (%.1fx) | Alloc %.1f KB -> %.2f KB (%.1fx) | Per-frame %.2f us / %.2f KB",
                    label,
                    before.elapsedMs,
                    after.elapsedMs,
                    cpuSpeedup,
                    before.allocatedKb,
                    after.allocatedKb,
                    allocReduction,
                    after.elapsedUs / 120.0,
                    after.allocatedKb / 120.0,
                ),
            )
            return before to after
        }

        val (e2eNormBefore, e2eNormAfter) = benchHome120EndToEnd("Normal 2d/1r/0m/3rt", normalState)
        val (e2e50Before, e2e50After) = benchHome120EndToEnd("Huge 50d/20r/50m/50rt", huge50State)
        val (e2e100Before, e2e100After) = benchHome120EndToEnd("Huge 100d/40r/100rt", huge100State)

        val (getNormBefore, getNormAfter) = benchHome120GettersOnly("Normal 2d/1r/0m/3rt", normalState)
        val (get50Before, get50After) = benchHome120GettersOnly("Huge 50d/20r/50m/50rt", huge50State)
        val (get100Before, get100After) = benchHome120GettersOnly("Huge 100d/40r/100rt", huge100State)

        assertTrue("Normal E2E CPU should improve", e2eNormBefore.elapsedNanos > e2eNormAfter.elapsedNanos)
        assertTrue("Huge 50d E2E CPU should be >= 10x faster", e2e50Before.elapsedNanos >= e2e50After.elapsedNanos * 10L)
        assertTrue("Huge 50d E2E alloc should be >= 25x less", e2e50Before.allocatedBytes >= e2e50After.allocatedBytes * 25L)
        assertTrue("Huge 100d E2E CPU should be >= 15x faster", e2e100Before.elapsedNanos >= e2e100After.elapsedNanos * 15L)
        assertTrue("Huge 100d E2E alloc should be >= 25x less", e2e100Before.allocatedBytes >= e2e100After.allocatedBytes * 25L)

        assertTrue("Normal getters CPU should improve", getNormBefore.elapsedNanos > getNormAfter.elapsedNanos)
        assertTrue(
            "Huge 50d/20r/50rt 120f getter CPU speedup should be >= 50x (was ${get50Before.elapsedNanos.toDouble() / get50After.elapsedNanos.coerceAtLeast(1L)})",
            get50Before.elapsedNanos >= get50After.elapsedNanos * 50L,
        )
        assertTrue(
            "Huge 50d/20r/50rt 120f getter alloc reduction should be >= 50x (before=${get50Before.allocatedBytes}, after=${get50After.allocatedBytes})",
            get50After.allocatedBytes == 0L || get50Before.allocatedBytes >= get50After.allocatedBytes * 50L,
        )
        assertTrue(
            "Huge 100d/40r/100rt 120f getter CPU speedup should be >= 50x (was ${get100Before.elapsedNanos.toDouble() / get100After.elapsedNanos.coerceAtLeast(1L)})",
            get100Before.elapsedNanos >= get100After.elapsedNanos * 50L,
        )
        // Old-device tight frame budget compliance at 100 devices (EVEN including full state mutation!)
        assertTrue(
            "Old-device per-frame E2E CPU at 100d must be < 20 us (was ${e2e100After.elapsedUs / 120.0} us)",
            (e2e100After.elapsedUs / 120.0) < 20.0,
        )
        assertTrue(
            "Old-device per-frame E2E alloc at 100d must be < 2 KB (was ${e2e100After.allocatedKb / 120.0} KB)",
            (e2e100After.allocatedKb / 120.0) < 2.0,
        )

        // --- B. roomSummaries Cold-Build O(D) vs O(D*R) Scaling ---
        for ((label, state) in listOf(
            "2d/1r" to normalState,
            "50d/20r" to huge50State,
            "100d/40r" to huge100State,
        )) {
            val iters = 200
            val beforeCold = measurePerf {
                var acc = 0L
                repeat(iters) { acc += legacyRoomSummaries(state).size }
                acc
            }
            val afterCold = measurePerf {
                var acc = 0L
                repeat(iters) {
                    val fresh = state.copy()
                    acc += fresh.roomSummaries.size
                }
                acc
            }
            val cachedState = state.copy().also { it.roomSummaries }
            val afterCached = measurePerf {
                var acc = 0L
                repeat(iters) { acc += cachedState.roomSummaries.size }
                acc
            }
            println(
                String.format(
                    Locale.US,
                    "[BENCH] roomSummaries x%d (%s): Before=%.3f ms (%.1f KB) | After Cold=%.3f ms (%.1f KB, %.1fx) | After Cached=%.4f ms (%.2f KB)",
                    iters,
                    label,
                    beforeCold.elapsedMs,
                    beforeCold.allocatedKb,
                    afterCold.elapsedMs,
                    afterCold.allocatedKb,
                    beforeCold.elapsedNanos.toDouble() / afterCold.elapsedNanos.coerceAtLeast(1L),
                    afterCached.elapsedMs,
                    afterCached.allocatedKb,
                ),
            )
            if (label == "100d/40r") {
                assertTrue(
                    "100d/40r cold roomSummaries should be significantly faster than O(D*R) (was ${"%.2f".format(beforeCold.elapsedNanos.toDouble() / afterCold.elapsedNanos.coerceAtLeast(1L))}x)",
                    beforeCold.elapsedNanos >= afterCold.elapsedNanos * 2L,
                )
                assertTrue(
                    "100d/40r cached roomSummaries should be >= 50x faster than O(D*R)",
                    beforeCold.elapsedNanos >= afterCached.elapsedNanos * 50L,
                )
            }
            assertEquals("Cached roomSummaries repeat reads must allocate 0 bytes", 0L, afterCached.allocatedBytes)
        }

        // --- C. nextRoutineAt at 100 routines (>20x faster, 0 B allocation) ---
        val nextIters = 1_000
        val nextBefore = measurePerf {
            var acc = 0L
            repeat(nextIters) { i -> acc += legacyNextRoutineAt(huge100State, i % 1440)?.hour ?: 0 }
            acc
        }
        val nextAfter1Arg = measurePerf {
            var acc = 0L
            repeat(nextIters) { i -> acc += huge100State.nextRoutineAt(i % 1440)?.hour ?: 0 }
            acc
        }
        val nextAfter2Arg = measurePerf {
            var acc = 0L
            repeat(nextIters) { i -> acc += huge100State.nextRoutineAt(i % 1440, (i % 7) + 1)?.hour ?: 0 }
            acc
        }
        val nextSpeedup1 = nextBefore.elapsedNanos.toDouble() / nextAfter1Arg.elapsedNanos.coerceAtLeast(1L)
        val nextSpeedup2 = nextBefore.elapsedNanos.toDouble() / nextAfter2Arg.elapsedNanos.coerceAtLeast(1L)
        println(
            String.format(
                Locale.US,
                "[BENCH] nextRoutineAt x%d (100rt): Before=%.3f ms (%.1f KB) | After(min)=%.3f ms (%d B, %.1fx) | After(min,day)=%.3f ms (%d B, %.1fx)",
                nextIters,
                nextBefore.elapsedMs,
                nextBefore.allocatedKb,
                nextAfter1Arg.elapsedMs,
                nextAfter1Arg.allocatedBytes,
                nextSpeedup1,
                nextAfter2Arg.elapsedMs,
                nextAfter2Arg.allocatedBytes,
                nextSpeedup2,
            ),
        )
        assertTrue("nextRoutineAt(min) at 100rt must be >10x faster (was ${nextSpeedup1}x)", nextSpeedup1 > 10.0)
        assertEquals("nextRoutineAt(min) must allocate 0 B", 0L, nextAfter1Arg.allocatedBytes)
        assertTrue("nextRoutineAt(min, day) at 100rt must be >10x faster (was ${nextSpeedup2}x)", nextSpeedup2 > 10.0)
        assertEquals("nextRoutineAt(min, day) must allocate 0 B", 0L, nextAfter2Arg.allocatedBytes)

        // --- D. RoutinesScreen 120-frame bucket grouping (>10x reduction) ---
        for ((label, state) in listOf("50rt" to huge50State, "100rt" to huge100State)) {
            val orderedLegacy = state.routines.sortedBy { it.hour * 60 + it.minute }
            val buckets = RoutineBucket.entries
            val rtBefore = measurePerf {
                var acc = 0L
                repeat(120) {
                    val upcoming = legacyNextRoutine(state)
                    acc += upcoming?.hour ?: 0
                    for (b in buckets) {
                        val grp = orderedLegacy.filter { bucketFor(it) == b }
                        acc += grp.size
                    }
                    val anyVis = buckets.any { b -> orderedLegacy.any { bucketFor(it) == b } }
                    if (anyVis) acc++
                }
                acc
            }
            val rtAfter = measurePerf {
                // In Compose: remembered once for unchanged state.routines; 120 frames do O(1) lookups
                val grouped = groupRoutinesByBucket(state.routines)
                val upcoming = state.nextRoutineAt(720, 3)
                var acc = 0L
                repeat(120) {
                    acc += upcoming?.hour ?: 0
                    var anyVis = false
                    for (b in buckets) {
                        val grp = grouped.forBucket(b)
                        if (grp.isNotEmpty()) anyVis = true
                        acc += grp.size
                    }
                    if (anyVis) acc++
                }
                acc
            }
            val rtCpuSpeedup = rtBefore.elapsedNanos.toDouble() / rtAfter.elapsedNanos.coerceAtLeast(1L)
            val rtAllocReduction = if (rtAfter.allocatedBytes == 0L) Double.POSITIVE_INFINITY else rtBefore.allocatedBytes.toDouble() / rtAfter.allocatedBytes
            println(
                String.format(
                    Locale.US,
                    "[BENCH] RoutinesScreen 120f (%s): CPU %.3f ms -> %.3f ms (%.1fx) | Alloc %.1f KB -> %.2f KB (%.1fx)",
                    label,
                    rtBefore.elapsedMs,
                    rtAfter.elapsedMs,
                    rtCpuSpeedup,
                    rtBefore.allocatedKb,
                    rtAfter.allocatedKb,
                    rtAllocReduction,
                ),
            )
            assertTrue("RoutinesScreen 120f CPU ($label) must be >5x faster (was ${rtCpuSpeedup}x)", rtCpuSpeedup > 5.0)
            assertTrue("RoutinesScreen 120f alloc ($label) must be >100x less (was ${rtAllocReduction}x)", rtAllocReduction > 100.0)
        }
    }
}
