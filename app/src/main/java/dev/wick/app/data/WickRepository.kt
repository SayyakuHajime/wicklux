package dev.wick.app.data

import android.content.Context
import dev.wick.app.domain.CommandResult
import dev.wick.app.domain.CustomMood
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
import dev.wick.app.protocol.AndroidLanNetworkProvider
import dev.wick.app.protocol.LanNetworkProvider
import dev.wick.app.protocol.TuyaLanAdapter
import dev.wick.app.protocol.WizUdpAdapter
import dev.wick.app.scheduler.RoutineScheduler
import dev.wick.app.widget.WickWidgetRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * Single source of truth coordinating optimistic local-LAN lighting commands,
 * multi-place / multi-room / per-device scoping, RGB/dynamic modes, sleep fade timers,
 * routine alarms, and direct widget updates.
 */
class WickRepository internal constructor(
    private val appContext: Context?,
    private val store: StatePersistence,
    private val lanNetworkProvider: LanNetworkProvider,
    private val wizAdapter: LightAdapter = WizUdpAdapter(networkProvider = lanNetworkProvider),
    private val tuyaAdapter: LightAdapter = TuyaLanAdapter(networkProvider = lanNetworkProvider),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val widgetUpdater: (RoomState) -> Unit = { snapshot ->
        appContext?.let { WickWidgetRenderer.updateAllWidgets(it, snapshot) }
    },
    private val routineSyncOne: (RoutineItem, List<RoutineItem>) -> Unit = { routine, all ->
        appContext?.let { RoutineScheduler.syncOne(it, routine, allRoutinesForFingerprint = all) }
    },
    private val routineCancel: (RoutineItem, List<RoutineItem>) -> Unit = { routine, all ->
        appContext?.let { RoutineScheduler.cancel(it, routine, allRoutinesForFingerprint = all) }
    },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val widgetStragglerGraceMs: Long = WIDGET_STRAGGLER_GRACE_MS,
    private val persistCoalesceDelayMs: Long = DEFAULT_PERSIST_COALESCE_MS,
) {
    private constructor(
        appContext: Context,
        lanNetworkProvider: AndroidLanNetworkProvider,
    ) : this(
        appContext = appContext,
        store = SettingsStore(appContext),
        lanNetworkProvider = lanNetworkProvider,
        wizAdapter = WizUdpAdapter(networkProvider = lanNetworkProvider),
        tuyaAdapter = TuyaLanAdapter(networkProvider = lanNetworkProvider),
    )

    constructor(context: Context) : this(
        appContext = context.applicationContext,
        lanNetworkProvider = AndroidLanNetworkProvider(context.applicationContext),
    )
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val commandDispatcher = TargetCommandDispatcher(wizAdapter, tuyaAdapter, scope)

    private val _state = MutableStateFlow(store.load())
    val state: StateFlow<RoomState> = _state.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private var sleepTimerJob: Job? = null
    private var lastAutoSyncMs: Long = 0L
    private var lastMacRecoveryMs: Long = 0L
    private val macRecoveryMutex = Mutex()
    private val widgetCommandSeq = AtomicLong(0L)
    private val widgetNetworkLock = Any()
    private var activeWidgetNetworkJob: Job? = null
    private val moodOrphansPruned = AtomicBoolean(false)
    private val persistSignal = Channel<Unit>(Channel.CONFLATED)
    private val persistRequestSeq = AtomicLong(0L)
    private val persistSavedSeq = AtomicLong(0L)
    private val persistImmediateRequested = AtomicBoolean(false)
    private val persistNotifyWidgetsRequested = AtomicBoolean(false)
    private val persistMutex = Mutex()
    private val persistWorkerJob: Job

    init {
        pruneOrphanedMoodCoversOnce()
        // Single serialized persistence worker: never overlaps store.save() calls,
        // coalesces high-frequency scrub updates, and guarantees the final state is always saved.
        persistWorkerJob = scope.launch {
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
                    val shouldNotifyWidgets = persistNotifyWidgetsRequested.getAndSet(false)
                    val snapshot = _state.value
                    runCatching {
                        persistMutex.withLock {
                            store.save(snapshot)
                        }
                    }
                    if (shouldNotifyWidgets) {
                        runCatching {
                            widgetUpdater(snapshot)
                        }
                    }
                    persistSavedSeq.set(seqBeforeSave)
                }
            }
        }
    }

    private fun pruneOrphanedMoodCoversOnce() {
        val ctx = appContext ?: return
        if (!moodOrphansPruned.compareAndSet(false, true)) return
        scope.launch {
            val activeFiles = _state.value.customMoods
                .mapNotNull { it.coverImageFile }
                .toSet()
            MoodCoverStore.pruneOrphans(ctx, activeFiles)
        }
    }

    internal data class PreparedWidgetCommand(
        val seq: Long,
        val actionKind: String,
        val optimistic: RoomState,
    )

    internal suspend fun joinPendingWork() {
        scope.coroutineContext[Job]?.children?.toList()
            ?.filter { it !== persistWorkerJob }
            ?.forEach { it.join() }
        awaitPersistenceIdle()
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

    /**
     * Silently polls local WiZ bulbs on app open/resume over a single multiplexed socket.
     * Flushes online bulbs progressively to the UI instead of blocking behind dead bulbs or
     * MAC recovery, skips /24 sweeps on silent startup sync, and skips mutate() when nothing changed.
     */
    fun syncLiveStateFromLan(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAutoSyncMs < 4_000L) return
        lastAutoSyncMs = now

        val wizDevices = _state.value.placeDevices.filter { it.protocol == ProtocolKind.WIZ_UDP && it.ipAddress.isNotBlank() }
        if (wizDevices.isEmpty()) return

        scope.launch {
            runProgressiveLanSync(
                wizDevices = wizDevices,
                wizAdapter = wizAdapter,
                lanNetworkProvider = lanNetworkProvider,
                allowSubnetSweep = false,
                onFlushProbed = { probed, vpnOn ->
                    if (applyProbedLiveState(_state.value, probed, vpnOn) != null) {
                        mutate { current -> applyProbedLiveState(current, probed, vpnOn) ?: current }
                    }
                },
                onAllOffline = { vpnOn ->
                    _state.update { current ->
                        if (current.isOffline && current.isVpnActive == vpnOn) current
                        else current.copy(isOffline = true, isVpnActive = vpnOn)
                    }
                },
                onRecoverMissing = { missingIds, allowSweep ->
                    recoverMissingWizIpsWithPilots(
                        failedDeviceIds = missingIds,
                        force = false,
                        allowSubnetSweep = allowSweep,
                    )
                },
                onApplyRecovered = { recovered, vpnOn ->
                    val recoveredPilots = recovered.associate { it.device.id to it.pilot }
                    if (applyProbedLiveState(_state.value, recoveredPilots, vpnOn) != null) {
                        mutate { current -> applyProbedLiveState(current, recoveredPilots, vpnOn) ?: current }
                    }
                },
            )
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
            targets = next.targetDevices,
            command = LightCommand(
                power = true,
                brightness = mood.brightness,
                kelvin = if (mood.rgb == null) mood.kelvin else null,
                rgb = mood.rgb,
            ),
            scopeKey = selectionScopeKey(next),
        )
    }

    fun removeCustomMood(moodId: String) {
        val removed = _state.value.customMoods.firstOrNull { it.id == moodId }
        mutate { it.copy(customMoods = it.customMoods.filterNot { m -> m.id == moodId }) }
        removed?.coverImageFile?.let { fileName ->
            MoodCoverStore.evictFromCache(fileName)
            appContext?.let { ctx ->
                scope.launch {
                    MoodCoverStore.deleteCover(ctx, fileName)
                }
            }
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
        dispatchTargets(next.targetDevices, cmd, scopeKey = selectionScopeKey(next))
    }

    fun applyScene(scene: ScenePreset) {
        val next = mutate { it.applyScene(scene) }
        dispatchTargets(
            targets = next.targetDevices,
            command = LightCommand(
                power = true,
                brightness = scene.brightness,
                kelvin = if (scene.rgb == null) scene.kelvin else null,
                sceneId = scene.wizSceneId,
                rgb = scene.rgb,
                speed = if (scene.isDynamic) next.dynamicSpeed else null,
            ),
            scopeKey = selectionScopeKey(next),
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
            targets = next.targetDevices,
            command = LightCommand(
                power = true,
                brightness = next.displayBrightness,
                kelvin = if (next.displayRgb == null) next.displayKelvin else null,
                rgb = next.displayRgb,
            ),
            scopeKey = selectionScopeKey(next),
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
        val cmd = enrichWhiteBlend(
            LightCommand(
                power = target.isOn,
                brightness = if (target.isLight) target.brightness else null,
                kelvin = if (target.isLight && target.rgb == null) target.kelvin else null,
                rgb = if (target.isLight) target.rgb else null,
            ),
        )
        commandDispatcher.dispatch(
            scopeKey = "device:${next.activePlace.id}:$deviceId",
            targets = listOf(target),
            command = cmd,
        )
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
        dispatchTargets(targets, cmd, scopeKey = "room:${next.activePlace.id}:$roomName")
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
        dispatchTargets(targets, cmd, scopeKey = "place:${next.activePlace.id}")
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
        (tuyaAdapter as? TuyaLanAdapter)?.closeDevice(deviceId)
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
                    val merged = mergeDiscoveredDevices(
                        currentDevices = current.devices,
                        discovered = discovered,
                        activePlaceId = current.activePlace.id,
                    )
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
        val toggled = next.routines.firstOrNull { it.id == routineId } ?: return
        scope.launch {
            routineSyncOne(toggled, next.routines)
        }
    }

    fun addRoutine(item: RoutineItem) {
        val next = mutate { it.copy(routines = (it.routines + item).sortedBy { r -> r.hour * 60 + r.minute }) }
        scope.launch {
            routineSyncOne(item, next.routines)
        }
        emitBanner("Added ${item.name} at ${item.timeLabel}")
    }

    fun updateRoutine(item: RoutineItem) {
        val next = mutate { current ->
            val updated = current.routines.map { r -> if (r.id == item.id) item else r }
                .sortedBy { r -> r.hour * 60 + r.minute }
            current.copy(routines = updated)
        }
        scope.launch {
            routineSyncOne(item, next.routines)
        }
        emitBanner("Saved ${item.name} for ${item.timeLabel}")
    }

    fun removeRoutine(routineId: String) {
        val removed = _state.value.routines.firstOrNull { it.id == routineId }
        val next = mutate { it.copy(routines = it.routines.filterNot { r -> r.id == routineId }) }
        if (removed != null) {
            scope.launch {
                routineCancel(removed, next.routines)
            }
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
                targets = next.targetDevices,
                command = LightCommand(
                    power = true,
                    brightness = next.displayBrightness,
                    rgb = activeRgb,
                    whiteBlend = whiteBlendFor(next, activeRgb),
                ),
                scopeKey = selectionScopeKey(next),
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
        val prevLinkState = current.widgetLinkState
        val optimisticLinkState = if (prevLinkState != WidgetLinkState.SYNCED) {
            WidgetLinkState.SENDING
        } else {
            WidgetLinkState.SYNCED
        }
        val optimistic = mutate(notifyWidgets = false) {
            it.applySceneToRoom(preset, targetRoom).copy(widgetLinkState = optimisticLinkState)
        }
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
        val nextLinkState = if (anyDelivered) WidgetLinkState.SYNCED else prevLinkState
        val finalState = mutate(notifyWidgets = false) { s ->
            s.copy(
                widgetLinkState = nextLinkState,
                lastSyncedLabel = if (anyDelivered) "LAN (${results.first { it.delivered }.latencyMs} ms)" else s.lastSyncedLabel,
            )
        }
        if (nextLinkState != optimisticLinkState) {
            widgetUpdater(finalState)
        }
        return finalState
    }

    fun retryConnection() {
        _state.update { it.copy(widgetLinkState = WidgetLinkState.SENDING) }
        scope.launch {
            val vpnOn = lanNetworkProvider.isVpnActive()
            val wizDevices = _state.value.placeDevices.filter {
                it.protocol == ProtocolKind.WIZ_UDP && it.ipAddress.isNotBlank()
            }
            val concreteWiz = wizAdapter as? WizUdpAdapter
            val probed = if (concreteWiz != null) {
                concreteWiz.queryStates(wizDevices).toMutableMap()
            } else {
                coroutineScope {
                    wizDevices.map { d -> async { d.id to wizAdapter.queryState(d) } }.awaitAll().toMap().toMutableMap()
                }
            }
            val missingIds = probed.filterValues { it == null }.keys
            if (missingIds.isNotEmpty() && wizDevices.any { it.id in missingIds && it.macAddress.isNotBlank() }) {
                val recovered = recoverMissingWizIpsWithPilots(
                    failedDeviceIds = missingIds,
                    force = true,
                    allowSubnetSweep = true,
                )
                for (item in recovered) {
                    probed[item.device.id] = item.pilot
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
     * Pure in-memory (<0.05ms) optimistic state update for widget/Quick-Tile taps so callers
     * (like WickQuickTileService.onClick) can flip UI on Main Thread immediately before IO dispatch.
     */
    internal fun beginWidgetCommand(actionKind: String, payload: String?): PreparedWidgetCommand {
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
        return PreparedWidgetCommand(seq = seq, actionKind = actionKind, optimistic = optimistic)
    }

    /**
     * Executes a direct widget action with zero-wait UDP dispatch:
     * 1. Computes optimistic state in memory (<0.1ms) without triggering redundant mutate() widget rebuilds.
     * 2. Blasts the LAN UDP packet ONLY to scoped `targetDevices` AND updates the widget concurrently.
     * 3. Offloads dead-bulb DHCP recovery off the `goAsync()` hot path whenever online bulbs already delivered.
     * 4. Skips the second AppWidgetManager redraw completely on the happy path.
     */
    suspend fun executeWidgetCommand(actionKind: String, payload: String?): RoomState =
        finishWidgetCommand(beginWidgetCommand(actionKind, payload))

    internal suspend fun finishWidgetCommand(prepared: PreparedWidgetCommand): RoomState {
        val seq = prepared.seq
        val actionKind = prepared.actionKind
        val optimistic = prepared.optimistic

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
        // Dispatch ONLY to scoped targetDevices (matching optimistic state mutation)
        val targets = optimistic.targetDevices

        var recoveredAnyIp = false
        val results = try {
            coroutineScope {
                val firstDelivered = CompletableDeferred<CommandResult>()
                val allDone = CompletableDeferred<List<CommandResult>>()
                val deliveredResults = Collections.synchronizedList(mutableListOf<CommandResult>())

                // Launch LAN dispatch with rapid-tap cancellation so superseded taps cancel sockets
                // immediately while slow/dead stragglers don't hold goAsync() past straggler grace.
                val dispatchJob = synchronized(widgetNetworkLock) {
                    activeWidgetNetworkJob?.cancel()
                    scope.launch(start = CoroutineStart.LAZY) {
                        var allRes: List<CommandResult>? = null
                        try {
                            allRes = coroutineScope {
                                targets.map { device ->
                                    async {
                                        val r = sendToDevice(device, cmd)
                                        if (r.delivered) {
                                            deliveredResults.add(r)
                                            firstDelivered.complete(r)
                                        }
                                        r
                                    }
                                }.awaitAll()
                            }
                            allDone.complete(allRes)
                        } finally {
                            if (!allDone.isCompleted) {
                                allDone.complete(synchronized(deliveredResults) { deliveredResults.toList() })
                            }
                        }
                        val completedRes = allRes ?: return@launch

                        // Async recovery off goAsync() when at least one online bulb already delivered
                        val failedWizIds = findRecoverableWizIds(completedRes, targets)
                        if (failedWizIds.isNotEmpty() &&
                            seq == widgetCommandSeq.get() &&
                            completedRes.any { it.delivered } &&
                            actionKind != "retry"
                        ) {
                            val recovered = recoverMissingWizIps(failedWizIds, force = false)
                            if (recovered.isNotEmpty() && seq == widgetCommandSeq.get()) {
                                sendToAllDevices(recovered, cmd)
                            }
                        }
                    }.also { job ->
                        activeWidgetNetworkJob = job
                        job.invokeOnCompletion {
                            if (!allDone.isCompleted) {
                                allDone.complete(synchronized(deliveredResults) { deliveredResults.toList() })
                            }
                            synchronized(widgetNetworkLock) {
                                if (activeWidgetNetworkJob === job) {
                                    activeWidgetNetworkJob = null
                                }
                            }
                        }
                        job.start()
                    }
                }

                // Priority 1: Await LAN response (bounded straggler grace once any online bulb delivers)
                val networkDeferred = async {
                    try {
                        if (targets.isEmpty()) {
                            emptyList()
                        } else if (actionKind == "retry" || targets.size == 1) {
                            var res = allDone.await()
                            val failedWizIds = extractFailedWizIds(res, targets)
                            if (failedWizIds.isNotEmpty() && seq == widgetCommandSeq.get()) {
                                val anyDeliveredInitial = res.any { it.delivered }
                                if (!anyDeliveredInitial || actionKind == "retry") {
                                    val recovered = recoverMissingWizIps(failedWizIds, force = (actionKind == "retry"))
                                    if (recovered.isNotEmpty()) {
                                        recoveredAnyIp = true
                                        val retryResults = sendToAllDevices(recovered, cmd)
                                        val retryMap = retryResults.associateBy { it.deviceId }
                                        res = res.map { retryMap[it.deviceId] ?: it }
                                    }
                                }
                            }
                            res
                        } else {
                            val completedAll = select<Boolean> {
                                allDone.onAwait { true }
                                firstDelivered.onAwait { false }
                            }
                            if (completedAll) {
                                var res = allDone.await()
                                val failedWizIds = extractFailedWizIds(res, targets)
                                if (failedWizIds.isNotEmpty() && seq == widgetCommandSeq.get() && res.none { it.delivered }) {
                                    val recovered = recoverMissingWizIps(failedWizIds, force = false)
                                    if (recovered.isNotEmpty()) {
                                        recoveredAnyIp = true
                                        val retryResults = sendToAllDevices(recovered, cmd)
                                        val retryMap = retryResults.associateBy { it.deviceId }
                                        res = res.map { retryMap[it.deviceId] ?: it }
                                    }
                                }
                                res
                            } else {
                                val maybeAll = withTimeoutOrNull(widgetStragglerGraceMs) { allDone.await() }
                                maybeAll ?: synchronized(deliveredResults) { deliveredResults.toList() }
                            }
                        }
                    } catch (ce: CancellationException) {
                        // Propagate caller timeout/cancellation to abort active sockets cleanly
                        dispatchJob.cancel(ce)
                        throw ce
                    }
                }

                // Priority 2: Update widget visually + persist latest state in parallel
                launch {
                    val snapshot = _state.value
                    widgetUpdater(snapshot)
                    persistMutex.withLock {
                        store.save(snapshot)
                    }
                }

                networkDeferred.await()
            }
        } catch (ce: CancellationException) {
            coroutineContext.ensureActive()
            return _state.value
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

    private fun extractFailedWizIds(
        results: List<CommandResult>,
        targets: List<LightDevice>,
    ): Set<String> = findRecoverableWizIds(results, targets)

    private fun selectionScopeKey(state: RoomState): String = when {
        state.selectedDeviceId != null -> "device:${state.activePlace.id}:${state.selectedDeviceId}"
        state.selectedRoom != null -> "room:${state.activePlace.id}:${state.selectedRoom}"
        else -> "place:${state.activePlace.id}"
    }

    private fun dispatchTargets(
        targets: List<LightDevice>,
        command: LightCommand,
        scopeKey: String = selectionScopeKey(_state.value),
    ) {
        val enrichedCmd = enrichWhiteBlend(command)
        commandDispatcher.dispatch(scopeKey = scopeKey, targets = targets, command = enrichedCmd) { initialResults ->
            var results = initialResults
            val failedWizIds = findRecoverableWizIds(results, targets)
            if (failedWizIds.isNotEmpty()) {
                coroutineContext.ensureActive()
                val recovered = recoverMissingWizIps(failedWizIds)
                if (recovered.isNotEmpty()) {
                    coroutineContext.ensureActive()
                    val retryResults = sendToAllDevices(recovered, enrichedCmd)
                    val retryMap = retryResults.associateBy { it.deviceId }
                    results = results.map { retryMap[it.deviceId] ?: it }
                }
            }
            coroutineContext.ensureActive()
            val anyConfigured = targets.any {
                (it.protocol == ProtocolKind.WIZ_UDP && it.ipAddress.isNotBlank()) ||
                    it.tuyaLocalKey.isNotBlank()
            }
            if (anyConfigured) {
                val anyDelivered = results.any { it.delivered }
                val vpnOn = lanNetworkProvider.isVpnActive()
                val nextLinkState = if (anyDelivered) WidgetLinkState.SYNCED else WidgetLinkState.OFFLINE
                val nextOffline = !anyDelivered
                var linkChanged = false
                var latest = _state.value
                _state.update { current ->
                    linkChanged = current.widgetLinkState != nextLinkState || current.isOffline != nextOffline
                    latest = current.copy(
                        isOffline = nextOffline,
                        isVpnActive = vpnOn,
                        widgetLinkState = nextLinkState,
                    )
                    latest
                }
                if (linkChanged) {
                    widgetUpdater(latest)
                }
            }

        }
    }

    /**
     * Automatic DHCP IP recovery: when saved WiZ bulbs stop responding on their old IP,
     * runs a targeted, rate-limited LAN discovery (without Pass 3 metadata RPCs) and matches
     * them by MAC address to heal their IP silently. Skips mutate() when nothing recovers.
     */
    private suspend fun recoverMissingWizIps(
        failedDeviceIds: Set<String>,
        force: Boolean = false,
        allowSubnetSweep: Boolean = true,
    ): List<LightDevice> = recoverMissingWizIpsWithPilots(
        failedDeviceIds = failedDeviceIds,
        force = force,
        allowSubnetSweep = allowSubnetSweep,
    ).map { it.device }

    private suspend fun recoverMissingWizIpsWithPilots(
        failedDeviceIds: Set<String>,
        force: Boolean = false,
        allowSubnetSweep: Boolean = true,
    ): List<RecoveredWiz> = macRecoveryMutex.withLock {
        val now = clockMs()
        if (!force && now - lastMacRecoveryMs < 15_000L) return@withLock emptyList()

        val targetMacs = _state.value.devices
            .asSequence()
            .filter { it.id in failedDeviceIds && it.macAddress.isNotBlank() }
            .map { it.macAddress.lowercase() }
            .toSet()
        if (targetMacs.isEmpty()) return@withLock emptyList()

        lastMacRecoveryMs = now
        val concreteWiz = wizAdapter as? WizUdpAdapter
        val discovered = if (concreteWiz != null) {
            concreteWiz.discoverWithPilots(
                timeoutMs = 900,
                targetMacs = targetMacs,
                enrichMetadata = false,
                allowSubnetSweep = allowSubnetSweep,
            )
        } else {
            wizAdapter.discover(timeoutMs = 900).map { d ->
                WizUdpAdapter.DiscoveredWiz(
                    device = d,
                    pilot = LightCommand(
                        power = d.isOn,
                        brightness = d.brightness,
                        kelvin = d.kelvin,
                        rgb = d.rgb,
                        rssiDbm = d.rssiDbm,
                    ),
                )
            }
        }
        if (discovered.isEmpty()) return@withLock emptyList()
        val byMac = discovered
            .filter { it.device.macAddress.isNotBlank() }
            .associateBy { it.device.macAddress.lowercase() }
        if (byMac.isEmpty()) return@withLock emptyList()

        val (previewState, previewRecovered) = applyRecoveredWizDevices(
            current = _state.value,
            failedDeviceIds = failedDeviceIds,
            discoveredByMac = byMac,
        )
        if (previewRecovered.isEmpty()) return@withLock emptyList()
        if (previewState == null) return@withLock previewRecovered

        var recovered: List<RecoveredWiz> = emptyList()
        mutate { current ->
            val (nextState, rec) = applyRecoveredWizDevices(
                current = current,
                failedDeviceIds = failedDeviceIds,
                discoveredByMac = byMac,
            )
            recovered = rec
            nextState ?: current
        }
        recovered
    }

    /**
     * Conflated, fast-path dispatcher for 60-120Hz slider/dial dragging:
     * sends WiZ targets via a single batched UDP pass and conflates Tuya targets per device.
     */
    private fun dispatchScrubTargets(targets: List<LightDevice>, command: LightCommand) {
        val enriched = enrichWhiteBlend(command)
        commandDispatcher.dispatchScrub(targets, enriched)
    }

    private suspend fun sendToAllDevices(devices: List<LightDevice>, command: LightCommand) =
        commandDispatcher.sendToAllDevices(devices, enrichWhiteBlend(command))

    private suspend fun sendToDevice(device: LightDevice, command: LightCommand): CommandResult =
        commandDispatcher.sendToDevice(device, enrichWhiteBlend(command))

    /**
     * Updates StateFlow in <0.05ms on the calling thread; enqueues persistence and widget updates
     * onto the single serialized conflated worker on Dispatchers.IO.
     * Skips persistence and widget IPC completely when the block produces no state change.
     */
    private fun mutate(
        coalescePersistence: Boolean = false,
        notifyWidgets: Boolean = true,
        block: (RoomState) -> RoomState,
    ): RoomState {
        var nextState = _state.value
        var changed = false
        _state.update { current ->
            val computed = block(current)
            changed = computed != current
            nextState = computed
            computed
        }
        if (!changed) return nextState
        persistRequestSeq.incrementAndGet()
        if (notifyWidgets) {
            persistNotifyWidgetsRequested.set(true)
        }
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
        private const val WIDGET_STRAGGLER_GRACE_MS = 120L
        private const val DEFAULT_PERSIST_COALESCE_MS = 220L

        internal data class RecoveredWiz(
            val device: LightDevice,
            val pilot: LightCommand,
        )

        /**
         * O(N) HashMap-indexed device merge for `scanNearbyLights()`, matching by MAC first
         * and then by `(activePlaceId, ipAddress)`.
         */
        internal fun mergeDiscoveredDevices(
            currentDevices: List<LightDevice>,
            discovered: List<LightDevice>,
            activePlaceId: String,
        ): List<LightDevice> {
            val merged = ArrayList<LightDevice>(currentDevices.size + discovered.size)
            val indexByMac = HashMap<String, Int>(currentDevices.size * 2)
            val indexByPlaceIp = HashMap<String, Int>(currentDevices.size * 2)

            for (d in currentDevices) {
                if (RoomState.isLegacyPlaceholder(d)) continue
                val idx = merged.size
                merged.add(d)
                if (d.macAddress.isNotBlank()) {
                    indexByMac.putIfAbsent(d.macAddress.lowercase(), idx)
                }
                if (d.placeId == activePlaceId && d.ipAddress.isNotBlank()) {
                    indexByPlaceIp.putIfAbsent(d.ipAddress, idx)
                }
            }

            for (rawFound in discovered) {
                val found = rawFound.copy(placeId = activePlaceId)
                val normMac = found.macAddress.lowercase()
                val existingIdx = (if (normMac.isNotBlank()) indexByMac[normMac] else null)
                    ?: if (found.ipAddress.isNotBlank()) indexByPlaceIp[found.ipAddress] else null

                if (existingIdx != null) {
                    val existing = merged[existingIdx]
                    val updated = existing.copy(
                        ipAddress = found.ipAddress,
                        macAddress = found.macAddress.ifBlank { existing.macAddress },
                        capability = if (found.capabilityDetected) found.capability else existing.capability,
                        minKelvin = if (found.kelvinRangeDetected) found.minKelvin else existing.minKelvin,
                        maxKelvin = if (found.kelvinRangeDetected) found.maxKelvin else existing.maxKelvin,
                        firmwareVersion = found.firmwareVersion.ifBlank { existing.firmwareVersion },
                        rssiDbm = found.rssiDbm ?: existing.rssiDbm,
                        isReachable = true,
                    )
                    merged[existingIdx] = updated
                    if (existing.placeId == activePlaceId && existing.ipAddress != updated.ipAddress) {
                        if (indexByPlaceIp[existing.ipAddress] == existingIdx) {
                            indexByPlaceIp.remove(existing.ipAddress)
                        }
                    }
                    if (updated.macAddress.isNotBlank()) {
                        indexByMac[updated.macAddress.lowercase()] = existingIdx
                    }
                    if (updated.placeId == activePlaceId && updated.ipAddress.isNotBlank()) {
                        indexByPlaceIp[updated.ipAddress] = existingIdx
                    }
                } else {
                    val newIdx = merged.size
                    merged.add(found)
                    if (normMac.isNotBlank()) {
                        indexByMac.putIfAbsent(normMac, newIdx)
                    }
                    if (found.ipAddress.isNotBlank()) {
                        indexByPlaceIp.putIfAbsent(found.ipAddress, newIdx)
                    }
                }
            }
            return merged
        }

        /**
         * O(N) HashSet lookup for failed WiZ device IDs eligible for MAC DHCP recovery.
         */
        internal fun findRecoverableWizIds(
            results: List<CommandResult>,
            targets: List<LightDevice>,
        ): Set<String> {
            val recoverableWizIds = HashSet<String>(targets.size * 2)
            for (target in targets) {
                if (target.protocol == ProtocolKind.WIZ_UDP && target.macAddress.isNotBlank()) {
                    recoverableWizIds.add(target.id)
                }
            }
            if (recoverableWizIds.isEmpty()) return emptySet()
            val failed = HashSet<String>()
            for (result in results) {
                if (!result.delivered && result.deviceId in recoverableWizIds) {
                    failed.add(result.deviceId)
                }
            }
            return failed
        }

        /**
         * Applies live probed WiZ pilot states onto [current], returning null if zero meaningful
         * fields (power/brightness/kelvin/rgb/reachability/offline/vpn/link state) changed.
         */
        internal fun applyProbedLiveState(
            current: RoomState,
            probed: Map<String, LightCommand>,
            vpnOn: Boolean,
        ): RoomState? {
            if (probed.isEmpty()) return null
            var devicesMeaningfullyChanged = false
            var firstLive: LightDevice? = null
            var anyOnInActivePlace = false
            val activePlaceId = current.activePlace.id

            val updatedDevices = current.devices.map { d ->
                val p = probed[d.id]
                val next = if (p != null) {
                    val updated = d.copy(
                        isOn = p.power,
                        brightness = p.brightness ?: d.brightness,
                        kelvin = p.kelvin ?: d.kelvin,
                        rgb = p.rgb,
                        isReachable = true,
                        rssiDbm = p.rssiDbm ?: d.rssiDbm,
                    )
                    if (updated.isOn != d.isOn ||
                        updated.brightness != d.brightness ||
                        updated.kelvin != d.kelvin ||
                        updated.rgb != d.rgb ||
                        updated.isReachable != d.isReachable
                    ) {
                        devicesMeaningfullyChanged = true
                    }
                    if (firstLive == null) firstLive = updated
                    updated
                } else {
                    d
                }
                if (next.placeId == activePlaceId && next.isOn) {
                    anyOnInActivePlace = true
                }
                next
            }

            if (firstLive == null) return null

            val nextBrightness = firstLive!!.brightness
            val nextKelvin = firstLive!!.kelvin
            val nextActiveRgb = firstLive!!.rgb ?: current.activeRgb

            val stateChanged = devicesMeaningfullyChanged ||
                anyOnInActivePlace != current.power ||
                nextBrightness != current.brightness ||
                nextKelvin != current.kelvin ||
                nextActiveRgb != current.activeRgb ||
                current.isOffline ||
                current.isVpnActive != vpnOn ||
                current.widgetLinkState != WidgetLinkState.SYNCED

            if (!stateChanged) return null

            return current.copy(
                devices = updatedDevices,
                power = anyOnInActivePlace,
                brightness = nextBrightness,
                kelvin = nextKelvin,
                activeRgb = nextActiveRgb,
                isOffline = false,
                isVpnActive = vpnOn,
                widgetLinkState = WidgetLinkState.SYNCED,
                lastSyncedLabel = "Just now",
            )
        }

        /**
         * Heals MAC-matched WiZ devices directly from discovery results (preserving live pilot
         * fields without needing a follow-up queryState RPC). Returns `(null, emptyList())` when
         * nothing matched so callers skip mutate() completely.
         */
        internal fun applyRecoveredWizDevices(
            current: RoomState,
            failedDeviceIds: Set<String>,
            discoveredByMac: Map<String, WizUdpAdapter.DiscoveredWiz>,
        ): Pair<RoomState?, List<RecoveredWiz>> {
            val recovered = mutableListOf<RecoveredWiz>()
            var anyStateChanged = false

            val updatedDevices = current.devices.map { existing ->
                val match = if (existing.id in failedDeviceIds && existing.macAddress.isNotBlank()) {
                    discoveredByMac[existing.macAddress.lowercase()]
                } else {
                    null
                }
                if (match != null) {
                    val mDev = match.device
                    val pilot = match.pilot
                    val healed = existing.copy(
                        ipAddress = mDev.ipAddress,
                        isOn = pilot.power,
                        brightness = pilot.brightness ?: existing.brightness,
                        kelvin = pilot.kelvin ?: existing.kelvin,
                        rgb = pilot.rgb,
                        capability = if (mDev.capabilityDetected) mDev.capability else existing.capability,
                        minKelvin = if (mDev.kelvinRangeDetected) mDev.minKelvin else existing.minKelvin,
                        maxKelvin = if (mDev.kelvinRangeDetected) mDev.maxKelvin else existing.maxKelvin,
                        firmwareVersion = mDev.firmwareVersion.ifBlank { existing.firmwareVersion },
                        rssiDbm = pilot.rssiDbm ?: existing.rssiDbm,
                        isReachable = true,
                    )
                    recovered.add(RecoveredWiz(device = healed, pilot = pilot))
                    if (healed.ipAddress != existing.ipAddress ||
                        healed.isOn != existing.isOn ||
                        healed.brightness != existing.brightness ||
                        healed.kelvin != existing.kelvin ||
                        healed.rgb != existing.rgb ||
                        healed.isReachable != existing.isReachable ||
                        healed.capability != existing.capability ||
                        healed.minKelvin != existing.minKelvin ||
                        healed.maxKelvin != existing.maxKelvin ||
                        healed.firmwareVersion != existing.firmwareVersion
                    ) {
                        anyStateChanged = true
                    }
                    healed
                } else {
                    existing
                }
            }

            if (recovered.isEmpty()) return null to emptyList()
            val nextState = if (anyStateChanged || current.isOffline) {
                current.copy(devices = updatedDevices, isOffline = false)
            } else {
                null
            }
            return nextState to recovered
        }

        /**
         * Progressive, non-blocking LAN sync coordinator used by [syncLiveStateFromLan].
         * Streams live replies to UI after a short coalescing window while any unreachable bulb
         * finishes timing out, reports all-offline immediately after the single-socket probe window,
         * and runs MAC recovery decoupled without blocking the first fresh UI update.
         */
        internal suspend fun runProgressiveLanSync(
            wizDevices: List<LightDevice>,
            wizAdapter: LightAdapter,
            lanNetworkProvider: LanNetworkProvider,
            probeTimeoutMs: Int = 380,
            progressiveFlushDelayMs: Long = 15L,
            allowSubnetSweep: Boolean = false,
            onFlushProbed: (probed: Map<String, LightCommand>, vpnOn: Boolean) -> Unit,
            onAllOffline: (vpnOn: Boolean) -> Unit,
            onRecoverMissing: suspend (failedDeviceIds: Set<String>, allowSubnetSweep: Boolean) -> List<RecoveredWiz>,
            onApplyRecovered: (recovered: List<RecoveredWiz>, vpnOn: Boolean) -> Unit,
        ) = coroutineScope {
            val vpnOn = lanNetworkProvider.isVpnActive()
            val probedMap = ConcurrentHashMap<String, LightCommand>()
            val hasUnflushed = AtomicBoolean(false)
            val flushLock = Mutex()
            var pendingFlushJob: Job? = null

            suspend fun flushIfNeeded() {
                flushLock.withLock {
                    if (!hasUnflushed.getAndSet(false)) return
                    val snapshot = HashMap(probedMap)
                    if (snapshot.isNotEmpty()) {
                        onFlushProbed(snapshot, vpnOn)
                    }
                }
            }

            val concreteWiz = wizAdapter as? WizUdpAdapter
            val rawResults = if (concreteWiz != null) {
                concreteWiz.queryStates(
                    devices = wizDevices,
                    timeoutMs = probeTimeoutMs,
                    onReply = { deviceId, state ->
                        probedMap[deviceId] = state
                        hasUnflushed.set(true)
                        if (pendingFlushJob?.isActive != true) {
                            pendingFlushJob = launch {
                                delay(progressiveFlushDelayMs)
                                flushIfNeeded()
                            }
                        }
                    },
                )
            } else {
                coroutineScope {
                    wizDevices.map { d ->
                        async {
                            val st = wizAdapter.queryState(d)
                            if (st != null) {
                                probedMap[d.id] = st
                                hasUnflushed.set(true)
                                if (pendingFlushJob?.isActive != true) {
                                    pendingFlushJob = launch {
                                        delay(progressiveFlushDelayMs)
                                        flushIfNeeded()
                                    }
                                }
                            }
                            d.id to st
                        }
                    }.awaitAll().toMap()
                }
            }
            pendingFlushJob?.cancel()
            for ((id, state) in rawResults) {
                if (state != null && probedMap.putIfAbsent(id, state) == null) {
                    hasUnflushed.set(true)
                }
            }

            if (probedMap.isEmpty()) {
                onAllOffline(vpnOn)
            } else {
                flushIfNeeded()
            }

            val missingIds = rawResults.filterValues { it == null }.keys
            if (missingIds.isNotEmpty() && wizDevices.any { it.id in missingIds && it.macAddress.isNotBlank() }) {
                val recovered = onRecoverMissing(missingIds, allowSubnetSweep)
                if (recovered.isNotEmpty()) {
                    onApplyRecovered(recovered, vpnOn)
                }
            }
        }
    }
}

/**
 * Coordinates generation-cancelled command dispatch and batched/conflated scrub dispatch
 * across WiZ UDP and Tuya TCP adapters.
 */
internal class TargetCommandDispatcher(
    private val wizAdapter: LightAdapter,
    private val tuyaAdapter: LightAdapter,
    private val scope: CoroutineScope,
) {
    private val dispatchJobsLock = Any()
    private val activeDispatchJobs = HashMap<String, Job>()

    private val scrubLock = Any()
    private var scrubDispatchJob: Job? = null
    @Volatile
    private var lastScrubSendMs: Long = 0L

    /**
     * Dispatches a command to [targets] under [scopeKey], immediately cancelling any superseded
     * in-flight dispatch for the same scope (or narrower child scopes when a place-wide command fires).
     */
    fun dispatch(
        scopeKey: String,
        targets: List<LightDevice>,
        command: LightCommand,
        onCompleted: suspend (List<CommandResult>) -> Unit = {},
    ): Job {
        val newJob = synchronized(dispatchJobsLock) {
            activeDispatchJobs.remove(scopeKey)?.cancel()
            if (scopeKey.startsWith("place:")) {
                val placeId = scopeKey.removePrefix("place:")
                val roomPrefix = "room:$placeId:"
                val devicePrefix = "device:$placeId:"
                val toCancel = activeDispatchJobs.keys.filter {
                    it.startsWith(roomPrefix) || it.startsWith(devicePrefix)
                }
                for (key in toCancel) {
                    activeDispatchJobs.remove(key)?.cancel()
                }
            }
            scope.launch(start = CoroutineStart.LAZY) {
                val results = sendToAllDevices(targets, command)
                coroutineContext.ensureActive()
                onCompleted(results)
            }.also { job ->
                activeDispatchJobs[scopeKey] = job
            }
        }
        newJob.invokeOnCompletion {
            synchronized(dispatchJobsLock) {
                if (activeDispatchJobs[scopeKey] === newJob) {
                    activeDispatchJobs.remove(scopeKey)
                }
            }
        }
        newJob.start()
        return newJob
    }

    /**
     * Conflated 40ms-throttled scrub dispatcher:
     * - WiZ targets go through a single batched UDP send (1 JSON encode, 1 lock acquisition, 0 async fan-out).
     * - Tuya targets go through per-device conflated latest-command slots on a bounded worker pool.
     */
    fun dispatchScrub(targets: List<LightDevice>, command: LightCommand): Job {
        val job = synchronized(scrubLock) {
            scrubDispatchJob?.cancel()
            scope.launch(start = CoroutineStart.LAZY) {
                val elapsed = System.currentTimeMillis() - lastScrubSendMs
                if (elapsed < SCRUB_INTERVAL_MS) {
                    delay(SCRUB_INTERVAL_MS - elapsed)
                }
                coroutineContext.ensureActive()
                lastScrubSendMs = System.currentTimeMillis()

                var wizTargets: ArrayList<LightDevice>? = null
                var tuyaTargets: ArrayList<LightDevice>? = null
                for (i in targets.indices) {
                    val d = targets[i]
                    if (d.protocol == ProtocolKind.WIZ_UDP) {
                        val list = wizTargets ?: ArrayList<LightDevice>().also { wizTargets = it }
                        list.add(d)
                    } else {
                        val list = tuyaTargets ?: ArrayList<LightDevice>().also { tuyaTargets = it }
                        list.add(d)
                    }
                }
                wizTargets?.let { list ->
                    val fastWiz = wizAdapter as? WizUdpAdapter
                    if (fastWiz != null) {
                        fastWiz.sendFastBatch(list, command)
                    } else {
                        coroutineScope { list.map { d -> async { wizAdapter.sendCommand(d, command) } }.awaitAll() }
                    }
                }
                tuyaTargets?.let { list ->
                    val pooledTuya = tuyaAdapter as? TuyaLanAdapter
                    if (pooledTuya != null) {
                        pooledTuya.sendScrubBatch(list, command)
                    } else {
                        coroutineScope { list.map { d -> async { tuyaAdapter.sendCommand(d, command) } }.awaitAll() }
                    }
                }
            }.also { launched ->
                scrubDispatchJob = launched
            }
        }
        job.start()
        return job
    }

    suspend fun sendToAllDevices(devices: List<LightDevice>, command: LightCommand): List<CommandResult> =
        coroutineScope {
            devices.map { d -> async { sendToDevice(d, command) } }.awaitAll()
        }

    suspend fun sendToDevice(device: LightDevice, command: LightCommand): CommandResult =
        when (device.protocol) {
            ProtocolKind.WIZ_UDP -> wizAdapter.sendCommand(device, command)
            ProtocolKind.BARDI_TUYA_TCP -> tuyaAdapter.sendCommand(device, command)
        }

    fun cancelAll() {
        synchronized(dispatchJobsLock) {
            activeDispatchJobs.values.forEach { it.cancel() }
            activeDispatchJobs.clear()
        }
        synchronized(scrubLock) {
            scrubDispatchJob?.cancel()
            scrubDispatchJob = null
        }
    }

    companion object {
        private const val SCRUB_INTERVAL_MS = 40L
    }
}
