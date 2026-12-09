// SpotifyPkceCallbackActivity.kt
// Dedicated translucent Activity (matching Mochy's DiscordLoginActivity / CloudLoginActivity pattern)
// that reliably receives Spotify's mochyspotify://callback?code=... PKCE redirect from the browser,
// forwards it to SpotifyRemoteEngine, and brings MainActivity back to the front.

package com.mochyy.mochymusic.playback.spotify

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.mochyy.mochymusic.MainActivity
import dagger.hilt.android.EntryPointAccessors

class SpotifyPkceCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        intent?.data?.let { redirect ->
            runCatching {
                EntryPointAccessors
                    .fromApplication(applicationContext, SpotifyRemoteEntryPoint::class.java)
                    .spotifyRemoteEngine()
                    .handlePkceCallback(redirect, hostActivity = null)
            }
        }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}
