package dev.wick.app.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.wick.app.WickApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class RoutineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext as? WickApp ?: return

        when (action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                val pending = goAsync()
                receiverScope.launch {
                    try {
                        val routines = app.repository.state.value.routines
                        RoutineScheduler.syncIfNeeded(app, routines)
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_RUN_ROUTINE -> {
                val sceneId = intent.getStringExtra(EXTRA_SCENE_ID) ?: return
                val targetRoom = intent.getStringExtra(EXTRA_TARGET_ROOM)
                val routineId = intent.getStringExtra(EXTRA_ROUTINE_ID)
                val pending = goAsync()
                receiverScope.launch {
                    try {
                        val repo = app.repository
                        withTimeoutOrNull(4_500L) {
                            repo.executeRoutine(sceneId, targetRoom)
                        }
                        val routines = repo.state.value.routines
                        val fired = routineId?.let { id -> routines.firstOrNull { it.id == id } }
                            ?: routines.singleOrNull { r ->
                                r.enabled &&
                                    r.scene.id == sceneId &&
                                    r.targetRoom.orEmpty() == targetRoom.orEmpty()
                            }
                        if (fired != null) {
                            RoutineScheduler.syncOne(
                                context = app,
                                routine = fired,
                                minLeadMs = 1_000L,
                                allRoutinesForFingerprint = routines,
                            )
                        } else if (routineId == null) {
                            // Legacy alarm scheduled before EXTRA_ROUTINE_ID was added
                            RoutineScheduler.syncAll(app, routines)
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        const val ACTION_RUN_ROUTINE = "dev.wick.app.RUN_ROUTINE"
        const val EXTRA_ROUTINE_ID = "routine_id"
        const val EXTRA_SCENE_ID = "scene_id"
        const val EXTRA_TARGET_ROOM = "target_room"
    }
}
