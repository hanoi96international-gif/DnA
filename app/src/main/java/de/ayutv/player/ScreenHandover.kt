package de.ayutv.player

/**
 * Seitenwechsel zwischen Menüs und Player, ohne dass der Fernseher auf seinen Standard (59,94 Hz) springt.
 *
 * Ursache des Sprungs (Kurzbericht 24.12.: beim Öffnen eines Films 0,47 s lang 59,94 Hz, HDMI handelte zweimal neu aus): Android 11
 * beachtet die Modusnummer eines Fensters nicht, solange dessen Seite auf ihr erstes Bild wartet oder animiert
 * (RefreshRatePolicy.getPreferredModeId, ActivityRecord.isWaitingForTransitionStart). Beim Öffnen des Players betrifft das ihn und die
 * Menüs zugleich, bis er gezeichnet hat – auf dem Fire TV rund eine halbe Sekunde. Dann verlangt niemand etwas, und der Fernseher
 * bekommt den Standardmodus. Die Bildwiederholrate, die jedes Fenster zusätzlich nennt ([FrameRateMatcher]), überbrückt das in
 * Android 11 eigentlich (gemessen im Emulator), auf dem Fire TV sprang er trotzdem. Braucht der Player über 5 s bis zum ersten Bild,
 * blendet Android die Menüs vorher aus, dann hilft auch sie nicht.
 *
 * Deshalb liegen beide kurz übereinander: Der Player öffnet als durchsichtige Activity (Theme.AyuTV.Player.OverMenus), so bleiben die
 * Menüs sichtbar, bis sein erstes Bild steht. Dann wird er undurchsichtig, und die Menüs halten an wie bisher. Beim Verlassen wird er
 * erst wieder durchsichtig und schließt, sobald die Menüs dahinter gezeichnet sind.
 *
 * Ohne Android-Klassen, damit sich der Ablauf prüfen lässt ([ScreenHandoverTest]). Alles im Hauptthread.
 */
internal class ScreenHandover(private val screen: Screen) {
    interface Screen {
        /** Activity durchsichtig machen oder undurchsichtig. false: ging nicht (oder sie war es schon). */
        fun seeThrough(on: Boolean): Boolean

        fun after(ms: Long, block: () -> Unit)
    }

    private enum class State { OPENING, SHOWING, LEAVING, LEFT }

    private var state = State.OPENING
    private var drawn = false
    private var close: () -> Unit = {}

    /** Der Player wird gerade verlassen: keine Tasten mehr, keine Wiedergabe. */
    val leaving: Boolean get() = state == State.LEAVING || state == State.LEFT

    /** Hinter dem Player liegen nicht die Menüs (anderer Player, Startseite des Geräts): gleich undurchsichtig, wie früher. */
    fun nothingBehind() {
        if (state != State.OPENING) return
        state = State.SHOWING
        screen.seeThrough(false)
    }

    /** Das erste Bild des Players ist unterwegs zum Bildschirm. */
    fun drawn() {
        if (drawn || state != State.OPENING) return
        drawn = true
        screen.after(SETTLE_MS) {
            if (state != State.OPENING) return@after
            state = State.SHOWING
            screen.seeThrough(false)
        }
    }

    /** Verlassen: [close] schließt die Activity – sofort, oder sobald die Menüs dahinter stehen ([menusBehind]). Nur einmal. */
    fun leave(menusBehind: Boolean, close: () -> Unit) {
        when (state) {
            State.LEAVING, State.LEFT -> return
            // Noch durchsichtig: Die Menüs sind ohnehin zu sehen.
            State.OPENING -> Unit
            State.SHOWING -> if (menusBehind && screen.seeThrough(true)) {
                state = State.LEAVING
                this.close = close
                screen.after(MAX_WAIT_MS, ::finish)
                return
            }
        }
        state = State.LEFT
        close()
    }

    /** Die Menüs hinter dem Player haben ihr erstes Bild gezeichnet. */
    fun menusDrawn() {
        if (state == State.LEAVING) screen.after(COMMIT_MS, ::finish)
    }

    private fun finish() {
        if (state != State.LEAVING) return
        state = State.LEFT
        close()
    }

    companion object {
        /** Nach dem ersten Bild so lange warten, bis Android es sicher zeigt. */
        const val SETTLE_MS = 400L
        const val COMMIT_MS = 100L
        /** Zeichnen die Menüs so lange nichts, schließt der Player trotzdem. Früher zu schließen brächte sie nicht schneller auf den Bildschirm. */
        const val MAX_WAIT_MS = 3_000L
    }
}
