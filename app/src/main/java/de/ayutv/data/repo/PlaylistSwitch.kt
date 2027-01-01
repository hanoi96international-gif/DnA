package de.ayutv.data.repo

import de.ayutv.data.toTheEnd
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Playlists ein- und ausschalten. Der Schalter gilt vom Tastendruck an, auch wenn die Datenbank noch wartet, und ein Druck schaltet um, was jetzt gilt.
 *
 * Bis 0.80.5 ging die Seite von dem aus, was sie zuletzt gezeichnet hatte: Zweimal schnell gedrückt hieß zweimal „aus“. Und lief das Aufräumen nach
 * „aus“ noch, während schon wieder „an“ galt, stand die Playlist danach ohne Programm da.
 */
internal class PlaylistSwitch(private val target: Target) {
    /** Wo der Schalter gespeichert ist und was beim Ausschalten zu tun ist (für Tests austauschbar). */
    interface Target {
        /** null: Diese Playlist gibt es nicht (mehr). */
        suspend fun enabled(id: Long): Boolean?
        suspend fun store(id: Long, on: Boolean)
        /** Ausgeschaltet: Laden abbrechen, Programm entfernen. */
        suspend fun leave(id: Long)
    }

    private val _wishes = MutableStateFlow<Map<Long, Boolean>>(emptyMap())
    /** Umgeschaltet, aber noch nicht gespeichert. */
    val wishes: StateFlow<Map<Long, Boolean>> = _wishes
    private val pressing = Mutex()
    private val working = Mutex()

    /** [wanted]: bisher an? → soll sie an sein? Liefert true, wenn sie jetzt an ist und geladen werden darf; false, wenn nicht oder ein späterer Druck gilt. */
    suspend fun switch(id: Long, wanted: (Boolean) -> Boolean): Boolean = toTheEnd {
        val on = pressing.withLock {
            val now = _wishes.value[id] ?: target.enabled(id) ?: return@toTheEnd false
            wanted(now).also { on -> _wishes.update { it + (id to on) } }
        }
        working.withLock {
            // Inzwischen wieder umgeschaltet oder vom vorigen Druck schon erledigt.
            if (_wishes.value[id] != on) return@toTheEnd false
            try {
                target.store(id, on)
                if (!on) target.leave(id)
            } finally {
                // Ein neuer Druck in der Zwischenzeit bleibt stehen und kommt gleich dran. Ging das Speichern nicht, gilt wieder, was gespeichert ist.
                _wishes.update { if (it[id] == on) it - id else it }
            }
        }
        on
    }
}
