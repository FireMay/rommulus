package com.romm.androidtv.remotepad

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.romm.androidtv.R
import com.romm.androidtv.library.ui.RommTvColors
import com.romm.androidtv.library.ui.TvButton
import com.romm.androidtv.onboarding.ui.createQrBitmap

/** Shown on the TV: QR code for any phone, code for the RomMulus app. */
@Composable
internal fun RemotePadConnectScreen(state: RemotePadHostState, onPlay: () -> Unit) {
    val playFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { playFocus.requestFocus() }
    Box(
        modifier = Modifier.fillMaxSize().background(RommTvColors.NightLo).padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            state.url?.let { url ->
                val qr = remember(url) { createQrBitmap(url, 512).asImageBitmap() }
                Image(
                    bitmap = qr,
                    contentDescription = stringResource(R.string.pad_qr_description),
                    filterQuality = FilterQuality.None,
                    modifier = Modifier.size(260.dp).clip(RoundedCornerShape(12.dp)),
                )
            }
            Column(modifier = Modifier.widthIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(R.string.pad_title),
                    color = RommTvColors.TextPrimary,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Spacer(Modifier.height(14.dp))
                if (state.url == null) {
                    Text(stringResource(R.string.pad_no_network), color = RommTvColors.TextSecondary)
                } else {
                    Text(
                        stringResource(R.string.pad_with_app),
                        color = RommTvColors.TextPrimary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        state.code,
                        color = RommTvColors.Romm300,
                        fontSize = 40.sp,
                        letterSpacing = 8.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        stringResource(R.string.pad_without_app),
                        color = RommTvColors.TextSecondary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Spacer(Modifier.height(16.dp))
                if (state.players.isEmpty()) {
                    Text(stringResource(R.string.pad_nobody_yet), color = RommTvColors.TextSecondary)
                } else {
                    state.players.forEach { (port, name) ->
                        Text(
                            stringResource(R.string.pad_player_connected, (port + 1).toString(), name.ifBlank { "?" }),
                            color = RommTvColors.TextPrimary,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Text(stringResource(R.string.pad_press_start), color = RommTvColors.TextSecondary)
                }
                Spacer(Modifier.height(18.dp))
                TvButton(onClick = onPlay, modifier = Modifier.focusRequester(playFocus)) {
                    Text(stringResource(R.string.pad_play))
                }
            }
        }
    }
}
