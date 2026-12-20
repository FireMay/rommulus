package com.romm.androidtv.savestates

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.romm.androidtv.R
import com.romm.androidtv.library.ui.RommTvColors
import com.romm.androidtv.library.ui.TvButton
import com.romm.androidtv.library.ui.TvOutlinedButton
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The picture the game shows right now; the surface holds nothing but the game. */
fun captureGamePicture(root: View, onPicture: (Bitmap) -> Unit) {
    val surface = findSurface(root) ?: return
    if (surface.width <= 0 || surface.height <= 0 || !surface.holder.surface.isValid) return
    val width = 480
    val height = (width.toLong() * surface.height / surface.width).toInt().coerceIn(120, 960)
    val picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    runCatching {
        PixelCopy.request(surface, picture, { result ->
            if (result == PixelCopy.SUCCESS) onPicture(picture)
        }, Handler(Looper.getMainLooper()))
    }
}

private fun findSurface(view: View): SurfaceView? = when (view) {
    is SurfaceView -> view
    is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findSurface(view.getChildAt(it)) }
    else -> null
}

/** All save states of the running, paused game. */
@Composable
fun SaveStatesScreen(states: SaveStates, picture: () -> Bitmap?, onLoaded: () -> Unit, onBack: () -> Unit) {
    var round by remember { mutableIntStateOf(0) }
    val slots by produceState<List<SaveStateSlot>>(emptyList(), round) { value = withContext(Dispatchers.IO) { states.slots() } }
    var chosen by remember { mutableStateOf<SaveStateSlot?>(null) }
    var message by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    var lastIndex by remember { mutableIntStateOf(1) }
    val scope = rememberCoroutineScope()
    val slotFocus = remember { FocusRequester() }

    fun work(action: () -> Boolean, failed: Int, done: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching(action).getOrDefault(false) }
            busy = false
            chosen = null
            round++
            if (ok) done() else message = failed
        }
    }
    fun save(index: Int) = work({ states.save(index, picture()) }, R.string.state_save_failed) { message = R.string.state_saved }

    LaunchedEffect(slots.isNotEmpty(), chosen, slots) {
        if (slots.isNotEmpty() && chosen == null) runCatching { slotFocus.requestFocus() }
    }

    Box(Modifier.fillMaxSize().background(RommTvColors.NightLo).safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 900.dp).fillMaxWidth().padding(horizontal = 24.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.state_title), color = RommTvColors.TextPrimary, style = MaterialTheme.typography.headlineSmall)
                    Text(
                        stringResource(message ?: R.string.state_hint),
                        color = if (message == null) RommTvColors.TextSecondary else RommTvColors.Romm300,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TvOutlinedButton(onClick = onBack, enabled = chosen == null) { Text(stringResource(R.string.video_options_return)) }
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(170.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(slots, key = { it.index }) { slot ->
                    SlotCard(
                        slot = slot,
                        // Not while busy: a disabled card would hand a remote's focus to another button.
                        enabled = chosen == null,
                        modifier = if (slot.index == lastIndex) Modifier.focusRequester(slotFocus) else Modifier,
                    ) {
                        lastIndex = slot.index
                        message = null
                        if (slot.filled) chosen = slot else save(slot.index)
                    }
                }
            }
        }
        chosen?.let { slot ->
            SlotDialog(
                slot = slot,
                busy = busy,
                onLoad = { work({ states.load(slot.index, picture()) }, R.string.state_load_failed, onLoaded) },
                onOverwrite = { save(slot.index) },
                onDelete = {
                    if (slot.automatic) lastIndex = 1
                    work({ states.delete(slot.index); true }, R.string.state_save_failed) { message = R.string.state_deleted }
                },
                onCancel = { chosen = null },
            )
        }
    }
}

@Composable
private fun slotName(slot: SaveStateSlot) =
    if (slot.automatic) stringResource(R.string.state_automatic) else stringResource(R.string.state_slot, slot.index.toString())

@Composable
private fun SlotCard(slot: SaveStateSlot, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Column(
        modifier
            .onFocusChanged { focused = it.isFocused }
            .clip(RoundedCornerShape(12.dp))
            .background(RommTvColors.NightHi)
            .border(2.dp, if (focused) RommTvColors.Romm300 else Color.Transparent, RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(8.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(4f / 3f).clip(RoundedCornerShape(8.dp)).background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            val picture = slotPicture(slot)
            when {
                picture != null -> Image(picture.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                !slot.filled -> Text("+", color = RommTvColors.Romm300, style = MaterialTheme.typography.headlineMedium)
            }
        }
        Text(
            slotName(slot),
            color = RommTvColors.TextPrimary,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            modifier = Modifier.padding(top = 6.dp),
        )
        Text(
            slot.savedAt?.let(::date) ?: stringResource(R.string.state_empty),
            color = RommTvColors.TextSecondary,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
        )
    }
}

@Composable
private fun slotPicture(slot: SaveStateSlot): Bitmap? {
    val file: File? = slot.picture
    val picture by produceState<Bitmap?>(null, file, slot.savedAt) {
        value = file?.let { withContext(Dispatchers.IO) { BitmapFactory.decodeFile(it.absolutePath) } }
    }
    return picture
}

private fun date(time: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time))

@Composable
private fun SlotDialog(
    slot: SaveStateSlot,
    busy: Boolean,
    onLoad: () -> Unit,
    onOverwrite: () -> Unit,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(slot) { runCatching { focus.requestFocus() } }
    androidx.activity.compose.BackHandler(onBack = onCancel)
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.7f)).clickable(enabled = false) {},
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.padding(16.dp).widthIn(max = 420.dp).clip(RoundedCornerShape(18.dp))
                .background(RommTvColors.NightLo).border(1.dp, RommTvColors.NightHi, RoundedCornerShape(18.dp)).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                slotName(slot) + slot.savedAt?.let { " · " + date(it) }.orEmpty(),
                color = RommTvColors.TextPrimary,
                style = MaterialTheme.typography.titleLarge,
            )
            Text(stringResource(if (slot.automatic) R.string.state_automatic_note else R.string.state_load_note), color = RommTvColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
            TvButton(onClick = onLoad, enabled = !busy, modifier = Modifier.fillMaxWidth().focusRequester(focus)) {
                Text(stringResource(R.string.state_load))
            }
            if (!slot.automatic) {
                TvOutlinedButton(onClick = onOverwrite, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.state_overwrite))
                }
            }
            TvOutlinedButton(onClick = onDelete, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.state_delete)) }
            TvOutlinedButton(onClick = onCancel, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.state_cancel)) }
        }
    }
}
