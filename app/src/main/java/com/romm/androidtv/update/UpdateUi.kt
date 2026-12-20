package com.romm.androidtv.update

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.romm.androidtv.R
import com.romm.androidtv.library.ui.RommTvColors
import com.romm.androidtv.library.ui.TvButton
import com.romm.androidtv.library.ui.TvOutlinedButton
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class UpdateState(
    val checking: Boolean = false,
    val found: AppUpdate? = null,
    val open: Boolean = false,
    val progress: Float? = null,
    val ready: File? = null,
    /** Answer to a search the player asked for, or a failed download. */
    val message: Int? = null,
)

/** Shared by the notice over the library and the entry in the settings. */
object UpdateCenter {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(UpdateState())
    val state: StateFlow<UpdateState> = _state.asStateFlow()
    private var download: Job? = null

    private fun prefs(context: Context) = context.getSharedPreferences("app_update", Context.MODE_PRIVATE)

    /** Once a day, silent unless there is something new that was not postponed. */
    fun checkQuietly(context: Context) {
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("checked", 0L) in 0 until DAY_MS) return
        check(context, quiet = true)
    }

    fun check(context: Context, quiet: Boolean = false) {
        if (_state.value.checking || download?.isActive == true) return
        val app = context.applicationContext
        _state.value = _state.value.copy(checking = true, message = null)
        scope.launch {
            val result = runCatching { AppUpdates.create(app).find() }
            if (result.isSuccess) prefs(app).edit().putLong("checked", System.currentTimeMillis()).apply()
            val found = result.getOrNull()
            _state.value = UpdateState(
                found = found,
                open = found != null && !(quiet && prefs(app).getInt("skipped", 0) == found.versionCode),
                message = when {
                    quiet || found != null -> null
                    result.isFailure -> R.string.update_offline
                    else -> R.string.update_none
                },
            )
        }
    }

    fun show() { _state.value = _state.value.copy(open = _state.value.found != null) }

    /** Not again by itself for this version; the settings still offer it. */
    fun later(context: Context) {
        download?.cancel()
        _state.value.found?.let { prefs(context).edit().putInt("skipped", it.versionCode).apply() }
        _state.value = _state.value.copy(open = false, progress = null, message = null)
    }

    fun install(context: Context) {
        val update = _state.value.found ?: return
        if (!AppUpdates.mayInstall(context)) {
            _state.value = _state.value.copy(message = if (AppUpdates.openInstallPermission(context)) R.string.update_permission else R.string.update_permission_manual)
            return
        }
        _state.value.ready?.takeIf { it.isFile }?.let { return startInstaller(context, it) }
        if (download?.isActive == true) return
        _state.value = _state.value.copy(progress = 0f, message = null)
        download = scope.launch {
            val result = runCatching {
                AppUpdates.create(context.applicationContext).download(update) { part ->
                    if (download?.isCancelled == true) throw java.io.IOException("cancelled")
                    val shown = _state.value.progress ?: 0f
                    if (part - shown >= 0.01f) _state.value = _state.value.copy(progress = part.coerceAtMost(1f))
                }
            }
            if (download?.isCancelled == true) return@launch
            val apk = result.getOrNull()
            _state.value = _state.value.copy(progress = null, ready = apk, message = if (apk == null) R.string.update_failed else null)
            if (apk != null) launch(Dispatchers.Main) { startInstaller(context, apk) }
        }
    }

    fun permissionGranted(context: Context) {
        if (_state.value.message == R.string.update_permission && AppUpdates.mayInstall(context)) install(context)
    }

    private fun startInstaller(context: Context, apk: File) {
        if (!AppUpdates.install(context, apk)) _state.value = _state.value.copy(message = R.string.update_failed)
    }

    private const val DAY_MS = 24 * 60 * 60 * 1000L
}

@Composable
fun UpdateNotice() {
    val state by UpdateCenter.state.collectAsState()
    val update = state.found
    if (!state.open || update == null) return
    val context = LocalContext.current
    val language = androidx.compose.ui.platform.LocalConfiguration.current.locales[0].language
    val focus = remember { FocusRequester() }
    LaunchedEffect(update, state.progress != null) { runCatching { focus.requestFocus() } }
    // Back from the system page with the permission granted: go on without another tap.
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { UpdateCenter.permissionGranted(context) }
    }
    BackHandler { UpdateCenter.later(context) }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).clickable(enabled = false) {},
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.padding(20.dp).widthIn(max = 480.dp).clip(RoundedCornerShape(18.dp)).background(RommTvColors.NightLo).padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.update_title, update.versionName),
                color = RommTvColors.TextPrimary,
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                update.notesFor(language),
                color = RommTvColors.TextSecondary,
                modifier = Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState()),
            )
            state.progress?.let {
                LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth(), color = RommTvColors.Romm300)
                Text(
                    stringResource(R.string.update_loading, (it * 100).toInt().toString(), (update.size / 1_000_000).toString()),
                    color = RommTvColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            state.message?.let { Text(stringResource(it), color = RommTvColors.Romm300) }
            val loading = state.progress != null
            if (!loading) {
                TvButton(
                    onClick = { UpdateCenter.install(context) },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                ) { Text(stringResource(R.string.update_install)) }
            }
            TvOutlinedButton(
                onClick = { UpdateCenter.later(context) },
                modifier = if (loading) Modifier.fillMaxWidth().focusRequester(focus) else Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(if (loading) R.string.state_cancel else R.string.handover_later))
            }
        }
    }
}

/** Button and answer below the version number. */
@Composable
fun UpdateSettings(modifier: Modifier = Modifier) {
    val state by UpdateCenter.state.collectAsState()
    val context = LocalContext.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TvOutlinedButton(onClick = {
            if (state.found != null) UpdateCenter.show() else UpdateCenter.check(context)
        }) {
            val found = state.found
            Text(
                when {
                    state.checking -> stringResource(R.string.update_checking)
                    found != null -> stringResource(R.string.update_title, found.versionName)
                    else -> stringResource(R.string.update_search)
                },
            )
        }
        if (!state.open) state.message?.let { Text(stringResource(it), color = RommTvColors.TextSecondary) }
    }
}
