package com.reaream.app.ui.stream

import android.Manifest
import android.location.Location
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.reaream.app.data.LocationAccess
import com.reaream.app.data.model.ClockWidgetConfig
import com.reaream.app.data.model.LocationWidgetConfig
import com.reaream.app.data.model.WidgetSettings
import com.reaream.app.streaming.MAP_WIDGET_BORDER_DP
import com.reaream.app.streaming.MAP_WIDGET_CORNER_DP
import com.reaream.app.streaming.TEXT_WIDGET_CORNER_DP
import com.reaream.app.streaming.TEXT_WIDGET_LINE_HEIGHT
import com.reaream.app.streaming.TEXT_WIDGET_PADDING_X_DP
import com.reaream.app.streaming.TEXT_WIDGET_PADDING_Y_DP
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.roundToInt

@Composable
fun WidgetOverlay(
    widgetSettings: WidgetSettings,
    currentLocation: Location?,
    currentAddress: String?,
    modifier: Modifier = Modifier,
    speedKmh: Float = 0f,
    mapBitmap: android.graphics.Bitmap? = null,
    locationAccess: LocationAccess = LocationAccess.PRECISE,
    isEditMode: Boolean = false,
    landscapeLayout: Boolean = false,
    /** Density for the edit buttons, which keep their size when the widgets are drawn scaled. */
    controlsDensity: Density = LocalDensity.current,
    onUpdateWidgets: ((WidgetSettings) -> Unit)? = null,
    onRecheckPermission: (() -> Unit)? = null,
) {
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    // Use updatedState so lambdas always see latest widgetSettings
    val currentWidgets by rememberUpdatedState(widgetSettings)
    // Edit controls of neighbouring widgets overlap, so only the widget touched last shows them.
    var selectedWidget by remember { mutableStateOf<EditableWidget?>(null) }
    LaunchedEffect(isEditMode) { if (!isEditMode) selectedWidget = null }
    // Where each widget is, so a selected widget's buttons can keep off the others.
    val widgetBounds = remember { mutableStateMapOf<EditableWidget, IntRect>() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            // A tap outside every widget hides the controls, which can cover a neighbouring widget.
            .then(if (isEditMode) Modifier.pointerInput(Unit) { detectTapGestures { selectedWidget = null } } else Modifier),
    ) {
        if (containerSize.width == 0 || containerSize.height == 0) return@Box

        if (widgetSettings.mapWidget.enabled && mapBitmap != null) {
            DraggableWidget(
                x = widgetSettings.mapWidget.xFor(landscapeLayout),
                y = widgetSettings.mapWidget.yFor(landscapeLayout),
                fontSize = widgetSettings.mapWidget.sizeDp,
                containerSize = containerSize,
                controlsDensity = controlsDensity,
                isEditMode = isEditMode,
                selected = selectedWidget == EditableWidget.MAP,
                obstacles = widgetBounds.filterKeys { it != EditableWidget.MAP }.values.toList(),
                onBounds = { if (it == null) widgetBounds.remove(EditableWidget.MAP) else widgetBounds[EditableWidget.MAP] = it },
                onSelect = { selectedWidget = EditableWidget.MAP },
                minSize = 60,
                maxSize = 400,
                sizeStep = 10,
                onPositionChange = { newX, newY ->
                    val w = currentWidgets
                    onUpdateWidgets?.invoke(w.copy(mapWidget = w.mapWidget.withPosition(landscapeLayout, newX, newY)))
                },
                onFontSizeChange = { newSize ->
                    val w = currentWidgets
                    onUpdateWidgets?.invoke(w.copy(mapWidget = w.mapWidget.copy(sizeDp = newSize.coerceIn(60, 400))))
                },
                extraEditContent = if (isEditMode) {
                    {
                        val mapConfig = currentWidgets.mapWidget
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(bottom = 4.dp),
                        ) {
                            SizeButton(icon = Icons.Filled.ZoomOut) {
                                if (mapConfig.zoom > 10) {
                                    val w = currentWidgets
                                    onUpdateWidgets?.invoke(w.copy(mapWidget = w.mapWidget.copy(zoom = w.mapWidget.zoom - 1)))
                                }
                            }
                            Text(
                                text = "z${mapConfig.zoom}",
                                color = Color.White,
                                fontSize = 10.sp,
                                modifier = Modifier
                                    .background(Color(0x80000000), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                            SizeButton(icon = Icons.Filled.ZoomIn) {
                                if (mapConfig.zoom < 18) {
                                    val w = currentWidgets
                                    onUpdateWidgets?.invoke(w.copy(mapWidget = w.mapWidget.copy(zoom = w.mapWidget.zoom + 1)))
                                }
                            }
                        }
                    }
                } else null,
            ) {
                MapWidgetView(bitmap = mapBitmap, sizeDp = widgetSettings.mapWidget.sizeDp)
            }
        }

        if (widgetSettings.clockWidget.enabled) {
            DraggableWidget(
                x = widgetSettings.clockWidget.xFor(landscapeLayout),
                y = widgetSettings.clockWidget.yFor(landscapeLayout),
                fontSize = widgetSettings.clockWidget.fontSize,
                containerSize = containerSize,
                controlsDensity = controlsDensity,
                isEditMode = isEditMode,
                selected = selectedWidget == EditableWidget.CLOCK,
                obstacles = widgetBounds.filterKeys { it != EditableWidget.CLOCK }.values.toList(),
                onBounds = { if (it == null) widgetBounds.remove(EditableWidget.CLOCK) else widgetBounds[EditableWidget.CLOCK] = it },
                onSelect = { selectedWidget = EditableWidget.CLOCK },
                onPositionChange = { newX, newY ->
                    val w = currentWidgets
                    onUpdateWidgets?.invoke(w.copy(clockWidget = w.clockWidget.withPosition(landscapeLayout, newX, newY)))
                },
                onFontSizeChange = { newSize ->
                    val w = currentWidgets
                    onUpdateWidgets?.invoke(w.copy(clockWidget = w.clockWidget.copy(fontSize = newSize)))
                },
            ) {
                ClockContent(format = widgetSettings.clockWidget.format.pattern, fontSize = widgetSettings.clockWidget.fontSize)
            }
        }

        if (widgetSettings.locationWidget.enabled) {
            val text = when {
                currentAddress != null -> currentAddress
                currentLocation != null -> String.format(
                    Locale.US, "%.4f, %.4f", currentLocation.latitude, currentLocation.longitude
                )
                else -> null
            }

            if (text != null) {
                DraggableWidget(
                    x = widgetSettings.locationWidget.xFor(landscapeLayout),
                    y = widgetSettings.locationWidget.yFor(landscapeLayout),
                    fontSize = widgetSettings.locationWidget.fontSize,
                    containerSize = containerSize,
                controlsDensity = controlsDensity,
                    isEditMode = isEditMode,
                    selected = selectedWidget == EditableWidget.LOCATION,
                    obstacles = widgetBounds.filterKeys { it != EditableWidget.LOCATION }.values.toList(),
                    onBounds = { if (it == null) widgetBounds.remove(EditableWidget.LOCATION) else widgetBounds[EditableWidget.LOCATION] = it },
                    onSelect = { selectedWidget = EditableWidget.LOCATION },
                    onPositionChange = { newX, newY ->
                        val w = currentWidgets
                        onUpdateWidgets?.invoke(w.copy(locationWidget = w.locationWidget.withPosition(landscapeLayout, newX, newY)))
                    },
                    onFontSizeChange = { newSize ->
                        val w = currentWidgets
                        onUpdateWidgets?.invoke(w.copy(locationWidget = w.locationWidget.copy(fontSize = newSize)))
                    },
                ) {
                    WidgetBadge(text = text, fontSize = widgetSettings.locationWidget.fontSize)
                }
            }
        }

        if (widgetSettings.speedWidget.enabled && speedKmh >= 0f) {
            val speedConfig = widgetSettings.speedWidget
            val value = if (speedConfig.unit == com.reaream.app.data.model.SpeedUnit.MPH) speedKmh * 0.621371f else speedKmh
            val text = String.format(Locale.US, "%.0f %s", value, speedConfig.unit.label)

            DraggableWidget(
                x = speedConfig.xFor(landscapeLayout),
                y = speedConfig.yFor(landscapeLayout),
                fontSize = speedConfig.fontSize,
                containerSize = containerSize,
                controlsDensity = controlsDensity,
                isEditMode = isEditMode,
                selected = selectedWidget == EditableWidget.SPEED,
                obstacles = widgetBounds.filterKeys { it != EditableWidget.SPEED }.values.toList(),
                onBounds = { if (it == null) widgetBounds.remove(EditableWidget.SPEED) else widgetBounds[EditableWidget.SPEED] = it },
                onSelect = { selectedWidget = EditableWidget.SPEED },
                onPositionChange = { newX, newY ->
                    val w = currentWidgets
                    onUpdateWidgets?.invoke(w.copy(speedWidget = w.speedWidget.withPosition(landscapeLayout, newX, newY)))
                },
                onFontSizeChange = { newSize ->
                    val w = currentWidgets
                    onUpdateWidgets?.invoke(w.copy(speedWidget = w.speedWidget.copy(fontSize = newSize)))
                },
            ) {
                WidgetBadge(text = text, fontSize = speedConfig.fontSize)
            }
        }

        val banner = if (isEditMode) null else locationBanner(locationAccess, widgetSettings)
        if (banner != null) {
            LocationPermissionBanner(
                banner = banner,
                onPermissionResult = { onRecheckPermission?.invoke() },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

internal enum class LocationBanner(val text: String) {
    PERMISSION_NEEDED("⚠ タップして位置情報の権限を許可"),
    SPEED_NEEDS_PRECISE("⚠ 位置情報が「おおよそ」のため速度を測れません。タップして「正確」を許可"),
}

/** The warning to show for the granted location access, or null when the enabled widgets work with it. */
internal fun locationBanner(access: LocationAccess, widgets: WidgetSettings): LocationBanner? {
    val usesLocation = widgets.locationWidget.enabled || widgets.speedWidget.enabled || widgets.mapWidget.enabled
    return when {
        !usesLocation -> null
        access == LocationAccess.DENIED -> LocationBanner.PERMISSION_NEEDED
        // Approximate fixes are kilometres off and rare; they place the map but cannot measure speed.
        access == LocationAccess.APPROXIMATE && widgets.speedWidget.enabled -> LocationBanner.SPEED_NEEDS_PRECISE
        else -> null
    }
}

@OptIn(ExperimentalPermissionsApi::class)
@Composable
private fun LocationPermissionBanner(
    banner: LocationBanner,
    onPermissionResult: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val permissionsState = rememberMultiplePermissionsState(
        listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    ) { onPermissionResult() }

    Text(
        text = banner.text,
        color = Color(0xFFFFC107),
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        modifier = modifier
            .padding(bottom = 120.dp)
            .clickable { permissionsState.launchMultiplePermissionRequest() }
            .background(Color(0xCC000000), RoundedCornerShape(6.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

private enum class EditableWidget { MAP, CLOCK, LOCATION, SPEED }

@Composable
private fun DraggableWidget(
    x: Float,
    y: Float,
    fontSize: Int,
    containerSize: IntSize,
    isEditMode: Boolean,
    selected: Boolean,
    obstacles: List<IntRect>,
    onBounds: (IntRect?) -> Unit,
    onSelect: () -> Unit,
    onPositionChange: (Float, Float) -> Unit,
    onFontSizeChange: (Int) -> Unit,
    minSize: Int = 8,
    maxSize: Int = 60,
    sizeStep: Int = 2,
    controlsDensity: Density = LocalDensity.current,
    extraEditContent: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    var widgetSize by remember { mutableStateOf(IntSize.Zero) }
    var offsetX by remember { mutableFloatStateOf(x * containerSize.width) }
    var offsetY by remember { mutableFloatStateOf(y * containerSize.height) }
    var isDragging by remember { mutableStateOf(false) }
    val currentOnSelect by rememberUpdatedState(onSelect)
    // The drag handler outlives a rotation in edit mode, so it must read the current size and orientation.
    val currentContainerSize by rememberUpdatedState(containerSize)
    val currentOnPositionChange by rememberUpdatedState(onPositionChange)
    val showControls = isEditMode && selected

    // Sync from external state changes (e.g. reset), but not during drag
    LaunchedEffect(x, y, containerSize) {
        if (!isDragging) {
            offsetX = x * containerSize.width
            offsetY = y * containerSize.height
        }
    }

    // Clamp to prevent overflow on initial layout
    val clampedX = offsetX.coerceIn(0f, (containerSize.width - widgetSize.width).coerceAtLeast(0).toFloat())
    val clampedY = offsetY.coerceIn(0f, (containerSize.height - widgetSize.height).coerceAtLeast(0).toFloat())

    Box(
        modifier = Modifier
            // On top, so the controls win over a neighbour's outline they reach into.
            .zIndex(if (showControls) 1f else 0f)
            .offset { IntOffset(clampedX.roundToInt(), clampedY.roundToInt()) }
            .onSizeChanged { widgetSize = it }
            .then(
                if (isEditMode) {
                    Modifier
                        .border(if (selected) 2.dp else 1.dp, Color(0xFFFFC107), RoundedCornerShape(6.dp))
                        .pointerInput(Unit) { detectTapGestures { currentOnSelect() } }
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = {
                                    isDragging = true
                                    currentOnSelect()
                                },
                                onDragEnd = { isDragging = false },
                                onDragCancel = { isDragging = false },
                            ) { change, dragAmount ->
                                change.consume()
                                val size = currentContainerSize
                                val maxX = (size.width - widgetSize.width).coerceAtLeast(0).toFloat()
                                val maxY = (size.height - widgetSize.height).coerceAtLeast(0).toFloat()
                                offsetX = (offsetX + dragAmount.x).coerceIn(0f, maxX)
                                offsetY = (offsetY + dragAmount.y).coerceIn(0f, maxY)
                                currentOnPositionChange(
                                    offsetX / size.width,
                                    offsetY / size.height,
                                )
                            }
                        }
                } else Modifier
            ),
    ) {
        content()
    }

    val currentOnBounds by rememberUpdatedState(onBounds)
    LaunchedEffect(clampedX, clampedY, widgetSize) {
        currentOnBounds(IntRect(IntOffset(clampedX.roundToInt(), clampedY.roundToInt()), widgetSize))
    }
    DisposableEffect(Unit) { onDispose { currentOnBounds(null) } }

    if (showControls) {
        var controlsSize by remember { mutableStateOf(IntSize.Zero) }
        val gap = with(controlsDensity) { 4.dp.roundToPx() }
        // The side chosen before a drag is kept during it, so the buttons do not jump around under the finger.
        val sideHeld = remember { intArrayOf(NO_SIDE) }
        val placement = editControlsPlacement(
            widgetX = clampedX.roundToInt(),
            widgetY = clampedY.roundToInt(),
            widget = widgetSize,
            controls = controlsSize,
            container = containerSize,
            gap = gap,
            obstacles = obstacles,
            keepSide = if (isDragging) sideHeld[0] else NO_SIDE,
        )
        // Until the buttons are measured every side looks free, and that guess must not be the side a drag keeps.
        if (controlsSize != IntSize.Zero) sideHeld[0] = placement.side
        val controlsOffset = placement.offset
        Box(
            modifier = Modifier
                .zIndex(2f)
                .offset { controlsOffset }
                .onSizeChanged { controlsSize = it }
                // A tap between the buttons must not reach the container, which would hide them.
                .pointerInput(Unit) { detectTapGestures { } },
        ) {
            // Finger-sized whatever scale the widgets are drawn at.
            CompositionLocalProvider(LocalDensity provides controlsDensity) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    extraEditContent?.invoke()
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SizeButton(icon = Icons.Filled.Remove) {
                            if (fontSize > minSize) onFontSizeChange(fontSize - sizeStep)
                        }
                        Text(
                            text = "${fontSize}",
                            color = Color.White,
                            fontSize = 10.sp,
                            modifier = Modifier
                                .background(Color(0x80000000), RoundedCornerShape(4.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                        SizeButton(icon = Icons.Filled.Add) {
                            if (fontSize < maxSize) onFontSizeChange(fontSize + sizeStep)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Where a selected widget's edit controls go: next to the widget (under, above, left, right, in that order),
 * inside the container where they can be tapped, and off the other widgets when one of the sides allows it.
 */
internal fun editControlsOffset(
    widgetX: Int,
    widgetY: Int,
    widget: IntSize,
    controls: IntSize,
    container: IntSize,
    gap: Int,
    obstacles: List<IntRect> = emptyList(),
): IntOffset = editControlsPlacement(widgetX, widgetY, widget, controls, container, gap, obstacles).offset

internal const val NO_SIDE = -1

/** [side] is the index of the side taken (under, above, left, right), or [NO_SIDE] when none had room. */
internal data class EditControlsPlacement(val side: Int, val offset: IntOffset)

/** As [editControlsOffset]; [keepSide] is taken again while it still has room, whatever it covers. */
internal fun editControlsPlacement(
    widgetX: Int,
    widgetY: Int,
    widget: IntSize,
    controls: IntSize,
    container: IntSize,
    gap: Int,
    obstacles: List<IntRect> = emptyList(),
    keepSide: Int = NO_SIDE,
): EditControlsPlacement {
    val maxX = (container.width - controls.width).coerceAtLeast(0)
    val maxY = (container.height - controls.height).coerceAtLeast(0)
    val centredX = (widgetX + (widget.width - controls.width) / 2).coerceIn(0, maxX)
    val centredY = (widgetY + (widget.height - controls.height) / 2).coerceIn(0, maxY)
    val fitsContainer = controls.width <= container.width && controls.height <= container.height
    val candidates = listOf(
        IntOffset(centredX, widgetY + widget.height + gap),
        IntOffset(centredX, widgetY - gap - controls.height),
        IntOffset(widgetX - gap - controls.width, centredY),
        IntOffset(widgetX + widget.width + gap, centredY),
    ).mapIndexed { side, offset -> EditControlsPlacement(side, offset) }
        .filter { fitsContainer && it.offset.x in 0..maxX && it.offset.y in 0..maxY }
    return candidates.firstOrNull { it.side == keepSide }
        ?: candidates.firstOrNull { c -> obstacles.none { it.overlaps(IntRect(c.offset, controls)) } }
        ?: candidates.firstOrNull()
        ?: EditControlsPlacement(NO_SIDE, IntOffset(centredX, maxY))
}

@Composable
private fun SizeButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
) {
    // A plain box: IconButton draws 48dp while taking 24dp of layout, so neighbours overlapped.
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(Color(0xCC000000))
            .clickable(onClick = onClick),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun ClockContent(format: String, fontSize: Int) {
    var time by remember { mutableStateOf("") }

    LaunchedEffect(format) {
        val sdf = SimpleDateFormat(format, Locale.getDefault())
        while (true) {
            time = sdf.format(Date())
            delay(1000)
        }
    }

    WidgetBadge(text = time, fontSize = fontSize)
}

@Composable
private fun WidgetBadge(text: String, fontSize: Int) {
    val lineHeight = (fontSize * TEXT_WIDGET_LINE_HEIGHT).sp
    // A fixed height: fallback fonts (Japanese addresses) make the text's own line taller than the stream draws it.
    val boxHeight = with(LocalDensity.current) { lineHeight.toDp() } + (TEXT_WIDGET_PADDING_Y_DP * 2).dp
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .background(Color(0xA0000000), RoundedCornerShape(TEXT_WIDGET_CORNER_DP.dp))
            .padding(horizontal = TEXT_WIDGET_PADDING_X_DP.dp)
            .height(boxHeight),
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = fontSize.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            lineHeight = lineHeight,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.wrapContentHeight(unbounded = true),
        )
    }
}

@Composable
private fun MapWidgetView(bitmap: android.graphics.Bitmap, sizeDp: Int) {
    val imageBitmap = remember(bitmap) {
        bitmap.asImageBitmap()
    }
    androidx.compose.foundation.Image(
        bitmap = imageBitmap,
        contentDescription = "Map",
        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(RoundedCornerShape(MAP_WIDGET_CORNER_DP.dp))
            .border(MAP_WIDGET_BORDER_DP.dp, Color.White, RoundedCornerShape(MAP_WIDGET_CORNER_DP.dp)),
    )
}
