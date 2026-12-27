package dev.wick.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.wick.app.domain.DeviceCapability
import dev.wick.app.domain.LampForm
import dev.wick.app.domain.LightDevice
import dev.wick.app.domain.ProtocolKind
import dev.wick.app.domain.RoomState
import dev.wick.app.ui.components.DeviceDimmerCard
import dev.wick.app.ui.components.GlassCircleButton
import dev.wick.app.ui.components.PrimaryActionPill
import dev.wick.app.ui.components.SemanticSwitch
import dev.wick.app.ui.components.WickBottomSheet
import dev.wick.app.ui.components.WickChoiceRow
import dev.wick.app.ui.components.WickGlyph
import dev.wick.app.ui.components.WickIcon
import dev.wick.app.ui.components.WickSheetButton
import dev.wick.app.ui.components.WickTextField
import dev.wick.app.ui.components.roomVisualFor
import dev.wick.app.ui.components.springPressable
import dev.wick.app.ui.theme.wickColors
import java.util.UUID

private val AddDeviceProtocolOptions = listOf(
    "Philips WiZ" to false,
    "Bardi / Tuya" to true,
)

private val AddDeviceFormOptions = listOf(
    "Ceiling" to LampForm.CEILING_DOWNLIGHT,
    "Lamp" to LampForm.BEDSIDE_LAMP,
    "Strip" to LampForm.LIGHT_STRIP,
    "Plug" to LampForm.SMART_PLUG,
)

@Composable
fun DevicesScreen(
    state: RoomState,
    onToggleDevice: (String) -> Unit,
    onToggleRoomPower: (String) -> Unit = {},
    onScrubDeviceBrightness: (String, Int) -> Unit = { _, _ -> },
    onScanNearby: () -> Unit,
    onToggleAwayRelay: () -> Unit,
    onAddDevice: (LightDevice) -> Unit,
    onRemoveDevice: (String) -> Unit,
    onBlinkDevice: (String) -> Unit = {},
    onUpdateNetwork: (deviceId: String, ip: String, tuyaId: String, tuyaKey: String, room: String, name: String) -> Unit,
) {
    val c = wickColors
    var showAddDialog by remember { mutableStateOf(false) }
    var showNetSheet by remember { mutableStateOf(false) }

    val placeDevices = state.placeDevices
    val rooms = state.roomSummaries

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Pure hardware header: Devices + '+' (zero duplicate settings gear)
        item(key = "devices_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(text = "Devices", color = c.ink, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold)
                    Text(text = state.homeName, color = c.inkSoft, fontSize = 12.5.sp)
                }
                GlassCircleButton(
                    glyph = WickGlyph.PLUS,
                    contentDescription = "Add light",
                    onClick = { showAddDialog = true },
                )
            }
        }

        // Virtualized Room Headers + DeviceDimmerCards directly inside LazyColumn
        if (placeDevices.isEmpty()) {
            item(key = "devices_empty") {
                val shape = RoundedCornerShape(24.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(c.card)
                        .border(1.dp, c.cardBorder, shape)
                        .padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    WickIcon(WickGlyph.LAMP, c.inkMuted, size = 26.dp)
                    Text("No lights added yet", color = c.ink, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
                    Text(
                        "Tap Find nearby lights below to discover WiZ bulbs on your Wi-Fi, or add one manually with +.",
                        color = c.inkSoft,
                        fontSize = 12.5.sp,
                    )
                }
            }
        } else if (state.isMultiRoom) {
            rooms.forEachIndexed { roomIdx, room ->
                val roomName = room.name
                val roomKey = roomName.lowercase()
                item(key = "room_hdr_$roomKey") {
                    val (roomGlyph, _) = remember(roomName, roomIdx) { roomVisualFor(roomName, roomIdx) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp, end = 4.dp, top = if (roomIdx > 0) 6.dp else 0.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            WickIcon(
                                glyph = roomGlyph,
                                tint = if (room.isOn) c.amber.accent else c.inkMuted,
                                size = 15.dp,
                            )
                            Text(
                                text = roomName.uppercase(),
                                color = c.inkMuted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = 0.9.sp,
                            )
                        }
                        Text(
                            text = if (room.isOn) "Turn off" else "Turn on",
                            color = if (room.isOn) c.amber.accent else c.inkMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(CircleShape)
                                .springPressable { onToggleRoomPower(roomName) }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                items(
                    items = room.devices,
                    key = { "dev_${it.id}" },
                ) { device ->
                    val deviceId = device.id
                    DeviceDimmerCard(
                        device = device,
                        showRoomInSubtitle = false,
                        onTogglePower = { onToggleDevice(deviceId) },
                        onScrubBrightness = { pct -> onScrubDeviceBrightness(deviceId, pct) },
                    )
                }
            }
        } else {
            items(
                items = placeDevices,
                key = { "dev_${it.id}" },
            ) { device ->
                val deviceId = device.id
                DeviceDimmerCard(
                    device = device,
                    showRoomInSubtitle = true,
                    onTogglePower = { onToggleDevice(deviceId) },
                    onScrubBrightness = { pct -> onScrubDeviceBrightness(deviceId, pct) },
                )
            }
        }

        // Single Friendly Local Discovery CTA
        item(key = "devices_scan_cta") {
            PrimaryActionPill(
                label = if (state.isScanning) "Searching Wi-Fi…" else "Find nearby lights",
                glyph = WickGlyph.WIFI,
                enabled = !state.isScanning,
                onClick = onScanNearby,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        // Grouped Utility Section (matches SettingsScreen visual hierarchy)
        item(key = "devices_connection_keys") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "CONNECTION & KEYS",
                    color = c.inkMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.9.sp,
                    modifier = Modifier.padding(start = 6.dp),
                )
                val shape = RoundedCornerShape(22.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(c.card)
                        .border(1.dp, c.cardBorder, shape),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(c.sky.accent.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            WickIcon(WickGlyph.DEVICES, c.sky.accent, size = 16.dp)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Away from home", color = c.ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            Text("Control lights off local Wi-Fi", color = c.inkMuted, fontSize = 11.5.sp)
                        }
                        SemanticSwitch(
                            checked = state.settings.awayCloudRelay,
                            activeColor = Color(0xFF10B981),
                            onCheckedChange = { onToggleAwayRelay() },
                        )
                    }

                    HorizontalDivider(
                        color = c.cardBorder.copy(alpha = 0.65f),
                        thickness = 1.dp,
                        modifier = Modifier.padding(start = 58.dp, end = 14.dp),
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .springPressable { showNetSheet = true }
                            .padding(horizontal = 14.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(c.amber.accent.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            WickIcon(WickGlyph.KEY, c.amber.accent, size = 16.dp)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Device settings & IPs", color = c.ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            val count = state.placeDevices.size
                            Text(
                                text = when (count) {
                                    0 -> "No devices configured yet"
                                    1 -> "1 device ready on Wi-Fi"
                                    else -> "$count devices ready on Wi-Fi"
                                },
                                color = c.inkMuted,
                                fontSize = 11.5.sp,
                            )
                        }
                        WickIcon(WickGlyph.CHEVRON, c.inkMuted, size = 14.dp)
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddDeviceDialog(
            activePlaceId = state.activePlace.id,
            onDismiss = { showAddDialog = false },
            onAdd = { dev ->
                onAddDevice(dev)
                showAddDialog = false
            },
        )
    }

    if (showNetSheet) {
        LocalKeysDialog(
            devices = state.placeDevices,
            onDismiss = { showNetSheet = false },
            onBlink = onBlinkDevice,
            onSave = { id, ip, devId, key, room, name ->
                onUpdateNetwork(id, ip, devId, key, room, name)
                showNetSheet = false
            },
            onRemove = { id ->
                onRemoveDevice(id)
                showNetSheet = false
            },
        )
    }
}

@Composable
private fun AddDeviceDialog(
    activePlaceId: String,
    onDismiss: () -> Unit,
    onAdd: (LightDevice) -> Unit,
) {
    val c = wickColors
    var name by remember { mutableStateOf("Desk lamp") }
    var room by remember { mutableStateOf("Bedroom") }
    var ip by remember { mutableStateOf("192.168.1.40") }
    var isBardi by remember { mutableStateOf(false) }
    var selectedForm by remember { mutableStateOf(LampForm.BEDSIDE_LAMP) }
    var tuyaId by remember { mutableStateOf("") }
    var tuyaKey by remember { mutableStateOf("") }

    WickBottomSheet(
        title = "Add device",
        subtitle = "Connect directly over local Wi-Fi",
        onDismiss = onDismiss,
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                WickSheetButton(
                    label = "Cancel",
                    primary = false,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                WickSheetButton(
                    label = "Add device",
                    onClick = {
                        val capability = if (selectedForm == LampForm.SMART_PLUG) {
                            DeviceCapability.SMART_PLUG
                        } else {
                            DeviceCapability.LIGHT_RGBTW
                        }
                        onAdd(
                            LightDevice(
                                id = UUID.randomUUID().toString(),
                                name = name.ifBlank { "Light" },
                                room = room.trim().ifBlank { "Bedroom" },
                                brand = if (isBardi) "Bardi" else "WiZ",
                                protocol = if (isBardi) ProtocolKind.BARDI_TUYA_TCP else ProtocolKind.WIZ_UDP,
                                form = selectedForm,
                                ipAddress = ip.trim(),
                                placeId = activePlaceId,
                                capability = capability,
                                tuyaDeviceId = tuyaId.trim(),
                                tuyaLocalKey = tuyaKey.trim(),
                            ),
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        },
    ) {
        Text("Protocol", color = c.inkSoft, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        WickChoiceRow(
            options = AddDeviceProtocolOptions,
            selected = isBardi,
            onSelect = { isBardi = it },
        )
        Text("Fixture type", color = c.inkSoft, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        WickChoiceRow(
            options = AddDeviceFormOptions,
            selected = selectedForm,
            onSelect = { selectedForm = it },
        )
        WickTextField(value = name, onValueChange = { name = it }, label = "Name", placeholder = "Desk lamp")
        WickTextField(value = room, onValueChange = { room = it }, label = "Room", placeholder = "Bedroom")
        WickTextField(value = ip, onValueChange = { ip = it }, label = "Local IP", placeholder = "192.168.1.40")
        if (isBardi) {
            WickTextField(value = tuyaId, onValueChange = { tuyaId = it }, label = "Tuya Device ID")
            WickTextField(value = tuyaKey, onValueChange = { tuyaKey = it }, label = "Tuya localKey (16 chars)")
        }
    }
}

@Composable
private fun LocalKeysDialog(
    devices: List<LightDevice>,
    onDismiss: () -> Unit,
    onBlink: (String) -> Unit,
    onSave: (String, String, String, String, String, String) -> Unit,
    onRemove: (String) -> Unit,
) {
    val c = wickColors
    if (devices.isEmpty()) {
        WickBottomSheet(
            title = "Device settings",
            subtitle = "No devices saved yet",
            onDismiss = onDismiss,
        ) {
            Text(
                text = "Tap Find nearby lights or + to add a lamp first.",
                color = c.inkSoft,
                fontSize = 13.5.sp,
            )
            WickSheetButton(
                label = "Close",
                primary = false,
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        return
    }

    var selected by remember(devices) { mutableStateOf(devices.first()) }
    var name by remember(selected) { mutableStateOf(selected.name) }
    var room by remember(selected) { mutableStateOf(selected.room) }
    var ip by remember(selected) { mutableStateOf(selected.ipAddress) }
    var tuyaId by remember(selected) { mutableStateOf(selected.tuyaDeviceId) }
    var tuyaKey by remember(selected) { mutableStateOf(selected.tuyaLocalKey) }

    WickBottomSheet(
        title = "Device settings",
        subtitle = if (selected.protocol == ProtocolKind.WIZ_UDP) {
            "WiZ Local UDP 38899 (no key needed)"
        } else {
            "Bardi / Tuya Local TCP 6668 (v${selected.tuyaVersion})"
        },
        onDismiss = onDismiss,
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                WickSheetButton(
                    label = "Remove",
                    destructive = true,
                    onClick = { onRemove(selected.id) },
                    modifier = Modifier.weight(1f),
                )
                WickSheetButton(
                    label = "Save",
                    onClick = {
                        onSave(
                            selected.id,
                            ip,
                            tuyaId,
                            tuyaKey,
                            room.trim().ifBlank { "Bedroom" },
                            name.trim().ifBlank { selected.name },
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        },
    ) {
        if (devices.size in 2..3) {
            val options = remember(devices) { devices.map { it.name to it } }
            WickChoiceRow(
                options = options,
                selected = selected,
                onSelect = { selected = it },
            )
        } else if (devices.size > 3) {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(devices, key = { it.id }) { device ->
                    val isSelected = device.id == selected.id
                    Box(
                        modifier = Modifier
                            .height(36.dp)
                            .clip(CircleShape)
                            .background(if (isSelected) c.amber.container else c.chip)
                            .border(
                                width = 1.dp,
                                color = if (isSelected) c.amber.accent else c.chipBorder,
                                shape = CircleShape,
                            )
                            .springPressable { selected = device }
                            .padding(horizontal = 13.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = device.name,
                            color = if (isSelected) c.amber.accent else c.inkSoft,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        // Hardware info strip (capability, firmware, Wi-Fi RSSI) + 1-tap Blink / Identify
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(if (c.isDark) Color(0xFF171D2D) else c.chip)
                .border(1.dp, c.chipBorder, RoundedCornerShape(16.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f).padding(end = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val hwLine = buildList {
                    add(selected.capabilityLabel)
                    if (selected.firmwareVersion.isNotBlank()) add("FW ${selected.firmwareVersion}")
                }.joinToString(", ")
                Text(
                    text = hwLine,
                    color = c.ink,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val metaParts = buildList {
                    selected.signalQualityLabel?.let { add("Wi-Fi $it") }
                    if (selected.macAddress.isNotBlank()) add("MAC ${selected.macAddress.takeLast(6).uppercase()}")
                    if (selected.supportsKelvin) add("${selected.minKelvin}-${selected.maxKelvin} K")
                }
                if (metaParts.isNotEmpty()) {
                    Text(
                        text = metaParts.joinToString(", "),
                        color = c.inkSoft,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (selected.protocol == ProtocolKind.WIZ_UDP) {
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(CircleShape)
                        .background(c.amber.container)
                        .border(1.dp, c.amber.border, CircleShape)
                        .springPressable { onBlink(selected.id) }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Blink",
                        color = c.amber.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                    )
                }
            }
        }
        WickTextField(value = name, onValueChange = { name = it }, label = "Name")
        WickTextField(value = room, onValueChange = { room = it }, label = "Room")
        WickTextField(value = ip, onValueChange = { ip = it }, label = "IP address")
        if (selected.protocol == ProtocolKind.BARDI_TUYA_TCP) {
            WickTextField(value = tuyaId, onValueChange = { tuyaId = it }, label = "Tuya Device ID")
            WickTextField(value = tuyaKey, onValueChange = { tuyaKey = it }, label = "Tuya localKey")
        }
    }
}
