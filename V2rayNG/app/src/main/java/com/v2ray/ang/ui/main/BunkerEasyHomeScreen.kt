package com.v2ray.ang.ui.main

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.v2ray.ang.R

@Composable
internal fun BunkerEasyHomeScreen(
    isRunning: Boolean,
    isTesting: Boolean,
    statusText: String,
    currentServerRemark: String?,
    onAutoSelect: () -> Unit,
    onDisconnect: () -> Unit,
    onOpenAdvanced: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val accent = colors.primary
    val statusColor by animateColorAsState(
        targetValue = when {
            isRunning -> Color(0xFF35D07F)
            isTesting -> Color(0xFFFFB84D)
            else -> accent
        },
        animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
        label = "bunker-easy-status-color"
    )
    val pulseTransition = rememberInfiniteTransition(label = "bunker-easy-pulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (isRunning) 1900 else if (isTesting) 900 else 1400,
                easing = FastOutSlowInEasing
            ),
            repeatMode = RepeatMode.Reverse
        ),
        label = "bunker-easy-pulse-progress"
    )
    val heroScale = if (isRunning) 1f + pulse * 0.025f else 1f + pulse * 0.012f
    val statusLabel = if (isRunning) stringResource(R.string.bunker_hero_status_active)
    else if (isTesting) stringResource(R.string.connection_test_testing)
    else stringResource(R.string.bunker_hero_status_off)

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color.Transparent
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            colors.background,
                            colors.surface,
                            colors.background
                        )
                    )
                )
        ) {
            // Soft radial brand glow behind the hero card.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(420.dp)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                accent.copy(alpha = 0.16f + pulse * 0.06f),
                                Color.Transparent
                            ),
                            radius = 760f
                        )
                    )
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = 22.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 3.sp,
                        color = colors.onBackground
                    )
                    Spacer(Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .width(56.dp)
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.horizontalGradient(
                                    listOf(Color.Transparent, accent, Color.Transparent)
                                )
                            )
                    )
                }
                Spacer(Modifier.height(18.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(28.dp))
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    colors.surfaceVariant.copy(alpha = 0.92f),
                                    colors.surface.copy(alpha = 0.96f)
                                )
                            )
                        )
                        .border(
                            width = 1.dp,
                            color = statusColor.copy(alpha = 0.32f + pulse * 0.24f),
                            shape = RoundedCornerShape(28.dp)
                        )
                        .padding(horizontal = 20.dp, vertical = 18.dp)
                        .semantics {
                            stateDescription = statusLabel
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        // Status pill with pulsing indicator dot.
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(statusColor.copy(alpha = 0.12f))
                                .border(
                                    1.dp,
                                    statusColor.copy(alpha = 0.35f),
                                    RoundedCornerShape(50)
                                )
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = statusLabel,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = statusColor
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = when {
                                isTesting -> statusText
                                isRunning && !currentServerRemark.isNullOrBlank() -> currentServerRemark
                                isRunning -> statusText
                                else -> stringResource(R.string.bunker_hero_tap_to_connect)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(10.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(250.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(210.dp)
                                    .graphicsLayer {
                                        scaleX = heroScale
                                        scaleY = heroScale
                                        alpha = 0.55f
                                    }
                                    .clip(CircleShape)
                                    .background(
                                        Brush.radialGradient(
                                            listOf(
                                                statusColor.copy(alpha = 0.22f + pulse * 0.12f),
                                                Color.Transparent
                                            )
                                        )
                                    )
                            )
                            Image(
                                painter = painterResource(R.drawable.bunker_easy_cat),
                                contentDescription = stringResource(R.string.app_name),
                                modifier = Modifier
                                    .size(230.dp)
                                    .graphicsLayer {
                                        scaleX = 1f + pulse * 0.008f
                                        scaleY = 1f + pulse * 0.008f
                                    }
                            )
                            Button(
                                onClick = onAutoSelect,
                                enabled = !isTesting,
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .offset(y = 34.dp)
                                    .fillMaxWidth(0.58f)
                                    .height(52.dp),
                                shape = RoundedCornerShape(18.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = accent,
                                    contentColor = colors.onPrimary
                                ),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) {
                                Text(
                                    text = if (isTesting) stringResource(R.string.connection_test_testing)
                                    else stringResource(R.string.bunker_btn_auto),
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    letterSpacing = 0.4.sp
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                if (isRunning) {
                    OutlinedButton(
                        onClick = onDisconnect,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp),
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = accent
                        )
                    ) {
                        Text(
                            text = stringResource(R.string.action_stop_service),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                }
                OutlinedButton(
                    onClick = onOpenAdvanced,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = colors.onBackground
                    )
                ) {
                    Text(
                        text = stringResource(R.string.title_settings),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}
