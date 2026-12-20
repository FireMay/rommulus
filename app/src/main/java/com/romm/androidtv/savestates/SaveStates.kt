package com.romm.androidtv.savestates

import android.graphics.Bitmap
import java.io.File

/** One place to keep the exact position of a game. */
data class SaveStateSlot(val index: Int, val savedAt: Long?, val picture: File?) {
    val filled get() = savedAt != null
    /** Filled by the app itself right before another state is loaded. */
    val automatic get() = index == SaveStates.AUTOMATIC
}

/**
 * The save states of one game for one user, kept on this device.
 *
 * [capture] and [restore] are the native calls; both only work on the core that wrote the state,
 * which is why the core is part of the folder.
 */
class SaveStates(
    private val folder: File,
    private val capture: (String) -> Boolean,
    private val restore: (String) -> Boolean,
) {
    fun slots(): List<SaveStateSlot> = (1..SLOTS).map(::slot) + listOfNotNull(slot(AUTOMATIC).takeIf { it.filled })

    private fun slot(index: Int): SaveStateSlot {
        val state = stateFile(index)
        val saved = state.isFile && state.length() > 0
        return SaveStateSlot(
            index,
            state.lastModified().takeIf { saved },
            pictureFile(index).takeIf { saved && it.isFile },
        )
    }

    /** Writes next to the old state first, so a failure never costs the one that is there. */
    @Synchronized
    fun save(index: Int, picture: Bitmap?): Boolean {
        folder.mkdirs()
        val fresh = File(folder, "new.state")
        fresh.delete()
        if (!capture(fresh.absolutePath) || fresh.length() == 0L) {
            fresh.delete()
            return false
        }
        // A picture of an older position next to a new state would mislead.
        pictureFile(index).delete()
        if (!fresh.renameTo(stateFile(index))) {
            fresh.delete()
            return false
        }
        if (picture != null) {
            runCatching { pictureFile(index).outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 88, it) } }
                .onFailure { pictureFile(index).delete() }
        }
        return true
    }

    /** Keeps the present position in the automatic slot, so that a wrong tap can be undone. */
    @Synchronized
    fun load(index: Int, picture: Bitmap?): Boolean {
        val wanted = stateFile(index)
        if (!wanted.isFile) return false
        if (index == AUTOMATIC) return restore(wanted.absolutePath)
        save(AUTOMATIC, picture)
        return restore(wanted.absolutePath)
    }

    @Synchronized
    fun delete(index: Int) {
        stateFile(index).delete()
        pictureFile(index).delete()
    }

    private fun stateFile(index: Int) = File(folder, "$index.state")
    private fun pictureFile(index: Int) = File(folder, "$index.jpg")

    companion object {
        const val SLOTS = 8
        const val AUTOMATIC = 0

        /**
         * [savePath] is the game's own save file, `saves/<server>/<user>/<game>/<hash>/<slot>/<file>`:
         * everything above the slot separates servers, users, games and versions.
         */
        fun folder(filesDir: File, savePath: String, coreId: String): File {
            val game = File(savePath).absoluteFile.parentFile?.parentFile?.absolutePath.orEmpty()
            val key = java.security.MessageDigest.getInstance("SHA-1").digest(game.toByteArray())
                .joinToString("") { "%02x".format(it) }
            return File(filesDir, "save_states/$key/${coreId.replace(Regex("[^a-zA-Z0-9._-]"), "_")}")
        }
    }
}
