package com.romm.androidtv.together

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.romm.androidtv.BuildConfig
import com.romm.androidtv.R
import com.romm.androidtv.library.ui.ControllerFriendlyTextField
import com.romm.androidtv.library.ui.RommTvColors
import com.romm.androidtv.library.ui.TvButton
import com.romm.androidtv.library.ui.TvOutlinedButton
import com.romm.androidtv.onboarding.ui.createQrBitmap
import com.romm.androidtv.platform.currentDeviceProfile

/** Code, QR code and share button for the second player. Used in the game and in the link lobby. */
@Composable
fun InvitePanel(title: String, code: String, link: String, game: String, status: String, buttons: @Composable () -> Unit) {
    val device = currentDeviceProfile()
    val context = LocalContext.current
    Box(
        Modifier.fillMaxSize().background(RommTvColors.NightLo).safeDrawingPadding().padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(36.dp), verticalAlignment = Alignment.CenterVertically) {
            // A phone shares the link; only another screen needs something to scan.
            if (link.isNotEmpty() && !device.isCompactWidth && !device.usePortraitTouchLayout) {
                val qr = remember(link) { createQrBitmap(link, 512).asImageBitmap() }
                Image(
                    qr,
                    contentDescription = stringResource(R.string.together_qr),
                    filterQuality = FilterQuality.None,
                    modifier = Modifier.size(220.dp).clip(RoundedCornerShape(12.dp)),
                )
            }
            Column(
                Modifier.widthIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(title, color = RommTvColors.TextPrimary, style = MaterialTheme.typography.headlineSmall)
                Text(
                    stringResource(if (BuildConfig.TOGETHER_RELAY.isBlank()) R.string.together_how_local else R.string.together_how),
                    color = RommTvColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    RoomCode.display(code),
                    color = RommTvColors.Romm300,
                    fontSize = 36.sp,
                    letterSpacing = 4.sp,
                    fontWeight = FontWeight.Bold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), color = RommTvColors.Romm300, strokeWidth = 2.dp)
                    Text(status, color = RommTvColors.TextPrimary)
                }
                if (!device.isTv && link.isNotEmpty()) {
                    TvButton(onClick = { shareInvite(context, code, link, game) }) { Text(stringResource(R.string.together_share)) }
                }
                buttons()
            }
        }
    }
}

private fun shareInvite(context: Context, code: String, link: String, game: String) {
    val text = if (link.startsWith("http")) {
        context.getString(R.string.together_message, game, link)
    } else {
        // Without the relay there is no tappable link, so the code has to do.
        context.getString(R.string.together_message_code, game, RoomCode.display(code))
    }
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    runCatching { context.startActivity(Intent.createChooser(send, null)) }
}

/** In-game invitation screen of the host. */
@Composable
fun TogetherHostScreen(ui: TogetherUi, game: String, onPlay: () -> Unit, onStop: () -> Unit) {
    val playFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { playFocus.requestFocus() } }
    val status = when (ui.phase) {
        TogetherPhase.CONNECTING -> R.string.together_connecting
        TogetherPhase.PLAYING -> R.string.together_playing
        else -> R.string.together_waiting
    }
    InvitePanel(stringResource(R.string.together_title), ui.code, ui.link, game, stringResource(status)) {
        TvOutlinedButton(onClick = onPlay, modifier = Modifier.focusRequester(playFocus)) {
            Text(stringResource(if (ui.phase == TogetherPhase.PLAYING) R.string.pause_menu_resume else R.string.together_keep_playing))
        }
        TvOutlinedButton(onClick = onStop) { Text(stringResource(R.string.together_stop)) }
    }
}

/** What the second player, or both with a link cable, see when it is over. */
@Composable
fun TogetherEndScreen(end: TogetherEnd?, onQuit: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Box(Modifier.fillMaxSize().background(RommTvColors.NightLo).padding(32.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.together_over), color = RommTvColors.TextPrimary, style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(endMessage(end)), color = RommTvColors.TextSecondary)
            TvButton(onClick = onQuit, modifier = Modifier.focusRequester(focus)) { Text(stringResource(R.string.ui_back_to_library)) }
        }
    }
}

internal fun endMessage(end: TogetherEnd?): Int = when (end) {
    TogetherEnd.LEFT -> R.string.together_end_left
    TogetherEnd.DIFFERENT_VERSION -> R.string.together_end_version
    TogetherEnd.STATE_FAILED -> R.string.together_end_state
    TogetherEnd.LOST, null -> R.string.together_end_lost
}

/** A quiet line at the top of the game: connecting, the other player pauses, or left. */
@Composable
fun TogetherBanner(ui: TogetherUi, modifier: Modifier = Modifier) {
    val text = when {
        ui.phase == TogetherPhase.CONNECTING -> stringResource(R.string.together_connecting)
        ui.phase == TogetherPhase.PLAYING && ui.otherPaused -> stringResource(R.string.together_other_paused)
        ui.phase == TogetherPhase.WAITING && ui.end != null -> stringResource(endMessage(ui.end))
        else -> return
    }
    Text(
        text,
        color = RommTvColors.TextPrimary,
        modifier = modifier
            .padding(16.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(RommTvColors.NightLo.copy(alpha = 0.92f))
            .padding(horizontal = 18.dp, vertical = 10.dp),
    )
}

sealed interface JoinState {
    data object Idle : JoinState
    data object Searching : JoinState
    data class Preparing(val game: String) : JoinState
    /** Link cable: this device shows the code and waits. */
    data class Waiting(val code: String, val link: String, val game: String) : JoinState
    data class Problem(val message: Int, val game: String = "") : JoinState
}

/** Entering a code on the library side; for the link cable also offers to show one. */
@Composable
fun JoinScreen(
    state: JoinState,
    linkGame: String?,
    onJoin: (String) -> Unit,
    onHostLink: () -> Unit,
    onClose: () -> Unit,
) {
    if (state is JoinState.Waiting) {
        InvitePanel(
            stringResource(R.string.link_title), state.code, state.link, state.game, stringResource(R.string.together_waiting),
        ) { TvOutlinedButton(onClick = onClose) { Text(stringResource(R.string.together_cancel)) } }
        return
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    var typed by remember { mutableStateOf("") }
    val join = { RoomCode.parse(typed)?.let(onJoin) ?: Unit }
    val busy = state is JoinState.Searching || state is JoinState.Preparing
    Box(
        Modifier.fillMaxSize().background(RommTvColors.NightLo).safeDrawingPadding().padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.widthIn(max = 480.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                stringResource(if (linkGame != null) R.string.link_title else R.string.join_title),
                color = RommTvColors.TextPrimary,
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                if (linkGame != null) stringResource(R.string.link_how, linkGame) else stringResource(R.string.join_how),
                color = RommTvColors.TextSecondary,
            )
            when (state) {
                is JoinState.Problem -> Text(stringResource(state.message, state.game), color = RommTvColors.Romm300)
                is JoinState.Preparing, JoinState.Searching -> Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), color = RommTvColors.Romm300, strokeWidth = 2.dp)
                    Text(
                        if (state is JoinState.Preparing) stringResource(R.string.join_preparing, state.game)
                        else stringResource(R.string.join_searching),
                        color = RommTvColors.TextPrimary,
                    )
                }
                else -> Unit
            }
            if (!busy) {
                if (linkGame != null) {
                    TvButton(onClick = onHostLink, modifier = Modifier.focusRequester(focus)) { Text(stringResource(R.string.link_show_code)) }
                }
                ControllerFriendlyTextField(
                    value = typed,
                    onValueChange = { typed = it.uppercase().take(12) },
                    label = { Text(stringResource(R.string.join_code), color = RommTvColors.TextSecondary) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { join() }),
                    touchEditEnabled = currentDeviceProfile().hasTouchscreen,
                    modifier = if (linkGame == null) Modifier.focusRequester(focus) else Modifier,
                )
                TvButton(onClick = join, enabled = RoomCode.parse(typed) != null) { Text(stringResource(R.string.join_go)) }
            }
            TvOutlinedButton(onClick = onClose) { Text(stringResource(R.string.together_cancel)) }
        }
    }
}
