package de.ayutv.player.dna.engine

import android.opengl.GLES20

/**
 * Zum Zeichnen hat jede Art von Bild ([K]) ihr eigenes Programm, statt eines für alle mit Abfragen: Macht der Prozessor die Arbeit der Grafikkarte mit (Emulator,
 * Geräte ohne Grafikchip), rechnet er für jeden Bildpunkt beide Zweige jeder Abfrage aus. Bis 0.80.5 lief so bei jedem gewöhnlichen Bild die
 * HDR-Umrechnung mit, und das Zeichnen dauerte dreimal so lange (gemessen mit SwiftShader: 97 statt 34 ms für Full HD). Übersetzt wird jedes beim ersten Mal. Alles auf dem Thread, der zeichnet.
 */
internal class GlPrograms<K : Any>(private val link: (K) -> Int) {
    /** Ein Programm und seine Stellschrauben; Ebenen heißen `sTex0`, `sTex1`, … */
    class Program(val id: Int) {
        private val places = HashMap<String, Int>()

        init {
            GLES20.glUseProgram(id)
            for (k in 0 until 3) GLES20.glGetUniformLocation(id, "sTex$k").let { if (it >= 0) GLES20.glUniform1i(it, k) }
        }

        /** Stelle von [name], -1 = hat es nicht (Android übergeht das Setzen dann). */
        operator fun get(name: String): Int = places.getOrPut(name) { GLES20.glGetUniformLocation(id, name) }
        val corner: Int = GLES20.glGetAttribLocation(id, "aPos")
    }

    private val programs = HashMap<K, Program>()
    private var current: Program? = null

    /** Ab jetzt wird mit dem Programm für [kind] gezeichnet. */
    fun use(kind: K): Program {
        val program = programs.getOrPut(kind) { Program(link(kind)).also { current = it } }
        if (program !== current) {
            GLES20.glUseProgram(program.id)
            current = program
        }
        return program
    }
}
