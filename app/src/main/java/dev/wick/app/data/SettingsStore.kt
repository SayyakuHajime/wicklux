package dev.wick.app.data

import android.content.Context
import android.content.SharedPreferences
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
import java.io.File
import java.io.FileOutputStream

internal interface StatePersistence {
    fun load(): RoomState
    fun save(state: RoomState)
}

/**
 * Split, dirty-tracked, atomic unescaped JSON store shared between the Compose app,
 * direct AppWidgetManager widget receivers, and local routine AlarmManager triggers.
 *
 * - Lightweight scalar settings (~1 KB) live in SharedPreferences (`wick_state_v1.xml`).
 * - Collection blobs (`places.json`, `devices.json`, `custom_moods.json`, `routines.json`)
 *   live as direct UTF-8 JSON files under `filesDir/wick_store/` with zero XML `&quot;` bloat.
 * - Volatile runtime device states (`isOn`, `brightness`, `kelvin`, `rgb`, `rssiDbm`) are
 *   persisted as a tiny generation-tagged delta overlay (`devices_live.json`) so brightness
 *   scrubs and LAN polls never rewrite full static device configuration.
 * - Existing v0.2.8 SharedPreferences collection keys migrate transparently on load/save.
 */
class SettingsStore internal constructor(
    private val prefs: SharedPreferences,
    private val storeDir: File,
) : StatePersistence {
    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        storeDir = File(context.applicationContext.filesDir, STORE_DIR_NAME),
    )

    private val ioLock = Any()

    private val placesFile = File(storeDir, FILE_PLACES)
    private val devicesFile = File(storeDir, FILE_DEVICES)
    private val devicesLiveFile = File(storeDir, FILE_DEVICES_LIVE)
    private val customMoodsFile = File(storeDir, FILE_CUSTOM_MOODS)
    private val routinesFile = File(storeDir, FILE_ROUTINES)

    // Dirty-tracking snapshots guarded by ioLock
    private var lastSavedScalars: ScalarSnapshot? = null
    private var lastSavedPlaces: List<PlaceItem>? = null
    private var lastBaseDevices: List<LightDevice>? = null
    private var lastSavedDevices: List<LightDevice>? = null
    private var lastSavedCustomMoods: List<CustomMood>? = null
    private var lastSavedRoutines: List<RoutineItem>? = null
    private var devicesGen: Long = 0L

    private var placesOnDisk: Boolean = false
    private var devicesOnDisk: Boolean = false
    private var customMoodsOnDisk: Boolean = false
    private var routinesOnDisk: Boolean = false
    private var hasLegacyCollectionKeys: Boolean = false

    override fun load(): RoomState = synchronized(ioLock) {
        val power = prefs.getBoolean(KEY_POWER, true)
        val brightness = prefs.getInt(KEY_BRIGHTNESS, 64).coerceIn(1, 100)
        val kelvin = prefs.getInt(KEY_KELVIN, 3000).coerceIn(2000, 6500)
        val dynamicSpeed = prefs.getInt(KEY_DYNAMIC_SPEED, 100).coerceIn(10, 200)
        val scene = ScenePreset.byId(prefs.getString(KEY_SCENE, ScenePreset.EVENING.id))
        val sky = SkyTheme.byId(prefs.getString(KEY_SKY, SkyTheme.DARK.id))
        val motion = MotionPreset.byId(prefs.getString(KEY_MOTION, MotionPreset.BOUNCY.id))
        val solidGlass = prefs.getBoolean(KEY_SOLID_GLASS, false)
        val haptics = prefs.getBoolean(KEY_HAPTICS, true)
        val awayRelay = prefs.getBoolean(KEY_AWAY_RELAY, false)
        val userName = prefs.getString(KEY_USER_NAME, "") ?: ""
        val circadian = prefs.getBoolean(KEY_CIRCADIAN, false)
        val warmGlow = prefs.getBoolean(KEY_WARM_GLOW, false)
        val brighterColors = prefs.getBoolean(KEY_BRIGHTER_COLORS, false)
        val wSize = WidgetSize.byId(prefs.getString(KEY_WIDGET_SIZE, WidgetSize.COMMAND_4X2.id) ?: "4x2")
        val wMovieTouched = prefs.getBoolean(KEY_WIDGET_MOVIE_TOUCHED, false)
        val wPicksRaw = prefs.getString(KEY_WIDGET_PICKS, null)
        val picks = wPicksRaw
            ?.split(',')
            ?.mapNotNull { WidgetShortcut.byId(it) }
            ?.takeIf { it.size >= 2 }
            ?: WidgetShortcut.DefaultPicks

        val legacyPlacesPresent = prefs.contains(LEGACY_KEY_PLACES)
        val legacyDevicesPresent = prefs.contains(LEGACY_KEY_DEVICES)
        val legacyMoodsPresent = prefs.contains(LEGACY_KEY_CUSTOM_MOODS)
        val legacyRoutinesPresent = prefs.contains(LEGACY_KEY_ROUTINES)
        hasLegacyCollectionKeys =
            legacyPlacesPresent || legacyDevicesPresent || legacyMoodsPresent || legacyRoutinesPresent

        val loadedPlaces = loadPlaces()
        val places = loadedPlaces.value
        val activePlaceId = prefs.getString(KEY_ACTIVE_PLACE_ID, null)
            ?.takeIf { id -> places.any { it.id == id } }
            ?: places.first().id

        val loadedDevices = loadDevices()
        val devices = loadedDevices.merged
        val loadedMoods = loadCustomMoods()
        val customMoods = loadedMoods.value
        val loadedRoutines = loadRoutines()
        val routines = loadedRoutines.value ?: RoomState.defaultRoutines()

        val linkState = runCatching {
            WidgetLinkState.valueOf(
                prefs.getString(KEY_WIDGET_LINK_STATE, WidgetLinkState.SYNCED.name) ?: "SYNCED",
            )
        }.getOrDefault(WidgetLinkState.SYNCED)

        val rawSleepEnd = prefs.getLong(KEY_SLEEP_TIMER_END, 0L)
        val sleepEnd = rawSleepEnd.takeIf { it > System.currentTimeMillis() }
        val isOffline = prefs.getBoolean(KEY_IS_OFFLINE, false)

        val state = RoomState(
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
            isOffline = isOffline,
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

        placesOnDisk = loadedPlaces.fromSplitFile
        devicesOnDisk = loadedDevices.fromSplitFile
        customMoodsOnDisk = loadedMoods.fromSplitFile
        routinesOnDisk = loadedRoutines.fromSplitFile
        devicesGen = loadedDevices.generation

        lastSavedPlaces = if (placesOnDisk) places else null
        lastBaseDevices = if (devicesOnDisk) loadedDevices.base else null
        lastSavedDevices = if (devicesOnDisk) devices else null
        lastSavedCustomMoods = if (customMoodsOnDisk) customMoods else null
        lastSavedRoutines = if (routinesOnDisk) routines else null

        // Only consider scalars already persisted if prefs has data; otherwise first save writes defaults
        val hasScalarPrefs = prefs.contains(KEY_ACTIVE_PLACE_ID) || prefs.contains(KEY_POWER)
        lastSavedScalars = if (hasScalarPrefs) ScalarSnapshot.from(state, persistedSleepEnd = rawSleepEnd) else null

        state
    }

    override fun save(state: RoomState) = synchronized(ioLock) {
        // 1. Places collection
        val placesDirty = !placesOnDisk || (state.places !== lastSavedPlaces && state.places != lastSavedPlaces)
        if (placesDirty) {
            writeAtomic(placesFile, encodePlaces(state.places))
            placesOnDisk = true
        }
        lastSavedPlaces = state.places

        // 2. Devices collection (static base + compact volatile live overlay)
        saveDevicesIfDirty(state.devices)

        // 3. Custom moods collection
        val moodsDirty =
            !customMoodsOnDisk || (state.customMoods !== lastSavedCustomMoods && state.customMoods != lastSavedCustomMoods)
        if (moodsDirty) {
            writeAtomic(customMoodsFile, encodeCustomMoods(state.customMoods))
            customMoodsOnDisk = true
        }
        lastSavedCustomMoods = state.customMoods

        // 4. Routines collection
        val routinesDirty =
            !routinesOnDisk || (state.routines !== lastSavedRoutines && state.routines != lastSavedRoutines)
        if (routinesDirty) {
            writeAtomic(routinesFile, encodeRoutines(state.routines))
            routinesOnDisk = true
        }
        lastSavedRoutines = state.routines

        // 5. Lightweight scalars in SharedPreferences (skip apply() completely if unchanged!)
        val nextScalars = ScalarSnapshot.from(state)
        val prevScalars = lastSavedScalars
        val needsLegacyCleanup = hasLegacyCollectionKeys &&
            placesOnDisk && devicesOnDisk && customMoodsOnDisk && routinesOnDisk

        if (prevScalars == null || nextScalars != prevScalars || needsLegacyCleanup) {
            val editor = prefs.edit()
            if (prevScalars == null) {
                putAllScalars(editor, nextScalars)
            } else if (nextScalars != prevScalars) {
                putChangedScalars(editor, prevScalars, nextScalars)
            }
            if (needsLegacyCleanup) {
                editor.remove(LEGACY_KEY_PLACES)
                editor.remove(LEGACY_KEY_DEVICES)
                editor.remove(LEGACY_KEY_CUSTOM_MOODS)
                editor.remove(LEGACY_KEY_ROUTINES)
                hasLegacyCollectionKeys = false
            }
            editor.apply()
            lastSavedScalars = nextScalars
        }
    }

    private fun saveDevicesIfDirty(devices: List<LightDevice>) {
        if (devicesOnDisk && devices === lastSavedDevices) return

        val base = lastBaseDevices
        if (devicesOnDisk && base != null && staticConfigMatches(devices, base)) {
            val prevSaved = lastSavedDevices
            if (prevSaved != null && liveStateMatches(devices, prevSaved)) {
                lastSavedDevices = devices
                return
            }
            // Only volatile runtime fields (on/brightness/kelvin/rgb/rssi) changed:
            // write compact delta overlay instead of full static device config.
            val encodedLive = encodeDevicesLiveDelta(devicesGen, devices, base)
            if (encodedLive == null) {
                if (devicesLiveFile.exists()) {
                    devicesLiveFile.delete()
                }
            } else {
                writeAtomic(devicesLiveFile, encodedLive)
            }
            lastSavedDevices = devices
            return
        }

        // Static configuration changed (add/remove/rename/IP/MAC/capability/first write):
        // atomically write new generation base file, then clear stale live overlay.
        val nextGen = devicesGen + 1L
        writeAtomic(devicesFile, encodeDevicesBase(nextGen, devices))
        devicesGen = nextGen
        if (devicesLiveFile.exists()) {
            devicesLiveFile.delete()
        }
        devicesOnDisk = true
        lastBaseDevices = devices
        lastSavedDevices = devices
    }

    private fun staticConfigMatches(current: List<LightDevice>, base: List<LightDevice>): Boolean {
        if (current.size != base.size) return false
        for (i in 0 until current.size) {
            val a = current[i]
            val b = base[i]
            if (a === b) continue
            if (a.id != b.id ||
                a.name != b.name ||
                a.room != b.room ||
                a.placeId != b.placeId ||
                a.brand != b.brand ||
                a.protocol != b.protocol ||
                a.form != b.form ||
                a.capability != b.capability ||
                a.ipAddress != b.ipAddress ||
                a.macAddress != b.macAddress ||
                a.tuyaDeviceId != b.tuyaDeviceId ||
                a.tuyaLocalKey != b.tuyaLocalKey ||
                a.tuyaVersion != b.tuyaVersion ||
                a.minKelvin != b.minKelvin ||
                a.maxKelvin != b.maxKelvin ||
                a.firmwareVersion != b.firmwareVersion
            ) {
                return false
            }
        }
        return true
    }

    private fun liveStateMatches(current: List<LightDevice>, prev: List<LightDevice>): Boolean {
        if (current.size != prev.size) return false
        for (i in 0 until current.size) {
            val a = current[i]
            val b = prev[i]
            if (a === b) continue
            if (a.isOn != b.isOn ||
                a.brightness != b.brightness ||
                a.kelvin != b.kelvin ||
                a.rgb != b.rgb ||
                a.rssiDbm != b.rssiDbm
            ) {
                return false
            }
        }
        return true
    }

    private fun putAllScalars(editor: SharedPreferences.Editor, s: ScalarSnapshot) {
        editor.putString(KEY_ACTIVE_PLACE_ID, s.activePlaceId)
        editor.putBoolean(KEY_POWER, s.power)
        editor.putInt(KEY_BRIGHTNESS, s.brightness)
        editor.putInt(KEY_KELVIN, s.kelvin)
        editor.putInt(KEY_DYNAMIC_SPEED, s.dynamicSpeed)
        editor.putString(KEY_SCENE, s.sceneId ?: "")
        editor.putString(KEY_SKY, s.skyId)
        editor.putString(KEY_MOTION, s.motionId)
        editor.putBoolean(KEY_SOLID_GLASS, s.solidGlass)
        editor.putBoolean(KEY_HAPTICS, s.hapticsEnabled)
        editor.putBoolean(KEY_AWAY_RELAY, s.awayCloudRelay)
        editor.putString(KEY_USER_NAME, s.userName)
        editor.putBoolean(KEY_CIRCADIAN, s.circadianEnabled)
        editor.putBoolean(KEY_WARM_GLOW, s.warmGlowEnabled)
        editor.putBoolean(KEY_BRIGHTER_COLORS, s.brighterColors)
        editor.putLong(KEY_SLEEP_TIMER_END, s.sleepTimerEndEpochMs)
        editor.putString(KEY_WIDGET_SIZE, s.widgetSizeId)
        editor.putBoolean(KEY_WIDGET_MOVIE_TOUCHED, s.widgetMovieTouched)
        editor.putString(KEY_WIDGET_PICKS, encodeWidgetPicks(s.widgetPicks))
        editor.putString(KEY_WIDGET_LINK_STATE, s.widgetLinkStateName)
        editor.putBoolean(KEY_IS_OFFLINE, s.isOffline)
    }

    private fun putChangedScalars(editor: SharedPreferences.Editor, prev: ScalarSnapshot, next: ScalarSnapshot) {
        if (next.activePlaceId != prev.activePlaceId) editor.putString(KEY_ACTIVE_PLACE_ID, next.activePlaceId)
        if (next.power != prev.power) editor.putBoolean(KEY_POWER, next.power)
        if (next.brightness != prev.brightness) editor.putInt(KEY_BRIGHTNESS, next.brightness)
        if (next.kelvin != prev.kelvin) editor.putInt(KEY_KELVIN, next.kelvin)
        if (next.dynamicSpeed != prev.dynamicSpeed) editor.putInt(KEY_DYNAMIC_SPEED, next.dynamicSpeed)
        if (next.sceneId != prev.sceneId) editor.putString(KEY_SCENE, next.sceneId ?: "")
        if (next.skyId != prev.skyId) editor.putString(KEY_SKY, next.skyId)
        if (next.motionId != prev.motionId) editor.putString(KEY_MOTION, next.motionId)
        if (next.solidGlass != prev.solidGlass) editor.putBoolean(KEY_SOLID_GLASS, next.solidGlass)
        if (next.hapticsEnabled != prev.hapticsEnabled) editor.putBoolean(KEY_HAPTICS, next.hapticsEnabled)
        if (next.awayCloudRelay != prev.awayCloudRelay) editor.putBoolean(KEY_AWAY_RELAY, next.awayCloudRelay)
        if (next.userName != prev.userName) editor.putString(KEY_USER_NAME, next.userName)
        if (next.circadianEnabled != prev.circadianEnabled) editor.putBoolean(KEY_CIRCADIAN, next.circadianEnabled)
        if (next.warmGlowEnabled != prev.warmGlowEnabled) editor.putBoolean(KEY_WARM_GLOW, next.warmGlowEnabled)
        if (next.brighterColors != prev.brighterColors) editor.putBoolean(KEY_BRIGHTER_COLORS, next.brighterColors)
        if (next.sleepTimerEndEpochMs != prev.sleepTimerEndEpochMs) editor.putLong(KEY_SLEEP_TIMER_END, next.sleepTimerEndEpochMs)
        if (next.widgetSizeId != prev.widgetSizeId) editor.putString(KEY_WIDGET_SIZE, next.widgetSizeId)
        if (next.widgetMovieTouched != prev.widgetMovieTouched) editor.putBoolean(KEY_WIDGET_MOVIE_TOUCHED, next.widgetMovieTouched)
        if (next.widgetPicks != prev.widgetPicks) editor.putString(KEY_WIDGET_PICKS, encodeWidgetPicks(next.widgetPicks))
        if (next.widgetLinkStateName != prev.widgetLinkStateName) editor.putString(KEY_WIDGET_LINK_STATE, next.widgetLinkStateName)
        if (next.isOffline != prev.isOffline) editor.putBoolean(KEY_IS_OFFLINE, next.isOffline)
    }

    private fun encodeWidgetPicks(picks: List<WidgetShortcut>): String {
        val sb = StringBuilder(picks.size * 8)
        for (i in 0 until picks.size) {
            if (i > 0) sb.append(',')
            sb.append(picks[i].id)
        }
        return sb.toString()
    }

    // ==================== ATOMIC FILE I/O ====================

    private fun writeAtomic(target: File, content: String) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(parent, "${target.name}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
            }
            if (!tmp.renameTo(target)) {
                if (target.exists()) {
                    target.delete()
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    private fun readFileOrNull(file: File): String? {
        if (!file.isFile) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    // ==================== DIRECT STRINGBUILDER JSON ENCODERS ====================

    internal fun encodePlaces(places: List<PlaceItem>): String {
        val sb = StringBuilder(places.size * 64 + 16)
        sb.append('[')
        for (i in 0 until places.size) {
            if (i > 0) sb.append(',')
            val p = places[i]
            sb.append("{\"id\":")
            sb.appendJsonString(p.id)
            sb.append(",\"name\":")
            sb.appendJsonString(p.name)
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    internal fun encodeDevicesBase(generation: Long, devices: List<LightDevice>): String {
        val sb = StringBuilder(devices.size * 320 + 32)
        sb.append("{\"g\":")
        sb.append(generation)
        sb.append(",\"d\":[")
        for (i in 0 until devices.size) {
            if (i > 0) sb.append(',')
            val d = devices[i]
            sb.append("{\"id\":")
            sb.appendJsonString(d.id)
            sb.append(",\"name\":")
            sb.appendJsonString(d.name)
            sb.append(",\"room\":")
            sb.appendJsonString(d.room)
            sb.append(",\"placeId\":")
            sb.appendJsonString(d.placeId)
            sb.append(",\"brand\":")
            sb.appendJsonString(d.brand)
            sb.append(",\"protocol\":\"")
            sb.append(d.protocol.name)
            sb.append("\",\"form\":\"")
            sb.append(d.form.name)
            sb.append("\",\"capability\":\"")
            sb.append(d.capability.name)
            sb.append("\",\"ip\":")
            sb.appendJsonString(d.ipAddress)
            sb.append(",\"mac\":")
            sb.appendJsonString(d.macAddress)
            sb.append(",\"tuyaId\":")
            sb.appendJsonString(d.tuyaDeviceId)
            sb.append(",\"tuyaKey\":")
            sb.appendJsonString(d.tuyaLocalKey)
            sb.append(",\"tuyaVer\":")
            sb.appendJsonString(d.tuyaVersion)
            sb.append(",\"on\":")
            sb.append(d.isOn)
            sb.append(",\"brightness\":")
            sb.append(d.brightness)
            sb.append(",\"kelvin\":")
            sb.append(d.kelvin)
            sb.append(",\"minKelvin\":")
            sb.append(d.minKelvin)
            sb.append(",\"maxKelvin\":")
            sb.append(d.maxKelvin)
            sb.append(",\"fw\":")
            sb.appendJsonString(d.firmwareVersion)
            d.rssiDbm?.let {
                sb.append(",\"rssi\":")
                sb.append(it)
            }
            d.rgb?.let { (r, g, b) ->
                sb.append(",\"r\":")
                sb.append(r)
                sb.append(",\"g\":")
                sb.append(g)
                sb.append(",\"b\":")
                sb.append(b)
            }
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    /**
     * Encodes ONLY devices whose volatile live fields differ from [base].
     * Returns null if every device matches [base] (allowing the overlay file to be deleted).
     */
    internal fun encodeDevicesLiveDelta(
        generation: Long,
        current: List<LightDevice>,
        base: List<LightDevice>,
    ): String? {
        var dirtyCount = 0
        for (i in 0 until current.size) {
            val c = current[i]
            val b = base[i]
            if (c !== b && (c.isOn != b.isOn || c.brightness != b.brightness || c.kelvin != b.kelvin || c.rgb != b.rgb || c.rssiDbm != b.rssiDbm)) {
                dirtyCount++
            }
        }
        if (dirtyCount == 0) return null

        val sb = StringBuilder(dirtyCount * 64 + 32)
        sb.append("{\"g\":")
        sb.append(generation)
        sb.append(",\"d\":[")
        var written = 0
        for (i in 0 until current.size) {
            val c = current[i]
            val b = base[i]
            if (c === b || (c.isOn == b.isOn && c.brightness == b.brightness && c.kelvin == b.kelvin && c.rgb == b.rgb && c.rssiDbm == b.rssiDbm)) {
                continue
            }
            if (written > 0) sb.append(',')
            written++
            sb.append("{\"id\":")
            sb.appendJsonString(c.id)
            sb.append(",\"on\":")
            sb.append(c.isOn)
            sb.append(",\"br\":")
            sb.append(c.brightness)
            sb.append(",\"k\":")
            sb.append(c.kelvin)
            c.rssiDbm?.let {
                sb.append(",\"rs\":")
                sb.append(it)
            }
            c.rgb?.let { (r, g, bl) ->
                sb.append(",\"r\":")
                sb.append(r)
                sb.append(",\"g\":")
                sb.append(g)
                sb.append(",\"b\":")
                sb.append(bl)
            }
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    internal fun encodeCustomMoods(moods: List<CustomMood>): String {
        val sb = StringBuilder(moods.size * 128 + 16)
        sb.append('[')
        for (i in 0 until moods.size) {
            if (i > 0) sb.append(',')
            val m = moods[i]
            sb.append("{\"id\":")
            sb.appendJsonString(m.id)
            sb.append(",\"name\":")
            sb.appendJsonString(m.name)
            sb.append(",\"brightness\":")
            sb.append(m.brightness)
            sb.append(",\"kelvin\":")
            sb.append(m.kelvin)
            m.rgb?.let { (r, g, b) ->
                sb.append(",\"r\":")
                sb.append(r)
                sb.append(",\"g\":")
                sb.append(g)
                sb.append(",\"b\":")
                sb.append(b)
            }
            m.coverPresetId?.let {
                sb.append(",\"coverPreset\":")
                sb.appendJsonString(it)
            }
            m.coverImageFile?.takeIf { MoodCoverStore.isValidCoverFileName(it) }?.let {
                sb.append(",\"coverFile\":")
                sb.appendJsonString(it)
            }
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    internal fun encodeRoutines(routines: List<RoutineItem>): String {
        val sb = StringBuilder(routines.size * 140 + 16)
        sb.append('[')
        for (i in 0 until routines.size) {
            if (i > 0) sb.append(',')
            val r = routines[i]
            sb.append("{\"id\":")
            sb.appendJsonString(r.id)
            sb.append(",\"name\":")
            sb.appendJsonString(r.name)
            sb.append(",\"hour\":")
            sb.append(r.hour)
            sb.append(",\"minute\":")
            sb.append(r.minute)
            sb.append(",\"scene\":")
            sb.appendJsonString(r.scene.id)
            sb.append(",\"enabled\":")
            sb.append(r.enabled)
            sb.append(",\"days\":[")
            if (r.daysOfWeek.isNotEmpty()) {
                val sorted = r.daysOfWeek.sorted()
                for (dIdx in 0 until sorted.size) {
                    if (dIdx > 0) sb.append(',')
                    sb.append(sorted[dIdx])
                }
            }
            sb.append(']')
            r.targetRoom?.takeIf { it.isNotBlank() }?.let {
                sb.append(",\"targetRoom\":")
                sb.appendJsonString(it)
            }
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    // ==================== ZERO-MAP STREAMING LOADERS ====================

    private fun loadPlaces(): LoadedCollection<List<PlaceItem>> {
        val fileRaw = readFileOrNull(placesFile)
        if (fileRaw != null) {
            val parsed = parsePlacesJson(fileRaw)
            if (parsed != null) {
                return LoadedCollection(parsed.takeIf { it.isNotEmpty() } ?: listOf(PlaceItem.Default), fromSplitFile = true)
            }
        }
        val legacyRaw = prefs.getString(LEGACY_KEY_PLACES, null)
        if (legacyRaw != null) {
            val parsed = parsePlacesJson(legacyRaw)
            if (parsed != null) {
                return LoadedCollection(parsed.takeIf { it.isNotEmpty() } ?: listOf(PlaceItem.Default), fromSplitFile = false)
            }
        }
        return LoadedCollection(listOf(PlaceItem.Default), fromSplitFile = false)
    }

    private fun loadDevices(): LoadedDevices {
        val fileRaw = readFileOrNull(devicesFile)
        if (fileRaw != null) {
            val parsed = parseDevicesFileJson(fileRaw)
            if (parsed != null) {
                val base = parsed.devices
                val gen = parsed.generation
                val liveRaw = readFileOrNull(devicesLiveFile)
                val merged = if (liveRaw != null) {
                    applyLiveOverlay(base, gen, liveRaw)
                } else {
                    base
                }
                return LoadedDevices(base = base, merged = merged, generation = gen, fromSplitFile = true)
            }
        }
        val legacyRaw = prefs.getString(LEGACY_KEY_DEVICES, null)
        if (legacyRaw != null) {
            val parsed = parseDevicesFileJson(legacyRaw)
            if (parsed != null) {
                return LoadedDevices(base = parsed.devices, merged = parsed.devices, generation = 0L, fromSplitFile = false)
            }
        }
        return LoadedDevices(base = emptyList(), merged = emptyList(), generation = 0L, fromSplitFile = false)
    }

    private fun loadCustomMoods(): LoadedCollection<List<CustomMood>> {
        val fileRaw = readFileOrNull(customMoodsFile)
        if (fileRaw != null) {
            val parsed = parseCustomMoodsJson(fileRaw)
            if (parsed != null) {
                return LoadedCollection(parsed, fromSplitFile = true)
            }
        }
        val legacyRaw = prefs.getString(LEGACY_KEY_CUSTOM_MOODS, null)
        if (legacyRaw != null) {
            val parsed = parseCustomMoodsJson(legacyRaw)
            if (parsed != null) {
                return LoadedCollection(parsed, fromSplitFile = false)
            }
        }
        return LoadedCollection(emptyList(), fromSplitFile = false)
    }

    private fun loadRoutines(): LoadedCollection<List<RoutineItem>?> {
        val fileRaw = readFileOrNull(routinesFile)
        if (fileRaw != null) {
            val parsed = parseRoutinesJson(fileRaw)
            if (parsed != null) {
                return LoadedCollection(parsed.takeIf { it.isNotEmpty() }, fromSplitFile = true)
            }
        }
        val legacyRaw = prefs.getString(LEGACY_KEY_ROUTINES, null)
        if (legacyRaw != null) {
            val parsed = parseRoutinesJson(legacyRaw)
            if (parsed != null) {
                return LoadedCollection(parsed.takeIf { it.isNotEmpty() }, fromSplitFile = false)
            }
        }
        return LoadedCollection(null, fromSplitFile = false)
    }

    private fun parsePlacesJson(raw: String): List<PlaceItem>? = runCatching {
        val reader = FastJsonReader(raw)
        val out = ArrayList<PlaceItem>(4)
        reader.readArray {
            var id: String? = null
            var name: String? = null
            reader.readObject { key ->
                when (key) {
                    "id" -> id = reader.nextString()
                    "name" -> name = reader.nextString()
                    else -> reader.skipValue()
                }
            }
            out.add(PlaceItem(id = id ?: error("missing place id"), name = name ?: error("missing place name")))
        }
        reader.expectEof()
        out
    }.getOrNull()

    private fun parseDevicesFileJson(raw: String): ParsedDevicesBase? = runCatching {
        val reader = FastJsonReader(raw)
        var gen = 0L
        var list: List<LightDevice>? = null
        when (reader.peekChar()) {
            '{' -> {
                reader.readObject { key ->
                    when (key) {
                        "g" -> gen = reader.nextLong()
                        "d", "items" -> list = readDeviceList(reader)
                        else -> reader.skipValue()
                    }
                }
            }
            '[' -> {
                list = readDeviceList(reader)
            }
            else -> error("Expected JSON object or array for devices")
        }
        reader.expectEof()
        ParsedDevicesBase(generation = gen, devices = list ?: error("missing devices array"))
    }.getOrNull()

    private fun readDeviceList(reader: FastJsonReader): List<LightDevice> {
        val out = ArrayList<LightDevice>(16)
        reader.readArray {
            var id: String? = null
            var name: String? = null
            var room = "Bedroom"
            var placeId = PlaceItem.DEFAULT_ID
            var brand = "WiZ"
            var protocolStr: String? = null
            var formStr: String? = null
            var capStr: String? = null
            var ip: String? = null
            var mac = ""
            var tuyaId = ""
            var tuyaKey = ""
            var tuyaVer = "3.4"
            var isOn = true
            var brightness = 64
            var kelvin = 3000
            var minKelvin = 2000
            var maxKelvin = 6500
            var fw = ""
            var rssi: Int? = null
            var hasR = false
            var hasG = false
            var hasB = false
            var r = 0
            var g = 0
            var b = 0

            reader.readObject { key ->
                when (key) {
                    "id" -> id = reader.nextString()
                    "name" -> name = reader.nextString()
                    "room" -> room = reader.nextStringOrNull() ?: "Bedroom"
                    "placeId" -> placeId = reader.nextStringOrNull()?.ifBlank { PlaceItem.DEFAULT_ID } ?: PlaceItem.DEFAULT_ID
                    "brand" -> brand = reader.nextStringOrNull() ?: "WiZ"
                    "protocol" -> protocolStr = reader.nextString()
                    "form" -> formStr = reader.nextStringOrNull()
                    "capability" -> capStr = reader.nextStringOrNull()
                    "ip" -> ip = reader.nextString()
                    "mac" -> mac = reader.nextStringOrNull() ?: ""
                    "tuyaId" -> tuyaId = reader.nextStringOrNull() ?: ""
                    "tuyaKey" -> tuyaKey = reader.nextStringOrNull() ?: ""
                    "tuyaVer" -> tuyaVer = reader.nextStringOrNull() ?: "3.4"
                    "on" -> isOn = reader.nextBoolean()
                    "brightness" -> brightness = reader.nextInt()
                    "kelvin" -> kelvin = reader.nextInt()
                    "minKelvin" -> minKelvin = reader.nextInt()
                    "maxKelvin" -> maxKelvin = reader.nextInt()
                    "fw" -> fw = reader.nextStringOrNull() ?: ""
                    "rssi" -> rssi = reader.nextIntOrNull()
                    "r" -> {
                        val v = reader.nextIntOrNull()
                        if (v != null) {
                            r = v
                            hasR = true
                        }
                    }
                    "g" -> {
                        val v = reader.nextIntOrNull()
                        if (v != null) {
                            g = v
                            hasG = true
                        }
                    }
                    "b" -> {
                        val v = reader.nextIntOrNull()
                        if (v != null) {
                            b = v
                            hasB = true
                        }
                    }
                    else -> reader.skipValue()
                }
            }

            val form = formStr?.let { runCatching { LampForm.valueOf(it) }.getOrNull() }
                ?: LampForm.CEILING_DOWNLIGHT
            val cap = capStr?.let { runCatching { DeviceCapability.valueOf(it) }.getOrNull() }
                ?: if (form == LampForm.SMART_PLUG) DeviceCapability.SMART_PLUG else DeviceCapability.LIGHT_RGBTW
            val rgb = if (hasR && hasG && hasB) Triple(r, g, b) else null
            val loadedMinK = minKelvin.coerceIn(2000, 6000)
            val loadedMaxK = maxKelvin.coerceIn(loadedMinK + 200, 6500)

            val device = LightDevice(
                id = id ?: error("missing device id"),
                name = name ?: error("missing device name"),
                room = room,
                placeId = placeId,
                brand = brand,
                protocol = ProtocolKind.valueOf(protocolStr ?: error("missing device protocol")),
                form = form,
                capability = cap,
                ipAddress = ip ?: error("missing device ip"),
                macAddress = mac,
                tuyaDeviceId = tuyaId,
                tuyaLocalKey = tuyaKey,
                tuyaVersion = tuyaVer,
                isOn = isOn,
                brightness = brightness,
                kelvin = kelvin,
                rgb = rgb,
                minKelvin = loadedMinK,
                maxKelvin = loadedMaxK,
                firmwareVersion = fw,
                rssiDbm = rssi,
            )
            if (!RoomState.isLegacyPlaceholder(device)) {
                out.add(device)
            }
        }
        return out
    }

    private fun applyLiveOverlay(
        base: List<LightDevice>,
        expectedGen: Long,
        raw: String,
    ): List<LightDevice> {
        val parsed = runCatching {
            val reader = FastJsonReader(raw)
            var gen = -1L
            var deltas: HashMap<String, LiveDevicePatch>? = null
            reader.readObject { key ->
                when (key) {
                    "g" -> gen = reader.nextLong()
                    "d" -> {
                        val map = HashMap<String, LiveDevicePatch>(base.size)
                        reader.readArray {
                            var id: String? = null
                            var isOn = true
                            var brightness = 64
                            var kelvin = 3000
                            var rssi: Int? = null
                            var hasR = false
                            var hasG = false
                            var hasB = false
                            var r = 0
                            var g = 0
                            var b = 0
                            reader.readObject { dk ->
                                when (dk) {
                                    "id" -> id = reader.nextString()
                                    "on" -> isOn = reader.nextBoolean()
                                    "br" -> brightness = reader.nextInt()
                                    "k" -> kelvin = reader.nextInt()
                                    "rs" -> rssi = reader.nextIntOrNull()
                                    "r" -> {
                                        val v = reader.nextIntOrNull()
                                        if (v != null) {
                                            r = v
                                            hasR = true
                                        }
                                    }
                                    "g" -> {
                                        val v = reader.nextIntOrNull()
                                        if (v != null) {
                                            g = v
                                            hasG = true
                                        }
                                    }
                                    "b" -> {
                                        val v = reader.nextIntOrNull()
                                        if (v != null) {
                                            b = v
                                            hasB = true
                                        }
                                    }
                                    else -> reader.skipValue()
                                }
                            }
                            val devId = id ?: error("missing live delta id")
                            map[devId] = LiveDevicePatch(
                                isOn = isOn,
                                brightness = brightness,
                                kelvin = kelvin,
                                rgb = if (hasR && hasG && hasB) Triple(r, g, b) else null,
                                rssiDbm = rssi,
                            )
                        }
                        deltas = map
                    }
                    else -> reader.skipValue()
                }
            }
            reader.expectEof()
            if (gen != expectedGen) return@runCatching null
            deltas
        }.getOrNull() ?: return base

        if (parsed.isEmpty()) return base
        val merged = ArrayList<LightDevice>(base.size)
        for (i in 0 until base.size) {
            val d = base[i]
            val patch = parsed[d.id]
            if (patch != null) {
                merged.add(
                    d.copy(
                        isOn = patch.isOn,
                        brightness = patch.brightness,
                        kelvin = patch.kelvin,
                        rgb = patch.rgb,
                        rssiDbm = patch.rssiDbm,
                    ),
                )
            } else {
                merged.add(d)
            }
        }
        return merged
    }

    private fun parseCustomMoodsJson(raw: String): List<CustomMood>? = runCatching {
        val reader = FastJsonReader(raw)
        val out = ArrayList<CustomMood>(8)
        reader.readArray {
            var id: String? = null
            var name: String? = null
            var brightness = 64
            var kelvin = 3000
            var hasR = false
            var hasG = false
            var hasB = false
            var r = 0
            var g = 0
            var b = 0
            var coverPreset: String? = null
            var coverFile: String? = null

            reader.readObject { key ->
                when (key) {
                    "id" -> id = reader.nextString()
                    "name" -> name = reader.nextString()
                    "brightness" -> brightness = reader.nextInt()
                    "kelvin" -> kelvin = reader.nextInt()
                    "r" -> {
                        val v = reader.nextIntOrNull()
                        if (v != null) {
                            r = v
                            hasR = true
                        }
                    }
                    "g" -> {
                        val v = reader.nextIntOrNull()
                        if (v != null) {
                            g = v
                            hasG = true
                        }
                    }
                    "b" -> {
                        val v = reader.nextIntOrNull()
                        if (v != null) {
                            b = v
                            hasB = true
                        }
                    }
                    "coverPreset" -> coverPreset = reader.nextStringOrNull()?.ifBlank { null }
                    "coverFile" -> coverFile = reader.nextStringOrNull()?.takeIf { MoodCoverStore.isValidCoverFileName(it) }
                    else -> reader.skipValue()
                }
            }
            out.add(
                CustomMood(
                    id = id ?: error("missing mood id"),
                    name = name ?: error("missing mood name"),
                    brightness = brightness.coerceIn(1, 100),
                    kelvin = kelvin.coerceIn(2000, 6500),
                    rgb = if (hasR && hasG && hasB) Triple(r, g, b) else null,
                    coverPresetId = coverPreset,
                    coverImageFile = coverFile,
                ),
            )
        }
        reader.expectEof()
        out
    }.getOrNull()

    private fun parseRoutinesJson(raw: String): List<RoutineItem>? = runCatching {
        val reader = FastJsonReader(raw)
        val out = ArrayList<RoutineItem>(8)
        reader.readArray {
            var id: String? = null
            var name: String? = null
            var hour: Int? = null
            var minute: Int? = null
            var sceneId: String? = null
            var enabled = true
            var days: Set<Int> = emptySet()
            var targetRoom: String? = null

            reader.readObject { key ->
                when (key) {
                    "id" -> id = reader.nextString()
                    "name" -> name = reader.nextString()
                    "hour" -> hour = reader.nextInt()
                    "minute" -> minute = reader.nextInt()
                    "scene" -> sceneId = reader.nextStringOrNull()
                    "enabled" -> enabled = reader.nextBoolean()
                    "days" -> {
                        if (reader.peekChar() == 'n') {
                            reader.skipNull()
                            days = emptySet()
                        } else {
                            val set = LinkedHashSet<Int>(7)
                            reader.readArray {
                                set.add(reader.nextInt())
                            }
                            days = set
                        }
                    }
                    "targetRoom" -> targetRoom = reader.nextStringOrNull()?.ifBlank { null }
                    else -> reader.skipValue()
                }
            }
            out.add(
                RoutineItem(
                    id = id ?: error("missing routine id"),
                    name = name ?: error("missing routine name"),
                    hour = hour ?: error("missing routine hour"),
                    minute = minute ?: error("missing routine minute"),
                    scene = ScenePreset.byId(sceneId) ?: ScenePreset.EVENING,
                    enabled = enabled,
                    daysOfWeek = days,
                    targetRoom = targetRoom,
                ),
            )
        }
        reader.expectEof()
        out
    }.getOrNull()

    // ==================== INTERNAL SNAPSHOT & STREAMING JSON READER ====================

    private data class LoadedCollection<T>(val value: T, val fromSplitFile: Boolean)

    private data class ParsedDevicesBase(val generation: Long, val devices: List<LightDevice>)

    private data class LoadedDevices(
        val base: List<LightDevice>,
        val merged: List<LightDevice>,
        val generation: Long,
        val fromSplitFile: Boolean,
    )

    private data class LiveDevicePatch(
        val isOn: Boolean,
        val brightness: Int,
        val kelvin: Int,
        val rgb: Triple<Int, Int, Int>?,
        val rssiDbm: Int?,
    )

    private data class ScalarSnapshot(
        val activePlaceId: String,
        val power: Boolean,
        val brightness: Int,
        val kelvin: Int,
        val dynamicSpeed: Int,
        val sceneId: String?,
        val skyId: String,
        val motionId: String,
        val solidGlass: Boolean,
        val hapticsEnabled: Boolean,
        val awayCloudRelay: Boolean,
        val userName: String,
        val circadianEnabled: Boolean,
        val warmGlowEnabled: Boolean,
        val brighterColors: Boolean,
        val sleepTimerEndEpochMs: Long,
        val widgetSizeId: String,
        val widgetMovieTouched: Boolean,
        val widgetPicks: List<WidgetShortcut>,
        val widgetLinkStateName: String,
        val isOffline: Boolean,
    ) {
        companion object {
            fun from(state: RoomState, persistedSleepEnd: Long = state.sleepTimerEndEpochMs ?: 0L): ScalarSnapshot =
                ScalarSnapshot(
                    activePlaceId = state.activePlaceId,
                    power = state.power,
                    brightness = state.brightness,
                    kelvin = state.kelvin,
                    dynamicSpeed = state.dynamicSpeed,
                    sceneId = state.activeScene?.id,
                    skyId = state.settings.skyTheme.id,
                    motionId = state.settings.motionPreset.id,
                    solidGlass = state.settings.solidGlass,
                    hapticsEnabled = state.settings.hapticsEnabled,
                    awayCloudRelay = state.settings.awayCloudRelay,
                    userName = state.settings.userName,
                    circadianEnabled = state.settings.circadianEnabled,
                    warmGlowEnabled = state.settings.warmGlowEnabled,
                    brighterColors = state.settings.brighterColors,
                    sleepTimerEndEpochMs = persistedSleepEnd,
                    widgetSizeId = state.widgetPlan.size.id,
                    widgetMovieTouched = state.widgetPlan.movieTouched,
                    widgetPicks = state.widgetPlan.picks,
                    widgetLinkStateName = state.widgetLinkState.name,
                    isOffline = state.isOffline,
                )
        }
    }

    /**
     * Zero-map, RFC 8259 compliant streaming JSON reader.
     * Avoids allocating intermediate JSONObject/LinkedHashMap/Map.Entry trees during cold load.
     */
    private class FastJsonReader(private val src: String) {
        private var pos: Int = 0
        private val len: Int = src.length

        private fun skipWs() {
            while (pos < len) {
                when (src[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun peekChar(): Char {
            skipWs()
            if (pos >= len) throw IllegalArgumentException("Unexpected end of JSON")
            return src[pos]
        }

        fun expectEof() {
            skipWs()
            if (pos != len) throw IllegalArgumentException("Trailing content at index $pos")
        }

        private fun expect(ch: Char) {
            skipWs()
            if (pos >= len || src[pos] != ch) {
                throw IllegalArgumentException("Expected '$ch' at $pos")
            }
            pos++
        }

        inline fun readArray(element: () -> Unit) {
            expect('[')
            skipWs()
            if (pos < len && src[pos] == ']') {
                pos++
                return
            }
            while (true) {
                element()
                skipWs()
                if (pos >= len) throw IllegalArgumentException("Unterminated JSON array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        inline fun readObject(field: (String) -> Unit) {
            expect('{')
            skipWs()
            if (pos < len && src[pos] == '}') {
                pos++
                return
            }
            while (true) {
                val key = nextString()
                expect(':')
                field(key)
                skipWs()
                if (pos >= len) throw IllegalArgumentException("Unterminated JSON object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        fun nextStringOrNull(): String? {
            return if (peekChar() == 'n') {
                skipNull()
                null
            } else {
                nextString()
            }
        }

        fun nextString(): String {
            expect('"')
            val start = pos
            while (pos < len) {
                val c = src[pos]
                if (c == '"') {
                    val result = src.substring(start, pos)
                    pos++
                    return result
                }
                if (c == '\\') {
                    return readEscapedString(start)
                }
                if (c.code < 0x20) {
                    throw IllegalArgumentException("Unescaped control char at $pos")
                }
                pos++
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun readEscapedString(start: Int): String {
            val sb = StringBuilder((pos - start) + 16)
            sb.append(src, start, pos)
            while (pos < len) {
                val c = src[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= len) throw IllegalArgumentException("Incomplete escape at end of JSON")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > len) throw IllegalArgumentException("Incomplete unicode escape")
                                val code = parseHex4(pos)
                                pos += 4
                                sb.append(code.toChar())
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc' at ${pos - 1}")
                        }
                    }
                    else -> {
                        if (c.code < 0x20) throw IllegalArgumentException("Unescaped control char at ${pos - 1}")
                        sb.append(c)
                    }
                }
            }
            throw IllegalArgumentException("Unterminated escaped JSON string")
        }

        private fun parseHex4(offset: Int): Int {
            var acc = 0
            for (i in 0 until 4) {
                val c = src[offset + i]
                val digit = when (c) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> throw IllegalArgumentException("Invalid hex char '$c'")
                }
                acc = (acc shl 4) or digit
            }
            return acc
        }

        fun nextIntOrNull(): Int? {
            return if (peekChar() == 'n') {
                skipNull()
                null
            } else {
                nextInt()
            }
        }

        fun nextInt(): Int = nextLong().toInt()

        fun nextLong(): Long {
            skipWs()
            if (pos >= len) throw IllegalArgumentException("Unexpected end of JSON number")
            var negative = false
            if (src[pos] == '-') {
                negative = true
                pos++
            }
            if (pos >= len || src[pos] !in '0'..'9') {
                throw IllegalArgumentException("Invalid number at $pos")
            }
            var value = 0L
            while (pos < len && src[pos] in '0'..'9') {
                value = value * 10L + (src[pos] - '0')
                pos++
            }
            // Handle optional fractional/exponent parts cleanly if present
            if (pos < len && (src[pos] == '.' || src[pos] == 'e' || src[pos] == 'E')) {
                val fracStart = pos
                while (pos < len && (src[pos] in '0'..'9' || src[pos] == '.' || src[pos] == 'e' || src[pos] == 'E' || src[pos] == '+' || src[pos] == '-')) {
                    pos++
                }
                val numStr = (if (negative) "-" else "") + value.toString() + src.substring(fracStart, pos)
                return numStr.toDouble().toLong()
            }
            return if (negative) -value else value
        }

        fun nextBoolean(): Boolean {
            skipWs()
            if (src.startsWith("true", pos)) {
                pos += 4
                return true
            }
            if (src.startsWith("false", pos)) {
                pos += 5
                return false
            }
            throw IllegalArgumentException("Expected boolean at $pos")
        }

        fun skipNull() {
            skipWs()
            if (!src.startsWith("null", pos)) {
                throw IllegalArgumentException("Expected null at $pos")
            }
            pos += 4
        }

        fun skipValue() {
            when (peekChar()) {
                '"' -> nextString()
                '{' -> readObject { skipValue() }
                '[' -> readArray { skipValue() }
                't', 'f' -> nextBoolean()
                'n' -> skipNull()
                '-', in '0'..'9' -> skipNumber()
                else -> throw IllegalArgumentException("Unexpected JSON token '${src[pos]}' at $pos")
            }
        }

        private fun skipNumber() {
            if (pos < len && src[pos] == '-') pos++
            var sawDigit = false
            while (pos < len && src[pos] in '0'..'9') {
                sawDigit = true
                pos++
            }
            if (!sawDigit) throw IllegalArgumentException("Invalid number at $pos")
            if (pos < len && src[pos] == '.') {
                pos++
                var sawFrac = false
                while (pos < len && src[pos] in '0'..'9') {
                    sawFrac = true
                    pos++
                }
                if (!sawFrac) throw IllegalArgumentException("Invalid fraction at $pos")
            }
            if (pos < len && (src[pos] == 'e' || src[pos] == 'E')) {
                pos++
                if (pos < len && (src[pos] == '+' || src[pos] == '-')) pos++
                var sawExp = false
                while (pos < len && src[pos] in '0'..'9') {
                    sawExp = true
                    pos++
                }
                if (!sawExp) throw IllegalArgumentException("Invalid exponent at $pos")
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "wick_state_v1"
        internal const val STORE_DIR_NAME = "wick_store"

        internal const val FILE_PLACES = "places.json"
        internal const val FILE_DEVICES = "devices.json"
        internal const val FILE_DEVICES_LIVE = "devices_live.json"
        internal const val FILE_CUSTOM_MOODS = "custom_moods.json"
        internal const val FILE_ROUTINES = "routines.json"

        internal const val LEGACY_KEY_PLACES = "places_json"
        internal const val LEGACY_KEY_DEVICES = "devices_json"
        internal const val LEGACY_KEY_CUSTOM_MOODS = "custom_moods_json"
        internal const val LEGACY_KEY_ROUTINES = "routines_json"

        private const val KEY_ACTIVE_PLACE_ID = "active_place_id"
        private const val KEY_POWER = "power"
        private const val KEY_BRIGHTNESS = "brightness"
        private const val KEY_KELVIN = "kelvin"
        private const val KEY_DYNAMIC_SPEED = "dynamic_speed"
        private const val KEY_SCENE = "scene"
        private const val KEY_SKY = "sky"
        private const val KEY_MOTION = "motion"
        private const val KEY_SOLID_GLASS = "solid_glass"
        private const val KEY_HAPTICS = "haptics"
        private const val KEY_AWAY_RELAY = "away_relay"
        private const val KEY_USER_NAME = "user_name"
        private const val KEY_CIRCADIAN = "circadian_enabled"
        private const val KEY_WARM_GLOW = "warm_glow_enabled"
        private const val KEY_BRIGHTER_COLORS = "brighter_colors"
        private const val KEY_SLEEP_TIMER_END = "sleep_timer_end"
        private const val KEY_WIDGET_SIZE = "widget_size"
        private const val KEY_WIDGET_MOVIE_TOUCHED = "widget_movie_touched"
        private const val KEY_WIDGET_PICKS = "widget_picks"
        private const val KEY_WIDGET_LINK_STATE = "widget_link_state"
        private const val KEY_IS_OFFLINE = "is_offline"

        private fun StringBuilder.appendJsonString(value: String): StringBuilder {
            append('"')
            for (i in 0 until value.length) {
                when (val c = value[i]) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (c.code < 0x20) {
                        append("\\u")
                        val hex = c.code.toString(16)
                        for (p in hex.length until 4) append('0')
                        append(hex)
                    } else {
                        append(c)
                    }
                }
            }
            append('"')
            return this
        }
    }
}
