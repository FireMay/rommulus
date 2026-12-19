package com.romm.androidtv.library.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.romm.androidtv.R
import com.romm.androidtv.network.FoundRommServer
import com.romm.androidtv.network.RommServerFinder

/** Finds RomM in the home network; nothing is connected until the user picks a result. */
@Composable
fun ServerSearch(
    autoStart: Boolean,
    onPick: (origin: String) -> Unit,
    modifier: Modifier = Modifier,
    /** TV remote: put the cursor on the first result, so OK is enough. */
    focusFirstResult: Boolean = false,
    finder: RommServerFinder = remember { RommServerFinder() },
) {
    var run by remember { mutableIntStateOf(if (autoStart) 1 else 0) }
    var searching by remember { mutableStateOf(autoStart) }
    var found by remember { mutableStateOf<List<FoundRommServer>>(emptyList()) }

    val firstResult = remember { FocusRequester() }
    LaunchedEffect(found.isNotEmpty()) {
        if (found.isNotEmpty() && focusFirstResult) runCatching { firstResult.requestFocus() }
    }

    LaunchedEffect(run) {
        if (run == 0) return@LaunchedEffect
        found = emptyList()
        searching = true
        finder.search().collect { server -> if (server !in found) found = found + server }
        searching = false
    }

    Column(
        modifier = modifier.fillMaxWidth().testTag("server_search"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        found.forEachIndexed { index, server ->
            TvButton(
                onClick = { onPick(server.origin) },
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (index == 0) Modifier.focusRequester(firstResult) else Modifier),
            ) {
                Text(stringResource(R.string.server_search_result, server.origin.removePrefix("http://"), server.version))
            }
        }
        if (searching) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(20.dp), color = RommTvColors.Romm300, strokeWidth = 2.dp)
                Text(
                    stringResource(R.string.server_search_running),
                    color = RommTvColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else {
            if (run > 0 && found.isEmpty()) {
                Text(
                    stringResource(R.string.server_search_nothing),
                    color = RommTvColors.TextSecondary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            TvOutlinedButton(onClick = { run++ }) {
                Text(stringResource(if (run == 0) R.string.server_search_start else R.string.server_search_again))
            }
        }
    }
}
