package dev.wick.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import dev.wick.app.MainActivity
import dev.wick.app.R
import dev.wick.app.domain.LightDevice
import dev.wick.app.domain.PlaceItem
import dev.wick.app.domain.RoomState
import dev.wick.app.domain.SkyTheme
import dev.wick.app.domain.WidgetLinkState
import dev.wick.app.domain.WidgetPlan
import dev.wick.app.domain.WidgetShortcut
import dev.wick.app.domain.WidgetSize
import java.util.concurrent.ConcurrentHashMap

internal interface WidgetManagerAdapter {
    fun getAppWidgetIds(providerClass: Class<*>): IntArray
    fun getAppWidgetOptions(appWidgetId: Int): Bundle?
    fun updateAppWidget(appWidgetId: Int, views: RemoteViews)
}

internal interface WidgetPresenceStore {
    fun loadActiveFamilyMask(): Int
    fun saveActiveFamilyMask(mask: Int)
}

/**
 * Direct AppWidgetManager RemoteViews renderer supporting ANY resized widget dimension (2x1 through 5x4+).
 *
 * Optimizations:
 * - Deduplicates redraws via `WidgetRenderSignature` (skips non-widget mutations with 0 IPCs).
 * - Tracks per-family active widget presence so 0-widget installs execute 0 `getAppWidgetIds` IPCs.
 * - Precomputes a single O(D) `WidgetSnapshot` once per update batch (instead of O(W x 9 x D) + O(W x R x D)).
 * - Uses pre-parsed `const val` ARGB colors and static `PhotoSlot` tables (0 `Color.parseColor` calls).
 */
object WickWidgetRenderer {

    private const val PREFS_NAME = "wick_widget_presence_v1"
    private const val KEY_ACTIVE_FAMILY_MASK = "active_family_mask"
    internal const val MASK_UNPROBED = -1

    // Pre-parsed ARGB color constants (zero runtime Color.parseColor string parsing / allocations)
    private const val COLOR_ROOM_ON_LIGHT = 0xFF0F172A.toInt()
    private const val COLOR_ROOM_ON_DARK = 0xFFF4F7FC.toInt()
    private const val COLOR_MUTED_LIGHT = 0xFF64748B.toInt()
    private const val COLOR_MUTED_DARK = 0xFF94A3B8.toInt()
    private const val COLOR_POWER_ICON_ON = 0xFF0B0E17.toInt()
    private const val COLOR_ICON_OFF_LIGHT = 0xFF334155.toInt()
    private const val COLOR_ICON_OFF_DARK = 0xFFCBD5E1.toInt()
    private const val COLOR_WHITE = 0xFFFFFFFF.toInt()
    private const val COLOR_SUBTITLE_ACTIVE = 0xFFFDE68A.toInt()
    private const val COLOR_SUBTITLE_IDLE = 0xFFC4D0E2.toInt()
    private const val COLOR_AMBIENT_CANDLE = 0xFFFB923C.toInt()
    private const val COLOR_AMBIENT_WARM = 0xFFFBBF24.toInt()
    private const val COLOR_AMBIENT_NEUTRAL = 0xFFFDE68A.toInt()
    private const val COLOR_AMBIENT_COOL = 0xFF60A5FA.toInt()

    enum class ResponsiveBucket(val actionCount: Int) {
        MINI_2X1(1),          // Power only (1x1, 2x1)
        STRIP_4X1(3),         // Power + circular -/+ (3x1, 4x1, 5x1)
        COMPACT_2X2(5),       // Power + 2 photo cards + compact -/+ (2x2)
        COMMAND_4X2(6),       // Power + header -/+ + 3 square photo cards (shallow 4x2)
        COMMAND_4X2_TALL(7),  // Power + header -/+ + 4 photo cards 2x2 (One UI 4x2 / 3x2)
        TALL_2X3(7),          // Power + 4 photo cards 2x2 + compact -/+ (2x3, 2x4)
        DECK_4X3(9),          // Power + header -/+ + 6 photo cards 2x3 (One UI 4x3)
        DECK_4X4(11),         // Power + header -/+ + 8 photo cards 2x4 (4x4, 5x4+)
    }

    internal data class WidgetRenderSignature(
        val skyTheme: SkyTheme,
        val displayPower: Boolean,
        val displayBrightness: Int,
        val displayKelvin: Int,
        val displayRgb: Triple<Int, Int, Int>?,
        val widgetLinkState: WidgetLinkState,
        val roomName: String,
        val activeSceneId: String?,
        val widgetPlan: WidgetPlan,
        val activePlaceId: String,
        val isOffline: Boolean,
    )

    internal data class WidgetSnapshot(
        val signature: WidgetRenderSignature,
        val isLight: Boolean,
        val displayPower: Boolean,
        val displayBrightness: Int,
        val displayKelvin: Int,
        val displayRgb: Triple<Int, Int, Int>?,
        val widgetLinkState: WidgetLinkState,
        val roomName: String,
        val activeSceneId: String?,
        val curatedScenes: List<WidgetShortcut>,
    ) {
        companion object {
            /**
             * Single-pass O(D) projection of all widget-visible fields with zero intermediate
             * `placeDevices`, `roomSummaries`, or `scopedRoomDevices` list allocations.
             */
            fun from(state: RoomState): WidgetSnapshot {
                val activePlaceId = state.places.firstOrNull { it.id == state.activePlaceId }?.id
                    ?: state.places.firstOrNull()?.id
                    ?: PlaceItem.DEFAULT_ID

                val selectedRoom = state.selectedRoom
                val selectedDeviceId = state.selectedDeviceId

                var firstPlaceRoom: String? = null
                var hasScopedRoomDevice = false
                var anyScopedRoomOn = false
                var firstScopedRoomDevice: LightDevice? = null
                var firstOnScopedRoomDevice: LightDevice? = null
                var scopedDevice: LightDevice? = null

                val devices = state.devices
                for (i in devices.indices) {
                    val d = devices[i]
                    if (d.placeId != activePlaceId) continue
                    val normalizedRoom = d.room.trim().ifBlank { "Bedroom" }
                    if (firstPlaceRoom == null) {
                        firstPlaceRoom = normalizedRoom
                    }
                    val inScopedRoom = selectedRoom == null || normalizedRoom.equals(selectedRoom, ignoreCase = true)
                    if (!inScopedRoom) continue

                    hasScopedRoomDevice = true
                    if (d.isOn) {
                        anyScopedRoomOn = true
                        if (firstOnScopedRoomDevice == null) {
                            firstOnScopedRoomDevice = d
                        }
                    }
                    if (firstScopedRoomDevice == null) {
                        firstScopedRoomDevice = d
                    }
                    if (selectedDeviceId != null && scopedDevice == null && d.id == selectedDeviceId) {
                        scopedDevice = d
                    }
                }

                val refDevice = scopedDevice ?: firstOnScopedRoomDevice ?: firstScopedRoomDevice
                val displayPower = scopedDevice?.isOn ?: if (!hasScopedRoomDevice) state.power else anyScopedRoomOn
                val displayBrightness = refDevice?.brightness ?: state.brightness
                val displayKelvin = refDevice?.kelvin ?: state.kelvin
                val displayRgb = when {
                    scopedDevice != null -> scopedDevice.rgb
                    selectedRoom != null && hasScopedRoomDevice -> refDevice?.rgb
                    else -> refDevice?.rgb ?: state.activeRgb
                }
                val roomName = selectedRoom ?: firstPlaceRoom ?: "Bedroom"
                val activeSceneId = state.activeScene?.id
                val skyTheme = state.settings.skyTheme
                val curatedScenes = resolveCuratedScenesPool(state.widgetPlan)

                val signature = WidgetRenderSignature(
                    skyTheme = skyTheme,
                    displayPower = displayPower,
                    displayBrightness = displayBrightness,
                    displayKelvin = displayKelvin,
                    displayRgb = displayRgb,
                    widgetLinkState = state.widgetLinkState,
                    roomName = roomName,
                    activeSceneId = activeSceneId,
                    widgetPlan = state.widgetPlan,
                    activePlaceId = activePlaceId,
                    isOffline = state.isOffline,
                )

                return WidgetSnapshot(
                    signature = signature,
                    isLight = skyTheme == SkyTheme.LIGHT,
                    displayPower = displayPower,
                    displayBrightness = displayBrightness,
                    displayKelvin = displayKelvin,
                    displayRgb = displayRgb,
                    widgetLinkState = state.widgetLinkState,
                    roomName = roomName,
                    activeSceneId = activeSceneId,
                    curatedScenes = curatedScenes,
                )
            }

            private fun resolveCuratedScenesPool(plan: WidgetPlan): List<WidgetShortcut> {
                if (plan.picks == WidgetShortcut.DefaultPicks) {
                    return WidgetShortcut.CuratedSceneOrder
                }
                val userScenes = plan.picks.filter { it.scene != null }.distinct()
                return userScenes + WidgetShortcut.CuratedSceneOrder.filterNot { it in userScenes }
            }
        }
    }

    private data class PhotoSlot(
        val containerId: Int,
        val photoId: Int,
        val scrimId: Int,
        val pipId: Int,
        val labelId: Int,
        val subtitleId: Int? = null,
    )

    private data class WidgetFamily(
        val providerClass: Class<*>,
        val size: WidgetSize,
        val bit: Int,
    )

    private val widgetFamilies: List<WidgetFamily> = listOf(
        WidgetFamily(WickStripWidgetProvider::class.java, WidgetSize.STRIP_4X1, 1 shl 0),
        WidgetFamily(WickCompactWidgetProvider::class.java, WidgetSize.COMPACT_2X2, 1 shl 1),
        WidgetFamily(WickCommandWidgetProvider::class.java, WidgetSize.COMMAND_4X2, 1 shl 2),
        WidgetFamily(WickDeckWidgetProvider::class.java, WidgetSize.DECK_4X4, 1 shl 3),
    )

    private val photoSlotsWithSubtitle: List<PhotoSlot> = listOf(
        PhotoSlot(R.id.wgt_slot_0, R.id.wgt_slot_0_photo, R.id.wgt_slot_0_scrim, R.id.wgt_slot_0_pip, R.id.wgt_slot_0_label, R.id.wgt_slot_0_sub),
        PhotoSlot(R.id.wgt_slot_1, R.id.wgt_slot_1_photo, R.id.wgt_slot_1_scrim, R.id.wgt_slot_1_pip, R.id.wgt_slot_1_label, R.id.wgt_slot_1_sub),
        PhotoSlot(R.id.wgt_slot_2, R.id.wgt_slot_2_photo, R.id.wgt_slot_2_scrim, R.id.wgt_slot_2_pip, R.id.wgt_slot_2_label, R.id.wgt_slot_2_sub),
        PhotoSlot(R.id.wgt_slot_3, R.id.wgt_slot_3_photo, R.id.wgt_slot_3_scrim, R.id.wgt_slot_3_pip, R.id.wgt_slot_3_label, R.id.wgt_slot_3_sub),
        PhotoSlot(R.id.wgt_slot_4, R.id.wgt_slot_4_photo, R.id.wgt_slot_4_scrim, R.id.wgt_slot_4_pip, R.id.wgt_slot_4_label, R.id.wgt_slot_4_sub),
        PhotoSlot(R.id.wgt_slot_5, R.id.wgt_slot_5_photo, R.id.wgt_slot_5_scrim, R.id.wgt_slot_5_pip, R.id.wgt_slot_5_label, R.id.wgt_slot_5_sub),
        PhotoSlot(R.id.wgt_slot_6, R.id.wgt_slot_6_photo, R.id.wgt_slot_6_scrim, R.id.wgt_slot_6_pip, R.id.wgt_slot_6_label, R.id.wgt_slot_6_sub),
        PhotoSlot(R.id.wgt_slot_7, R.id.wgt_slot_7_photo, R.id.wgt_slot_7_scrim, R.id.wgt_slot_7_pip, R.id.wgt_slot_7_label, R.id.wgt_slot_7_sub),
    )

    private val photoSlotsCompact: List<PhotoSlot> = listOf(
        PhotoSlot(R.id.wgt_slot_0, R.id.wgt_slot_0_photo, R.id.wgt_slot_0_scrim, R.id.wgt_slot_0_pip, R.id.wgt_slot_0_label, null),
        PhotoSlot(R.id.wgt_slot_1, R.id.wgt_slot_1_photo, R.id.wgt_slot_1_scrim, R.id.wgt_slot_1_pip, R.id.wgt_slot_1_label, null),
        PhotoSlot(R.id.wgt_slot_2, R.id.wgt_slot_2_photo, R.id.wgt_slot_2_scrim, R.id.wgt_slot_2_pip, R.id.wgt_slot_2_label, null),
        PhotoSlot(R.id.wgt_slot_3, R.id.wgt_slot_3_photo, R.id.wgt_slot_3_scrim, R.id.wgt_slot_3_pip, R.id.wgt_slot_3_label, null),
        PhotoSlot(R.id.wgt_slot_4, R.id.wgt_slot_4_photo, R.id.wgt_slot_4_scrim, R.id.wgt_slot_4_pip, R.id.wgt_slot_4_label, null),
        PhotoSlot(R.id.wgt_slot_5, R.id.wgt_slot_5_photo, R.id.wgt_slot_5_scrim, R.id.wgt_slot_5_pip, R.id.wgt_slot_5_label, null),
        PhotoSlot(R.id.wgt_slot_6, R.id.wgt_slot_6_photo, R.id.wgt_slot_6_scrim, R.id.wgt_slot_6_pip, R.id.wgt_slot_6_label, null),
        PhotoSlot(R.id.wgt_slot_7, R.id.wgt_slot_7_photo, R.id.wgt_slot_7_scrim, R.id.wgt_slot_7_pip, R.id.wgt_slot_7_label, null),
    )

    private val openAppIntentCache = ConcurrentHashMap<Int, PendingIntent>()
    private val actionIntentCache = ConcurrentHashMap<Int, Pair<String, PendingIntent>>()
    private val presenceLock = Any()

    @Volatile
    private var cachedActiveFamilyMask: Int = MASK_UNPROBED

    @Volatile
    private var lastRenderedSignature: WidgetRenderSignature? = null

    private val sizeBreakpoints: List<Pair<Pair<Float, Float>, ResponsiveBucket>> = listOf(
        (110f to 56f) to ResponsiveBucket.MINI_2X1,
        (210f to 56f) to ResponsiveBucket.STRIP_4X1,
        (110f to 120f) to ResponsiveBucket.COMPACT_2X2,
        (220f to 120f) to ResponsiveBucket.COMMAND_4X2,
        (220f to 190f) to ResponsiveBucket.COMMAND_4X2_TALL,
        (110f to 270f) to ResponsiveBucket.TALL_2X3,
        (220f to 280f) to ResponsiveBucket.DECK_4X3,
        (220f to 410f) to ResponsiveBucket.DECK_4X4,
    )

    private fun familyBit(size: WidgetSize): Int = when (size) {
        WidgetSize.STRIP_4X1 -> 1 shl 0
        WidgetSize.COMPACT_2X2 -> 1 shl 1
        WidgetSize.COMMAND_4X2 -> 1 shl 2
        WidgetSize.DECK_4X4 -> 1 shl 3
    }

    internal fun resetCacheForTests() {
        synchronized(presenceLock) {
            cachedActiveFamilyMask = MASK_UNPROBED
            lastRenderedSignature = null
        }
        openAppIntentCache.clear()
        actionIntentCache.clear()
    }

    fun markFamilyEnabled(context: Context, size: WidgetSize) {
        val store = AndroidWidgetPresenceStore(context.applicationContext ?: context)
        markFamilyEnabledWithStore(store, size)
    }

    internal fun markFamilyEnabledWithStore(store: WidgetPresenceStore, size: WidgetSize) {
        synchronized(presenceLock) {
            val current = resolveMaskLocked(store)
            val bit = familyBit(size)
            if (current != MASK_UNPROBED) {
                val next = current or bit
                if (next != current) {
                    cachedActiveFamilyMask = next
                    store.saveActiveFamilyMask(next)
                }
            }
        }
    }

    fun markFamilyHasWidgets(context: Context, size: WidgetSize, hasWidgets: Boolean) {
        val store = AndroidWidgetPresenceStore(context.applicationContext ?: context)
        markFamilyHasWidgetsWithStore(store, size, hasWidgets)
    }

    internal fun markFamilyHasWidgetsWithStore(store: WidgetPresenceStore, size: WidgetSize, hasWidgets: Boolean) {
        synchronized(presenceLock) {
            val current = resolveMaskLocked(store)
            val bit = familyBit(size)
            if (current != MASK_UNPROBED) {
                val next = if (hasWidgets) current or bit else current and bit.inv()
                if (next != current) {
                    cachedActiveFamilyMask = next
                    store.saveActiveFamilyMask(next)
                }
            } else if (!hasWidgets) {
                // Keep unprobed so other families are still discovered on next probe
                return
            }
        }
    }

    fun markFamilyDisabled(context: Context, size: WidgetSize) {
        val appCtx = context.applicationContext ?: context
        val store = AndroidWidgetPresenceStore(appCtx)
        val adapter = AndroidWidgetManagerAdapter(appCtx, AppWidgetManager.getInstance(appCtx))
        markFamilyDisabledWithStore(adapter, store, size)
    }

    internal fun markFamilyDisabledWithStore(
        adapter: WidgetManagerAdapter,
        store: WidgetPresenceStore,
        size: WidgetSize,
    ) {
        synchronized(presenceLock) {
            val current = resolveMaskLocked(store)
            val bit = familyBit(size)
            val next = if (current != MASK_UNPROBED) {
                current and bit.inv()
            } else {
                var probed = 0
                widgetFamilies.forEach { family ->
                    if (family.size != size && adapter.getAppWidgetIds(family.providerClass).isNotEmpty()) {
                        probed = probed or family.bit
                    }
                }
                probed
            }
            cachedActiveFamilyMask = next
            store.saveActiveFamilyMask(next)
            if (next == 0) {
                lastRenderedSignature = null
            }
        }
    }

    fun onFamilyWidgetsDeleted(context: Context, providerClass: Class<*>, size: WidgetSize) {
        val appCtx = context.applicationContext ?: context
        val manager = AppWidgetManager.getInstance(appCtx)
        val remaining = manager.getAppWidgetIds(ComponentName(appCtx, providerClass))
        if (remaining.isEmpty()) {
            markFamilyDisabled(appCtx, size)
        }
    }

    private fun resolveMaskLocked(store: WidgetPresenceStore): Int {
        val mem = cachedActiveFamilyMask
        if (mem != MASK_UNPROBED) return mem
        val persisted = store.loadActiveFamilyMask()
        if (persisted != MASK_UNPROBED) {
            cachedActiveFamilyMask = persisted
        }
        return persisted
    }

    /** Pure breakpoint resolver for any launcher width x height in dp. */
    fun resolveResponsiveBucket(
        widthDp: Int,
        heightDp: Int,
        fallback: WidgetSize = WidgetSize.COMMAND_4X2,
    ): ResponsiveBucket {
        if (widthDp <= 0 || heightDp <= 0) {
            return when (fallback) {
                WidgetSize.STRIP_4X1 -> ResponsiveBucket.STRIP_4X1
                WidgetSize.COMPACT_2X2 -> ResponsiveBucket.COMPACT_2X2
                WidgetSize.COMMAND_4X2 -> ResponsiveBucket.COMMAND_4X2
                WidgetSize.DECK_4X4 -> ResponsiveBucket.DECK_4X4
            }
        }
        return when {
            heightDp < 120 -> if (widthDp < 210) ResponsiveBucket.MINI_2X1 else ResponsiveBucket.STRIP_4X1
            heightDp < 270 -> if (widthDp < 220) ResponsiveBucket.COMPACT_2X2 else ResponsiveBucket.COMMAND_4X2
            else -> if (widthDp < 220) ResponsiveBucket.TALL_2X3 else ResponsiveBucket.DECK_4X4
        }
    }

    /**
     * Matches Android 12+ RemoteViews(sizeMap) selection logic for an exact launcher SizeF,
     * so widget updates build ONLY the 1 active layout instead of all 8 buckets every tap.
     */
    fun resolveExactBucket(
        widthDp: Float,
        heightDp: Float,
        fallback: WidgetSize = WidgetSize.COMMAND_4X2,
    ): ResponsiveBucket {
        if (widthDp <= 0f || heightDp <= 0f) {
            return resolveResponsiveBucket(0, 0, fallback)
        }
        val fitting = sizeBreakpoints.filter { (dims, _) ->
            dims.first <= widthDp + 1f && dims.second <= heightDp + 1f
        }
        if (fitting.isNotEmpty()) {
            return fitting.maxBy { (dims, _) -> dims.first * dims.second }.second
        }
        return sizeBreakpoints.minBy { (dims, _) ->
            val dw = dims.first - widthDp
            val dh = dims.second - heightDp
            dw * dw + dh * dh
        }.second
    }

    @JvmOverloads
    fun updateAllWidgets(context: Context, state: RoomState, force: Boolean = false) {
        val appCtx = context.applicationContext ?: context
        val manager = AppWidgetManager.getInstance(appCtx)
        updateAllWidgetsInternal(
            context = appCtx,
            adapter = AndroidWidgetManagerAdapter(appCtx, manager),
            presenceStore = AndroidWidgetPresenceStore(appCtx),
            state = state,
            force = force,
        )
    }

    internal fun updateAllWidgetsInternal(
        context: Context,
        adapter: WidgetManagerAdapter,
        presenceStore: WidgetPresenceStore,
        state: RoomState,
        force: Boolean = false,
    ): Int {
        val currentMask = synchronized(presenceLock) { resolveMaskLocked(presenceStore) }
        if (!force && currentMask == 0) {
            return 0
        }

        val snapshot = WidgetSnapshot.from(state)
        if (!force && currentMask != MASK_UNPROBED && snapshot.signature == lastRenderedSignature) {
            return 0
        }

        var updatedMask = if (currentMask == MASK_UNPROBED) 0 else currentMask
        var updatedCount = 0

        widgetFamilies.forEach { family ->
            if (!force && currentMask != MASK_UNPROBED && (currentMask and family.bit) == 0) {
                return@forEach
            }
            val ids = adapter.getAppWidgetIds(family.providerClass)
            if (ids.isEmpty()) {
                updatedMask = updatedMask and family.bit.inv()
                return@forEach
            }
            updatedMask = updatedMask or family.bit
            ids.forEach { id ->
                val options = adapter.getAppWidgetOptions(id)
                val views = buildResponsiveViews(context, options, family.size, snapshot)
                adapter.updateAppWidget(id, views)
                updatedCount++
            }
        }

        synchronized(presenceLock) {
            if (updatedMask != currentMask) {
                cachedActiveFamilyMask = updatedMask
                presenceStore.saveActiveFamilyMask(updatedMask)
            }
            if (updatedCount > 0 || updatedMask > 0) {
                lastRenderedSignature = snapshot.signature
            } else {
                lastRenderedSignature = null
            }
        }
        return updatedCount
    }

    fun updateFamily(
        context: Context,
        manager: AppWidgetManager,
        providerClass: Class<*>,
        size: WidgetSize,
        state: RoomState,
    ) {
        val ids = manager.getAppWidgetIds(ComponentName(context, providerClass))
        if (ids.isEmpty()) return
        val snapshot = WidgetSnapshot.from(state)
        ids.forEach { id ->
            val options = manager.getAppWidgetOptions(id)
            updateWidgetInstance(context, manager, id, options, size, snapshot)
        }
    }

    fun updateWidgetInstance(
        context: Context,
        manager: AppWidgetManager,
        appWidgetId: Int,
        options: Bundle?,
        fallbackSize: WidgetSize,
        state: RoomState,
    ) {
        val snapshot = WidgetSnapshot.from(state)
        updateWidgetInstance(context, manager, appWidgetId, options, fallbackSize, snapshot)
    }

    internal fun updateWidgetInstance(
        context: Context,
        manager: AppWidgetManager,
        appWidgetId: Int,
        options: Bundle?,
        fallbackSize: WidgetSize,
        snapshot: WidgetSnapshot,
    ) {
        val views = buildResponsiveViews(context, options, fallbackSize, snapshot)
        manager.updateAppWidget(appWidgetId, views)
    }

    fun buildResponsiveViews(
        context: Context,
        options: Bundle?,
        fallbackSize: WidgetSize,
        state: RoomState,
    ): RemoteViews = buildResponsiveViews(context, options, fallbackSize, WidgetSnapshot.from(state))

    internal fun buildResponsiveViews(
        context: Context,
        options: Bundle?,
        fallbackSize: WidgetSize,
        snapshot: WidgetSnapshot,
    ): RemoteViews {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            val reportedSizes: List<SizeF>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                options?.getParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
            } else {
                options?.getParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES)
            }
            if (!reportedSizes.isNullOrEmpty()) {
                val mapped = reportedSizes.map { sz -> sz to resolveExactBucket(sz.width, sz.height, fallbackSize) }
                val distinctBuckets = mapped.map { it.second }.distinct()
                if (distinctBuckets.size == 1) {
                    return buildViewsForBucket(context, distinctBuckets.first(), snapshot)
                }
                val builtByBucket = distinctBuckets.associateWith { b -> buildViewsForBucket(context, b, snapshot) }
                val sizeMap = linkedMapOf<SizeF, RemoteViews>()
                mapped.forEach { (sz, b) -> sizeMap[sz] = builtByBucket.getValue(b) }
                return RemoteViews(sizeMap)
            }
        }

        val minW = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) ?: 0
        val minH = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0) ?: 0
        val bucket = resolveExactBucket(minW.toFloat(), minH.toFloat(), fallbackSize)
        return buildViewsForBucket(context, bucket, snapshot)
    }

    fun buildViews(context: Context, size: WidgetSize, state: RoomState): RemoteViews {
        val bucket = resolveResponsiveBucket(0, 0, size)
        return buildViewsForBucket(context, bucket, WidgetSnapshot.from(state))
    }

    fun buildViewsForBucket(context: Context, bucket: ResponsiveBucket, state: RoomState): RemoteViews =
        buildViewsForBucket(context, bucket, WidgetSnapshot.from(state))

    internal fun buildViewsForBucket(
        context: Context,
        bucket: ResponsiveBucket,
        snapshot: WidgetSnapshot,
    ): RemoteViews {
        val layoutId = when (bucket) {
            ResponsiveBucket.MINI_2X1 -> R.layout.widget_2x1
            ResponsiveBucket.STRIP_4X1 -> R.layout.widget_4x1
            ResponsiveBucket.COMPACT_2X2 -> R.layout.widget_2x2
            ResponsiveBucket.COMMAND_4X2 -> R.layout.widget_4x2
            ResponsiveBucket.COMMAND_4X2_TALL -> R.layout.widget_4x2_tall
            ResponsiveBucket.TALL_2X3 -> R.layout.widget_2x3
            ResponsiveBucket.DECK_4X3 -> R.layout.widget_4x3
            ResponsiveBucket.DECK_4X4 -> R.layout.widget_4x4
        }
        val rv = RemoteViews(context.packageName, layoutId)
        val isLight = snapshot.isLight
        val isPowerOn = snapshot.displayPower
        val brightness = snapshot.displayBrightness
        val kelvin = snapshot.displayKelvin
        val rgb = snapshot.displayRgb

        rv.setInt(
            R.id.wgt_root,
            "setBackgroundResource",
            if (isLight) R.drawable.bg_widget_card_light else R.drawable.bg_widget_card,
        )

        // Subtle live radial ambient light wash behind the header orb (calm obsidian when Off)
        if (isPowerOn) {
            rv.setViewVisibility(R.id.wgt_ambient_glow, View.VISIBLE)
            rv.setInt(R.id.wgt_ambient_glow, "setColorFilter", liveAmbientColor(kelvin, rgb))
            rv.setInt(R.id.wgt_ambient_glow, "setImageAlpha", if (isLight) 105 else 195)
        } else {
            rv.setViewVisibility(R.id.wgt_ambient_glow, View.GONE)
        }

        val openAppIntent = openAppIntentCache[bucket.ordinal] ?: run {
            val appCtx = context.applicationContext ?: context
            PendingIntent.getActivity(
                appCtx,
                900 + bucket.ordinal,
                Intent(appCtx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )?.also { openAppIntentCache[bucket.ordinal] = it }
        }
        if (openAppIntent != null) {
            rv.setOnClickPendingIntent(R.id.wgt_header_tap, openAppIntent)
        }

        // Kelvin or active RGB orb
        if (isPowerOn && rgb != null) {
            rv.setImageViewResource(R.id.wgt_orb, R.drawable.bg_wgt_orb_rgb)
            rv.setInt(R.id.wgt_orb, "setColorFilter", packRgb(rgb.first, rgb.second, rgb.third))
        } else {
            rv.setImageViewResource(R.id.wgt_orb, orbDrawable(isPowerOn, kelvin))
            rv.setInt(R.id.wgt_orb, "setColorFilter", 0)
        }

        val dotDrawable = when (snapshot.widgetLinkState) {
            WidgetLinkState.SYNCED -> R.drawable.bg_wgt_dot_mint
            WidgetLinkState.SENDING -> R.drawable.bg_wgt_dot_amber
            WidgetLinkState.OFFLINE -> R.drawable.bg_wgt_dot_tomato
        }
        rv.setImageViewResource(R.id.wgt_status_dot, dotDrawable)

        val isNarrow = bucket == ResponsiveBucket.MINI_2X1 ||
            bucket == ResponsiveBucket.COMPACT_2X2 ||
            bucket == ResponsiveBucket.TALL_2X3

        rv.setTextViewText(R.id.wgt_room, if (isPowerOn) "$brightness%" else "Off")
        rv.setTextColor(
            R.id.wgt_room,
            when {
                isPowerOn && isLight -> COLOR_ROOM_ON_LIGHT
                isPowerOn -> COLOR_ROOM_ON_DARK
                isLight -> COLOR_MUTED_LIGHT
                else -> COLOR_MUTED_DARK
            },
        )
        val roomName = snapshot.roomName
        val subtitle = when {
            snapshot.widgetLinkState == WidgetLinkState.OFFLINE -> "$roomName (Offline)"
            isNarrow -> roomName
            isPowerOn && rgb != null -> "$roomName, Color"
            isPowerOn -> "$roomName, $kelvin K"
            else -> "$roomName, tap to wake"
        }
        rv.setTextViewText(R.id.wgt_meta, subtitle)
        rv.setTextColor(R.id.wgt_meta, if (isLight) COLOR_MUTED_LIGHT else COLOR_MUTED_DARK)

        // Hero Power Toggle Button
        rv.setInt(
            R.id.wgt_btn_power,
            "setBackgroundResource",
            when {
                isPowerOn -> R.drawable.bg_widget_power_on
                isLight -> R.drawable.bg_widget_power_off_light
                else -> R.drawable.bg_widget_power_off
            },
        )
        rv.setInt(
            R.id.wgt_btn_power,
            "setColorFilter",
            when {
                isPowerOn -> COLOR_POWER_ICON_ON
                isLight -> COLOR_ICON_OFF_LIGHT
                else -> COLOR_ICON_OFF_DARK
            },
        )
        actionPendingIntent(context, 100 + bucket.ordinal * 20, "power", null)?.let { pi ->
            rv.setOnClickPendingIntent(R.id.wgt_btn_power, pi)
        }

        when (bucket) {
            ResponsiveBucket.MINI_2X1 -> {
                // Header + Power only
            }
            ResponsiveBucket.STRIP_4X1 -> {
                bindDimmerPair(context, rv, isLight, circular = true, reqBase = 200)
            }
            ResponsiveBucket.COMPACT_2X2 -> {
                bindDimmerPair(context, rv, isLight, circular = false, reqBase = 310)
                bindPhotoSlots(
                    context = context,
                    rv = rv,
                    slots = photoSlotsCompact,
                    slotCount = 2,
                    snapshot = snapshot,
                    baseReqCode = 300,
                    compact = true,
                )
            }
            ResponsiveBucket.COMMAND_4X2 -> {
                bindDimmerPair(context, rv, isLight, circular = true, reqBase = 410)
                bindPhotoSlots(
                    context = context,
                    rv = rv,
                    slots = photoSlotsWithSubtitle,
                    slotCount = 3,
                    snapshot = snapshot,
                    baseReqCode = 400,
                    compact = false,
                )
            }
            ResponsiveBucket.COMMAND_4X2_TALL -> {
                bindDimmerPair(context, rv, isLight, circular = true, reqBase = 460)
                bindPhotoSlots(
                    context = context,
                    rv = rv,
                    slots = photoSlotsWithSubtitle,
                    slotCount = 4,
                    snapshot = snapshot,
                    baseReqCode = 450,
                    compact = false,
                )
            }
            ResponsiveBucket.TALL_2X3 -> {
                bindDimmerPair(context, rv, isLight, circular = false, reqBase = 510)
                bindPhotoSlots(
                    context = context,
                    rv = rv,
                    slots = photoSlotsCompact,
                    slotCount = 4,
                    snapshot = snapshot,
                    baseReqCode = 500,
                    compact = true,
                )
            }
            ResponsiveBucket.DECK_4X3 -> {
                bindDimmerPair(context, rv, isLight, circular = true, reqBase = 560)
                bindPhotoSlots(
                    context = context,
                    rv = rv,
                    slots = photoSlotsWithSubtitle,
                    slotCount = 6,
                    snapshot = snapshot,
                    baseReqCode = 550,
                    compact = false,
                )
            }
            ResponsiveBucket.DECK_4X4 -> {
                bindDimmerPair(context, rv, isLight, circular = true, reqBase = 620)
                bindPhotoSlots(
                    context = context,
                    rv = rv,
                    slots = photoSlotsWithSubtitle,
                    slotCount = 8,
                    snapshot = snapshot,
                    baseReqCode = 600,
                    compact = false,
                )
            }
        }
        return rv
    }

    private fun bindDimmerPair(
        context: Context,
        rv: RemoteViews,
        isLight: Boolean,
        circular: Boolean,
        reqBase: Int,
    ) {
        val bg = when {
            circular && isLight -> R.drawable.bg_wgt_circle_btn_light
            circular -> R.drawable.bg_wgt_circle_btn
            isLight -> R.drawable.bg_wgt_tile_light_neutral
            else -> R.drawable.bg_wgt_tile_neutral
        }
        // Subtle secondary ink so Power stays the unmistakable primary action
        val tint = if (isLight) COLOR_ICON_OFF_LIGHT else COLOR_ICON_OFF_DARK
        rv.setInt(R.id.wgt_btn_dim, "setBackgroundResource", bg)
        rv.setInt(R.id.wgt_btn_bright, "setBackgroundResource", bg)
        rv.setInt(R.id.wgt_btn_dim, "setColorFilter", tint)
        rv.setInt(R.id.wgt_btn_bright, "setColorFilter", tint)
        actionPendingIntent(context, reqBase + 1, "nudge", "-15")?.let { pi ->
            rv.setOnClickPendingIntent(R.id.wgt_btn_dim, pi)
        }
        actionPendingIntent(context, reqBase + 2, "nudge", "15")?.let { pi ->
            rv.setOnClickPendingIntent(R.id.wgt_btn_bright, pi)
        }
    }

    private fun bindPhotoSlots(
        context: Context,
        rv: RemoteViews,
        slots: List<PhotoSlot>,
        slotCount: Int,
        snapshot: WidgetSnapshot,
        baseReqCode: Int,
        compact: Boolean,
    ) {
        val shortcuts = snapshot.curatedScenes
        val isPowerOn = snapshot.displayPower
        val activeSceneId = snapshot.activeSceneId

        for (idx in 0 until slotCount) {
            val slot = slots[idx]
            val shortcut = shortcuts[idx]
            val scene = shortcut.scene
            val active = scene != null && isPowerOn && activeSceneId == scene.id

            rv.setImageViewResource(slot.photoId, shortcutPhoto(shortcut))
            rv.setImageViewResource(
                slot.scrimId,
                if (active) R.drawable.bg_wgt_photo_scrim_active else R.drawable.bg_wgt_photo_scrim,
            )
            rv.setViewVisibility(slot.pipId, if (active) View.VISIBLE else View.GONE)

            rv.setTextViewText(slot.labelId, if (compact) shortcut.compactLabel else shortcut.label)
            rv.setTextColor(slot.labelId, COLOR_WHITE)
            rv.setContentDescription(slot.containerId, shortcut.label)

            if (slot.subtitleId != null) {
                val sub = scene?.subtitle.orEmpty()
                rv.setViewVisibility(slot.subtitleId, if (sub.isNotBlank()) View.VISIBLE else View.GONE)
                rv.setTextViewText(slot.subtitleId, sub)
                rv.setTextColor(
                    slot.subtitleId,
                    if (active) COLOR_SUBTITLE_ACTIVE else COLOR_SUBTITLE_IDLE,
                )
            }

            val payload = scene?.id ?: shortcut.brightnessDelta?.toString()
            actionPendingIntent(context, baseReqCode + idx, "scene", payload)?.let { pi ->
                rv.setOnClickPendingIntent(slot.containerId, pi)
            }
        }
    }

    private fun shortcutPhoto(shortcut: WidgetShortcut): Int = when (shortcut) {
        WidgetShortcut.WAKE_UP -> R.drawable.bg_preset_wakeup
        WidgetShortcut.COZY -> R.drawable.bg_preset_cozy
        WidgetShortcut.BEDTIME -> R.drawable.bg_preset_bedtime
        WidgetShortcut.BRIGHT, WidgetShortcut.DAY -> R.drawable.bg_preset_bright
        WidgetShortcut.FOCUS -> R.drawable.bg_preset_focus
        WidgetShortcut.EVENING -> R.drawable.bg_preset_relax
        WidgetShortcut.MOVIE -> R.drawable.bg_preset_movie
        WidgetShortcut.NIGHT -> R.drawable.bg_preset_fireplace
        else -> R.drawable.bg_preset_cozy
    }

    private fun packRgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r.coerceIn(0, 255)) shl 16) or ((g.coerceIn(0, 255)) shl 8) or b.coerceIn(0, 255)

    private fun liveAmbientColor(kelvin: Int, rgb: Triple<Int, Int, Int>?): Int {
        if (rgb != null) {
            return packRgb(rgb.first, rgb.second, rgb.third)
        }
        return when {
            kelvin <= 2300 -> COLOR_AMBIENT_CANDLE
            kelvin <= 3200 -> COLOR_AMBIENT_WARM
            kelvin <= 4200 -> COLOR_AMBIENT_NEUTRAL
            else -> COLOR_AMBIENT_COOL
        }
    }

    private fun orbDrawable(power: Boolean, kelvin: Int): Int {
        if (!power) return R.drawable.bg_wgt_orb_off
        return when {
            kelvin <= 2300 -> R.drawable.bg_wgt_orb_candle
            kelvin <= 3200 -> R.drawable.bg_wgt_orb_warm
            kelvin <= 4200 -> R.drawable.bg_wgt_orb_neutral
            else -> R.drawable.bg_wgt_orb_cool
        }
    }

    private fun actionPendingIntent(
        context: Context,
        requestCode: Int,
        kind: String,
        payload: String?,
    ): PendingIntent? {
        val signature = "$kind|${payload.orEmpty()}"
        actionIntentCache[requestCode]?.let { (cachedSig, cachedPi) ->
            if (cachedSig == signature) return cachedPi
        }
        val appCtx = context.applicationContext ?: context
        val intent = Intent(appCtx, WickWidgetReceiver::class.java).apply {
            action = WickWidgetReceiver.ACTION_WIDGET_COMMAND
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            putExtra(WickWidgetReceiver.EXTRA_KIND, kind)
            putExtra(WickWidgetReceiver.EXTRA_PAYLOAD, payload)
        }
        val fresh = PendingIntent.getBroadcast(
            appCtx,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return null
        actionIntentCache[requestCode] = signature to fresh
        return fresh
    }

    private class AndroidWidgetManagerAdapter(
        private val context: Context,
        private val manager: AppWidgetManager,
    ) : WidgetManagerAdapter {
        override fun getAppWidgetIds(providerClass: Class<*>): IntArray =
            manager.getAppWidgetIds(ComponentName(context, providerClass))

        override fun getAppWidgetOptions(appWidgetId: Int): Bundle? =
            manager.getAppWidgetOptions(appWidgetId)

        override fun updateAppWidget(appWidgetId: Int, views: RemoteViews) {
            manager.updateAppWidget(appWidgetId, views)
        }
    }

    private class AndroidWidgetPresenceStore(context: Context) : WidgetPresenceStore {
        private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        override fun loadActiveFamilyMask(): Int = prefs.getInt(KEY_ACTIVE_FAMILY_MASK, MASK_UNPROBED)

        override fun saveActiveFamilyMask(mask: Int) {
            prefs.edit().putInt(KEY_ACTIVE_FAMILY_MASK, mask).apply()
        }
    }
}
