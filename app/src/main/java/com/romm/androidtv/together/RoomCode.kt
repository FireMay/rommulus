package com.romm.androidtv.together

import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/** The eight characters two players share. Leaves out lookalikes such as 0/O and 1/I/L. */
object RoomCode {
    private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    const val LENGTH = 8

    fun create(random: SecureRandom = SecureRandom()): String =
        String(CharArray(LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] })

    /** Accepts what people type or paste ("abcd-efgh"), or null when it cannot be a code. */
    fun parse(typed: String): String? =
        typed.uppercase().filter { it.isLetterOrDigit() }.takeIf { code -> code.length == LENGTH && code.all { it in ALPHABET } }

    fun display(code: String): String = code.take(4) + "-" + code.drop(4)

    /** Announced in the home network instead of the code itself. */
    fun fingerprint(code: String): String = sha256("room:$code".toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    fun proof(nonce: ByteArray, code: String): ByteArray = sha256(nonce + code.toByteArray())

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
}

/** Where a game can be joined. [address] ("100.64.1.2:47830") works without the relay, e.g. over Tailscale. */
data class Invite(val code: String, val address: String? = null) {
    /** Web link for messengers, which only make http(s) links tappable. */
    fun link(relay: String, game: String): String = buildString {
        append(relay.trimEnd('/')).append("/j/").append(code)
        // After '#', so it stays on the phone and never reaches the relay.
        append("#g=").append(URLEncoder.encode(game, "UTF-8"))
        address?.let { append("&a=").append(it) }
    }

    companion object {
        /** `andromeda://join?c=CODE&a=HOST:PORT` */
        fun parse(code: String?, address: String?): Invite? {
            val valid = code?.let(RoomCode::parse) ?: return null
            return Invite(valid, address?.takeIf { Regex("\\d{1,3}(\\.\\d{1,3}){3}:\\d{1,5}").matches(it) })
        }
    }
}
