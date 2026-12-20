package com.romm.androidtv.achievements

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.romm.androidtv.BuildConfig
import com.romm.androidtv.R
import com.romm.androidtv.library.ui.ControllerFriendlyTextField
import com.romm.androidtv.library.ui.RommTvColors
import com.romm.androidtv.library.ui.TvButton
import com.romm.androidtv.library.ui.TvOutlinedButton
import com.romm.androidtv.platform.currentDeviceProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A short notice over the running game; never takes focus or touches. */
@Composable
fun AchievementToast(news: AchievementNews?, modifier: Modifier = Modifier) {
    var last by remember { mutableStateOf<AchievementNews?>(null) }
    LaunchedEffect(news) { if (news != null) last = news }
    AnimatedVisibility(
        visible = news != null,
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it },
        modifier = modifier,
    ) {
        val shown = last ?: return@AnimatedVisibility
        Row(
            modifier = Modifier
                .padding(16.dp)
                .widthIn(max = 460.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(RommTvColors.NightLo.copy(alpha = 0.94f))
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val (title, text) = when (shown) {
                is AchievementNews.Unlocked -> shown.title to
                    stringResource(R.string.achievement_unlocked, shown.points.toString()) + "\n" + shown.description
                is AchievementNews.Loaded -> stringResource(R.string.achievements_title) to
                    stringResource(R.string.achievements_progress, shown.unlocked.toString(), shown.total.toString())
                is AchievementNews.Completed -> shown.game to stringResource(R.string.achievements_all_done)
                AchievementNews.LoginNeeded -> stringResource(R.string.achievements_title) to
                    stringResource(R.string.achievements_login_expired)
            }
            if (shown is AchievementNews.Unlocked) {
                AsyncImage(shown.badgeUrl, contentDescription = null, modifier = Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)))
            }
            Column {
                Text(title, color = RommTvColors.TextPrimary, fontWeight = FontWeight.Bold)
                Text(text, color = RommTvColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** All achievements of the running game, opened from the pause menu. */
@Composable
fun AchievementsScreen(load: () -> List<Achievement>, onBack: () -> Unit) {
    val entries by produceState<List<Achievement>>(emptyList()) { value = withContext(Dispatchers.IO) { load() } }
    val backFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { backFocus.requestFocus() } }
    Box(Modifier.fillMaxSize().background(RommTvColors.NightLo).safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            stringResource(R.string.achievements_title),
                            color = RommTvColors.TextPrimary,
                            style = MaterialTheme.typography.headlineSmall,
                        )
                        Text(
                            stringResource(
                                R.string.achievements_progress,
                                entries.count { it.unlocked }.toString(),
                                entries.size.toString(),
                            ),
                            color = RommTvColors.TextSecondary,
                        )
                    }
                    TvOutlinedButton(onClick = onBack, modifier = Modifier.focusRequester(backFocus)) {
                        Text(stringResource(R.string.video_options_return))
                    }
                }
            }
            items(entries) { entry -> AchievementRow(entry) }
        }
    }
}

@Composable
private fun AchievementRow(entry: Achievement) {
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (focused) RommTvColors.Romm600.copy(alpha = 0.5f) else RommTvColors.NightHi)
            // Focusable so a TV remote can scroll through the list.
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .padding(12.dp)
            .alpha(if (entry.unlocked) 1f else 0.65f),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(entry.badgeUrl, contentDescription = null, modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)))
        Column(Modifier.weight(1f)) {
            Text(entry.title, color = RommTvColors.TextPrimary, fontWeight = FontWeight.Bold)
            Text(entry.description, color = RommTvColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
            if (entry.progress.isNotBlank() && !entry.unlocked) {
                Text(entry.progress, color = RommTvColors.Romm300, style = MaterialTheme.typography.bodySmall)
            }
        }
        Text(entry.points.toString(), color = RommTvColors.Romm300, fontWeight = FontWeight.Bold)
    }
}

/** Login for RetroAchievements inside the app settings. */
@Composable
fun AchievementsSettings(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val account = remember { AchievementsAccount(context) }
    val scope = rememberCoroutineScope()
    var user by remember { mutableStateOf(account.user) }
    var name by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Int?>(null) }
    val touch = currentDeviceProfile().hasTouchscreen

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.achievements_setting), color = RommTvColors.Romm300, style = MaterialTheme.typography.titleLarge)
        val signedIn = user
        if (signedIn != null) {
            Text(stringResource(R.string.achievements_signed_in, signedIn), color = RommTvColors.TextPrimary)
            TvOutlinedButton(onClick = { account.forget(); user = null }) { Text(stringResource(R.string.ui_log_out)) }
        } else {
            Text(
                stringResource(R.string.achievements_explain),
                color = RommTvColors.TextSecondary,
                style = MaterialTheme.typography.bodySmall,
            )
            ControllerFriendlyTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.ui_username), color = RommTvColors.TextSecondary) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                touchEditEnabled = touch,
            )
            ControllerFriendlyTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text(stringResource(R.string.ui_password), color = RommTvColors.TextSecondary) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
                touchEditEnabled = touch,
            )
            TvButton(
                enabled = !busy && name.isNotBlank() && password.isNotEmpty(),
                onClick = {
                    busy = true
                    message = null
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            AchievementsApi.login(name.trim(), password, "AndROMeda/${BuildConfig.VERSION_NAME}")
                        }
                        message = when (result) {
                            is AchievementsLogin.Success -> if (account.save(result.user, result.token)) {
                                user = result.user
                                password = ""
                                null
                            } else {
                                R.string.achievements_not_saved
                            }
                            AchievementsLogin.Refused -> R.string.achievements_refused
                            AchievementsLogin.Offline -> R.string.achievements_offline
                        }
                        busy = false
                    }
                },
            ) { Text(stringResource(R.string.ui_log_in_2)) }
            message?.let { Text(stringResource(it), color = RommTvColors.Romm300) }
        }
        Spacer(Modifier.height(14.dp))
    }
}
