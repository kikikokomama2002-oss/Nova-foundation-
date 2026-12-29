package com.example.skydiving

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.CloseFullscreen
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.NovaThemeExtras
import kotlin.math.sin

/**
 * Combined floating SKYDIVING indicator:
 *  A. Distinctive animated SKYDIVING MARK
 *  B. Visually connected NOVA RESPONSE AREA directly underneath
 *
 * Reusable both inside [SkydivingOverlayService] (drawn above other apps) and inside
 * [com.example.presentation.skydiving.SkydivingScreen] as an interactive live preview.
 */
@Composable
fun SkydivingFloatingIndicator(
    state: SkydivingOverlayState,
    onToggleResponse: () -> Unit,
    onToggleExpanded: () -> Unit,
    onDismissResponse: () -> Unit,
    onToggleMicOrInterrupt: () -> Unit,
    onTogglePauseResume: () -> Unit,
    onStopSession: () -> Unit,
    onApproveAuth: () -> Unit,
    onDenyAuth: () -> Unit,
    modifier: Modifier = Modifier,
    onDrag: ((dx: Float, dy: Float) -> Unit)? = null,
    centerAligned: Boolean = false
) {
    val accentColor by animateColorAsState(
        targetValue = markAccentColor(state.markState, state.verificationStatus),
        animationSpec = tween(260),
        label = "skydiving_accent"
    )

    Column(
        modifier = modifier,
        horizontalAlignment = if (centerAligned) Alignment.CenterHorizontally else Alignment.Start
    ) {
        SkydivingFloatingMark(
            markState = state.markState,
            accentColor = accentColor,
            onClick = onToggleResponse,
            onDrag = onDrag
        )

        AnimatedVisibility(
            visible = !state.isResponseDismissed && (
                state.sessionState.isRunning ||
                    state.responseText.isNotBlank() ||
                    state.pendingAuthorization != null
                ),
            enter = expandVertically(
                animationSpec = spring(dampingRatio = 0.8f, stiffness = 420f),
                expandFrom = Alignment.Top
            ) + fadeIn(tween(180)),
            exit = shrinkVertically(
                animationSpec = tween(180),
                shrinkTowards = Alignment.Top
            ) + fadeOut(tween(140))
        ) {
            Column(
                horizontalAlignment = if (centerAligned) Alignment.CenterHorizontally else Alignment.Start
            ) {
                // Visual stem linking the mark cleanly to NOVA's connected response area
                Box(
                    modifier = Modifier
                        .padding(start = if (centerAligned) 0.dp else 27.dp)
                        .width(2.dp)
                        .height(8.dp)
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    accentColor.copy(alpha = 0.85f),
                                    accentColor.copy(alpha = 0.25f)
                                )
                            )
                        )
                )

                SkydivingResponsePanel(
                    state = state,
                    accentColor = accentColor,
                    onToggleExpanded = onToggleExpanded,
                    onDismiss = onDismissResponse,
                    onToggleMicOrInterrupt = onToggleMicOrInterrupt,
                    onTogglePauseResume = onTogglePauseResume,
                    onStopSession = onStopSession,
                    onApproveAuth = onApproveAuth,
                    onDenyAuth = onDenyAuth
                )
            }
        }
    }
}

/**
 * A. SKYDIVING MARK — lightweight obsidian orbital disc with a custom chevron-wing emblem
 * and subtle state-specific animations for ACTIVE, LISTENING, PROCESSING, PAUSED, and STOPPED.
 */
@Composable
fun SkydivingFloatingMark(
    markState: SkydivingMarkVisualState,
    accentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onDrag: ((dx: Float, dy: Float) -> Unit)? = null
) {
    val infinite = rememberInfiniteTransition(label = "skydiving_mark")
    val pulseProgress by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (markState == SkydivingMarkVisualState.LISTENING) 1_150 else 2_400,
                easing = FastOutSlowInEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulse"
    )
    val orbitAngle by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_350, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "orbit"
    )
    val wavePhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (Math.PI * 2).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wave"
    )

    val cd = stringResource(R.string.skydiving_cd_mark)
    val coreBg = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
    val deepCore = MaterialTheme.colorScheme.background.copy(alpha = 0.98f)

    val gestureModifier = if (onDrag != null) {
        Modifier.pointerInput(Unit) {
            detectDragGestures { change, dragAmount ->
                change.consume()
                onDrag(dragAmount.x, dragAmount.y)
            }
        }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .size(56.dp)
            .semantics { contentDescription = cd }
            .clip(CircleShape)
            .then(gestureModifier)
            .clickable(onClick = onClick)
            .testTag("skydiving_floating_mark"),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val baseRadius = size.minDimension * 0.36f

            // Subtle outer aura / halo for live states
            when (markState) {
                SkydivingMarkVisualState.LISTENING -> {
                    val waveR = baseRadius + (size.minDimension * 0.14f) * pulseProgress
                    drawCircle(
                        color = accentColor.copy(alpha = (1f - pulseProgress) * 0.42f),
                        radius = waveR,
                        center = center,
                        style = Stroke(width = 2.dp.toPx())
                    )
                    val second = (pulseProgress + 0.5f) % 1f
                    drawCircle(
                        color = accentColor.copy(alpha = (1f - second) * 0.28f),
                        radius = baseRadius + (size.minDimension * 0.14f) * second,
                        center = center,
                        style = Stroke(width = 1.5.dp.toPx())
                    )
                }
                SkydivingMarkVisualState.ACTIVE -> {
                    val breathe = 0.5f + 0.5f * sin(pulseProgress * Math.PI * 2).toFloat()
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                accentColor.copy(alpha = 0.20f + 0.12f * breathe),
                                Color.Transparent
                            ),
                            center = center,
                            radius = baseRadius * 1.45f
                        ),
                        radius = baseRadius * 1.45f,
                        center = center
                    )
                }
                SkydivingMarkVisualState.PROCESSING -> {
                    drawCircle(
                        color = accentColor.copy(alpha = 0.14f),
                        radius = baseRadius * 1.32f,
                        center = center
                    )
                }
                else -> Unit
            }

            // Precision obsidian circular core
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(coreBg, deepCore),
                    center = Offset(center.x - baseRadius * 0.25f, center.y - baseRadius * 0.25f),
                    radius = baseRadius * 1.5f
                ),
                radius = baseRadius,
                center = center
            )

            // Crisp perimeter ring
            drawCircle(
                color = accentColor.copy(
                    alpha = when (markState) {
                        SkydivingMarkVisualState.STOPPED -> 0.35f
                        SkydivingMarkVisualState.PAUSED -> 0.72f
                        else -> 0.85f
                    }
                ),
                radius = baseRadius,
                center = center,
                style = Stroke(width = 1.6.dp.toPx())
            )

            // Rotating arc while processing / executing
            if (markState == SkydivingMarkVisualState.PROCESSING) {
                val arcR = baseRadius + 4.dp.toPx()
                drawArc(
                    color = accentColor,
                    startAngle = orbitAngle,
                    sweepAngle = 105f,
                    useCenter = false,
                    topLeft = Offset(center.x - arcR, center.y - arcR),
                    size = Size(arcR * 2f, arcR * 2f),
                    style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round)
                )
            }

            // Center emblem matching SKYDIVING state
            when (markState) {
                SkydivingMarkVisualState.LISTENING -> {
                    // Animated 3-bar voice wave
                    val barOffsets = listOf(-6.dp.toPx(), 0f, 6.dp.toPx())
                    barOffsets.forEachIndexed { i, dx ->
                        val hFactor = 0.45f + 0.55f * ((sin(wavePhase + i * 1.25f) + 1f) * 0.5f)
                        val halfH = (8.dp.toPx() * hFactor).coerceAtLeast(2.5.dp.toPx())
                        drawLine(
                            color = accentColor,
                            start = Offset(center.x + dx, center.y - halfH),
                            end = Offset(center.x + dx, center.y + halfH),
                            strokeWidth = 2.6.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    }
                }
                SkydivingMarkVisualState.PAUSED -> {
                    val gap = 4.2.dp.toPx()
                    val halfH = 6.5.dp.toPx()
                    drawLine(
                        color = accentColor,
                        start = Offset(center.x - gap, center.y - halfH),
                        end = Offset(center.x - gap, center.y + halfH),
                        strokeWidth = 2.8.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = accentColor,
                        start = Offset(center.x + gap, center.y - halfH),
                        end = Offset(center.x + gap, center.y + halfH),
                        strokeWidth = 2.8.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
                SkydivingMarkVisualState.STOPPED -> {
                    drawCircle(
                        color = accentColor.copy(alpha = 0.65f),
                        radius = 4.dp.toPx(),
                        center = center
                    )
                }
                SkydivingMarkVisualState.ACTIVE,
                SkydivingMarkVisualState.PROCESSING -> {
                    // Signature aerodynamic twin-wing chevron ("SKYDIVING" mark)
                    val w = 8.5.dp.toPx()
                    val h = 4.5.dp.toPx()
                    val topWing = Path().apply {
                        moveTo(center.x - w, center.y - h * 0.7f)
                        lineTo(center.x, center.y + h * 0.45f)
                        lineTo(center.x + w, center.y - h * 0.7f)
                    }
                    val bottomWing = Path().apply {
                        moveTo(center.x - w * 0.62f, center.y + h * 0.45f)
                        lineTo(center.x, center.y + h * 1.4f)
                        lineTo(center.x + w * 0.62f, center.y + h * 0.45f)
                    }
                    drawPath(
                        path = topWing,
                        color = accentColor,
                        style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                    drawPath(
                        path = bottomWing,
                        color = accentColor.copy(alpha = 0.65f),
                        style = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }
        }
    }
}

/**
 * B. NOVA RESPONSE AREA — compact translucent panel anchored directly under the SKYDIVING mark.
 * Displays only the current relevant status/response, expands safely for longer responses,
 * surfaces explicit approval controls for consequential actions, and can be minimized without
 * stopping SKYDIVING.
 */
@Composable
fun SkydivingResponsePanel(
    state: SkydivingOverlayState,
    accentColor: Color,
    onToggleExpanded: () -> Unit,
    onDismiss: () -> Unit,
    onToggleMicOrInterrupt: () -> Unit,
    onTogglePauseResume: () -> Unit,
    onStopSession: () -> Unit,
    onApproveAuth: () -> Unit,
    onDenyAuth: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(16.dp)
    val panelColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
    val borderColor = accentColor.copy(alpha = 0.36f)
    val scrollState = rememberScrollState()

    Surface(
        modifier = modifier
            .width(262.dp)
            .shadow(elevation = 10.dp, shape = shape, clip = false)
            .animateContentSize(animationSpec = spring(dampingRatio = 0.85f, stiffness = 400f))
            .testTag("skydiving_response_panel"),
        shape = shape,
        color = panelColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Compact status header + minimize button (preserves 48.dp touch target)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(accentColor)
                )
                Spacer(modifier = Modifier.width(7.dp))
                Text(
                    text = state.statusLine.ifBlank { state.markState.label },
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp
                    ),
                    color = accentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (state.verificationStatus != SkydivingVerificationStatus.NOT_APPLICABLE) {
                    Text(
                        text = state.verificationStatus.label.uppercase(),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f))
                            .padding(horizontal = 5.dp, vertical = 2.dp)
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("skydiving_dismiss_response_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CloseFullscreen,
                        contentDescription = stringResource(R.string.skydiving_cd_dismiss_response),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            // Live transcript preview while user speaks, or concise current response
            val displayText = when {
                state.partialTranscript.isNotBlank() -> "“${state.partialTranscript}…”"
                state.responseText.isNotBlank() -> state.responseText
                else -> "Listening for a voice command."
            }
            val isLong = displayText.length > 96
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = isLong, onClick = onToggleExpanded)
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 6.dp)
                    .then(
                        if (state.isResponseExpanded) {
                            Modifier
                                .heightIn(max = 132.dp)
                                .verticalScroll(scrollState)
                        } else {
                            Modifier
                        }
                    )
            ) {
                Text(
                    text = displayText,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                        fontStyle = if (state.partialTranscript.isNotBlank()) FontStyle.Italic else FontStyle.Normal
                    ),
                    color = if (state.partialTranscript.isNotBlank()) {
                        accentColor
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = if (state.isResponseExpanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("skydiving_response_text")
                )
            }

            if (isLong) {
                Text(
                    text = if (state.isResponseExpanded) "Show less" else "Tap text to read more",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 4.dp)
                )
            }

            // Inline explicit user authorization gate for consequential actions
            if (state.pendingAuthorization != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onApproveAuth,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("skydiving_overlay_approve_button")
                    ) {
                        Text("Approve", style = MaterialTheme.typography.labelSmall)
                    }
                    OutlinedButton(
                        onClick = onDenyAuth,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("skydiving_overlay_deny_button")
                    ) {
                        Text("Cancel", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            // Minimal always-reachable controls (48.dp touch targets, compact inner icons)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    .padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Mic / Interrupt Speech
                IconButton(
                    onClick = onToggleMicOrInterrupt,
                    modifier = Modifier.testTag("skydiving_overlay_mic_button")
                ) {
                    Icon(
                        imageVector = when {
                            state.isSpeaking -> Icons.Outlined.VolumeOff
                            state.micActive -> Icons.Filled.GraphicEq
                            state.sessionState == SkydivingSessionState.PAUSED -> Icons.Outlined.MicOff
                            else -> Icons.Filled.Mic
                        },
                        contentDescription = if (state.isSpeaking) {
                            stringResource(R.string.skydiving_cd_interrupt)
                        } else {
                            stringResource(R.string.skydiving_cd_mic)
                        },
                        tint = if (state.micActive || state.isSpeaking) accentColor else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(19.dp)
                    )
                }

                // Pause / Resume
                IconButton(
                    onClick = onTogglePauseResume,
                    modifier = Modifier.testTag("skydiving_overlay_pause_button")
                ) {
                    val isPaused = state.sessionState == SkydivingSessionState.PAUSED
                    Icon(
                        imageVector = if (isPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                        contentDescription = if (isPaused) {
                            stringResource(R.string.skydiving_cd_resume)
                        } else {
                            stringResource(R.string.skydiving_cd_pause)
                        },
                        tint = if (isPaused) NovaThemeExtras.colors.warning else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(19.dp)
                    )
                }

                // Immediate Stop
                IconButton(
                    onClick = onStopSession,
                    modifier = Modifier.testTag("skydiving_overlay_stop_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Stop,
                        contentDescription = stringResource(R.string.skydiving_cd_stop),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun markAccentColor(
    markState: SkydivingMarkVisualState,
    verificationStatus: SkydivingVerificationStatus
): Color {
    val semantic = NovaThemeExtras.colors
    return when {
        verificationStatus == SkydivingVerificationStatus.BLOCKED && markState == SkydivingMarkVisualState.ACTIVE ->
            MaterialTheme.colorScheme.error
        markState == SkydivingMarkVisualState.LISTENING -> MaterialTheme.colorScheme.primary
        markState == SkydivingMarkVisualState.PROCESSING -> MaterialTheme.colorScheme.primary
        markState == SkydivingMarkVisualState.PAUSED -> semantic.warning
        markState == SkydivingMarkVisualState.STOPPED -> MaterialTheme.colorScheme.outline
        verificationStatus == SkydivingVerificationStatus.VERIFIED -> semantic.success
        else -> MaterialTheme.colorScheme.primary
    }
}
