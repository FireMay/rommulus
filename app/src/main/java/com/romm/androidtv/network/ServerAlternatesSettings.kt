package com.romm.androidtv.network

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.romm.androidtv.BuildConfig
import com.romm.androidtv.R
import com.romm.androidtv.config.SettingsRepository
import com.romm.androidtv.library.ui.ControllerFriendlyTextField
import com.romm.androidtv.library.ui.RommTvColors
import com.romm.androidtv.library.ui.TvOutlinedButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Further addresses for the saved server; [savedFor] only makes it refresh after saving. */
@Composable
fun ServerAlternatesSettings(savedFor: String, touch: Boolean) {
    val context = LocalContext.current
    val primary = remember(savedFor) {
        SettingsRepository(context.getSharedPreferences(SettingsRepository.PREFS_NAME, android.content.Context.MODE_PRIVATE), BuildConfig.ROMM_ORIGIN)
            .currentProfile().origin
    }
    if (primary.isBlank()) return
    var round by remember { mutableIntStateOf(0) }
    val list = remember(primary, round) { ServerAlternates.alternates(primary) }
    var text by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var none by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun check() {
        if (checking) return
        checking = true
        scope.launch {
            val found = withContext(Dispatchers.IO) { runCatching { ServerAlternates.probe(primary, force = true) }.getOrNull() }
            checking = false
            status = found
            none = found == null
        }
    }
    LaunchedEffect(primary, round) { if (list.isNotEmpty()) check() }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.alt_title), color = RommTvColors.TextPrimary, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.alt_hint), color = RommTvColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
        list.forEach { address ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(address, color = RommTvColors.TextPrimary, modifier = Modifier.weight(1f))
                TvOutlinedButton(onClick = {
                    ServerAlternates.remove(primary, address)
                    round++
                }) { Text(stringResource(R.string.alt_remove)) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ControllerFriendlyTextField(
                value = text,
                onValueChange = { text = it; invalid = false },
                label = { Text(stringResource(R.string.alt_field), color = RommTvColors.TextSecondary) },
                placeholder = { Text("http://100.64.0.1:8095", color = RommTvColors.TextSecondary) },
                isError = invalid,
                touchEditEnabled = touch,
                modifier = Modifier.weight(1f),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = RommTvColors.NightLo,
                    unfocusedContainerColor = RommTvColors.NightLo,
                ),
            )
            TvOutlinedButton(onClick = {
                if (ServerAlternates.add(primary, text.trim())) {
                    text = ""
                    round++
                } else {
                    invalid = true
                }
            }) { Text(stringResource(R.string.alt_add)) }
        }
        if (invalid) Text(stringResource(R.string.alt_invalid), color = Color(0xFFf44336), style = MaterialTheme.typography.bodySmall)
        if (list.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    when {
                        checking -> stringResource(R.string.alt_checking)
                        none -> stringResource(R.string.alt_none)
                        else -> stringResource(R.string.alt_in_use, status ?: ServerAlternates.current(primary))
                    },
                    color = if (none) Color(0xFFf44336) else RommTvColors.TextSecondary,
                    modifier = Modifier.weight(1f),
                )
                TvOutlinedButton(onClick = ::check, enabled = !checking) { Text(stringResource(R.string.alt_check)) }
            }
        }
    }
}
