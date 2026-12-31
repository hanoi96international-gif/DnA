package de.ayutv.player.dna.engine

/**
 * Wie weit etwas der echten Zeit voraus ist (−: hinterher), seit der Sender läuft: die Uhr der Wiedergabe und, getrennt davon, der Ton, den
 * die Tonausgabe wirklich verbraucht hat.
 *
 * Ein Sender kommt in Echtzeit herein, sein Vorrat hält also nur, solange die Wiedergabe nicht schneller ist. Am 31.12. lief er auf einem von
 * vier gebremsten Geräten nach 19 s leer, obwohl alles ankam und nichts verloren ging: Es war mehr Ton verbraucht, als Zeit vergangen war.
 * Eilen beide gleich weit voraus, spielt die Tonausgabe zu schnell; eilt nur die Uhr voraus, ließ die App Ton aus.
 *
 * Gezählt wird nur von Stand zu Stand derselben Quelle: Mit einer neuen Tonausgabe oder nach einem Zeitsprung beginnt deren Zählung von vorn,
 * der Vorsprung bis dahin bleibt stehen. Ohne Android-Klassen.
 */
internal class RealTimePace {
    private var source: Any? = null
    private var lastUs = 0L
    private var lastRealUs = 0L

    /** Vorsprung (µs), Stand der letzten Meldung. */
    @get:Synchronized var aheadUs = 0L
        private set

    /** [source] steht gerade bei [positionUs]; [realUs] = echte Zeit ohne die Pausen. null = gerade nicht messbar. */
    @Synchronized fun note(source: Any?, positionUs: Long?, realUs: Long) {
        if (source == null || positionUs == null) {
            this.source = null
            return
        }
        if (source == this.source) aheadUs += (positionUs - lastUs) - (realUs - lastRealUs)
        this.source = source
        lastUs = positionUs
        lastRealUs = realUs
    }

    @Synchronized fun reset() {
        source = null
        aheadUs = 0L
    }
}
