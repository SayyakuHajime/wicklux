package dev.wick.app.tile

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.wick.app.WickApp
import dev.wick.app.data.WickRepository
import dev.wick.app.domain.RoomState
import dev.wick.app.widget.WickWidgetRenderer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class TileSnapshot(
    val tileState: Int,
    val label: String,
    val subtitle: String,
) {
    companion object {
        fun from(state: RoomState): TileSnapshot {
            val widgetSnapshot = WickWidgetRenderer.WidgetSnapshot.from(state)
            return TileSnapshot(
                tileState = if (widgetSnapshot.displayPower) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE,
                label = widgetSnapshot.roomName,
                subtitle = if (widgetSnapshot.displayPower) {
                    "${widgetSnapshot.displayBrightness}%, ${widgetSnapshot.displayKelvin} K"
                } else {
                    "Off"
                },
            )
        }
    }
}

internal interface TileSurface {
    fun apply(snapshot: TileSnapshot): Boolean
}

/**
 * Main-thread-safe Quick Settings Tile controller:
 * - Caches last pushed `(tileState, label, subtitle)` so unchanged shade pulls issue 0 IPCs.
 * - Flips tile state optimistically in <1ms on Main Thread upon tap, dispatches LAN network
 *   on `Dispatchers.IO`, and only pushes a follow-up `updateTile()` on Main Thread if final
 *   state visually differs.
 */
internal class QuickTileController<T>(
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val readState: () -> RoomState,
    private val beginPowerToggle: () -> Pair<T, RoomState>,
    private val finishPowerToggle: suspend (T) -> RoomState,
    private val surface: TileSurface,
) {
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var lastPushed: TileSnapshot? = null
    private var latestClickSeq: Long = 0L

    fun onStartListening(): Boolean {
        val snapshot = TileSnapshot.from(readState())
        return pushIfChanged(snapshot)
    }

    fun onClick(): Job {
        val (token, optimisticState) = beginPowerToggle()
        val clickSeq = ++latestClickSeq
        val optimisticSnapshot = TileSnapshot.from(optimisticState)
        pushIfChanged(optimisticSnapshot)

        return scope.launch(mainDispatcher) {
            val finalState = withContext(ioDispatcher) {
                finishPowerToggle(token)
            }
            if (clickSeq != latestClickSeq) return@launch
            val finalSnapshot = TileSnapshot.from(finalState)
            pushIfChanged(finalSnapshot)
        }
    }

    fun onTileRemoved() {
        lastPushed = null
    }

    fun destroy() {
        scope.cancel()
        lastPushed = null
    }

    private fun pushIfChanged(snapshot: TileSnapshot): Boolean {
        if (lastPushed == snapshot) return false
        if (surface.apply(snapshot)) {
            lastPushed = snapshot
            return true
        }
        return false
    }
}

/**
 * Android Quick Settings Tile so you can toggle your active room's lights
 * directly from the notification shade or lock screen over local Wi-Fi.
 */
class WickQuickTileService : TileService() {
    private var controller: QuickTileController<WickRepository.PreparedWidgetCommand>? = null

    private fun obtainController(): QuickTileController<WickRepository.PreparedWidgetCommand>? {
        controller?.let { return it }
        val app = application as? WickApp ?: return null
        val created = QuickTileController(
            mainDispatcher = Dispatchers.Main.immediate,
            ioDispatcher = Dispatchers.IO,
            readState = { app.repository.state.value },
            beginPowerToggle = {
                val prepared = app.repository.beginWidgetCommand("power", null)
                prepared to prepared.optimistic
            },
            finishPowerToggle = { prepared ->
                app.repository.finishWidgetCommand(prepared)
            },
            surface = object : TileSurface {
                override fun apply(snapshot: TileSnapshot): Boolean {
                    val tile = qsTile ?: return false
                    tile.label = snapshot.label
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        tile.subtitle = snapshot.subtitle
                    }
                    tile.state = snapshot.tileState
                    tile.updateTile()
                    return true
                }
            },
        )
        controller = created
        return created
    }

    override fun onStartListening() {
        super.onStartListening()
        obtainController()?.onStartListening()
    }

    override fun onClick() {
        super.onClick()
        obtainController()?.onClick()
    }

    override fun onTileRemoved() {
        controller?.onTileRemoved()
        super.onTileRemoved()
    }

    override fun onDestroy() {
        controller?.destroy()
        controller = null
        super.onDestroy()
    }
}
