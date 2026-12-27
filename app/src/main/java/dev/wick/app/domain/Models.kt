package dev.wick.app.domain

import androidx.compose.runtime.Immutable
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

enum class ProtocolKind {
    WIZ_UDP,
    BARDI_TUYA_TCP,
}

enum class LampForm {
    CEILING_DOWNLIGHT,
    BEDSIDE_LAMP,
    LIGHT_STRIP,
    SMART_PLUG,
}

enum class DeviceCapability {
    LIGHT_RGBTW,
    LIGHT_WHITE,
    LIGHT_DIMMABLE,
    SMART_PLUG,
}

@Immutable
data class PlaceItem(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
) {
    companion object {
        const val DEFAULT_ID = "default-home"
        val Default = PlaceItem(id = DEFAULT_ID, name = "My Home")
    }
}

@Immutable
data class CustomMood(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val brightness: Int,
    val kelvin: Int,
    val rgb: Triple<Int, Int, Int>? = null,
    val coverPresetId: String? = null,
    val coverImageFile: String? = null,
) {
    val subtitle: String
        get() = if (rgb != null) "$brightness% Color" else "$brightness%, $kelvin K"
}

enum class SceneCategory(val label: String) {
    DAILY("Daily"),
    RELAX("Relax"),
    VIBE("Vibe"),
}

@Immutable
enum class ScenePreset(
    val id: String,
    val label: String,
    val subtitle: String,
    val brightness: Int,
    val kelvin: Int,
    val wizSceneId: Int? = null,
    val isDynamic: Boolean = false,
    val rgb: Triple<Int, Int, Int>? = null,
    val category: SceneCategory = SceneCategory.RELAX,
) {
    // Home 4 + legacy
    EVENING("evening", "Evening", "64% warm", 64, 3000, category = SceneCategory.RELAX),
    COZY("cozy", "Cozy", "36% soft", 36, 2400, wizSceneId = 6, category = SceneCategory.RELAX),
    NIGHT("night", "Night", "8% dim", 8, 2100, wizSceneId = 14, category = SceneCategory.RELAX),
    DAY("day", "Day", "100% crisp", 100, 5000, wizSceneId = 12, category = SceneCategory.DAILY),
    MOVIE("movie", "Movie", "22% dim", 22, 2200, wizSceneId = 18, category = SceneCategory.VIBE),

    // Daily & Task
    WAKE_UP("wakeup", "Wake Up", "Sunrise fade", 70, 4000, wizSceneId = 9, category = SceneCategory.DAILY),
    FOCUS("focus", "Focus", "90% study", 90, 4600, wizSceneId = 15, category = SceneCategory.DAILY),
    READING("reading", "Reading", "65% warm", 65, 2900, category = SceneCategory.DAILY),
    BRIGHT("bright", "Bright", "100% clean", 100, 4100, category = SceneCategory.DAILY),

    // Relax & Sleep
    RELAX("relax", "Relax", "45% unwind", 45, 2700, wizSceneId = 16, category = SceneCategory.RELAX),
    WIND_DOWN("winddown", "Wind Down", "22% warm", 22, 2200, wizSceneId = 14, category = SceneCategory.RELAX),
    BEDTIME("bedtime", "Bedtime", "Sleep fade", 12, 2100, wizSceneId = 10, category = SceneCategory.RELAX),
    DEEP_RED("deepred", "Deep Red", "10% midnight", 10, 2100, rgb = Triple(255, 28, 12), category = SceneCategory.RELAX),

    // Vibe & Entertainment
    GAMING("gaming", "Gaming", "32% bias", 32, 3000, rgb = Triple(90, 70, 255), category = SceneCategory.VIBE),
    SPA("spa", "Spa", "40% calm", 40, 3200, wizSceneId = 7, isDynamic = true, category = SceneCategory.VIBE),
    TOKYO("tokyo", "Tokyo", "45% neon", 45, 3000, rgb = Triple(185, 65, 255), category = SceneCategory.VIBE),
    CANDLELIGHT("candlelight", "Candlelight", "30% flicker", 30, 2100, wizSceneId = 29, isDynamic = true, category = SceneCategory.VIBE),
    FIREPLACE("fireplace", "Fireplace", "42% ember", 42, 2200, wizSceneId = 5, isDynamic = true, category = SceneCategory.VIBE),
    PARTY("party", "Party", "85% dynamic", 85, 4000, wizSceneId = 4, isDynamic = true, category = SceneCategory.VIBE),
    SUNSET("sunset", "Sunset", "55% glow", 55, 2300, wizSceneId = 3, isDynamic = true, category = SceneCategory.VIBE),
    OCEAN("ocean", "Ocean", "50% drift", 50, 5200, wizSceneId = 1, isDynamic = true, category = SceneCategory.VIBE);

    companion object {
        val HomeMoods: List<ScenePreset> = listOf(EVENING, COZY, NIGHT, DAY)
        val DailyModes: List<ScenePreset> = listOf(WAKE_UP, FOCUS, READING, BRIGHT)
        val RelaxModes: List<ScenePreset> = listOf(RELAX, COZY, WIND_DOWN, BEDTIME, DEEP_RED, CANDLELIGHT)
        val VibeModes: List<ScenePreset> = listOf(MOVIE, GAMING, SPA, TOKYO, FIREPLACE, PARTY)
        val ExtendedModes: List<ScenePreset> = DailyModes + RelaxModes + VibeModes

        fun forCategory(category: SceneCategory): List<ScenePreset> = when (category) {
            SceneCategory.DAILY -> DailyModes
            SceneCategory.RELAX -> RelaxModes
            SceneCategory.VIBE -> VibeModes
        }

        fun byId(id: String?): ScenePreset? = entries.firstOrNull { it.id == id }
    }
}

enum class WidgetShortcut(
    val id: String,
    val label: String,
    val compactLabel: String,
    val scene: ScenePreset? = null,
    val brightnessDelta: Int? = null,
) {
    DAY("day", "Day", "Day", scene = ScenePreset.DAY),
    NIGHT("night", "Night", "Night", scene = ScenePreset.NIGHT),
    COZY("cozy", "Cozy", "Cozy", scene = ScenePreset.COZY),
    DIMMER("dimmer", "Dimmer", "Dim", brightnessDelta = -15),
    BRIGHTER("brighter", "Brighter", "Bright", brightnessDelta = 15),
    MOVIE("movie", "Movie", "Movie", scene = ScenePreset.MOVIE),
    WAKE_UP("wakeup", "Wake Up", "Wake", scene = ScenePreset.WAKE_UP),
    BEDTIME("bedtime", "Bedtime", "Sleep", scene = ScenePreset.BEDTIME),
    BRIGHT("bright", "Bright", "Bright", scene = ScenePreset.BRIGHT),
    FOCUS("focus", "Focus", "Focus", scene = ScenePreset.FOCUS),
    EVENING("evening", "Evening", "Even.", scene = ScenePreset.EVENING);

    companion object {
        val DefaultPicks: List<WidgetShortcut> = listOf(DAY, NIGHT, COZY, DIMMER, BRIGHTER)
        val CuratedSceneOrder: List<WidgetShortcut> = listOf(
            WAKE_UP,
            COZY,
            BEDTIME,
            BRIGHT,
            FOCUS,
            EVENING,
            MOVIE,
            NIGHT,
            DAY,
        )
        fun byId(id: String): WidgetShortcut? = entries.firstOrNull { it.id == id }
    }
}

enum class WidgetSize(val id: String, val label: String, val cap: Int) {
    STRIP_4X1("4x1", "4×1", 2),
    COMPACT_2X2("2x2", "2×2", 4),
    COMMAND_4X2("4x2", "4×2", 5),
    DECK_4X4("4x4", "4×4", 6);

    companion object {
        fun byId(id: String): WidgetSize = entries.firstOrNull { it.id == id } ?: COMMAND_4X2
    }
}

enum class WidgetLinkState {
    SYNCED,
    SENDING,
    OFFLINE,
}

enum class SkyTheme(val id: String) {
    DARK("dark"),
    LIGHT("light");

    companion object {
        fun byId(id: String?): SkyTheme = entries.firstOrNull { it.id == id } ?: DARK
    }
}

enum class MotionPreset(val id: String, val label: String) {
    CALM("calm", "Calm"),
    BOUNCY("bouncy", "Bouncy"),
    JELLY("jelly", "Jelly");

    companion object {
        fun byId(id: String?): MotionPreset = entries.firstOrNull { it.id == id } ?: BOUNCY
    }
}

@Immutable
data class LightDevice(
    val id: String,
    val name: String,
    val room: String,
    val brand: String,
    val protocol: ProtocolKind,
    val form: LampForm,
    val ipAddress: String,
    val placeId: String = PlaceItem.DEFAULT_ID,
    val capability: DeviceCapability = if (form == LampForm.SMART_PLUG) DeviceCapability.SMART_PLUG else DeviceCapability.LIGHT_RGBTW,
    val macAddress: String = "",
    val tuyaDeviceId: String = "",
    val tuyaLocalKey: String = "",
    val tuyaVersion: String = "3.4",
    val isOn: Boolean = true,
    val brightness: Int = 64,
    val kelvin: Int = 3000,
    val rgb: Triple<Int, Int, Int>? = null,
    val isReachable: Boolean = true,
    val minKelvin: Int = 2000,
    val maxKelvin: Int = 6500,
    val firmwareVersion: String = "",
    val rssiDbm: Int? = null,
    val capabilityDetected: Boolean = false,
    val kelvinRangeDetected: Boolean = false,
) {
    val isLight: Boolean get() = capability != DeviceCapability.SMART_PLUG
    val supportsColor: Boolean get() = capability == DeviceCapability.LIGHT_RGBTW
    val supportsKelvin: Boolean get() = capability == DeviceCapability.LIGHT_RGBTW || capability == DeviceCapability.LIGHT_WHITE

    val capabilityLabel: String
        get() = when (capability) {
            DeviceCapability.LIGHT_RGBTW -> "RGB + White"
            DeviceCapability.LIGHT_WHITE -> "Tunable White"
            DeviceCapability.LIGHT_DIMMABLE -> "Dimmable"
            DeviceCapability.SMART_PLUG -> "Smart Plug"
        }

    val signalQualityLabel: String?
        get() = rssiDbm?.let { dbm ->
            val quality = when {
                dbm >= -55 -> "Strong"
                dbm >= -70 -> "Good"
                dbm >= -80 -> "Fair"
                else -> "Weak"
            }
            "$dbm dBm ($quality)"
        }
}

@Immutable
data class RoutineItem(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val hour: Int,
    val minute: Int,
    val scene: ScenePreset,
    val enabled: Boolean = true,
    val daysOfWeek: Set<Int> = emptySet(), // empty = every day; 1=Mon..7=Sun
    val targetRoom: String? = null, // null = whole home
) {
    val timeLabel: String
        get() = "%02d:%02d".format(hour, minute)

    /** 7-bit ISO weekday mask (bit 0 = Mon .. bit 6 = Sun; 0x7F = every day). */
    internal val daysMask: Int = run {
        if (daysOfWeek.isEmpty()) {
            0x7F
        } else {
            var mask = 0
            for (d in daysOfWeek) {
                if (d in 1..7) mask = mask or (1 shl (d - 1))
            }
            mask
        }
    }

    val shortSceneLabel: String
        get() = "${scene.label} ${scene.brightness}%"

    val repeatLabel: String
        get() = when {
            daysOfWeek.isEmpty() || daysOfWeek.size == 7 -> "Every day"
            daysOfWeek == setOf(1, 2, 3, 4, 5) -> "Weekdays"
            daysOfWeek == setOf(6, 7) -> "Weekends"
            else -> {
                val names = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
                daysOfWeek.sorted().mapNotNull { names.getOrNull(it - 1) }.joinToString(" ")
            }
        }

    val displaySubtitle: String
        get() {
            val base = if (name.equals(scene.label, ignoreCase = true)) {
                "${scene.label}, ${scene.brightness}% at ${scene.kelvin} K"
            } else {
                "$name, $shortSceneLabel"
            }
            val tags = buildList {
                targetRoom?.takeIf { it.isNotBlank() }?.let { add(it) }
                if (daysOfWeek.isNotEmpty() && daysOfWeek.size < 7) add(repeatLabel)
            }
            return if (tags.isEmpty()) base else "$base (${tags.joinToString(", ")})"
        }
}

@Immutable
data class WidgetPlan(
    val size: WidgetSize = WidgetSize.COMMAND_4X2,
    val picks: List<WidgetShortcut> = WidgetShortcut.DefaultPicks,
    val movieTouched: Boolean = false,
) {
    val effectivePicks: List<WidgetShortcut>
        get() = if (size == WidgetSize.DECK_4X4 && !movieTouched && WidgetShortcut.MOVIE !in picks) {
            picks + WidgetShortcut.MOVIE
        } else {
            picks
        }

    val shown: List<WidgetShortcut>
        get() = if (size == WidgetSize.STRIP_4X1) {
            listOf(WidgetShortcut.DIMMER, WidgetShortcut.BRIGHTER)
        } else {
            effectivePicks.take(size.cap)
        }

    val parked: List<WidgetShortcut>
        get() = if (size == WidgetSize.STRIP_4X1) {
            effectivePicks.filter { it != WidgetShortcut.DIMMER && it != WidgetShortcut.BRIGHTER }
        } else {
            effectivePicks.drop(size.cap)
        }

    fun toggleShortcut(shortcut: WidgetShortcut): Pair<WidgetPlan, Boolean> {
        val nextMovieTouched = movieTouched || shortcut == WidgetShortcut.MOVIE
        val current = picks.toMutableList()
        if (shortcut in current) {
            if (current.size <= 2) return this to false
            current.remove(shortcut)
        } else {
            current.add(shortcut)
        }
        return copy(picks = current, movieTouched = nextMovieTouched) to true
    }
}

@Immutable
data class RoomSummary(
    val name: String,
    val devices: List<LightDevice>,
    val isOn: Boolean,
    val onCount: Int,
    val brightness: Int,
    val kelvin: Int,
    val rgb: Triple<Int, Int, Int>?,
)

@Immutable
data class AppSettings(
    val skyTheme: SkyTheme = SkyTheme.DARK,
    val motionPreset: MotionPreset = MotionPreset.BOUNCY,
    val solidGlass: Boolean = false,
    val hapticsEnabled: Boolean = true,
    val awayCloudRelay: Boolean = false,
    val userName: String = "",
    val circadianEnabled: Boolean = false,
    val warmGlowEnabled: Boolean = false,
    val brighterColors: Boolean = false,
)

@Immutable
data class RoomState(
    val places: List<PlaceItem> = listOf(PlaceItem.Default),
    val activePlaceId: String = PlaceItem.DEFAULT_ID,
    val selectedRoom: String? = null,
    val selectedDeviceId: String? = null,
    val power: Boolean = true,
    val brightness: Int = 64,
    val kelvin: Int = 3000,
    val activeRgb: Triple<Int, Int, Int>? = null,
    val dynamicSpeed: Int = 100,
    val activeScene: ScenePreset? = ScenePreset.EVENING,
    val devices: List<LightDevice> = emptyList(),
    val customMoods: List<CustomMood> = emptyList(),
    val routines: List<RoutineItem> = defaultRoutines(),
    val widgetPlan: WidgetPlan = WidgetPlan(),
    val widgetLinkState: WidgetLinkState = WidgetLinkState.SYNCED,
    val isOffline: Boolean = false,
    val isVpnActive: Boolean = false,
    val isScanning: Boolean = false,
    val lastSyncedLabel: String = "Just now",
    val sleepTimerEndEpochMs: Long? = null,
    val settings: AppSettings = AppSettings(),
) {
    // Thread-safe lazy caches for pure derived properties (excluded from data class equals/hashCode/copy)
    @Volatile private var _activePlace: PlaceItem? = null
    @Volatile private var _placeDevices: List<LightDevice>? = null
    @Volatile private var _roomSummaries: List<RoomSummary>? = null
    @Volatile private var _availableRooms: List<String>? = null
    @Volatile private var _onRoomCount: Int = -1
    @Volatile private var _scopedRoomDevices: List<LightDevice>? = null
    @Volatile private var _targetDevices: List<LightDevice>? = null
    @Volatile private var _scopedDevice: Any? = UNCOMPUTED
    @Volatile private var _referenceScopedDevice: Any? = UNCOMPUTED
    @Volatile private var _displayPower: Int = -1
    @Volatile private var _onDeviceCount: Int = -1

    val activePlace: PlaceItem
        get() = _activePlace ?: computeActivePlace().also { _activePlace = it }

    private fun computeActivePlace(): PlaceItem {
        for (i in 0 until places.size) {
            val p = places[i]
            if (p.id == activePlaceId) return p
        }
        return if (places.isNotEmpty()) places[0] else PlaceItem.Default
    }

    val homeName: String get() = activePlace.name

    val placeDevices: List<LightDevice>
        get() = _placeDevices ?: computePlaceDevices().also { _placeDevices = it }

    private fun computePlaceDevices(): List<LightDevice> {
        if (devices.isEmpty()) return emptyList()
        val placeId = activePlace.id
        var allMatch = true
        for (i in 0 until devices.size) {
            if (devices[i].placeId != placeId) {
                allMatch = false
                break
            }
        }
        if (allMatch) return devices
        val filtered = ArrayList<LightDevice>()
        for (i in 0 until devices.size) {
            val d = devices[i]
            if (d.placeId == placeId) filtered.add(d)
        }
        return filtered
    }

    val availableRooms: List<String>
        get() = _availableRooms ?: computeAvailableRooms().also { _availableRooms = it }

    private fun computeAvailableRooms(): List<String> {
        val summaries = roomSummaries
        if (summaries.isEmpty()) return emptyList()
        val names = ArrayList<String>(summaries.size)
        for (i in 0 until summaries.size) {
            names.add(summaries[i].name)
        }
        return names
    }

    val roomSummaries: List<RoomSummary>
        get() = _roomSummaries ?: computeRoomSummaries().also { _roomSummaries = it }

    private fun computeRoomSummaries(): List<RoomSummary> {
        val list = placeDevices
        if (list.isEmpty()) return emptyList()
        if (list.size == 1) {
            val d = list[0]
            return listOf(
                RoomSummary(
                    name = normalizedRoomName(d.room),
                    devices = list,
                    isOn = d.isOn,
                    onCount = if (d.isOn) 1 else 0,
                    brightness = d.brightness.coerceIn(1, 100),
                    kelvin = d.kelvin,
                    rgb = d.rgb,
                ),
            )
        }
        // Fast path: all devices in a single room (common 2-3 bulb starter setups — zero HashMap/lowercase alloc)
        val firstRoomName = normalizedRoomName(list[0].room)
        var allSameRoom = true
        for (i in 1 until list.size) {
            if (!normalizedRoomName(list[i].room).equals(firstRoomName, ignoreCase = true)) {
                allSameRoom = false
                break
            }
        }
        if (allSameRoom) {
            var onCount = 0
            var onBrightnessSum = 0
            var firstActive: LightDevice? = null
            for (i in 0 until list.size) {
                val d = list[i]
                if (d.isOn) {
                    if (firstActive == null) firstActive = d
                    onCount++
                    onBrightnessSum += d.brightness
                }
            }
            val ref = firstActive ?: list[0]
            val avgBrightness = if (onCount > 0) {
                (onBrightnessSum / onCount).coerceIn(1, 100)
            } else {
                ref.brightness.coerceIn(1, 100)
            }
            return listOf(
                RoomSummary(
                    name = firstRoomName,
                    devices = list,
                    isOn = onCount > 0,
                    onCount = onCount,
                    brightness = avgBrightness,
                    kelvin = ref.kelvin,
                    rgb = ref.rgb,
                ),
            )
        }
        val byKey = LinkedHashMap<String, RoomBucket>((list.size / 2).coerceIn(4, 32))
        for (i in 0 until list.size) {
            val d = list[i]
            val displayName = normalizedRoomName(d.room)
            val lowerKey = displayName.lowercase(Locale.ROOT)
            var bucket = byKey[lowerKey]
            if (bucket == null) {
                bucket = RoomBucket(displayName = displayName, devices = ArrayList(2))
                byKey[lowerKey] = bucket
            }
            bucket.devices.add(d)
            if (d.isOn) {
                if (bucket.firstActive == null) bucket.firstActive = d
                bucket.onCount++
                bucket.onBrightnessSum += d.brightness
            }
        }
        val result = ArrayList<RoomSummary>(byKey.size)
        for (bucket in byKey.values) {
            val onCount = bucket.onCount
            val ref = bucket.firstActive ?: bucket.devices[0]
            val avgBrightness = if (onCount > 0) {
                (bucket.onBrightnessSum / onCount).coerceIn(1, 100)
            } else {
                ref.brightness.coerceIn(1, 100)
            }
            result.add(
                RoomSummary(
                    name = bucket.displayName,
                    devices = bucket.devices,
                    isOn = onCount > 0,
                    onCount = onCount,
                    brightness = avgBrightness,
                    kelvin = ref.kelvin,
                    rgb = ref.rgb,
                ),
            )
        }
        return result
    }

    val isMultiRoom: Boolean
        get() = roomSummaries.size >= 2

    val onRoomCount: Int
        get() {
            val cached = _onRoomCount
            if (cached >= 0) return cached
            val summaries = roomSummaries
            var count = 0
            for (i in 0 until summaries.size) {
                if (summaries[i].isOn) count++
            }
            _onRoomCount = count
            return count
        }

    val roomName: String
        get() = selectedRoom ?: roomSummaries.firstOrNull()?.name ?: "Bedroom"

    val scopedRoomDevices: List<LightDevice>
        get() = _scopedRoomDevices ?: computeScopedRoomDevices().also { _scopedRoomDevices = it }

    private fun computeScopedRoomDevices(): List<LightDevice> {
        val room = selectedRoom ?: return placeDevices
        return devicesInRoom(room)
    }

    val targetDevices: List<LightDevice>
        get() = _targetDevices ?: computeTargetDevices().also { _targetDevices = it }

    private fun computeTargetDevices(): List<LightDevice> {
        val id = selectedDeviceId ?: return scopedRoomDevices
        val list = scopedRoomDevices
        var count = 0
        var firstMatch: LightDevice? = null
        for (i in 0 until list.size) {
            val d = list[i]
            if (d.id == id) {
                if (firstMatch == null) firstMatch = d
                count++
            }
        }
        return when (count) {
            0 -> list
            1 -> listOf(firstMatch!!)
            else -> list.filter { it.id == id }
        }
    }

    val scopedDevice: LightDevice?
        get() {
            val cached = _scopedDevice
            if (cached !== UNCOMPUTED) return cached as LightDevice?
            val id = selectedDeviceId
            var found: LightDevice? = null
            if (id != null) {
                val list = scopedRoomDevices
                for (i in 0 until list.size) {
                    val d = list[i]
                    if (d.id == id) {
                        found = d
                        break
                    }
                }
            }
            _scopedDevice = found
            return found
        }

    private val referenceScopedDevice: LightDevice?
        get() {
            val cached = _referenceScopedDevice
            if (cached !== UNCOMPUTED) return cached as LightDevice?
            val found = scopedDevice ?: run {
                val list = scopedRoomDevices
                var firstOn: LightDevice? = null
                for (i in 0 until list.size) {
                    val d = list[i]
                    if (d.isOn) {
                        firstOn = d
                        break
                    }
                }
                firstOn ?: list.firstOrNull()
            }
            _referenceScopedDevice = found
            return found
        }

    val displayPower: Boolean
        get() {
            val cached = _displayPower
            if (cached >= 0) return cached == 1
            val sd = scopedDevice
            val result = if (sd != null) {
                sd.isOn
            } else {
                val list = scopedRoomDevices
                if (list.isEmpty()) {
                    power
                } else {
                    var anyOn = false
                    for (i in 0 until list.size) {
                        if (list[i].isOn) {
                            anyOn = true
                            break
                        }
                    }
                    anyOn
                }
            }
            _displayPower = if (result) 1 else 0
            return result
        }

    val displayBrightness: Int
        get() = referenceScopedDevice?.brightness ?: brightness

    val displayKelvin: Int
        get() = referenceScopedDevice?.kelvin ?: kelvin

    val displayRgb: Triple<Int, Int, Int>?
        get() {
            val sd = scopedDevice
            return if (sd != null) {
                sd.rgb
            } else if (selectedRoom != null && scopedRoomDevices.isNotEmpty()) {
                referenceScopedDevice?.rgb
            } else {
                referenceScopedDevice?.rgb ?: activeRgb
            }
        }

    val onDeviceCount: Int
        get() {
            val cached = _onDeviceCount
            if (cached >= 0) return cached
            val list = scopedRoomDevices
            var count = 0
            for (i in 0 until list.size) {
                if (list[i].isOn) count++
            }
            _onDeviceCount = count
            return count
        }

    val nextRoutine: RoutineItem?
        get() {
            if (routines.isEmpty()) return null
            val key = currentLocalMinuteAndDayKey()
            return nextRoutineAt(
                nowMinuteOfDay = (key and 0xFFFFFFFFL).toInt(),
                nowDayOfWeek = (key ushr 32).toInt(),
            )
        }

    fun nextRoutineAt(nowMinutes: Int): RoutineItem? {
        var bestAfter: RoutineItem? = null
        var bestAfterMin = Int.MAX_VALUE
        var earliest: RoutineItem? = null
        var earliestMin = Int.MAX_VALUE
        for (i in 0 until routines.size) {
            val r = routines[i]
            if (!r.enabled) continue
            val mins = r.hour * 60 + r.minute
            if (mins < earliestMin) {
                earliestMin = mins
                earliest = r
            }
            if (mins > nowMinutes && mins < bestAfterMin) {
                bestAfterMin = mins
                bestAfter = r
            }
        }
        return bestAfter ?: earliest
    }

    /**
     * Zero-allocation O(M) single-pass lookup of the next enabled routine at the given
     * [nowMinuteOfDay] (`0..1439`) and ISO [nowDayOfWeek] (`1=Mon..7=Sun`).
     */
    fun nextRoutineAt(nowMinuteOfDay: Int, nowDayOfWeek: Int): RoutineItem? {
        val list = routines
        val n = list.size
        if (n == 0) return null
        val todayBit = nowDayOfWeek - 1
        val wrapBase = 1440 - nowMinuteOfDay
        var best: RoutineItem? = null
        var bestDelta = Int.MAX_VALUE
        for (i in 0 until n) {
            val r = list[i]
            if (!r.enabled) continue
            val mins = r.hour * 60 + r.minute
            val mask = r.daysMask
            val delta = if (mask == 0x7F) {
                if (mins > nowMinuteOfDay) mins - nowMinuteOfDay else wrapBase + mins
            } else if (mask == 0) {
                Int.MAX_VALUE
            } else {
                val startOffset = if (mins > nowMinuteOfDay) 0 else 1
                val extraDays = Integer.numberOfTrailingZeros((mask or (mask shl 7)) ushr (todayBit + startOffset))
                if (extraDays >= 7) Int.MAX_VALUE else (startOffset + extraDays) * 1440 + mins - nowMinuteOfDay
            }
            if (delta < bestDelta) {
                bestDelta = delta
                best = r
            }
        }
        return best
    }

    private fun updateTargets(transform: (LightDevice) -> LightDevice): List<LightDevice> {
        if (devices.isEmpty()) return devices
        val placeId = activePlace.id
        val sd = scopedDevice
        val room = selectedRoom
        val result = ArrayList<LightDevice>(devices.size)
        for (i in 0 until devices.size) {
            val d = devices[i]
            val matches = if (sd != null) {
                d.placeId == placeId &&
                    d.id == sd.id &&
                    (room == null || normalizedRoomName(d.room).equals(room, ignoreCase = true))
            } else {
                d.placeId == placeId &&
                    (room == null || normalizedRoomName(d.room).equals(room, ignoreCase = true))
            }
            result.add(if (matches) transform(d) else d)
        }
        return result
    }

    fun applyScene(preset: ScenePreset): RoomState {
        val updated = updateTargets {
            it.copy(isOn = true, brightness = preset.brightness, kelvin = preset.kelvin, rgb = preset.rgb)
        }
        return copy(
            power = true,
            brightness = preset.brightness,
            kelvin = preset.kelvin,
            activeRgb = preset.rgb,
            activeScene = preset,
            devices = updated,
        )
    }

    fun applyCustomMood(mood: CustomMood): RoomState {
        val updated = updateTargets {
            it.copy(isOn = true, brightness = mood.brightness, kelvin = mood.kelvin, rgb = mood.rgb)
        }
        return copy(
            power = true,
            brightness = mood.brightness,
            kelvin = mood.kelvin,
            activeRgb = mood.rgb,
            activeScene = null,
            devices = updated,
        )
    }

    fun applyRgb(r: Int, g: Int, b: Int): RoomState {
        val rgb = Triple(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
        val updated = updateTargets { it.copy(isOn = true, rgb = rgb) }
        val next = copy(
            power = true,
            activeRgb = rgb,
            activeScene = null,
            devices = updated,
        )
        val touchedRoom = selectedRoom ?: scopedDevice?.let { normalizedRoomName(it.room) }
        if (touchedRoom != null) {
            propagateSingleRoomSummaryUpdate(next, touchedRoom, updated, activePlace.id)
        }
        return next
    }

    fun setDynamicSpeed(speed: Int): RoomState = copy(dynamicSpeed = speed.coerceIn(10, 200))

    fun nudgeBrightness(delta: Int): RoomState {
        val next = (displayBrightness + delta).coerceIn(1, 100)
        return setBrightness(next)
    }

    fun setBrightness(value: Int): RoomState {
        val clamped = value.coerceIn(1, 100)
        val warmK = if (settings.warmGlowEnabled && displayRgb == null) {
            warmGlowKelvinFor(clamped)
        } else {
            null
        }
        val updated = updateTargets { d ->
            val nextK = if (settings.warmGlowEnabled && d.rgb == null && d.supportsKelvin) {
                warmGlowKelvinFor(clamped, d.minKelvin, minOf(d.maxKelvin, 4200))
            } else {
                d.kelvin
            }
            d.copy(isOn = true, brightness = clamped, kelvin = nextK)
        }
        val next = copy(
            power = true,
            brightness = clamped,
            kelvin = warmK ?: kelvin,
            activeScene = null,
            devices = updated,
        )
        val touchedRoom = selectedRoom ?: scopedDevice?.let { normalizedRoomName(it.room) }
        if (touchedRoom != null) {
            propagateSingleRoomSummaryUpdate(next, touchedRoom, updated, activePlace.id)
        }
        return next
    }

    fun applySceneToRoom(scene: ScenePreset, targetRoom: String?): RoomState {
        if (targetRoom.isNullOrBlank()) {
            val activePlaceId = activePlace.id
            val updated = devices.map { d ->
                if (d.placeId == activePlaceId) {
                    val lo = d.minKelvin.coerceIn(2000, 6000)
                    val hi = d.maxKelvin.coerceIn(lo + 200, 6500)
                    d.copy(
                        isOn = true,
                        brightness = scene.brightness,
                        kelvin = scene.kelvin.coerceIn(lo, hi),
                        rgb = if (d.supportsColor) scene.rgb else null,
                    )
                } else d
            }
            return copy(
                power = true,
                brightness = scene.brightness,
                kelvin = scene.kelvin,
                activeRgb = scene.rgb,
                activeScene = scene,
                devices = updated,
            )
        }
        val roomTargets = devicesInRoom(targetRoom)
        if (roomTargets.isEmpty()) return this
        val targetIds = roomTargets.map { it.id }.toSet()
        val updated = devices.map { d ->
            if (d.id in targetIds) {
                d.copy(
                    isOn = true,
                    brightness = scene.brightness,
                    kelvin = scene.kelvin.coerceIn(d.minKelvin, d.maxKelvin),
                    rgb = if (d.supportsColor) scene.rgb else null,
                )
            } else d
        }
        return copy(
            power = true,
            brightness = if (selectedRoom.equals(targetRoom, ignoreCase = true)) scene.brightness else brightness,
            kelvin = if (selectedRoom.equals(targetRoom, ignoreCase = true)) scene.kelvin else kelvin,
            activeRgb = if (selectedRoom.equals(targetRoom, ignoreCase = true)) scene.rgb else activeRgb,
            activeScene = if (selectedRoom.equals(targetRoom, ignoreCase = true)) scene else activeScene,
            devices = updated,
        )
    }

    fun setKelvin(value: Int): RoomState {
        val clamped = value.coerceIn(2000, 6500)
        val updated = updateTargets { it.copy(isOn = true, kelvin = clamped, rgb = null) }
        val next = copy(
            power = true,
            kelvin = clamped,
            activeRgb = null,
            activeScene = null,
            devices = updated,
        )
        val touchedRoom = selectedRoom ?: scopedDevice?.let { normalizedRoomName(it.room) }
        if (touchedRoom != null) {
            propagateSingleRoomSummaryUpdate(next, touchedRoom, updated, activePlace.id)
        }
        return next
    }

    fun toggleMasterPower(hourOfDay: Int = currentLocalHourOfDay()): RoomState {
        val nextOn = !displayPower
        return if (nextOn && settings.circadianEnabled) {
            val (cBright, cKelvin) = circadianTarget(hourOfDay)
            val updated = updateTargets { it.copy(isOn = true, brightness = cBright, kelvin = cKelvin, rgb = null) }
            copy(
                power = true,
                brightness = cBright,
                kelvin = cKelvin,
                activeRgb = null,
                activeScene = null,
                devices = updated,
            )
        } else {
            val updated = updateTargets { it.copy(isOn = nextOn) }
            val anyRoomOn = anyDeviceOnInPlace(updated, activePlace.id)
            copy(
                power = if (scopedRoomDevices.isEmpty()) nextOn else anyRoomOn,
                devices = updated,
            )
        }
    }

    fun toggleDevice(deviceId: String): RoomState {
        val placeId = activePlace.id
        var anyOn = false
        var touchedRoom: String? = null
        val updated = ArrayList<LightDevice>(devices.size)
        for (i in 0 until devices.size) {
            val d = devices[i]
            val nextDev = if (d.id == deviceId) {
                if (d.placeId == placeId) touchedRoom = normalizedRoomName(d.room)
                d.copy(isOn = !d.isOn)
            } else {
                d
            }
            if (nextDev.placeId == placeId && nextDev.isOn) anyOn = true
            updated.add(nextDev)
        }
        val next = copy(power = anyOn, devices = updated)
        if (touchedRoom != null) {
            propagateSingleRoomSummaryUpdate(next, touchedRoom, updated, placeId)
        }
        return next
    }

    fun setDeviceBrightness(deviceId: String, value: Int): RoomState {
        val clamped = value.coerceIn(1, 100)
        val placeId = activePlace.id
        val warmGlow = settings.warmGlowEnabled
        var anyOn = false
        var touchedRoom: String? = null
        val updated = ArrayList<LightDevice>(devices.size)
        for (i in 0 until devices.size) {
            val d = devices[i]
            val nextDev = if (d.id == deviceId && d.isLight) {
                if (d.placeId == placeId) touchedRoom = normalizedRoomName(d.room)
                val nextK = if (warmGlow && d.rgb == null && d.supportsKelvin) {
                    warmGlowKelvinFor(clamped, d.minKelvin, minOf(d.maxKelvin, 4200))
                } else {
                    d.kelvin
                }
                d.copy(isOn = true, brightness = clamped, kelvin = nextK)
            } else {
                d
            }
            if (nextDev.placeId == placeId && nextDev.isOn) anyOn = true
            updated.add(nextDev)
        }
        val next = copy(
            power = anyOn,
            brightness = if (selectedDeviceId == deviceId || devices.size == 1) clamped else brightness,
            activeScene = null,
            devices = updated,
        )
        if (touchedRoom != null) {
            propagateSingleRoomSummaryUpdate(next, touchedRoom, updated, placeId)
        }
        return next
    }

    fun devicesInRoom(roomName: String): List<LightDevice> {
        val summaries = _roomSummaries
        if (summaries != null) {
            for (i in 0 until summaries.size) {
                val s = summaries[i]
                if (s.name.equals(roomName, ignoreCase = true)) return s.devices
            }
            return emptyList()
        }
        val list = placeDevices
        if (list.isEmpty()) return emptyList()
        val result = ArrayList<LightDevice>()
        for (i in 0 until list.size) {
            val d = list[i]
            if (normalizedRoomName(d.room).equals(roomName, ignoreCase = true)) {
                result.add(d)
            }
        }
        return result
    }

    fun toggleRoomPower(
        roomName: String,
        hourOfDay: Int = currentLocalHourOfDay(),
    ): RoomState {
        val placeId = activePlace.id
        var matched = false
        var anyTargetOn = false
        for (i in 0 until devices.size) {
            val d = devices[i]
            if (d.placeId == placeId && normalizedRoomName(d.room).equals(roomName, ignoreCase = true)) {
                matched = true
                if (d.isOn) anyTargetOn = true
            }
        }
        if (!matched) return this
        val nextOn = !anyTargetOn
        val useCircadian = nextOn && settings.circadianEnabled
        val circadian = if (useCircadian) circadianTarget(hourOfDay) else null
        var anyOn = false
        val updated = ArrayList<LightDevice>(devices.size)
        for (i in 0 until devices.size) {
            val d = devices[i]
            val nextDev = if (d.placeId == placeId && normalizedRoomName(d.room).equals(roomName, ignoreCase = true)) {
                if (circadian != null) {
                    d.copy(isOn = true, brightness = circadian.first, kelvin = circadian.second, rgb = null)
                } else {
                    d.copy(isOn = nextOn)
                }
            } else {
                d
            }
            if (nextDev.placeId == placeId && nextDev.isOn) anyOn = true
            updated.add(nextDev)
        }
        val next = copy(power = anyOn, devices = updated)
        propagateSingleRoomSummaryUpdate(next, roomName, updated, placeId)
        return next
    }

    fun setRoomBrightness(roomName: String, value: Int): RoomState {
        val placeId = activePlace.id
        val clamped = value.coerceIn(1, 100)
        val warmGlow = settings.warmGlowEnabled
        val prevSummaries = _roomSummaries
        val newRoomDevices = if (prevSummaries != null) ArrayList<LightDevice>(4) else null
        var matched = false
        val updated = ArrayList<LightDevice>(devices.size)
        for (i in 0 until devices.size) {
            val d = devices[i]
            if (d.placeId == placeId && normalizedRoomName(d.room).equals(roomName, ignoreCase = true)) {
                matched = true
                val nextK = if (warmGlow && d.rgb == null && d.supportsKelvin) {
                    warmGlowKelvinFor(clamped, d.minKelvin, minOf(d.maxKelvin, 4200))
                } else {
                    d.kelvin
                }
                val updatedDev = d.copy(isOn = true, brightness = clamped, kelvin = nextK)
                updated.add(updatedDev)
                newRoomDevices?.add(updatedDev)
            } else {
                updated.add(d)
            }
        }
        if (!matched) return this
        val next = copy(
            power = true,
            brightness = if (selectedRoom == null || selectedRoom.equals(roomName, ignoreCase = true)) clamped else brightness,
            activeScene = null,
            devices = updated,
        )
        if (prevSummaries != null && newRoomDevices != null && newRoomDevices.isNotEmpty()) {
            next._activePlace = _activePlace
            next._availableRooms = _availableRooms
            if (_placeDevices === devices) {
                next._placeDevices = updated
            }
            val nextSummaries = ArrayList<RoomSummary>(prevSummaries.size)
            var roomOnCount = 0
            val ref = newRoomDevices[0]
            for (i in 0 until prevSummaries.size) {
                val prev = prevSummaries[i]
                if (prev.name.equals(roomName, ignoreCase = true)) {
                    nextSummaries.add(
                        RoomSummary(
                            name = prev.name,
                            devices = newRoomDevices,
                            isOn = true,
                            onCount = newRoomDevices.size,
                            brightness = clamped,
                            kelvin = ref.kelvin,
                            rgb = ref.rgb,
                        ),
                    )
                    roomOnCount++
                } else {
                    nextSummaries.add(prev)
                    if (prev.isOn) roomOnCount++
                }
            }
            next._roomSummaries = nextSummaries
            next._onRoomCount = roomOnCount
        }
        return next
    }

    private fun propagateSingleRoomSummaryUpdate(
        next: RoomState,
        roomName: String,
        updatedDevices: List<LightDevice>,
        placeId: String,
    ) {
        val prevSummaries = _roomSummaries ?: return
        next._activePlace = _activePlace
        next._availableRooms = _availableRooms
        if (_placeDevices === devices) {
            next._placeDevices = updatedDevices
        }
        val nextSummaries = ArrayList<RoomSummary>(prevSummaries.size)
        var roomOnCount = 0
        for (i in 0 until prevSummaries.size) {
            val prev = prevSummaries[i]
            if (prev.name.equals(roomName, ignoreCase = true)) {
                val roomList = ArrayList<LightDevice>(prev.devices.size)
                var onCount = 0
                var brightnessSum = 0
                var firstActive: LightDevice? = null
                for (j in 0 until updatedDevices.size) {
                    val d = updatedDevices[j]
                    if (d.placeId == placeId && normalizedRoomName(d.room).equals(roomName, ignoreCase = true)) {
                        roomList.add(d)
                        if (d.isOn) {
                            if (firstActive == null) firstActive = d
                            onCount++
                            brightnessSum += d.brightness
                        }
                    }
                }
                if (roomList.isNotEmpty()) {
                    val ref = firstActive ?: roomList[0]
                    val avgBrightness = if (onCount > 0) {
                        (brightnessSum / onCount).coerceIn(1, 100)
                    } else {
                        ref.brightness.coerceIn(1, 100)
                    }
                    nextSummaries.add(
                        RoomSummary(
                            name = prev.name,
                            devices = roomList,
                            isOn = onCount > 0,
                            onCount = onCount,
                            brightness = avgBrightness,
                            kelvin = ref.kelvin,
                            rgb = ref.rgb,
                        ),
                    )
                    if (onCount > 0) roomOnCount++
                }
            } else {
                nextSummaries.add(prev)
                if (prev.isOn) roomOnCount++
            }
        }
        next._roomSummaries = nextSummaries
        next._onRoomCount = roomOnCount
    }

    fun setAllRoomsPower(
        turnOn: Boolean,
        hourOfDay: Int = currentLocalHourOfDay(),
    ): RoomState {
        val activePlaceId = activePlace.id
        val updated = if (turnOn && settings.circadianEnabled) {
            val (cBright, cKelvin) = circadianTarget(hourOfDay)
            devices.map { d ->
                if (d.placeId == activePlaceId) d.copy(isOn = true, brightness = cBright, kelvin = cKelvin, rgb = null) else d
            }
        } else {
            devices.map { d -> if (d.placeId == activePlaceId) d.copy(isOn = turnOn) else d }
        }
        return copy(
            power = turnOn,
            devices = updated,
        )
    }

    private class RoomBucket(
        val displayName: String,
        val devices: ArrayList<LightDevice>,
        var onCount: Int = 0,
        var onBrightnessSum: Int = 0,
        var firstActive: LightDevice? = null,
    )

    companion object {
        private val UNCOMPUTED = Any()

        private fun normalizedRoomName(room: String): String {
            val trimmed = room.trim()
            return if (trimmed.isBlank()) "Bedroom" else trimmed
        }

        private fun anyDeviceOnInPlace(list: List<LightDevice>, placeId: String): Boolean {
            for (i in 0 until list.size) {
                val d = list[i]
                if (d.placeId == placeId && d.isOn) return true
            }
            return false
        }

        /** Packs ISO day of week (high 32 bits, 1=Mon..7=Sun) and minute of day (low 32 bits, 0..1439). */
        internal fun currentLocalMinuteAndDayKey(nowEpochMs: Long = System.currentTimeMillis()): Long {
            val localMs = nowEpochMs + TimeZone.getDefault().getOffset(nowEpochMs)
            val totalMinutes = Math.floorDiv(localMs, 60_000L)
            val minuteOfDay = Math.floorMod(totalMinutes, 1440L).toInt()
            val epochDay = Math.floorDiv(totalMinutes, 1440L)
            // 1970-01-01 was Thursday (ISO day 4: Mon=1..Sun=7)
            val isoDay = (Math.floorMod(epochDay + 3L, 7L) + 1L).toInt()
            return (isoDay.toLong() shl 32) or (minuteOfDay.toLong() and 0xFFFFFFFFL)
        }

        internal fun currentLocalHourOfDay(nowEpochMs: Long = System.currentTimeMillis()): Int {
            val localMs = nowEpochMs + TimeZone.getDefault().getOffset(nowEpochMs)
            return Math.floorMod(Math.floorDiv(localMs, 3_600_000L), 24L).toInt()
        }

        internal fun minutesUntilRoutine(
            routine: RoutineItem,
            nowMinuteOfDay: Int,
            nowDayOfWeek: Int,
        ): Int {
            val mins = routine.hour * 60 + routine.minute
            val mask = routine.daysMask
            if (mask == 0x7F) {
                return if (mins > nowMinuteOfDay) {
                    mins - nowMinuteOfDay
                } else {
                    (1440 - nowMinuteOfDay) + mins
                }
            }
            if (mask == 0) return Int.MAX_VALUE
            val startOffset = if (mins > nowMinuteOfDay) 0 else 1
            val startBit = (nowDayOfWeek - 1) + startOffset
            val shifted = (mask or (mask shl 7)) ushr startBit
            val extraDays = Integer.numberOfTrailingZeros(shifted)
            if (extraDays >= 7) return Int.MAX_VALUE
            return (startOffset + extraDays) * 1440 + mins - nowMinuteOfDay
        }
        /**
         * Warm Glow (dim-to-warm curve): lowers color temperature smoothly as brightness dims,
         * mimicking halogen/filament warmth (1% -> ~2100 K, 50% -> ~2750 K, 100% -> ~4000 K).
         */
        fun warmGlowKelvinFor(brightness: Int, minKelvin: Int = 2100, maxKelvin: Int = 4000): Int {
            val lo = minKelvin.coerceIn(1800, 3200)
            val hi = maxKelvin.coerceIn(lo + 300, 6500)
            val t = ((brightness.coerceIn(1, 100) - 1) / 99f)
            val curved = t * t * 0.45f + t * 0.55f
            val raw = lo + ((hi - lo) * curved)
            return ((raw / 100f).toInt() * 100).coerceIn(lo, hi)
        }

        fun circadianTarget(hourOfDay: Int): Pair<Int, Int> = when (hourOfDay) {
            in 6..11 -> 90 to 5000
            in 12..16 -> 100 to 4200
            in 17..20 -> 60 to 2800
            else -> 20 to 2200
        }

        fun greetingForHour(hourOfDay: Int, userName: String = ""): String {
            val base = when (hourOfDay) {
                in 5..11 -> "Good morning"
                in 12..16 -> "Good afternoon"
                in 17..21 -> "Good evening"
                else -> "Late night"
            }
            val clean = userName.trim()
            return if (clean.isNotEmpty()) "$base, $clean" else base
        }

        fun defaultDevices(): List<LightDevice> = listOf(
            LightDevice(
                id = "wiz-ceiling",
                name = "Ceiling",
                room = "Bedroom",
                brand = "WiZ",
                protocol = ProtocolKind.WIZ_UDP,
                form = LampForm.CEILING_DOWNLIGHT,
                ipAddress = "192.168.1.24",
                isOn = true,
                brightness = 64,
                kelvin = 3000,
            ),
            LightDevice(
                id = "bardi-bedside",
                name = "Bedside",
                room = "Bedroom",
                brand = "Bardi",
                protocol = ProtocolKind.BARDI_TUYA_TCP,
                form = LampForm.BEDSIDE_LAMP,
                ipAddress = "192.168.1.31",
                tuyaDeviceId = "",
                tuyaLocalKey = "",
                tuyaVersion = "3.4",
                isOn = true,
                brightness = 64,
                kelvin = 3000,
            ),
        )

        fun defaultRoutines(): List<RoutineItem> = listOf(
            RoutineItem(id = "wake", name = "Wake up", hour = 6, minute = 30, scene = ScenePreset.DAY, enabled = true),
            RoutineItem(id = "sunset", name = "Sunset", hour = 17, minute = 45, scene = ScenePreset.COZY, enabled = true),
            RoutineItem(id = "night", name = "Bedtime", hour = 22, minute = 30, scene = ScenePreset.NIGHT, enabled = true),
        )

        fun isLegacyPlaceholder(device: LightDevice): Boolean {
            val isLegacyWiz = device.id == "wiz-ceiling" &&
                device.ipAddress == "192.168.1.24" &&
                device.macAddress.isBlank()
            val isLegacyBardi = device.id == "bardi-bedside" &&
                device.ipAddress == "192.168.1.31" &&
                device.tuyaDeviceId.isBlank() &&
                device.tuyaLocalKey.isBlank()
            return isLegacyWiz || isLegacyBardi
        }
    }
}
