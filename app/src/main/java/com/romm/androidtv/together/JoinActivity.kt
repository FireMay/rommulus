package com.romm.androidtv.together

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.romm.androidtv.MainActivity

/** Receives `andromeda://join?c=CODE&a=HOST:PORT` from an invitation and hands it to the library. */
class JoinActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val link = intent?.data?.takeIf { it.scheme == "andromeda" && it.host == "join" && it.isHierarchical }
        val invite = Invite.parse(link?.getQueryParameter("c"), link?.getQueryParameter("a"))
        if (invite != null) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_CODE, invite.code)
                    .putExtra(EXTRA_ADDRESS, invite.address),
            )
        }
        finish()
    }

    companion object {
        const val EXTRA_CODE = "com.romm.androidtv.together.JOIN_CODE"
        const val EXTRA_ADDRESS = "com.romm.androidtv.together.JOIN_ADDRESS"
    }
}
