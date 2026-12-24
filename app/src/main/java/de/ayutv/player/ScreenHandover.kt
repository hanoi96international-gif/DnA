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
 * erst wieder durchsichtig und schließt, sobald die Menüs dahinter gezeichnet sind. Genauso von Player zu Player (nächste Folge): Der
 * nächste öffnet erst dann. Den Augenblick des Schließens selbst überbrückt [RateHolder].
 *
 * Ohne Android-Klassen, damit sich der Ablauf prüfen lässt ([ScreenHandoverTest]). Alles im Hauptthread.
 */
internal class ScreenHandover(private val screen: Screen) {
    interface Screen {
        /** Activity durchsichtig machen oder undurchsichtig. false: ging nicht (oder sie war es schon). */
        fun seeThrough(on: Boolean): Boolean

        fun after(ms: Long, block: () -> Unit)

        /** [drawn], sobald die Menüs dahinter ihr nächstes Bild gezeichnet haben. */
        fun menusNextPicture(drawn: () -> Unit)

        /** Den Wunsch über den Wechsel hinweg halten ([RateHolder]); [ready], sobald das wirkt. false: geht nicht. */
        fun hold(ready: () -> Unit): Boolean

        /** Die Menüs stehen, der Player darüber wird nicht mehr gebraucht: ausblenden. Kommt vor dem Schließen, höchstens einmal. */
        fun showMenus()
    }

    private enum class State { OPENING, SHOWING, LEAVING, LEFT }

    private var state = State.OPENING
    private var drawn = false
    private var entered = false
    private var settling = false
    private var menusReady = false
    private var held = false
    private var holdFresh = false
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
        drawn = true
        cover()
    }

    /** Android hat den Seitenwechsel zum Player abgeschlossen (Activity.onEnterAnimationComplete): Ab jetzt zählt sein Wunsch. */
    fun entered() {
        entered = true
        cover()
    }

    /** Eine der Meldungen blieb aus: nicht länger warten. */
    fun waitedLongEnough() {
        drawn = true
        entered = true
        cover()
    }

    private fun cover() {
        if (!drawn || !entered || settling || state != State.OPENING) return
        settling = true
        screen.after(SETTLE_MS) {
            if (state != State.OPENING) return@after
            state = State.SHOWING
            screen.seeThrough(false)
        }
    }

    /**
     * Verlassen: [close] schließt die Activity – sofort, oder sobald die Menüs dahinter stehen ([menusBehind]) und der Wunsch über den
     * Wechsel gehalten wird. Nur einmal.
     */
    fun leave(menusBehind: Boolean, close: () -> Unit) {
        if (leaving) return
        // Noch durchsichtig: Die Menüs sind ohnehin zu sehen.
        val stillOpen = state == State.OPENING
        if (!menusBehind || !stillOpen && !screen.seeThrough(true)) {
            state = State.LEFT
            return close()
        }
        state = State.LEAVING
        this.close = close
        hold()
        screen.after(MAX_WAIT_MS, ::finish)
        if (stillOpen) menusStand() else screen.menusNextPicture { screen.after(COMMIT_MS, ::menusStand) }
    }

    /** Hält nur gut 3 s ([RateHolder]). Zeichnen die Menüs erst später, von neuem. */
    private fun hold() {
        held = false
        holdFresh = true
        screen.after(HOLD_FRESH_MS) { holdFresh = false }
        if (!screen.hold { held = true; finishIfReady() }) held = true
    }

    private fun menusStand() {
        if (state != State.LEAVING || menusReady) return
        menusReady = true
        screen.showMenus()
        if (!holdFresh) hold()
        screen.after(HOLD_WAIT_MS, ::finish)
        finishIfReady()
    }

    private fun finishIfReady() {
        if (menusReady && held) finish()
    }

    private fun finish() {
        if (state != State.LEAVING) return
        state = State.LEFT
        close()
    }

    companion object {
        /** Nach dem ersten Bild so lange warten, bis Android es auch auf einem beschäftigten Gerät sicher zeigt. */
        const val SETTLE_MS = 1_000L
        /** So lange nach dem ersten Zeichnen gibt [waitedLongEnough] auf. */
        const val GIVE_UP_MS = 4_000L
        const val COMMIT_MS = 100L
        /** So lange wartet der Player höchstens noch auf [Screen.hold], wenn die Menüs schon stehen. */
        const val HOLD_WAIT_MS = 900L
        const val HOLD_FRESH_MS = 2_500L
        /** Zeichnen die Menüs so lange nichts, schließt der Player trotzdem. Früher zu schließen brächte sie nicht schneller auf den Bildschirm. */
        const val MAX_WAIT_MS = 6_000L
    }
}
