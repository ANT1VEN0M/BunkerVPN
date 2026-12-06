package com.v2ray.ang.ui.main

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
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
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp, vertical = 24.dp)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Black,
                letterSpacing = 3.sp,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(Modifier.height(22.dp))
            Image(
                painter = painterResource(R.drawable.bunker_easy_cat),
                contentDescription = null,
                modifier = Modifier.size(230.dp)
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = if (isRunning) stringResource(R.string.bunker_hero_status_active)
                else if (isTesting) stringResource(R.string.connection_test_testing)
                else stringResource(R.string.bunker_hero_status_off),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = if (isRunning) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onBackground
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = when {
                    isTesting -> statusText
                    isRunning && !currentServerRemark.isNullOrBlank() -> currentServerRemark
                    isRunning -> statusText
                    else -> stringResource(R.string.bunker_hero_tap_to_connect)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier.fillMaxWidth().height(238.dp),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    painter = painterResource(R.drawable.bunker_easy_cat),
                    contentDescription = null,
                    modifier = Modifier.size(230.dp)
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
            if (isRunning) {
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = onDisconnect,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Text(stringResource(R.string.action_stop_service))
                }
            }
            Spacer(Modifier.height(22.dp))
            OutlinedButton(
                onClick = onOpenAdvanced,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp)
            ) {
                Text(stringResource(R.string.title_settings))
            }
        }
    }
}
