package com.v2ray.ang.ui.main

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.v2ray.ang.core.HotaruTunnelSpeedtest
import com.v2ray.ang.core.SpeedtestPhase
import com.v2ray.ang.core.SpeedtestState
import com.v2ray.ang.handler.SettingsManager
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val SpeedtestVoidBg = Color(0xFF04070E)
private val SpeedtestSurface = Color(0xFF0D1322)
private val SpeedtestCyan = Color(0xFF00F0FF)
private val SpeedtestMint = Color(0xFF00F5D4)
private val SpeedtestViolet = Color(0xFF8B7FFF)
private val SpeedtestMagenta = Color(0xFFFF2A85)
private val SpeedtestMuted = Color(0xFF8B93B3)

private data class OrbitSparkle(
    val angleOffsetDeg: Float,
    val radiusFactor: Float,
    val sizeDp: Float,
    val phaseOffset: Float,
    val isCyan: Boolean,
)

private val OrbitSparkles = listOf(
    OrbitSparkle(22f, 1.07f, 2.2f, 0.0f, true),
    OrbitSparkle(68f, 0.90f, 1.8f, 1.1f, false),
    OrbitSparkle(118f, 1.09f, 2.5f, 2.4f, true),
    OrbitSparkle(164f, 0.88f, 2.0f, 0.7f, false),
    OrbitSparkle(212f, 1.06f, 2.3f, 3.3f, true),
    OrbitSparkle(258f, 0.91f, 1.9f, 1.9f, false),
    OrbitSparkle(305f, 1.08f, 2.4f, 4.1f, true),
    OrbitSparkle(342f, 0.92f, 1.7f, 2.8f, false),
)

@Composable
fun HotaruSpeedtestDialog(
    isPersian: Boolean,
    activeMethodLabel: String,
    onDismiss: () -> Unit,
) {
    var runNonce by remember { mutableIntStateOf(0) }
    var state by remember { mutableStateOf(SpeedtestState(phase = SpeedtestPhase.PING, progress = 0.05f)) }

    LaunchedEffect(runNonce) {
        val socksPort = SettingsManager.getSocksPort()
        state = SpeedtestState(phase = SpeedtestPhase.PING, progress = 0.05f)
        HotaruTunnelSpeedtest.runSpeedtest(socksPort).collect { next ->
            state = next
        }
    }

    val isRunningPhase = state.phase == SpeedtestPhase.PING ||
        state.phase == SpeedtestPhase.DOWNLOAD ||
        state.phase == SpeedtestPhase.UPLOAD

    val infiniteTransition = rememberInfiniteTransition(label = "speedtestOrbit")
    val orbitDeg by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (isRunningPhase) 2600 else 6500,
                easing = LinearEasing,
            ),
            repeatMode = RepeatMode.Restart,
        ),
        label = "orbitDeg",
    )
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulse",
    )

    val animatedProgress by animateFloatAsState(
        targetValue = state.progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 240, easing = LinearEasing),
        label = "phaseProgress",
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        val layoutDir = if (isPersian) LayoutDirection.Rtl else LayoutDirection.Ltr
        CompositionLocalProvider(LocalLayoutDirection provides layoutDir) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                Color(0xFF0A1428),
                                SpeedtestVoidBg,
                                Color(0xFF020409),
                            )
                        )
                    )
                    .padding(horizontal = 20.dp, vertical = 24.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    // Header
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = if (isPersian) "تست سرعت تونل فعال" else "LIVE TUNNEL SPEEDTEST",
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = Color.White,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = if (isPersian) 0.sp else 1.4.sp,
                            ),
                        )
                        if (activeMethodLabel.isNotBlank()) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = SpeedtestMint.copy(alpha = 0.12f),
                                    border = BorderStroke(1.dp, SpeedtestMint.copy(alpha = 0.36f)),
                                ) {
                                    Text(
                                        text = "⚡ $activeMethodLabel",
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            color = SpeedtestMint,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    // Center Firefly Ring + Live Readout
                    Box(
                        modifier = Modifier.size(264.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val ringRadius = size.minDimension * 0.40f
                            val ringTopLeft = Offset(center.x - ringRadius, center.y - ringRadius)
                            val ringSize = Size(ringRadius * 2f, ringRadius * 2f)
                            val strokePx = 6.dp.toPx()

                            // Outer ambient glow
                            drawCircle(
                                brush = Brush.radialGradient(
                                    colors = listOf(
                                        SpeedtestCyan.copy(alpha = 0.14f),
                                        SpeedtestViolet.copy(alpha = 0.08f),
                                        Color.Transparent,
                                    ),
                                    center = center,
                                    radius = ringRadius * 1.38f,
                                ),
                                center = center,
                                radius = ringRadius * 1.38f,
                            )

                            // Base gradient ring (cyan-to-violet like reference artwork)
                            drawArc(
                                brush = Brush.sweepGradient(
                                    colors = listOf(
                                        SpeedtestCyan.copy(alpha = 0.72f),
                                        SpeedtestViolet.copy(alpha = 0.72f),
                                        SpeedtestMint.copy(alpha = 0.58f),
                                        SpeedtestViolet.copy(alpha = 0.75f),
                                        SpeedtestCyan.copy(alpha = 0.72f),
                                    ),
                                    center = center,
                                ),
                                startAngle = 0f,
                                sweepAngle = 360f,
                                useCenter = false,
                                topLeft = ringTopLeft,
                                size = ringSize,
                                style = Stroke(width = strokePx, cap = StrokeCap.Round),
                            )

                            // Phase progress arc
                            val progressColor = when (state.phase) {
                                SpeedtestPhase.PING -> SpeedtestViolet
                                SpeedtestPhase.DOWNLOAD -> SpeedtestCyan
                                SpeedtestPhase.UPLOAD -> SpeedtestMint
                                SpeedtestPhase.DONE -> SpeedtestMint
                                SpeedtestPhase.ERROR -> SpeedtestMagenta
                                SpeedtestPhase.IDLE -> SpeedtestCyan
                            }
                            if (animatedProgress > 0.01f) {
                                drawArc(
                                    color = progressColor.copy(alpha = 0.92f),
                                    startAngle = -90f,
                                    sweepAngle = 360f * animatedProgress,
                                    useCenter = false,
                                    topLeft = ringTopLeft,
                                    size = ringSize,
                                    style = Stroke(width = strokePx * 1.15f, cap = StrokeCap.Round),
                                )
                            }

                            // Sparkle particles around the ring
                            for (sp in OrbitSparkles) {
                                val rad = ((sp.angleOffsetDeg + orbitDeg * 0.15f) * PI / 180.0).toFloat()
                                val r = ringRadius * sp.radiusFactor
                                val px = center.x + cos(rad) * r
                                val py = center.y + sin(rad) * r
                                val alpha = (0.35f + 0.55f * ((sin(pulse + sp.phaseOffset) + 1f) * 0.5f))
                                    .coerceIn(0.15f, 0.95f)
                                val baseCol = if (sp.isCyan) SpeedtestCyan else SpeedtestViolet
                                drawCircle(
                                    color = baseCol.copy(alpha = alpha),
                                    radius = sp.sizeDp.dp.toPx(),
                                    center = Offset(px, py),
                                )
                            }

                            // Two orbiting Hotaru fireflies (180 degrees apart) with curved trails
                            for (idx in 0..1) {
                                val headAngleDeg = orbitDeg + idx * 180f
                                val trailSpan = if (isRunningPhase) 105f else 65f
                                val segments = 14
                                val segSweep = trailSpan / segments.toFloat()

                                // Curved luminous trail behind each firefly
                                for (seg in 0 until segments) {
                                    val frac = (segments - seg).toFloat() / segments.toFloat()
                                    val segStart = headAngleDeg - (seg + 1) * segSweep
                                    drawArc(
                                        color = SpeedtestCyan.copy(alpha = 0.68f * frac * frac),
                                        startAngle = segStart,
                                        sweepAngle = segSweep + 0.8f,
                                        useCenter = false,
                                        topLeft = Offset(
                                            ringTopLeft.x - 2.dp.toPx(),
                                            ringTopLeft.y - 2.dp.toPx(),
                                        ),
                                        size = Size(
                                            ringSize.width + 4.dp.toPx(),
                                            ringSize.height + 4.dp.toPx(),
                                        ),
                                        style = Stroke(
                                            width = (2.2f + 3.2f * frac).dp.toPx(),
                                            cap = StrokeCap.Round,
                                        ),
                                    )
                                }

                                // Firefly head & delicate wings
                                val headRad = (headAngleDeg * PI / 180.0).toFloat()
                                val hx = center.x + cos(headRad) * (ringRadius + 2.dp.toPx())
                                val hy = center.y + sin(headRad) * (ringRadius + 2.dp.toPx())

                                // Outer glow
                                drawCircle(
                                    brush = Brush.radialGradient(
                                        colors = listOf(
                                            Color.White.copy(alpha = 0.95f),
                                            SpeedtestCyan.copy(alpha = 0.75f),
                                            Color.Transparent,
                                        ),
                                        center = Offset(hx, hy),
                                        radius = 16.dp.toPx(),
                                    ),
                                    center = Offset(hx, hy),
                                    radius = 16.dp.toPx(),
                                )

                                // Two delicate wings angled backward from tangent
                                val tangentAngle = headRad + (PI / 2.0).toFloat()
                                val wingLen = 9.dp.toPx()
                                val wing1Angle = tangentAngle - 2.35f
                                val wing2Angle = tangentAngle + 2.35f
                                val wingPath = Path().apply {
                                    moveTo(hx, hy)
                                    lineTo(hx + cos(wing1Angle) * wingLen, hy + sin(wing1Angle) * wingLen)
                                    moveTo(hx, hy)
                                    lineTo(hx + cos(wing2Angle) * wingLen, hy + sin(wing2Angle) * wingLen)
                                }
                                drawPath(
                                    path = wingPath,
                                    color = Color(0xFFBDF9FF).copy(alpha = 0.9f),
                                    style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round),
                                )

                                // Bright firefly core
                                drawCircle(
                                    color = Color.White,
                                    radius = 3.5.dp.toPx(),
                                    center = Offset(hx, hy),
                                )
                            }
                        }

                        // Inside Ring Readout
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val phaseLabel = when (state.phase) {
                                SpeedtestPhase.PING -> if (isPersian) "پینگ" else "PING"
                                SpeedtestPhase.DOWNLOAD -> if (isPersian) "دانلود" else "DOWNLOAD"
                                SpeedtestPhase.UPLOAD -> if (isPersian) "آپلود" else "UPLOAD"
                                SpeedtestPhase.DONE -> if (isPersian) "نتیجه نهایی" else "COMPLETE"
                                SpeedtestPhase.ERROR -> if (isPersian) "خطا" else "ERROR"
                                SpeedtestPhase.IDLE -> if (isPersian) "آماده" else "READY"
                            }
                            val phaseBadgeColor = when (state.phase) {
                                SpeedtestPhase.PING -> SpeedtestViolet
                                SpeedtestPhase.DOWNLOAD -> SpeedtestCyan
                                SpeedtestPhase.UPLOAD -> SpeedtestMint
                                SpeedtestPhase.DONE -> SpeedtestMint
                                SpeedtestPhase.ERROR -> SpeedtestMagenta
                                SpeedtestPhase.IDLE -> SpeedtestCyan
                            }
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = phaseBadgeColor.copy(alpha = 0.16f),
                                border = BorderStroke(1.dp, phaseBadgeColor.copy(alpha = 0.50f)),
                            ) {
                                Text(
                                    text = phaseLabel,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        color = phaseBadgeColor,
                                        fontWeight = FontWeight.ExtraBold,
                                        letterSpacing = if (isPersian) 0.sp else 1.4.sp,
                                    ),
                                )
                            }

                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                when (state.phase) {
                                    SpeedtestPhase.PING -> {
                                        val valTxt = if (state.pingMs > 0) "${state.pingMs}" else "..."
                                        Text(
                                            text = valTxt,
                                            style = MaterialTheme.typography.displaySmall.copy(
                                                color = Color.White,
                                                fontWeight = FontWeight.ExtraBold,
                                            ),
                                        )
                                        Text(
                                            text = "ms",
                                            style = MaterialTheme.typography.labelLarge.copy(
                                                color = SpeedtestMuted,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                        )
                                    }
                                    SpeedtestPhase.DOWNLOAD, SpeedtestPhase.UPLOAD -> {
                                        Text(
                                            text = formatMbps(state.liveMbps),
                                            style = MaterialTheme.typography.displaySmall.copy(
                                                color = Color.White,
                                                fontWeight = FontWeight.ExtraBold,
                                            ),
                                        )
                                        Text(
                                            text = "Mbps",
                                            style = MaterialTheme.typography.labelLarge.copy(
                                                color = SpeedtestCyan,
                                                fontWeight = FontWeight.Bold,
                                            ),
                                        )
                                    }
                                    SpeedtestPhase.DONE -> {
                                        Text(
                                            text = formatMbps(state.downloadMbps),
                                            style = MaterialTheme.typography.displaySmall.copy(
                                                color = SpeedtestMint,
                                                fontWeight = FontWeight.ExtraBold,
                                            ),
                                        )
                                        Text(
                                            text = "↓ Mbps",
                                            style = MaterialTheme.typography.labelLarge.copy(
                                                color = SpeedtestMuted,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                        )
                                    }
                                    SpeedtestPhase.ERROR -> {
                                        Text(
                                            text = "!",
                                            style = MaterialTheme.typography.displaySmall.copy(
                                                color = SpeedtestMagenta,
                                                fontWeight = FontWeight.ExtraBold,
                                            ),
                                        )
                                    }
                                    SpeedtestPhase.IDLE -> Unit
                                }
                            }
                        }
                    }

                    // HotaruNet glowing wordmark (matching reference visual)
                    Row(
                        modifier = Modifier.fillMaxWidth(0.76f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(1.dp)
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(Color.Transparent, SpeedtestCyan.copy(alpha = 0.55f))
                                    )
                                )
                        )
                        Text(
                            text = "HotaruNet",
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = Color(0xFF9DF6FF),
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.6.sp,
                            ),
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(1.dp)
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(SpeedtestCyan.copy(alpha = 0.55f), Color.Transparent)
                                    )
                                )
                        )
                    }

                    // Result Metrics Cards + Action Buttons
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (state.phase == SpeedtestPhase.ERROR) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = SpeedtestMagenta.copy(alpha = 0.12f),
                                border = BorderStroke(1.dp, SpeedtestMagenta.copy(alpha = 0.40f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = if (isPersian) {
                                        "تست سرعت با خطا مواجه شد. لطفاً اتصال تونل را بررسی کنید و دوباره امتحان کنید."
                                    } else {
                                        "Speedtest could not reach the test server through your active tunnel. Please check your connection and try again."
                                    },
                                    modifier = Modifier.padding(12.dp),
                                    textAlign = TextAlign.Center,
                                    style = MaterialTheme.typography.bodySmall.copy(color = Color.White),
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SpeedMetricCard(
                                modifier = Modifier.weight(1f),
                                label = if (isPersian) "پینگ" else "PING",
                                value = if (state.pingMs > 0L) "${state.pingMs}" else "—",
                                unit = "ms",
                                accent = SpeedtestViolet,
                            )
                            SpeedMetricCard(
                                modifier = Modifier.weight(1f),
                                label = if (isPersian) "دانلود" else "DOWNLOAD",
                                value = if (state.downloadMbps > 0.0) {
                                    formatMbps(state.downloadMbps)
                                } else "—",
                                unit = "Mbps",
                                accent = SpeedtestCyan,
                            )
                            SpeedMetricCard(
                                modifier = Modifier.weight(1f),
                                label = if (isPersian) "آپلود" else "UPLOAD",
                                value = if (state.uploadMbps > 0.0) {
                                    formatMbps(state.uploadMbps)
                                } else "—",
                                unit = "Mbps",
                                accent = SpeedtestMint,
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = onDismiss,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
                            ) {
                                Text(
                                    text = if (isPersian) "بستن" else "Close",
                                    color = Color.White,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            Button(
                                onClick = { runNonce++ },
                                enabled = !isRunningPhase,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = SpeedtestCyan,
                                    contentColor = Color(0xFF04070E),
                                    disabledContainerColor = SpeedtestSurface,
                                    disabledContentColor = SpeedtestMuted,
                                ),
                            ) {
                                Text(
                                    text = if (isRunningPhase) {
                                        if (isPersian) "در حال تست..." else "Testing..."
                                    } else {
                                        if (isPersian) "تست مجدد" else "Run Again"
                                    },
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatMbps(mbps: Double): String {
    return if (mbps < 10.0) {
        String.format(Locale.US, "%.2f", mbps)
    } else {
        String.format(Locale.US, "%.1f", mbps)
    }
}

@Composable
private fun SpeedMetricCard(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
    unit: String,
    accent: Color,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = SpeedtestSurface.copy(alpha = 0.90f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.34f)),
    ) {
        Column(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = label,
                maxLines = 1,
                style = MaterialTheme.typography.labelSmall.copy(
                    color = accent,
                    fontWeight = FontWeight.Bold,
                ),
            )
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = value,
                        maxLines = 1,
                        style = MaterialTheme.typography.titleMedium.copy(
                            color = Color.White,
                            fontWeight = FontWeight.ExtraBold,
                        ),
                    )
                    Text(
                        text = unit,
                        maxLines = 1,
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = SpeedtestMuted,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
fun HotaruSpeedtestDisconnectedDialog(
    isPersian: Boolean,
    onConnectNow: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        val layoutDir = if (isPersian) LayoutDirection.Rtl else LayoutDirection.Ltr
        CompositionLocalProvider(LocalLayoutDirection provides layoutDir) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = SpeedtestSurface,
                border = BorderStroke(1.dp, SpeedtestCyan.copy(alpha = 0.38f)),
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(SpeedtestCyan.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = "⚡", fontSize = 20.sp)
                    }
                    Text(
                        text = if (isPersian) "تست سرعت تونل" else "Tunnel Speedtest",
                        style = MaterialTheme.typography.titleMedium.copy(
                            color = Color.White,
                            fontWeight = FontWeight.ExtraBold,
                        ),
                    )
                    Text(
                        text = if (isPersian) {
                            "لطفاً ابتدا به HotaruNet متصل شوید تا تست سرعت روی همان کانفیگ فعال انجام شود."
                        } else {
                            "Please connect to HotaruNet first so the speedtest measures your active tunnel configuration."
                        },
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall.copy(
                            color = SpeedtestMuted,
                            lineHeight = 19.sp,
                        ),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = if (isPersian) "بستن" else "Close",
                                color = SpeedtestMuted,
                            )
                        }
                        Button(
                            onClick = {
                                onDismiss()
                                onConnectNow()
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SpeedtestCyan,
                                contentColor = Color(0xFF04070E),
                            ),
                        ) {
                            Text(
                                text = if (isPersian) "اتصال" else "Connect",
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }
        }
    }
}
