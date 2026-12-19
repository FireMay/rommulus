package com.romm.androidtv.together

import java.io.IOException

/**
 * Before two Game Boys can be linked, each device needs both cartridges. The
 * lobby tells each side which game the other one brings and waits until both
 * found it in their own library.
 */
object LinkLobby {
    private const val CARTRIDGE = 'C'
    private const val FOUND = 'F'
    private const val MISSING = 'M'

    sealed interface Result {
        /** [cartridge] is whatever [find] returned for the other player's game. */
        data class Ready<T>(val cartridge: T, val other: GameHello) : Result
        data class MissingHere(val game: String) : Result
        data class MissingThere(val game: String) : Result
        data object Lost : Result
    }

    /** Both sides run the same steps. */
    fun <T : Any> meet(channel: RoomChannel, mine: GameHello, find: (GameHello) -> T?): Result = try {
        channel.send(CARTRIDGE, mine.toBytes())
        val other = GameHello.parse(await(channel, 15_000, CARTRIDGE)?.body ?: ByteArray(0))
        if (other == null || other.version != mine.version) {
            Result.Lost
        } else {
            val cartridge = find(other)
            channel.send(if (cartridge != null) FOUND else MISSING)
            val answer = await(channel, 180_000, FOUND, MISSING)
            when {
                cartridge == null -> Result.MissingHere(other.game)
                answer == null -> Result.Lost
                answer.type == MISSING -> Result.MissingThere(mine.game)
                else -> Result.Ready(cartridge, other)
            }
        }
    } catch (_: IOException) {
        Result.Lost
    }

    private fun await(channel: RoomChannel, timeoutMs: Long, vararg types: Char): RoomMessage? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val message = channel.receive(500) ?: continue
            if (message.type in types) return message
            if (message.type == RelayChannel.PEER_LEFT) return null
        }
        return null
    }
}
