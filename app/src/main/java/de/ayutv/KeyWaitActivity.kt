package de.ayutv

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import de.ayutv.data.security.Credentials

/**
 * Wartet auf den Schlüsselspeicher des Geräts und öffnet die App, sobald er antwortet (siehe [AyuApp.waitForKey]). Läuft im eigenen
 * Prozess und braucht nichts von ihr. Verlässt man die Seite, öffnet sie nichts mehr.
 */
class KeyWaitActivity : Activity() {
    @Volatile private var shown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            textSize = 20f
            setPadding(80, 40, 80, 40)
            text = "Dieses Gerät ist noch nicht so weit: Sein Schlüsselspeicher antwortet nicht. DnA-TV geht gleich von selbst auf. " +
                "Deine Playlists und Einstellungen sind alle noch da."
        }
        setContentView(text)
        Thread {
            for (second in 1..Int.MAX_VALUE) {
                Thread.sleep(1_000)
                if (isDestroyed) break
                if (Credentials.works()) {
                    runOnUiThread(::openApp)
                    break
                }
                if (second == LONG_S) runOnUiThread {
                    text.text = "Der Schlüsselspeicher dieses Geräts antwortet nicht. Bitte das Gerät neu starten – beim Fire TV den Stecker " +
                        "kurz ziehen. Deine Playlists und Einstellungen sind danach wieder da."
                }
            }
        }.start()
    }

    override fun onStart() {
        super.onStart()
        shown = true
    }

    override fun onStop() {
        super.onStop()
        shown = false
    }

    private fun openApp() {
        if (shown) startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    private companion object {
        /** Danach hilft Warten allein wohl nicht mehr. */
        const val LONG_S = 45
    }
}
