package com.romm.androidtv.savestates

import com.romm.androidtv.emulation.model.SavePathPolicy
import java.io.File
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SaveStatesTest {
    @TempDir lateinit var tmp: File
    private var game = "start"
    private var works = true

    private fun states() = SaveStates(
        File(tmp, "a/b"),
        capture = { path -> if (works) File(path).writeText(game); works },
        restore = { path -> if (works) game = File(path).readText(); works },
    )

    @Test fun `saves and loads the exact moment`() {
        val states = states()
        assertThat(states.slots().map { it.filled }).isEqualTo(List(SaveStates.SLOTS) { false })
        game = "boss"
        assertThat(states.save(3, null)).isTrue()
        game = "lost"
        assertThat(states.load(3, null)).isTrue()
        assertThat(game).isEqualTo("boss")
    }

    @Test fun `loading can be undone`() {
        val states = states()
        states.save(1, null)
        game = "far ahead"
        states.load(1, null)
        assertThat(game).isEqualTo("start")
        assertThat(states.slots().last().automatic).isTrue()
        states.load(SaveStates.AUTOMATIC, null)
        assertThat(game).isEqualTo("far ahead")
    }

    @Test fun `a failed save keeps the old state`() {
        val states = states()
        states.save(2, null)
        works = false
        assertThat(states.save(2, null)).isFalse()
        works = true
        game = "other"
        states.load(2, null)
        assertThat(game).isEqualTo("start")
    }

    @Test fun `an empty or deleted slot does nothing`() {
        val states = states()
        assertThat(states.load(5, null)).isFalse()
        states.save(5, null)
        states.delete(5)
        assertThat(states.slots().none { it.filled }).isTrue()
    }

    @Test fun `games and cores do not share states`() {
        fun folder(game: Long, slot: String, core: String) =
            SaveStates.folder(tmp, SavePathPolicy.slotSramPath(tmp, "server", "nils", game, "hash", slot), core)
        val one = folder(1, "autosave", "snes9x")
        assertThat(folder(1, "slot-2", "snes9x")).isEqualTo(one)
        assertThat(folder(2, "autosave", "snes9x")).isNotEqualTo(one)
        assertThat(folder(1, "autosave", "fceumm")).isNotEqualTo(one)
    }
}
