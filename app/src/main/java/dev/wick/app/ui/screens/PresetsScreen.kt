package dev.wick.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.wick.app.R
import dev.wick.app.domain.CustomMood
import dev.wick.app.domain.RoomState
import dev.wick.app.domain.SceneCategory
import dev.wick.app.domain.ScenePreset
import dev.wick.app.ui.components.CustomMoodPhotoCard
import dev.wick.app.ui.components.GlassCircleButton
import dev.wick.app.ui.components.SaveCustomMoodSheet
import dev.wick.app.ui.components.WickGlyph
import dev.wick.app.ui.components.WickIcon
import dev.wick.app.ui.components.WickSegmentedBar
import dev.wick.app.ui.components.WickSegmentedStyle
import dev.wick.app.ui.components.springPressable
import dev.wick.app.ui.theme.Feel
import dev.wick.app.ui.theme.rememberFeel
import dev.wick.app.ui.theme.wickColors
import kotlin.math.roundToInt

private val PresetCategoryFilters: List<Pair<String, SceneCategory?>> = listOf(
    "All" to null,
    "Daily" to SceneCategory.DAILY,
    "Relax" to SceneCategory.RELAX,
    "Vibe" to SceneCategory.VIBE,
)

private val DailyPresetRows: List<List<ScenePreset>> = ScenePreset.DailyModes.chunked(2)
private val RelaxPresetRows: List<List<ScenePreset>> = ScenePreset.RelaxModes.chunked(2)
private val VibePresetRows: List<List<ScenePreset>> = ScenePreset.VibeModes.chunked(2)

private fun presetRowsFor(category: SceneCategory): List<List<ScenePreset>> = when (category) {
    SceneCategory.DAILY -> DailyPresetRows
    SceneCategory.RELAX -> RelaxPresetRows
    SceneCategory.VIBE -> VibePresetRows
}

private val PresetCardShape = RoundedCornerShape(20.dp)
private val PresetPhotoColorFilter = ColorFilter.colorMatrix(
    ColorMatrix().apply { setToSaturation(1.12f) },
)
private val PresetPhotoScrim = Brush.verticalGradient(
    colorStops = arrayOf(
        0.0f to Color.Transparent,
        0.48f to Color.Transparent,
        0.74f to Color(0x52080A12),
        1.0f to Color(0xCC080A12),
    ),
)
private val PresetInactiveBorderBrush = Brush.verticalGradient(
    listOf(Color(0x38FFFFFF), Color(0x0AFFFFFF)),
)

@Composable
fun PresetsScreen(
    state: RoomState,
    onTogglePower: () -> Unit,
    onSelectScene: (ScenePreset) -> Unit,
    onSpeedChange: (Int) -> Unit,
    onSaveCustomMood: (String, Int, Int, Triple<Int, Int, Int>?, String?, String?) -> Unit,
    onApplyCustomMood: (CustomMood) -> Unit,
    onRemoveCustomMood: (String) -> Unit,
) {
    val c = wickColors
    val feel = rememberFeel()
    var selectedFilter by remember { mutableStateOf<SceneCategory?>(null) } // null = All
    var showSaveDialog by remember { mutableStateOf(false) }

    val activeLabel = when {
        !state.displayPower -> "${state.roomName} is off"
        state.activeScene != null -> "${state.roomName}, ${state.activeScene.label}"
        state.displayRgb != null -> "${state.roomName}, Color ${state.displayBrightness}%"
        else -> "${state.roomName}, ${state.displayKelvin} K at ${state.displayBrightness}%"
    }

    val customMoodRows = remember(state.customMoods) { state.customMoods.chunked(2) }
    val visibleCategories = remember(selectedFilter) {
        if (selectedFilter == null) SceneCategory.entries else listOf(selectedFilter!!)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header
        item(key = "presets_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Presets",
                        color = c.ink,
                        fontSize = 28.sp,
                        lineHeight = 32.sp,
                        fontWeight = FontWeight.ExtraBold,
                    )
                    Text(
                        text = activeLabel,
                        color = c.inkSoft,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                GlassCircleButton(
                    glyph = WickGlyph.POWER,
                    contentDescription = "Toggle power",
                    size = 46.dp,
                    containerColor = if (state.displayPower) c.powerOnBg else c.powerOffBg,
                    iconTint = if (state.displayPower) c.powerOnInk else c.powerOffInk,
                    onClick = onTogglePower,
                )
            }
        }

        // Direct-drag Segmented Category Filter Track: All · Daily · Relax · Vibe
        item(key = "presets_filter_bar") {
            WickSegmentedBar(
                options = PresetCategoryFilters,
                selected = selectedFilter,
                onSelect = { selectedFilter = it },
                style = WickSegmentedStyle.AMBER,
                height = 42.dp,
            )
        }

        // Dynamic Speed Card (shown when a dynamic preset like Fireplace or Party is active)
        item(key = "presets_dynamic_speed") {
            AnimatedVisibility(visible = state.displayPower && state.activeScene?.isDynamic == true) {
                val shape = RoundedCornerShape(22.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(c.card)
                        .border(1.dp, c.amber.border, shape)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${state.activeScene?.label.orEmpty()} speed",
                            color = c.inkSoft,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "${state.dynamicSpeed}%",
                            color = c.ink,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                    }
                    Slider(
                        value = state.dynamicSpeed.toFloat(),
                        onValueChange = {
                            val stepped = it.roundToInt().coerceIn(10, 200)
                            if (stepped % 10 == 0 && stepped != state.dynamicSpeed) {
                                feel(Feel.TICK)
                            }
                            onSpeedChange(stepped)
                        },
                        valueRange = 10f..200f,
                        modifier = Modifier.fillMaxWidth(),
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = c.amber.accent,
                            inactiveTrackColor = c.track,
                        ),
                    )
                }
            }
        }

        // Virtualized Photographic Preset Cards (only visible rows compose & decode WebPs)
        visibleCategories.forEachIndexed { catIdx, cat ->
            if (selectedFilter == null) {
                item(key = "preset_cat_${cat.name}") {
                    Text(
                        text = cat.label,
                        color = c.inkSoft,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .animateItem()
                            .padding(start = 2.dp, top = if (catIdx > 0) 4.dp else 0.dp),
                    )
                }
            }
            val rows = presetRowsFor(cat)
            items(
                items = rows,
                key = { pair -> "preset_row_${cat.name}_${pair.first().id}" },
            ) { pair ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    pair.forEach { preset ->
                        PresetPhotoCard(
                            preset = preset,
                            isActive = state.displayPower && state.activeScene == preset,
                            onClick = {
                                feel(Feel.TICK)
                                onSelectScene(preset)
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (pair.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }

        // Saved Moods Section Header
        item(key = "saved_moods_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, start = 2.dp, end = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Saved Moods",
                    color = c.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.ExtraBold,
                )
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(c.chip)
                        .border(1.dp, c.chipBorder, CircleShape)
                        .springPressable {
                            feel(Feel.TICK)
                            showSaveDialog = true
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    WickIcon(WickGlyph.PLUS, c.ink, size = 12.dp)
                    Text(
                        text = "Save current",
                        color = c.ink,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        // Virtualized Custom Saved Moods (only visible rows compose & decode covers)
        if (customMoodRows.isEmpty()) {
            item(key = "saved_moods_empty") {
                val shape = RoundedCornerShape(22.dp)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(c.card)
                        .border(1.dp, c.cardBorder, shape)
                        .padding(16.dp),
                ) {
                    Text(
                        text = "Tune your light and tap Save current to keep a personal photo mood card here.",
                        color = c.inkMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
            }
        } else {
            items(
                items = customMoodRows,
                key = { pair -> "mood_row_${pair.first().id}" },
            ) { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    pair.forEach { mood ->
                        val moodId = mood.id
                        val active = state.displayPower &&
                            state.activeScene == null &&
                            state.displayBrightness == mood.brightness &&
                            state.displayRgb == mood.rgb &&
                            (mood.rgb != null || state.displayKelvin == mood.kelvin)
                        CustomMoodPhotoCard(
                            mood = mood,
                            isActive = active,
                            onClick = {
                                feel(Feel.TICK)
                                onApplyCustomMood(mood)
                            },
                            onRemove = { onRemoveCustomMood(moodId) },
                            height = 104.dp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (pair.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }

    if (showSaveDialog) {
        SaveCustomMoodSheet(
            brightness = state.displayBrightness,
            kelvin = state.displayKelvin,
            rgb = state.displayRgb,
            onSave = { name, moodBrightness, moodKelvin, moodRgb, coverPresetId, coverImageFile ->
                onSaveCustomMood(name, moodBrightness, moodKelvin, moodRgb, coverPresetId, coverImageFile)
                showSaveDialog = false
            },
            onDismiss = { showSaveDialog = false },
        )
    }
}

@Composable
internal fun PresetPhotoCard(
    preset: ScenePreset,
    isActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = wickColors
    val tileShape = PresetCardShape
    Box(
        modifier = modifier
            .height(112.dp)
            .clip(tileShape)
            .springPressable(isCard = true, onClick = onClick),
    ) {
        Image(
            painter = painterResource(id = presetPhotoRes(preset)),
            contentDescription = preset.label,
            contentScale = ContentScale.Crop,
            colorFilter = PresetPhotoColorFilter,
            modifier = Modifier.fillMaxSize(),
        )
        // Crystal-clear top half; feathered dark scrim strictly behind bottom text
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(PresetPhotoScrim),
        )
        // Subtle top specular glass rim
        Box(
            modifier = Modifier
                .fillMaxSize()
                .border(
                    width = if (isActive) 2.dp else 1.dp,
                    brush = if (isActive) {
                        Brush.linearGradient(listOf(c.powerOnBg, Color(0xFFFDE68A)))
                    } else {
                        PresetInactiveBorderBrush
                    },
                    shape = tileShape,
                ),
        )
        if (isActive || preset.isDynamic) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp)
                    .clip(CircleShape)
                    .background(if (isActive) c.powerOnBg else Color(0x880B0E17))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text(
                    text = if (isActive) "ON" else "LIVE",
                    color = if (isActive) Color(0xFF0B0E17) else Color(0xFFFDE68A),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.ExtraBold,
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = preset.label,
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = preset.subtitle,
                color = Color(0xFFD6DFEE),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

internal fun presetPhotoRes(preset: ScenePreset): Int = when (preset) {
    ScenePreset.WAKE_UP -> R.drawable.bg_preset_wakeup
    ScenePreset.FOCUS -> R.drawable.bg_preset_focus
    ScenePreset.READING -> R.drawable.bg_preset_reading
    ScenePreset.BRIGHT, ScenePreset.DAY -> R.drawable.bg_preset_bright
    ScenePreset.RELAX, ScenePreset.EVENING -> R.drawable.bg_preset_relax
    ScenePreset.COZY -> R.drawable.bg_preset_cozy
    ScenePreset.WIND_DOWN, ScenePreset.SUNSET -> R.drawable.bg_preset_winddown
    ScenePreset.BEDTIME, ScenePreset.NIGHT -> R.drawable.bg_preset_bedtime
    ScenePreset.DEEP_RED -> R.drawable.bg_preset_deepred
    ScenePreset.MOVIE -> R.drawable.bg_preset_movie
    ScenePreset.GAMING -> R.drawable.bg_preset_gaming
    ScenePreset.SPA, ScenePreset.OCEAN -> R.drawable.bg_preset_spa
    ScenePreset.TOKYO -> R.drawable.bg_preset_tokyo
    ScenePreset.CANDLELIGHT -> R.drawable.bg_preset_candlelight
    ScenePreset.FIREPLACE -> R.drawable.bg_preset_fireplace
    ScenePreset.PARTY -> R.drawable.bg_preset_party
}
