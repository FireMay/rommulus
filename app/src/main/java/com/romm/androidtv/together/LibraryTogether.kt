package com.romm.androidtv.together

import android.os.Bundle
import android.os.Process
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.romm.androidtv.BuildConfig
import com.romm.androidtv.R
import com.romm.androidtv.emulation.model.LaunchSpec
import com.romm.androidtv.library.ui.RommTvColors
import com.romm.androidtv.library.ui.TvButton
import com.romm.androidtv.library.ui.TvOutlinedButton
import com.romm.androidtv.romm.Handover
import com.romm.androidtv.romm.HandoverApi
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Extras that tell the emulation process how a game is to be started. */
object TogetherExtras {
    const val ROLE = "com.romm.androidtv.together.ROLE"
    const val CODE = "com.romm.androidtv.together.CODE"
    const val ADDRESS = "com.romm.androidtv.together.ADDRESS"
    const val FIRST = "com.romm.androidtv.together.FIRST"
    const val SECOND = "com.romm.androidtv.together.SECOND"
    const val HANDOVER = "com.romm.androidtv.together.HANDOVER"
    const val GAME = "com.romm.androidtv.together.GAME"
    const val RESULT_HANDOVER = "handover_state"
    const val RESULT_LINK = "open_link_lobby"

    const val COOP_GUEST = "coop-guest"
    const val LINK_HOST = "link-host"
    const val LINK_GUEST = "link-guest"
}

/**
 * The library side of playing together and of moving a game between devices:
 * finds the right game in this device's own library and starts it.
 */
class LibraryTogether(
    private val scope: CoroutineScope,
    private val api: HandoverApi,
    private val deviceName: String,
    private val cacheDir: File,
    private val stage: suspend (romId: Long) -> LaunchSpec?,
    private val launch: (romId: Long, extras: Bundle) -> Unit,
    private val notify: (message: Int) -> Unit,
) {
    var visible by mutableStateOf(false)
        private set
    private var join by mutableStateOf<JoinState>(JoinState.Idle)
    private var linkRom by mutableStateOf<Pair<Long, String>?>(null)
    private var offer by mutableStateOf<Handover?>(null)
    private val postponed = HashSet<Long>()
    private var work: Job? = null
    @Volatile private var room: RoomHost? = null
    @Volatile private var joined: RoomChannel? = null

    // ---- Joining ----

    fun openJoin() {
        linkRom = null
        join = JoinState.Idle
        visible = true
    }

    fun openInvite(invite: Invite) {
        openJoin()
        joinWith(invite)
    }

    /** From the pause menu of a Game Boy game, which was saved and closed for this. */
    fun openLink(romId: Long, game: String) {
        linkRom = romId to game
        join = JoinState.Idle
        visible = true
    }

    fun close() {
        visible = false
        work?.cancel()
        val openRoom = room
        val openChannel = joined
        room = null
        joined = null
        scope.launch(Dispatchers.IO) {
            openRoom?.close()
            openChannel?.close()
        }
    }

    private fun joinWith(invite: Invite) {
        work?.cancel()
        join = JoinState.Searching
        work = scope.launch {
            join = withContext(Dispatchers.IO) { lookAndPrepare(invite) } ?: return@launch
        }
    }

    /** Returns what to show, or null once the game was started. */
    private suspend fun lookAndPrepare(invite: Invite): JoinState? {
        val look = RoomGuest.join(invite, BuildConfig.TOGETHER_RELAY, JoinPurpose.LOOK)
            ?: return JoinState.Problem(R.string.join_not_found)
        val hello = GameHello.parse(look.hello)
        look.channel.close()
        if (hello == null || hello.version != GameHello.VERSION) return JoinState.Problem(R.string.join_other_version)
        if (hello.mode == TogetherMode.LINK) return joinLink(invite, hello)
        show(JoinState.Preparing(hello.game))
        val romId = findRom(hello) ?: return JoinState.Problem(R.string.join_missing_game, hello.game)
        start(romId, Bundle().apply {
            putString(TogetherExtras.ROLE, TogetherExtras.COOP_GUEST)
            putString(TogetherExtras.CODE, invite.code)
            putString(TogetherExtras.ADDRESS, invite.address)
        })
        return null
    }

    private suspend fun joinLink(invite: Invite, host: GameHello): JoinState? {
        // Opened by an invitation: without a game of one's own, both use the same cartridge.
        val ownRom = linkRom?.first ?: findRom(host) ?: return JoinState.Problem(R.string.join_missing_game, host.game)
        show(JoinState.Preparing(linkRom?.second ?: host.game))
        val own = stage(ownRom) ?: return JoinState.Problem(R.string.join_wait_server, linkRom?.second ?: host.game)
        // The relay frees the guest's seat a moment after the first look.
        Thread.sleep(400)
        val connection = RoomGuest.join(invite, BuildConfig.TOGETHER_RELAY, JoinPurpose.PLAY)
            ?: return JoinState.Problem(R.string.join_not_found)
        joined = connection.channel
        return meet(connection.channel, own, ownRom, invite, hosting = false).also {
            joined = null
            Thread.sleep(300)
            connection.channel.close()
        }
    }

    private fun hostLink() {
        val (romId, game) = linkRom ?: return
        work?.cancel()
        join = JoinState.Preparing(game)
        work = scope.launch(Dispatchers.IO) {
            val own = stage(romId)
            if (own?.contentPath == null) return@launch show(JoinState.Problem(R.string.join_wait_server, game))
            val code = RoomCode.create()
            val hello = helloFor(own, game)
            val opened = RoomHost(code, BuildConfig.TOGETHER_RELAY, { hello.toBytes() }, { channel ->
                runBlocking {
                    val problem = meet(channel, own, romId, Invite(code), hosting = true)
                    channel.close()
                    if (problem != null) show(problem)
                }
            })
            room = opened
            opened.start()
            val invite = Invite(code, RoomHost.tailscaleAddress()?.let { "$it:${opened.port}" })
            val link = if (BuildConfig.TOGETHER_RELAY.isNotBlank()) invite.link(BuildConfig.TOGETHER_RELAY, game)
            else "andromeda://join?c=$code" + invite.address?.let { "&a=$it" }.orEmpty()
            show(JoinState.Waiting(code, link, game))
        }
    }

    private suspend fun meet(
        channel: RoomChannel, own: LaunchSpec, ownRom: Long, invite: Invite, hosting: Boolean,
    ): JoinState? {
        val mine = helloFor(own, own.serverSaveFileName.substringBeforeLast('.'))
        val result = LinkLobby.meet(channel, mine) { other ->
            runBlocking {
                if (other.sha1 == mine.sha1) own.contentPath
                else findRom(other)?.let { stage(it) }?.contentPath?.takeIf { TogetherController.sha1(File(it)) == other.sha1 }
            }
        }
        return when (result) {
            is LinkLobby.Result.Ready<*> -> {
                if (hosting) {
                    Thread.sleep(300) // The last answer must reach the guest first.
                    room?.close()
                    room = null
                }
                val theirs = result.cartridge as String
                start(ownRom, Bundle().apply {
                    putString(TogetherExtras.ROLE, if (hosting) TogetherExtras.LINK_HOST else TogetherExtras.LINK_GUEST)
                    putString(TogetherExtras.CODE, invite.code)
                    putString(TogetherExtras.ADDRESS, invite.address)
                    putString(TogetherExtras.FIRST, if (hosting) own.contentPath else theirs)
                    putString(TogetherExtras.SECOND, if (hosting) theirs else own.contentPath)
                })
                null
            }
            is LinkLobby.Result.MissingHere -> JoinState.Problem(R.string.join_missing_game, result.game)
            is LinkLobby.Result.MissingThere -> JoinState.Problem(R.string.join_missing_there, result.game)
            LinkLobby.Result.Lost -> JoinState.Problem(R.string.join_failed)
        }
    }

    private fun helloFor(spec: LaunchSpec, game: String) = GameHello(
        mode = TogetherMode.LINK,
        core = TogetherController.LINK_CORE,
        sha1 = TogetherController.sha1(File(checkNotNull(spec.contentPath))),
        game = game,
        player = deviceName,
    )

    private fun findRom(hello: GameHello): Long? = try {
        api.romIdBySha1(hello.sha1)
    } catch (_: IOException) {
        null
    }

    private suspend fun show(state: JoinState) = withContext(Dispatchers.Main) { if (visible) join = state }

    private suspend fun start(romId: Long, extras: Bundle) = withContext(Dispatchers.Main) {
        if (!visible) return@withContext
        visible = false
        launch(romId, extras)
    }

    // ---- Moving a game between devices ----

    /** Uploads the state a finished game left behind. */
    fun send(romId: Long, game: String, coreId: String, state: File) {
        notify(R.string.handover_sending)
        scope.launch(Dispatchers.IO) {
            val sent = runCatching { api.send(romId, game, deviceName, coreId, deviceBits(), state.readBytes()) }.isSuccess
            state.delete()
            withContext(Dispatchers.Main) { notify(if (sent) R.string.handover_sent else R.string.handover_failed) }
        }
    }

    /** Looks for a game another device handed over. Called regularly while the library is open. */
    suspend fun refreshOffers() {
        if (offer != null || visible) return
        val found = withContext(Dispatchers.IO) { runCatching { api.list() }.getOrDefault(emptyList()) }
        offer = found.firstOrNull { it.stateId !in postponed && isForThisDevice(it, deviceName, Instant.now()) }
    }

    private fun accept(handover: Handover) {
        offer = null
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching { File(cacheDir, "handover.state").apply { writeBytes(api.download(handover)) } }.getOrNull()
            }
            if (file == null) return@launch notify(R.string.handover_failed)
            launch(handover.romId, Bundle().apply { putString(TogetherExtras.HANDOVER, file.absolutePath) })
            // Kept until the download is safe; from here on the normal save takes over.
            withContext(Dispatchers.IO) { runCatching { api.delete(listOf(handover.stateId)) } }
        }
    }

    private fun discard(handover: Handover) {
        offer = null
        postponed += handover.stateId
        scope.launch(Dispatchers.IO) { runCatching { api.delete(listOf(handover.stateId)) } }
    }

    @Composable
    fun Overlay() {
        if (visible) {
            JoinScreen(join, linkRom?.second, { joinWith(Invite(it)) }, ::hostLink, ::close)
            return
        }
        val handover = offer ?: return
        val fits = handover.fits(deviceBits())
        val focus = remember { FocusRequester() }
        LaunchedEffect(handover) { runCatching { focus.requestFocus() } }
        Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f))
                .clickable(remember { MutableInteractionSource() }, indication = null) {},
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier.padding(24.dp).widthIn(max = 440.dp).clip(RoundedCornerShape(18.dp))
                    .background(RommTvColors.NightLo).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.handover_title, handover.game),
                    color = RommTvColors.TextPrimary,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    stringResource(if (fits) R.string.handover_text else R.string.handover_unfit, handover.device),
                    color = RommTvColors.TextSecondary,
                )
                if (fits) {
                    TvButton(onClick = { accept(handover) }, modifier = Modifier.focusRequester(focus)) {
                        Text(stringResource(R.string.handover_continue))
                    }
                }
                TvOutlinedButton(
                    onClick = { postponed += handover.stateId; offer = null },
                    modifier = if (fits) Modifier else Modifier.focusRequester(focus),
                ) { Text(stringResource(R.string.handover_later)) }
                TvOutlinedButton(onClick = { discard(handover) }) { Text(stringResource(R.string.handover_discard)) }
            }
        }
    }

    companion object {
        fun deviceBits(): Int = if (Process.is64Bit()) 64 else 32

        /**
         * The device that handed a game over is not asked right away, but after a
         * while it may take the game back. Old leftovers no longer pop up.
         */
        internal fun isForThisDevice(handover: Handover, device: String, now: Instant): Boolean {
            val age = Duration.between(handover.createdAt, now)
            if (age > Duration.ofDays(14)) return false
            return handover.device != device.take(24) || age > Duration.ofMinutes(5)
        }
    }
}
