package dev.wick.app.data

import android.content.Context
import dev.wick.app.domain.CustomMood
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
import dev.wick.app.protocol.AndroidLanNetworkProvider
import dev.wick.app.protocol.LanNetworkProvider
import dev.wick.app.protocol.TuyaLanAdapter
import dev.wick.app.protocol.WizUdpAdapter
import dev.wick.app.scheduler.RoutineScheduler
import dev.wick.app.widget.WickWidgetRenderer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single source of truth coordinating optimistic local-LAN lighting commands,
 * multi-place / multi-room / per-device scoping, RGB/dynamic modes, sleep fade timers,
 * routine alarms, and direct widget updates.
 */
class WickRepository internal constructor(
    private val appContext: Context?,
    private val store: SettingsStore,
    private val lanNetworkProvider: LanNetworkProvider,
    private val widgetUpdater: (RoomState) -> Unit,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val persistCoalesceDelayMs: Long = DEFAULT_PERSIST_COALESCE_MS,
) {
    constructor(context: Context) : this(
        appContext = context.applicationContext,
        store = SettingsStore(context.applicationContext),
        lanNetworkProvider = AndroidLanNetworkProvider(context.applicationContext),
        widgetUpdater = { snapshot -> WickWidgetRenderer.updateAllWidgets(context.applicationContext, snapshot) },
        ioDispatcher = Dispatchers.IO,
    )

    private val wizAdapter = WizUdpAdapter(networkProvider = lanNetworkProvider)
    private val tuyaAdapter = TuyaLanAdapter(networkProvider = lanNetworkProvider)
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val _state = MutableStateFlow(store.load())
    val state: StateFlow<RoomState> = _state.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private var sleepTimerJob: Job? = null
    private var lastAutoSyncMs: Long = 0L
    private var lastMacRecoveryMs: Long = 0L
    private val macRecoveryMutex = Mutex()
    private val widgetCommandSeq = AtomicLong(0L)
    private val persistSignal = Channel<Unit>(Channel.CONFLATED)
    private val persistRequestSeq = AtomicLong(0L)
    private val persistSavedSeq = AtomicLong(0L)
    private val persistImmediateRequested = AtomicBoolean(false)
    private val persistMutex = Mutex()
    private var scrubDispatchJob: Job? = null
    private var lastScrubSendMs: Long = 0L

    init {
        // Single serialized persistence worker: never overlaps store.save() calls,
        // coalesces high-frequency scrub updates, and guarantees the final state is always saved.
        scope.launch {
            for (@Suppress("UNUSED_VARIABLE") signal in persistSignal) {
                while (true) {
                    val requestedSeq = persistRequestSeq.get()
                    if (requestedSeq == persistSavedSeq.get()) break

                    if (!persistImmediateRequested.getAndSet(false) && persistCoalesceDelayMs > 0L) {
                        val deadlineNs = System.nanoTime() + persistCoalesceDelayMs * 1_000_000L
                        while (!persistImmediateRequested.get() && System.nanoTime() < deadlineNs) {
                            val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceIn(1L, 25L)
                            delay(remainingMs)
                        }
                        persistImmediateRequested.set(false)
                    }

                    val seqBeforeSave = persistRequestSeq.get()
                    val snapshot = _state.value
                    runCatching {
                        persistMutex.withLock {
                            store.save(snapshot)
                        }
                    }
                    runCatching {
                        widgetUpdater(snapshot)
                    }
                    persistSavedSeq.set(seqBeforeSave)
                }
            }
        }
    }

    private fun enrichWhiteBlend(command: LightCommand): LightCommand =
        if (command.power &&
            command.rgb != null &&
            command.sceneId == null &&
            command.whiteBlend == null &&
            _state.value.settings.brighterColors
        ) {
            command.copy(whiteBlend = 64)
        } else {
            command
        }

    private fun whiteBlendFor(state: RoomState, rgb: Triple<Int, Int, Int>?): Int? =
        if (rgb != null && state.settings.brighterColors) 64 else null

    /** Silently polls local WiZ bulbs on app open/resume so UI & widgets always reflect real hardware state. */
    fun syncLiveStateFromLan(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAutoSyncMs < 4_000L) return
        lastAutoSyncMs = now

        val wizDevices = _state.value.placeDevices.filter { it.protocol == ProtocolKind.WIZ_UDP && it.ipAddress.isNotBlank() }
        if (wizDevices.isEmpty()) return

        scope.launch {
            val vpnOn = lanNetworkProvider.isVpnActive()
            var probed = coroutineScope {
                wizDevices.map { d -> async { d.id to wizAdapter.queryState(d) } }.awaitAll().toMap()
            }
            val missingIds = probed.filterValues { it == null }.keys
            if (missingIds.isNotEmpty() && wizDevices.any { it.id in missingIds && it.macAddress.isNotBlank() }) {
                val recovered = recoverMissingWizIps(missingIds)
                if (recovered.isNotEmpty()) {
                    val reProbed = coroutineScope {
                        recovered.map { d -> async { d.id to wizAdapter.queryState(d) } }.awaitAll().toMap()
                    }
                    probed = probed + reProbed
                }
            }
            if (probed.values.none { it != null }) {
                _state.update { it.copy(isOffline = true, isVpnActive = vpnOn) }
                return@launch
            }
            mutate { current ->
                val updatedDevices = current.devices.map { d ->
                    val p = probed[d.id]
                    if (p != null) {
                        d.copy(
                            isOn = p.power,
                            brightness = p.brightness ?: d.brightness,
                            kelvin = p.kelvin ?: d.kelvin,
                            rgb = p.rgb,
                            isReachable = true,
                            rssiDbm = p.rssiDbm ?: d.rssiDbm,
                        )
                    } else {
                        d
                    }
                }
                val firstLive = updatedDevices.firstOrNull { it.id in probed && probed[it.id] != null }
                val anyOn = updatedDevices.filter { it.placeId == current.activePlace.id }.any { it.isOn }
                current.copy(
                    devices = updatedDevices,
                    power = anyOn,
                    brightness = firstLive?.brightness ?: current.brightness,
                    kelvin = firstLive?.kelvin ?: current.kelvin,
                    activeRgb = firstLive?.rgb ?: current.activeRgb,
                    isOffline = false,
                    isVpnActive = vpnOn,
                    widgetLinkState = WidgetLinkState.SYNCED,
                    lastSyncedLabel = "Just now",
                )
            }
        }
    }

    fun saveCurrentAsCustomMood(
        name: String,
        brightness: Int = _state.value.displayBrightness,
        kelvin: Int = _state.value.displayKelvin,
        rgb: Triple<Int, Int, Int>? = _state.value.displayRgb,
        coverPresetId: String? = null,
        coverImageFile: String? = null,
    ) {
        val clean = name.trim().ifBlank { return }
        val safeCoverFile = coverImageFile?.takeIf { MoodCoverStore.isValidCoverFileName(it) }
        val mood = CustomMood(
            name = clean,
            brightness = brightness.coerceIn(1, 100),
            kelvin = kelvin.coerceIn(2000, 6500),
            rgb = rgb,
            coverPresetId = if (safeCoverFile == null) coverPresetId else null,
            coverImageFile = safeCoverFile,
        )
        mutate { it.copy(customMoods = it.customMoods + mood) }
        emitBanner("Saved mood \"$clean\"")
    }

    fun applyCustomMood(mood: CustomMood) {
        val next = mutate { it.applyCustomMood(mood) }
        dispatchTargets(
            next.targetDevices,
            LightCommand(
                power = true,
                brightness = mood.brightness,
                kelvin = if (mood.rgb == null) mood.kelvin else null,
                rgb = mood.rgb,
            ),
        )
    }

    fun removeCustomMood(moodId: String) {
        val removed = _state.value.customMoods.firstOrNull { it.id == moodId }
        mutate { it.copy(customMoods = it.customMoods.filterNot { m -> m.id == moodId }) }
        removed?.coverImageFile?.let { fileName ->
            appContext?.let { MoodCoverStore.deleteCover(it, fileName) }
        }
        emitBanner("Removed custom mood")
    }

    fun clearBanner() {
        _bannerMessage.value = null
    }

    fun emitBanner(message: String) {
        _bannerMessage.value = message
    }

    // ==================== PLACES, ROOMS & SCOPE ====================

    fun selectPlace(placeId: String) {
        mutate { current ->
            if (current.places.none { it.id == placeId }) current
            else current.copy(activePlaceId = placeId, selectedRoom = null, selectedDeviceId = null)
        }
    }

    fun addPlace(name: String) {
        val clean = name.trim().ifBlank { "New Place" }
        val item = PlaceItem(name = clean)
        mutate { current ->
            current.copy(
                places = current.places + item,
                activePlaceId = item.id,
                selectedRoom = null,
                selectedDeviceId = null,
            )
        }
        emitBanner("Switched to $clean")
    }

    fun renamePlace(placeId: String, newName: String) {
        val clean = newName.trim().ifBlank { return }
        mutate { current ->
            current.copy(places = current.places.map { if (it.id == placeId) it.copy(name = clean) else it })
        }
        emitBanner("Renamed place to $clean")
    }

    fun selectRoom(room: String?) {
        _state.update { it.copy(selectedRoom = room, selectedDeviceId = null) }
    }

    fun selectDeviceScope(deviceId: String?) {
        _state.update { it.copy(selectedDeviceId = deviceId) }
    }

    // ==================== LIGHTING CONTROLS ====================

    fun toggleMasterPower() {
        val next = mutate { it.toggleMasterPower() }
        val cmd = LightCommand(
            power = next.displayPower,
            brightness = next.displayBrightness,
            kelvin = next.displayKelvin,
            rgb = next.displayRgb,
        )
        dispatchTargets(next.targetDevices, cmd)
    }

    fun applyScene(scene: ScenePreset) {
        val next = mutate { it.applyScene(scene) }
        dispatchTargets(
            next.targetDevices,
            LightCommand(
                power = true,
                brightness = scene.brightness,
                kelvin = if (scene.rgb == null) scene.kelvin else null,
                sceneId = scene.wizSceneId,
                rgb = scene.rgb,
                speed = if (scene.isDynamic) next.dynamicSpeed else null,
            ),
        )
    }

    fun applyRgb(r: Int, g: Int, b: Int) {
        val next = mutate(coalescePersistence = true) { it.applyRgb(r, g, b) }
        val rgb = Triple(r, g, b)
        dispatchScrubTargets(
            next.targetDevices,
            LightCommand(
                power = true,
                brightness = next.displayBrightness,
                rgb = rgb,
                whiteBlend = whiteBlendFor(next, rgb),
            ),
        )
    }

    fun setDynamicSpeed(speed: Int) {
        val next = mutate(coalescePersistence = true) { it.setDynamicSpeed(speed) }
        val active = next.activeScene
        if (active != null && active.isDynamic && active.wizSceneId != null) {
            dispatchScrubTargets(
                next.targetDevices,
                LightCommand(
                    power = true,
                    brightness = next.displayBrightness,
                    sceneId = active.wizSceneId,
                    speed = next.dynamicSpeed,
                ),
            )
        }
    }

    fun nudgeBrightness(delta: Int) {
        val next = mutate { it.nudgeBrightness(delta) }
        dispatchTargets(
            next.targetDevices,
            LightCommand(
                power = true,
                brightness = next.displayBrightness,
                kelvin = if (next.displayRgb == null) next.displayKelvin else null,
                rgb = next.displayRgb,
            ),
        )
    }

    fun setBrightness(value: Int) {
        val next = mutate(coalescePersistence = true) { it.setBrightness(value) }
        dispatchScrubTargets(
            next.targetDevices,
            LightCommand(
                power = true,
                brightness = next.displayBrightness,
                kelvin = if (next.displayRgb == null) next.displayKelvin else null,
                rgb = next.displayRgb,
            ),
        )
    }

    fun setKelvin(kelvin: Int) {
        val next = mutate(coalescePersistence = true) { it.setKelvin(kelvin) }
        dispatchScrubTargets(
            next.targetDevices,
            LightCommand(power = true, brightness = next.displayBrightness, kelvin = next.displayKelvin),
        )
    }

    fun toggleDevice(deviceId: String) {
        val next = mutate { it.toggleDevice(deviceId) }
        val target = next.devices.firstOrNull { it.id == deviceId } ?: return
        scope.launch {
            sendToDevice(
                target,
                LightCommand(
                    power = target.isOn,
                    brightness = if (target.isLight) target.brightness else null,
                    kelvin = if (target.isLight && target.rgb == null) target.kelvin else null,
                    rgb = if (target.isLight) target.rgb else null,
                ),
            )
            widgetUpdater(_state.value)
        }
    }

    fun setDeviceBrightness(deviceId: String, value: Int) {
        val next = mutate(coalescePersistence = true) { it.setDeviceBrightness(deviceId, value) }
        val target = next.devices.firstOrNull { it.id == deviceId } ?: return
        if (!target.isLight) return
        dispatchScrubTargets(
            listOf(target),
            LightCommand(
                power = true,
                brightness = target.brightness,
                kelvin = if (target.rgb == null) target.kelvin else null,
                rgb = target.rgb,
            ),
        )
    }

    fun toggleRoomPower(roomName: String) {
        val next = mutate { it.toggleRoomPower(roomName) }
        val targets = next.devicesInRoom(roomName)
        val ref = targets.firstOrNull() ?: return
        val cmd = LightCommand(
            power = targets.any { it.isOn },
            brightness = ref.brightness,
            kelvin = if (ref.rgb == null) ref.kelvin else null,
            rgb = ref.rgb,
        )
        dispatchTargets(targets, cmd)
    }

    fun setRoomBrightness(roomName: String, value: Int) {
        val next = mutate(coalescePersistence = true) { it.setRoomBrightness(roomName, value) }
        val targets = next.devicesInRoom(roomName)
        val ref = targets.firstOrNull() ?: return
        dispatchScrubTargets(
            targets,
            LightCommand(
                power = true,
                brightness = ref.brightness,
                kelvin = if (ref.rgb == null) ref.kelvin else null,
                rgb = ref.rgb,
            ),
        )
    }

    fun setAllRoomsPower(turnOn: Boolean) {
        val next = mutate { it.setAllRoomsPower(turnOn) }
        val targets = next.placeDevices
        val ref = targets.firstOrNull()
        val cmd = LightCommand(
            power = turnOn,
            brightness = if (turnOn) ref?.brightness ?: next.brightness else null,
            kelvin = if (turnOn && ref?.rgb == null) ref?.kelvin ?: next.kelvin else null,
            rgb = if (turnOn) ref?.rgb else null,
        )
        dispatchTargets(targets, cmd)
    }

    // ==================== SLEEP FADE TIMER ====================

    fun startSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        val durationMs = minutes.coerceIn(1, 180) * 60_000L
        val endMs = System.currentTimeMillis() + durationMs
        mutate { it.copy(sleepTimerEndEpochMs = endMs) }
        emitBanner("Sleep timer fading off in ${minutes}m")

        sleepTimerJob = scope.launch {
            val steps = 4
            val stepDelay = durationMs / steps
            val startBrightness = _state.value.displayBrightness.coerceAtLeast(15)
            for (step in 1 until steps) {
                delay(stepDelay)
                if (_state.value.sleepTimerEndEpochMs != endMs) return@launch
                val targetB = (startBrightness * (steps - step) / steps).coerceAtLeast(10)
                val updated = mutate { it.setBrightness(targetB) }
                sendToAllDevices(
                    updated.targetDevices,
                    LightCommand(power = true, brightness = targetB, kelvin = updated.displayKelvin),
                )
            }
            delay(stepDelay)
            if (_state.value.sleepTimerEndEpochMs != endMs) return@launch
            val turnedOff = mutate { current ->
                val targetIds = current.targetDevices.map { it.id }.toSet()
                current.copy(
                    power = false,
                    sleepTimerEndEpochMs = null,
                    devices = current.devices.map { d -> if (d.id in targetIds) d.copy(isOn = false) else d },
                )
            }
            sendToAllDevices(turnedOff.targetDevices, LightCommand(power = false))
        }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        mutate { it.copy(sleepTimerEndEpochMs = null) }
        emitBanner("Sleep timer cancelled")
    }

    // ==================== DEVICES & DISCOVERY ====================

    fun updateDeviceNetwork(
        deviceId: String,
        ipAddress: String,
        tuyaId: String,
        tuyaKey: String,
        room: String? = null,
        name: String? = null,
    ) {
        mutate { current ->
            current.copy(
                devices = current.devices.map { d ->
                    if (d.id == deviceId) {
                        d.copy(
                            name = name?.trim()?.ifBlank { d.name } ?: d.name,
                            ipAddress = ipAddress.trim(),
                            tuyaDeviceId = tuyaId.trim(),
                            tuyaLocalKey = tuyaKey.trim(),
                            room = room?.trim()?.ifBlank { d.room } ?: d.room,
                        )
                    } else {
                        d
                    }
                },
            )
        }
        emitBanner("Saved local LAN details")
    }

    fun addDevice(device: LightDevice) {
        var addedName = device.name
        var addedBrand = device.brand
        mutate { current ->
            val scoped = device.copy(placeId = current.activePlace.id)
            addedName = scoped.name
            addedBrand = scoped.brand
            current.copy(devices = current.devices + scoped)
        }
        emitBanner("Added $addedName ($addedBrand)")
    }

    fun addDevices(devices: List<LightDevice>) {
        if (devices.isEmpty()) return
        if (devices.size == 1) {
            addDevice(devices.first())
            return
        }
        var addedCount = 0
        mutate { current ->
            val activePlaceId = current.activePlace.id
            val scoped = devices.map { it.copy(placeId = activePlaceId) }
            addedCount = scoped.size
            current.copy(devices = current.devices + scoped)
        }
        emitBanner("Added $addedCount lights")
    }

    fun removeDevice(deviceId: String) {
        val removedName = _state.value.devices.firstOrNull { it.id == deviceId }?.name
        mutate { current ->
            val remaining = current.devices.filterNot { it.id == deviceId }
            val nextScope = if (current.selectedDeviceId == deviceId) null else current.selectedDeviceId
            current.copy(
                devices = remaining,
                selectedDeviceId = nextScope,
                power = if (remaining.isEmpty()) false else remaining.any { it.isOn },
            )
        }
        if (removedName != null) emitBanner("Removed $removedName")
    }

    fun scanNearbyLights() {
        if (_state.value.isScanning) return
        _state.update { it.copy(isScanning = true) }
        scope.launch {
            val discovered = wizAdapter.discover(timeoutMs = 1200)
            if (discovered.isNotEmpty()) {
                mutate { current ->
                    val activePlaceId = current.activePlace.id
                    val merged = current.devices
                        .filterNot { RoomState.isLegacyPlaceholder(it) }
                        .toMutableList()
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
                    current.copy(devices = merged, isScanning = false, isOffline = false, lastSyncedLabel = "Just now")
                }
                emitBanner("Found ${discovered.size} WiZ ${if (discovered.size == 1) "light" else "lights"} on Wi-Fi")
            } else {
                _state.update { it.copy(isScanning = false) }
                val count = _state.value.placeDevices.size
                emitBanner("Scan finished, $count saved ${if (count == 1) "light" else "lights"} ready")
            }
        }
    }

    // ==================== ROUTINES & SETTINGS ====================

    fun toggleRoutine(routineId: String) {
        val next = mutate { current ->
            current.copy(
                routines = current.routines.map { r ->
                    if (r.id == routineId) r.copy(enabled = !r.enabled) else r
                },
            )
        }
        appContext?.let { RoutineScheduler.syncAll(it, next.routines) }
    }

    fun addRoutine(item: RoutineItem) {
        val next = mutate { it.copy(routines = (it.routines + item).sortedBy { r -> r.hour * 60 + r.minute }) }
        appContext?.let { RoutineScheduler.syncAll(it, next.routines) }
        emitBanner("Added ${item.name} at ${item.timeLabel}")
    }

    fun updateRoutine(item: RoutineItem) {
        val next = mutate { current ->
            val updated = current.routines.map { r -> if (r.id == item.id) item else r }
                .sortedBy { r -> r.hour * 60 + r.minute }
            current.copy(routines = updated)
        }
        appContext?.let { RoutineScheduler.syncAll(it, next.routines) }
        emitBanner("Saved ${item.name} for ${item.timeLabel}")
    }

    fun removeRoutine(routineId: String) {
        val removed = _state.value.routines.firstOrNull { it.id == routineId }
        val next = mutate { it.copy(routines = it.routines.filterNot { r -> r.id == routineId }) }
        appContext?.let { ctx ->
            if (removed != null) RoutineScheduler.cancel(ctx, removed)
            RoutineScheduler.syncAll(ctx, next.routines)
        }
        emitBanner("Removed routine")
    }

    fun setWidgetSize(size: WidgetSize) {
        mutate { it.copy(widgetPlan = it.widgetPlan.copy(size = size)) }
    }

    fun toggleWidgetShortcut(shortcut: WidgetShortcut) {
        val (updated, ok) = _state.value.widgetPlan.toggleShortcut(shortcut)
        if (!ok) {
            emitBanner("Keep at least 2 shortcuts active")
            return
        }
        mutate { it.copy(widgetPlan = updated) }
    }

    fun resetWidgetShortcuts() {
        mutate {
            it.copy(widgetPlan = it.widgetPlan.copy(picks = WidgetShortcut.DefaultPicks, movieTouched = false))
        }
    }

    fun setSkyTheme(theme: SkyTheme) {
        mutate { it.copy(settings = it.settings.copy(skyTheme = theme)) }
    }

    fun setMotionPreset(preset: MotionPreset) {
        mutate { it.copy(settings = it.settings.copy(motionPreset = preset)) }
    }

    fun toggleSolidGlass() {
        mutate { it.copy(settings = it.settings.copy(solidGlass = !it.settings.solidGlass)) }
    }

    fun toggleHaptics() {
        mutate { it.copy(settings = it.settings.copy(hapticsEnabled = !it.settings.hapticsEnabled)) }
    }

    fun toggleAwayRelay() {
        mutate { it.copy(settings = it.settings.copy(awayCloudRelay = !it.settings.awayCloudRelay)) }
    }

    fun setUserName(name: String) {
        mutate { it.copy(settings = it.settings.copy(userName = name.trim())) }
    }

    fun toggleCircadian() {
        val next = mutate { it.copy(settings = it.settings.copy(circadianEnabled = !it.settings.circadianEnabled)) }
        emitBanner(if (next.settings.circadianEnabled) "Circadian auto-warmth enabled" else "Circadian auto-warmth off")
    }

    fun toggleWarmGlow() {
        val next = mutate { it.copy(settings = it.settings.copy(warmGlowEnabled = !it.settings.warmGlowEnabled)) }
        emitBanner(if (next.settings.warmGlowEnabled) "Warm Glow enabled" else "Warm Glow off")
    }

    fun toggleBrighterColors() {
        val next = mutate { it.copy(settings = it.settings.copy(brighterColors = !it.settings.brighterColors)) }
        val activeRgb = next.displayRgb
        if (next.displayPower && activeRgb != null) {
            dispatchTargets(
                next.targetDevices,
                LightCommand(
                    power = true,
                    brightness = next.displayBrightness,
                    rgb = activeRgb,
                    whiteBlend = whiteBlendFor(next, activeRgb),
                ),
            )
        }
        emitBanner(if (next.settings.brighterColors) "Brighter colors on" else "Pure RGB colors")
    }

    /** Sends a brief native WiZ hardware pulse so the user can visually identify which bulb is which. */
    fun pulseDevice(deviceId: String) {
        val device = _state.value.devices.firstOrNull { it.id == deviceId } ?: return
        scope.launch {
            val ok = when (device.protocol) {
                ProtocolKind.WIZ_UDP -> {
                    val primary = wizAdapter.pulse(device)
                    if (primary) true
                    else if (device.macAddress.isNotBlank()) {
                        val recovered = recoverMissingWizIps(setOf(device.id)).firstOrNull()
                        recovered != null && wizAdapter.pulse(recovered)
                    } else false
                }
                ProtocolKind.BARDI_TUYA_TCP -> false
            }
            emitBanner(if (ok) "Blinked ${device.name}" else "No reply from ${device.name}")
        }
    }

    /** Executes a scheduled local routine, optionally scoped to a single room. */
    suspend fun executeRoutine(sceneId: String, targetRoom: String?): RoomState {
        val preset = ScenePreset.byId(sceneId) ?: ScenePreset.EVENING
        val current = _state.value
        val targets = if (targetRoom.isNullOrBlank()) {
            current.placeDevices
        } else {
            current.devicesInRoom(targetRoom)
        }
        if (!targetRoom.isNullOrBlank() && targets.isEmpty()) {
            return current
        }
        val optimistic = mutate { it.applySceneToRoom(preset, targetRoom).copy(widgetLinkState = WidgetLinkState.SENDING) }
        widgetUpdater(optimistic)
        val cmd = enrichWhiteBlend(
            LightCommand(
                power = true,
                brightness = preset.brightness,
                kelvin = if (preset.rgb == null) preset.kelvin else null,
                sceneId = preset.wizSceneId,
                rgb = preset.rgb,
                speed = if (preset.isDynamic) optimistic.dynamicSpeed else null,
            ),
        )
        val updatedTargets = if (targetRoom.isNullOrBlank()) {
            optimistic.placeDevices
        } else {
            optimistic.devicesInRoom(targetRoom)
        }
        val results = sendToAllDevices(updatedTargets, cmd)
        val anyDelivered = results.any { it.delivered }
        val finalState = mutate { s ->
            s.copy(
                widgetLinkState = if (anyDelivered) WidgetLinkState.SYNCED else s.widgetLinkState,
                lastSyncedLabel = if (anyDelivered) "LAN (${results.first { it.delivered }.latencyMs} ms)" else s.lastSyncedLabel,
            )
        }
        widgetUpdater(finalState)
        return finalState
    }

    fun retryConnection() {
        _state.update { it.copy(widgetLinkState = WidgetLinkState.SENDING) }
        scope.launch {
            val vpnOn = lanNetworkProvider.isVpnActive()
            val wizDevices = _state.value.placeDevices.filter {
                it.protocol == ProtocolKind.WIZ_UDP && it.ipAddress.isNotBlank()
            }
            var probed = coroutineScope {
                wizDevices.map { d -> async { d.id to wizAdapter.queryState(d) } }.awaitAll().toMap()
            }
            val missingIds = probed.filterValues { it == null }.keys
            if (missingIds.isNotEmpty() && wizDevices.any { it.id in missingIds && it.macAddress.isNotBlank() }) {
                val recovered = recoverMissingWizIps(missingIds, force = true)
                if (recovered.isNotEmpty()) {
                    val reProbed = coroutineScope {
                        recovered.map { d -> async { d.id to wizAdapter.queryState(d) } }.awaitAll().toMap()
                    }
                    probed = probed + reProbed
                }
            }
            val anyLive = probed.values.any { it != null }
            val offline = wizDevices.isNotEmpty() && !anyLive
            mutate { current ->
                val updatedDevices = current.devices.map { d ->
                    val p = probed[d.id]
                    if (p != null) {
                        d.copy(
                            isOn = p.power,
                            brightness = p.brightness ?: d.brightness,
                            kelvin = p.kelvin ?: d.kelvin,
                            rgb = p.rgb,
                            isReachable = true,
                            rssiDbm = p.rssiDbm ?: d.rssiDbm,
                        )
                    } else d
                }
                val firstLive = updatedDevices.firstOrNull { it.id in probed && probed[it.id] != null }
                current.copy(
                    devices = updatedDevices,
                    isOffline = offline,
                    isVpnActive = vpnOn,
                    widgetLinkState = if (offline) WidgetLinkState.OFFLINE else WidgetLinkState.SYNCED,
                    brightness = firstLive?.brightness ?: current.brightness,
                    kelvin = firstLive?.kelvin ?: current.kelvin,
                    activeRgb = firstLive?.rgb ?: current.activeRgb,
                    lastSyncedLabel = if (offline) "No reply on Wi-Fi" else "Just now",
                )
            }
            emitBanner(
                when {
                    anyLive -> "Connected on local Wi-Fi"
                    offline && vpnOn -> "VPN may be blocking local Wi-Fi"
                    offline -> "No reply from lamp on Wi-Fi"
                    else -> "Ready on local Wi-Fi"
                },
            )
        }
    }

    /**
     * Executes a direct widget action with zero-wait UDP dispatch:
     * 1. Computes optimistic state in memory (<0.1ms) without triggering redundant mutate() widget rebuilds.
     * 2. Blasts the LAN UDP packet AND updates the widget concurrently (0ms wait behind RemoteViews IPC).
     * 3. Skips the second AppWidgetManager redraw completely on the happy path (no double-flash or launcher throttle).
     */
    suspend fun executeWidgetCommand(actionKind: String, payload: String?): RoomState {
        val seq = widgetCommandSeq.incrementAndGet()
        val prev = _state.value
        val wasOfflineOrRetrying = actionKind == "retry" || prev.widgetLinkState != WidgetLinkState.SYNCED
        val optimisticLinkState = if (wasOfflineOrRetrying) WidgetLinkState.SENDING else WidgetLinkState.SYNCED

        var optimistic = prev
        _state.update { current ->
            optimistic = when (actionKind) {
                "power" -> current.toggleMasterPower().copy(widgetLinkState = optimisticLinkState)
                "scene" -> {
                    val preset = ScenePreset.byId(payload) ?: ScenePreset.EVENING
                    current.applyScene(preset).copy(widgetLinkState = optimisticLinkState)
                }
                "nudge" -> {
                    val delta = payload?.toIntOrNull() ?: 15
                    current.nudgeBrightness(delta).copy(widgetLinkState = optimisticLinkState)
                }
                "retry" -> current.copy(widgetLinkState = WidgetLinkState.SENDING)
                else -> current
            }
            optimistic
        }

        val cmd = enrichWhiteBlend(
            LightCommand(
                power = optimistic.displayPower,
                brightness = optimistic.displayBrightness,
                kelvin = if (optimistic.displayRgb == null) optimistic.displayKelvin else null,
                sceneId = optimistic.activeScene?.wizSceneId,
                rgb = optimistic.displayRgb,
                speed = if (optimistic.activeScene?.isDynamic == true) optimistic.dynamicSpeed else null,
            ),
        )
        val targets = optimistic.placeDevices

        var recoveredAnyIp = false
        val results = coroutineScope {
            // Priority 1: Fire UDP packet IMMEDIATELY at t = 0ms (never wait for RemoteViews or SharedPreferences)
            val networkDeferred = async {
                var res = sendToAllDevices(targets, cmd)
                val failedWizIds = res
                    .filterNot { it.delivered }
                    .map { it.deviceId }
                    .filter { id ->
                        targets.any { it.id == id && it.protocol == ProtocolKind.WIZ_UDP && it.macAddress.isNotBlank() }
                    }
                    .toSet()
                if (failedWizIds.isNotEmpty() && seq == widgetCommandSeq.get()) {
                    val recovered = recoverMissingWizIps(failedWizIds, force = true)
                    if (recovered.isNotEmpty()) {
                        recoveredAnyIp = true
                        val retryResults = sendToAllDevices(recovered, cmd)
                        val retryMap = retryResults.associateBy { it.deviceId }
                        res = res.map { retryMap[it.deviceId] ?: it }
                    }
                }
                res
            }

            // Priority 2: Update widget visually + persist latest state in parallel (single-bucket, 0 PendingIntent IPCs)
            launch {
                val snapshot = _state.value
                widgetUpdater(snapshot)
                persistMutex.withLock {
                    store.save(snapshot)
                }
            }

            networkDeferred.await()
        }

        // If the user tapped again while this command was in flight, let the newer tap own the final state
        if (seq != widgetCommandSeq.get()) {
            return _state.value
        }

        val anyRealConfigured = targets.any {
            (it.protocol == ProtocolKind.WIZ_UDP && it.ipAddress.isNotBlank()) ||
                it.tuyaLocalKey.isNotBlank()
        }
        val anyDelivered = results.any { it.delivered }
        val targetLinkState = when {
            anyDelivered -> WidgetLinkState.SYNCED
            anyRealConfigured -> WidgetLinkState.OFFLINE
            else -> WidgetLinkState.SYNCED
        }
        val offlineNow = anyRealConfigured && !anyDelivered
        val syncedLabel = when {
            anyDelivered -> "LAN (${results.first { it.delivered }.latencyMs} ms)"
            anyRealConfigured -> "No reply on Wi-Fi"
            else -> "Saved"
        }

        var finalState = _state.value
        _state.update { current ->
            finalState = current.copy(
                isOffline = offlineNow,
                widgetLinkState = targetLinkState,
                lastSyncedLabel = syncedLabel,
            )
            finalState
        }

        // Only trigger a second widget IPC if visual link status actually changed (offline / recovered) or IP healed
        val visualChanged = targetLinkState != optimistic.widgetLinkState || recoveredAnyIp
        if (visualChanged) {
            persistMutex.withLock {
                store.save(finalState)
            }
            widgetUpdater(finalState)
        } else if (finalState.isOffline != optimistic.isOffline) {
            persistMutex.withLock {
                store.save(finalState)
            }
        }
        return finalState
    }

    private fun dispatchTargets(targets: List<LightDevice>, command: LightCommand) {
        scope.launch {
            val enrichedCmd = enrichWhiteBlend(command)
            var results = sendToAllDevices(targets, enrichedCmd)
            val failedWizIds = results
                .filterNot { it.delivered }
                .map { it.deviceId }
                .filter { id ->
                    targets.any { it.id == id && it.protocol == ProtocolKind.WIZ_UDP && it.macAddress.isNotBlank() }
                }
                .toSet()
            if (failedWizIds.isNotEmpty()) {
                val recovered = recoverMissingWizIps(failedWizIds)
                if (recovered.isNotEmpty()) {
                    val retryResults = sendToAllDevices(recovered, enrichedCmd)
                    val retryMap = retryResults.associateBy { it.deviceId }
                    results = results.map { retryMap[it.deviceId] ?: it }
                }
            }
            val anyConfigured = targets.any {
                (it.protocol == ProtocolKind.WIZ_UDP && it.ipAddress.isNotBlank()) ||
                    it.tuyaLocalKey.isNotBlank()
            }
            if (anyConfigured) {
                val anyDelivered = results.any { it.delivered }
                val vpnOn = lanNetworkProvider.isVpnActive()
                _state.update { current ->
                    current.copy(
                        isOffline = !anyDelivered,
                        isVpnActive = vpnOn,
                        widgetLinkState = if (anyDelivered) WidgetLinkState.SYNCED else WidgetLinkState.OFFLINE,
                    )
                }
            }
            widgetUpdater(_state.value)
        }
    }

    /**
     * Automatic DHCP IP recovery: when saved WiZ bulbs stop responding on their old IP,
     * runs a rate-limited LAN discovery and matches them by MAC address to heal their IP silently.
     */
    private suspend fun recoverMissingWizIps(
        failedDeviceIds: Set<String>,
        force: Boolean = false,
    ): List<LightDevice> = macRecoveryMutex.withLock {
        val now = System.currentTimeMillis()
        if (!force && now - lastMacRecoveryMs < 15_000L) return@withLock emptyList()
        lastMacRecoveryMs = now
        val discovered = wizAdapter.discover(timeoutMs = 900)
        if (discovered.isEmpty()) return@withLock emptyList()
        val byMac = discovered
            .filter { it.macAddress.isNotBlank() }
            .associateBy { it.macAddress.lowercase() }
        if (byMac.isEmpty()) return@withLock emptyList()

        val recovered = mutableListOf<LightDevice>()
        mutate { current ->
            recovered.clear()
            val updated = current.devices.map { existing ->
                val match = if (existing.id in failedDeviceIds && existing.macAddress.isNotBlank()) {
                    byMac[existing.macAddress.lowercase()]
                } else null
                if (match != null && match.ipAddress != existing.ipAddress) {
                    val healed = existing.copy(
                        ipAddress = match.ipAddress,
                        capability = if (match.capabilityDetected) match.capability else existing.capability,
                        minKelvin = if (match.kelvinRangeDetected) match.minKelvin else existing.minKelvin,
                        maxKelvin = if (match.kelvinRangeDetected) match.maxKelvin else existing.maxKelvin,
                        firmwareVersion = match.firmwareVersion.ifBlank { existing.firmwareVersion },
                        rssiDbm = match.rssiDbm ?: existing.rssiDbm,
                        isReachable = true,
                    )
                    recovered.add(healed)
                    healed
                } else {
                    existing
                }
            }
            if (recovered.isEmpty()) current else current.copy(devices = updated, isOffline = false)
        }
        recovered
    }

    /**
     * Conflated, fast-path dispatcher for 60-120Hz slider/dial dragging:
     * sends at most 1 zero-allocation UDP packet every 40ms while dragging and always flushes the final value.
     */
    private fun dispatchScrubTargets(targets: List<LightDevice>, command: LightCommand) {
        val enriched = enrichWhiteBlend(command)
        scrubDispatchJob?.cancel()
        scrubDispatchJob = scope.launch {
            val elapsed = System.currentTimeMillis() - lastScrubSendMs
            if (elapsed < 40L) delay(40L - elapsed)
            lastScrubSendMs = System.currentTimeMillis()
            coroutineScope {
                targets.map { d ->
                    async {
                        if (d.protocol == ProtocolKind.WIZ_UDP) {
                            wizAdapter.sendFast(d, enriched)
                        } else {
                            tuyaAdapter.sendCommand(d, enriched)
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private suspend fun sendToAllDevices(devices: List<LightDevice>, command: LightCommand) = coroutineScope {
        val enriched = enrichWhiteBlend(command)
        devices.map { d -> async { sendToDevice(d, enriched) } }.awaitAll()
    }

    private suspend fun sendToDevice(device: LightDevice, command: LightCommand): dev.wick.app.domain.CommandResult {
        val enriched = enrichWhiteBlend(command)
        return when (device.protocol) {
            ProtocolKind.WIZ_UDP -> wizAdapter.sendCommand(device, enriched)
            ProtocolKind.BARDI_TUYA_TCP -> tuyaAdapter.sendCommand(device, enriched)
        }
    }

    /**
     * Updates StateFlow in <0.05ms on the calling thread; enqueues persistence and widget updates
     * onto the single serialized conflated worker on Dispatchers.IO.
     */
    private fun mutate(
        coalescePersistence: Boolean = false,
        block: (RoomState) -> RoomState,
    ): RoomState {
        var nextState = _state.value
        _state.update { current ->
            nextState = block(current)
            nextState
        }
        persistRequestSeq.incrementAndGet()
        if (!coalescePersistence) {
            persistImmediateRequested.set(true)
        }
        persistSignal.trySend(Unit)
        return nextState
    }

    internal suspend fun awaitPersistenceIdle(timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (persistSavedSeq.get() == persistRequestSeq.get() && !persistMutex.isLocked) {
                return
            }
            delay(2L)
        }
    }

    internal fun closeForTest() {
        scope.cancel()
        persistSignal.close()
    }

    companion object {
        private const val DEFAULT_PERSIST_COALESCE_MS = 220L
    }
}
