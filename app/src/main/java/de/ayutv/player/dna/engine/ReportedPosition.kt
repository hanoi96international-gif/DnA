package de.ayutv.player.dna.engine

/**
 * Wiedergabestelle in einem an Media3 gemeldeten Zustand. Media3 fragt sie erst ab, wenn es sie braucht – nach einem Sprung also auch
 * die des Zustands davor. Lief sie einfach mit, war die „alte“ Stelle dann schon die neue: Jeder Sprung war 0 ms weit. Deshalb hielt
 * die Übersetzung den Film nach dem Spulen an der alten Stelle an (bis 40 s), DeepL holte an der neuen Stelle keinen Vorlauf, und die
 * Untertitel wurden nach einem großen Sprung nie am Ton nachgeprüft. Vor dem Springen hält [leave] die alte Stelle deshalb fest.
 */
internal class ReportedPosition(private val nowMs: () -> Long) {
    @Volatile private var leftAt: Long? = null

    fun get(): Long = leftAt ?: nowMs()

    /** Von hier wird gleich weggesprungen: Dieser Zustand gehört ab jetzt zur Stelle von eben. */
    fun leave() {
        if (leftAt == null) leftAt = nowMs()
    }
}
