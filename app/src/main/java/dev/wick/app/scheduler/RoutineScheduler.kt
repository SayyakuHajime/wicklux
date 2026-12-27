package dev.wick.app.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import dev.wick.app.domain.RoutineItem
import java.util.Calendar

internal interface AlarmBackend {
    fun canScheduleExactAlarms(): Boolean
    fun scheduleAlarm(routine: RoutineItem, triggerAtMillis: Long, exact: Boolean)
    fun cancelAlarmIfExists(routine: RoutineItem)
}

internal interface SchedulerSyncStore {
    fun currentBootCount(): Int
    fun getLastBootCount(): Int
    fun getLastFingerprint(): String?
    fun saveMarker(bootCount: Int, fingerprint: String)
}

/**
 * Schedules daily on-device local lighting routines using AlarmManager (zero cloud dependency).
 *
 * Optimizations:
 * - O(1) per-routine `syncOne` / `cancel` (2-3 Binder IPCs instead of O(N) full resync).
 * - Hoists `canScheduleExactAlarms()` and `Calendar` clock snapshot outside `syncAll` loops.
 * - Uses `PendingIntent.FLAG_NO_CREATE` for disabled/removed routines (0 AMS allocations if absent).
 * - Tracks `(BOOT_COUNT, routineFingerprint)` so cold starts skip redundant resyncs and boot
 *   broadcasts never double-schedule alongside `WickApp.onCreate()`.
 */
object RoutineScheduler {
    private const val META_PREFS = "wick_scheduler_meta_v1"
    private const val KEY_BOOT_COUNT = "synced_boot_count"
    private const val KEY_FINGERPRINT = "synced_fingerprint"

    private val syncLock = Any()

    fun cancel(
        context: Context,
        routine: RoutineItem,
        allRoutinesForFingerprint: List<RoutineItem>? = null,
    ) {
        val appCtx = context.applicationContext ?: context
        cancelWithBackend(
            backend = AndroidAlarmBackend(appCtx),
            routine = routine,
            syncStore = if (allRoutinesForFingerprint != null) AndroidSchedulerSyncStore(appCtx) else null,
            allRoutinesForFingerprint = allRoutinesForFingerprint,
        )
    }

    fun syncOne(
        context: Context,
        routine: RoutineItem,
        minLeadMs: Long = 0L,
        allRoutinesForFingerprint: List<RoutineItem>? = null,
    ) {
        val appCtx = context.applicationContext ?: context
        syncOneWithBackend(
            backend = AndroidAlarmBackend(appCtx),
            routine = routine,
            minLeadMs = minLeadMs,
            syncStore = if (allRoutinesForFingerprint != null) AndroidSchedulerSyncStore(appCtx) else null,
            allRoutinesForFingerprint = allRoutinesForFingerprint,
        )
    }

    fun syncAll(context: Context, routines: List<RoutineItem>) {
        val appCtx = context.applicationContext ?: context
        synchronized(syncLock) {
            syncAllWithBackend(
                backend = AndroidAlarmBackend(appCtx),
                routines = routines,
            )
            recordSyncMarker(AndroidSchedulerSyncStore(appCtx), routines)
        }
    }

    /**
     * Synchronizes all routine alarms only when the device has rebooted (`BOOT_COUNT` changed)
     * or the routine schedule fingerprint differs from the last synced snapshot.
     * Returns `true` if a full sync ran, or `false` if skipped (0 Binder IPCs).
     */
    fun syncIfNeeded(context: Context, routines: List<RoutineItem>): Boolean {
        val appCtx = context.applicationContext ?: context
        return syncIfNeededWithBackend(
            backend = AndroidAlarmBackend(appCtx),
            syncStore = AndroidSchedulerSyncStore(appCtx),
            routines = routines,
        )
    }

    internal fun cancelWithBackend(
        backend: AlarmBackend,
        routine: RoutineItem,
        syncStore: SchedulerSyncStore? = null,
        allRoutinesForFingerprint: List<RoutineItem>? = null,
    ) {
        synchronized(syncLock) {
            backend.cancelAlarmIfExists(routine)
            if (syncStore != null && allRoutinesForFingerprint != null) {
                recordSyncMarker(syncStore, allRoutinesForFingerprint)
            }
        }
    }

    internal fun syncOneWithBackend(
        backend: AlarmBackend,
        routine: RoutineItem,
        nowMillis: Long = System.currentTimeMillis(),
        minLeadMs: Long = 0L,
        syncStore: SchedulerSyncStore? = null,
        allRoutinesForFingerprint: List<RoutineItem>? = null,
    ) {
        synchronized(syncLock) {
            if (!routine.enabled) {
                backend.cancelAlarmIfExists(routine)
            } else {
                val canExact = backend.canScheduleExactAlarms()
                val triggerAt = nextTriggerMillis(
                    hour = routine.hour,
                    minute = routine.minute,
                    daysOfWeek = routine.daysOfWeek,
                    nowMillis = nowMillis,
                    minLeadMs = minLeadMs,
                )
                backend.scheduleAlarm(routine, triggerAt, exact = canExact)
            }
            if (syncStore != null && allRoutinesForFingerprint != null) {
                recordSyncMarker(syncStore, allRoutinesForFingerprint)
            }
        }
    }

    internal fun syncAllWithBackend(
        backend: AlarmBackend,
        routines: List<RoutineItem>,
        nowMillis: Long = System.currentTimeMillis(),
        minLeadMs: Long = 0L,
    ) {
        val hasEnabled = routines.any { it.enabled }
        val canExact = if (hasEnabled) backend.canScheduleExactAlarms() else false
        val calendar = Calendar.getInstance()
        routines.forEach { routine ->
            if (!routine.enabled) {
                backend.cancelAlarmIfExists(routine)
            } else {
                val triggerAt = nextTriggerMillis(
                    hour = routine.hour,
                    minute = routine.minute,
                    daysOfWeek = routine.daysOfWeek,
                    nowMillis = nowMillis,
                    minLeadMs = minLeadMs,
                    scratchCalendar = calendar,
                )
                backend.scheduleAlarm(routine, triggerAt, exact = canExact)
            }
        }
    }

    internal fun syncIfNeededWithBackend(
        backend: AlarmBackend,
        syncStore: SchedulerSyncStore,
        routines: List<RoutineItem>,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(syncLock) {
        val currentBoot = syncStore.currentBootCount()
        val fingerprint = computeFingerprint(routines)
        val savedBoot = syncStore.getLastBootCount()
        val savedFingerprint = syncStore.getLastFingerprint()
        if (currentBoot >= 0 && savedBoot == currentBoot && savedFingerprint == fingerprint) {
            return@synchronized false
        }
        syncAllWithBackend(backend, routines, nowMillis = nowMillis)
        if (currentBoot >= 0) {
            syncStore.saveMarker(currentBoot, fingerprint)
        }
        true
    }

    private fun recordSyncMarker(syncStore: SchedulerSyncStore, routines: List<RoutineItem>) {
        val currentBoot = syncStore.currentBootCount()
        if (currentBoot >= 0) {
            syncStore.saveMarker(currentBoot, computeFingerprint(routines))
        }
    }

    internal fun computeFingerprint(routines: List<RoutineItem>): String {
        if (routines.isEmpty()) return "empty"
        val sb = StringBuilder(routines.size * 32)
        routines.forEach { r ->
            sb.append(r.id).append('|')
                .append(r.hour).append(':')
                .append(r.minute).append('|')
                .append(r.scene.id).append('|')
                .append(if (r.enabled) '1' else '0').append('|')
                .append(r.targetRoom.orEmpty()).append('|')
            if (r.daysOfWeek.isNotEmpty()) {
                r.daysOfWeek.sorted().forEach { d -> sb.append(d).append(',') }
            }
            sb.append(';')
        }
        return sb.toString()
    }

    /**
     * Computes the next fire epoch ms strictly after `nowMillis + minLeadMs`.
     * Using `<=` (equivalent to `!after(now)` when `minLeadMs == 0L`) prevents same-minute
     * double-firing when an alarm triggers at `:00.000`, and passing `minLeadMs = 1_000L`
     * protects against early sub-second AlarmManager delivery when rescheduling a just-fired routine.
     */
    internal fun nextTriggerMillis(
        hour: Int,
        minute: Int,
        daysOfWeek: Set<Int> = emptySet(),
        nowMillis: Long = System.currentTimeMillis(),
        minLeadMs: Long = 0L,
        scratchCalendar: Calendar? = null,
    ): Long {
        val floorMillis = nowMillis + minLeadMs
        val target = (scratchCalendar ?: Calendar.getInstance()).apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= floorMillis) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        if (daysOfWeek.isNotEmpty() && daysOfWeek.size < 7) {
            repeat(7) {
                val calDay = target.get(Calendar.DAY_OF_WEEK) // Sun=1, Mon=2..Sat=7
                val isoDay = if (calDay == Calendar.SUNDAY) 7 else calDay - 1 // Mon=1..Sun=7
                if (isoDay in daysOfWeek) return target.timeInMillis
                target.add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return target.timeInMillis
    }

    private fun buildRoutineIntent(context: Context, routine: RoutineItem): Intent =
        Intent(context, RoutineReceiver::class.java).apply {
            action = RoutineReceiver.ACTION_RUN_ROUTINE
            putExtra(RoutineReceiver.EXTRA_ROUTINE_ID, routine.id)
            putExtra(RoutineReceiver.EXTRA_SCENE_ID, routine.scene.id)
            routine.targetRoom?.takeIf { it.isNotBlank() }?.let {
                putExtra(RoutineReceiver.EXTRA_TARGET_ROOM, it)
            }
        }

    private class AndroidAlarmBackend(private val context: Context) : AlarmBackend {
        private val alarmManager: AlarmManager? =
            context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

        override fun canScheduleExactAlarms(): Boolean {
            val am = alarmManager ?: return false
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        }

        override fun scheduleAlarm(routine: RoutineItem, triggerAtMillis: Long, exact: Boolean) {
            val am = alarmManager ?: return
            val pi = PendingIntent.getBroadcast(
                context,
                routine.id.hashCode(),
                buildRoutineIntent(context, routine),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ) ?: return
            if (exact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            }
        }

        override fun cancelAlarmIfExists(routine: RoutineItem) {
            val am = alarmManager ?: return
            val existing = PendingIntent.getBroadcast(
                context,
                routine.id.hashCode(),
                buildRoutineIntent(context, routine),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            ) ?: return
            am.cancel(existing)
            existing.cancel()
        }
    }

    private class AndroidSchedulerSyncStore(private val context: Context) : SchedulerSyncStore {
        private val prefs = context.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)

        override fun currentBootCount(): Int = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)

        override fun getLastBootCount(): Int = prefs.getInt(KEY_BOOT_COUNT, -1)

        override fun getLastFingerprint(): String? = prefs.getString(KEY_FINGERPRINT, null)

        override fun saveMarker(bootCount: Int, fingerprint: String) {
            prefs.edit()
                .putInt(KEY_BOOT_COUNT, bootCount)
                .putString(KEY_FINGERPRINT, fingerprint)
                .apply()
        }
    }
}
