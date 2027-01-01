package de.ayutv.data.parental

import de.ayutv.data.toTheEnd
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import android.content.Context
import de.ayutv.data.db.AyuDatabase
import de.ayutv.data.db.GroupKind
import de.ayutv.data.db.LockedGroupEntity
import de.ayutv.data.settingsDataStore
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Kindersicherung: Gesperrte Gruppen verschwinden überall (Listen, TV-Guide, Suche, Zappen), bis sie mit
 * der PIN entsperrt werden. Nach jedem App-Start ist wieder alles gesperrt. Die PIN wird nur als
 * Prüfwert gespeichert, und Raten kostet immer mehr Zeit (siehe [PinLock]).
 */
class ParentalControl(private val context: Context, private val db: AyuDatabase) {
    data class LockedGroup(val playlistId: Long, val kind: GroupKind, val name: String)

    private val pinKey = stringPreferencesKey("parental_pin")
    private val groupsKey = stringPreferencesKey("parental_groups")
    private val triesKey = stringPreferencesKey("parental_tries")
    /** Eine Eingabe nach der anderen: Gleichzeitige zählten sonst zusammen nur einmal. */
    private val entering = Mutex()
    private val mutex = Mutex()
    private val _unlocked = MutableStateFlow(false)

    /** true = bis zum nächsten App-Start entsperrt. */
    val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

    val hasPin: Flow<Boolean> = context.settingsDataStore.data.map { !it[pinKey].isNullOrEmpty() }

    val lockedGroups: Flow<Set<LockedGroup>> = context.settingsDataStore.data.map { decode(it[groupsKey]) }

    suspend fun setPin(pin: String) {
        require(pin.length >= 4 && pin.all(Char::isDigit)) { "PIN: mindestens 4 Ziffern" }
        toTheEnd { context.settingsDataStore.edit { it[pinKey] = withContext(Dispatchers.Default) { PinLock.hash(pin) }; it.remove(triesKey) } }
    }

    /** PIN entfernen (nur mit der richtigen PIN): Danach ist nichts mehr gesperrt. */
    suspend fun removePin(pin: String): Boolean {
        if (!check(pin)) return false
        toTheEnd {
            context.settingsDataStore.edit { it.remove(pinKey) }
            _unlocked.value = false
            applyLocks()
        }
        return true
    }

    suspend fun hasPinNow(): Boolean = !context.settingsDataStore.data.first()[pinKey].isNullOrEmpty()

    /** So viele Sekunden nimmt die App nach zu vielen falschen Eingaben keine PIN an (0: sofort). */
    suspend fun waitSeconds(): Long = PinLock.Tries.of(context.settingsDataStore.data.first()[triesKey]).waitSeconds(System.currentTimeMillis())

    /** Was nach einer abgelehnten Eingabe dasteht. */
    suspend fun refusal(): String = waitSeconds().let { if (it > 0) PinLock.waitText(it) else "Falsche PIN." }

    suspend fun check(pin: String): Boolean = entering.withLock {
        val prefs = context.settingsDataStore.data.first()
        val stored = prefs[pinKey] ?: return@withLock false
        val tries = PinLock.Tries.of(prefs[triesKey])
        if (pin.isEmpty() || tries.waitSeconds(System.currentTimeMillis()) > 0) return@withLock false
        val right = withContext(Dispatchers.Default) { PinLock.matches(pin, stored) }
        if (!right) toTheEnd { context.settingsDataStore.edit { it[triesKey] = tries.failed(System.currentTimeMillis()).toString() } }
        else if (tries.wrong > 0 || PinLock.outdated(stored)) toTheEnd {
            context.settingsDataStore.edit {
                it.remove(triesKey)
                if (PinLock.outdated(stored)) it[pinKey] = withContext(Dispatchers.Default) { PinLock.hash(pin) }
            }
        }
        right
    }

    suspend fun unlock(pin: String): Boolean {
        if (!check(pin)) return false
        _unlocked.value = true
        applyLocks()
        return true
    }

    suspend fun lock() {
        _unlocked.value = false
        applyLocks()
    }

    /** Gruppe sperren oder freigeben: umschalten, was jetzt gilt, nicht was die Seite zuletzt gezeichnet hat (siehe [de.ayutv.data.repo.GroupBook.toggle]). */
    suspend fun toggleLocked(group: LockedGroup) = toTheEnd {
        context.settingsDataStore.edit { prefs ->
            val set = decode(prefs[groupsKey]).toMutableSet()
            if (!set.remove(group)) set += group
            prefs[groupsKey] = encode(set)
        }
        applyLocks()
    }

    /** Sperren in der Datenbank anwenden (beim Start, nach Ändern, Sperren und Entsperren). */
    // Zu Ende: Sonst stand „entsperrt“ schon da, die Listen blieben aber gesperrt (oder umgekehrt), wenn die Seite gleich schloss.
    suspend fun applyLocks() = toTheEnd { mutex.withLock {
        val prefs = context.settingsDataStore.data.first()
        val active = !_unlocked.value && !prefs[pinKey].isNullOrEmpty()
        // In einem Zug: Sonst standen die gesperrten Gruppen kurz offen in den Listen (nach einem Abbruch bis zum nächsten Start).
        db.withTransaction {
            db.lockedGroups().clear()
            if (active) db.lockedGroups().insertAll(decode(prefs[groupsKey]).map { LockedGroupEntity(it.playlistId, it.kind, it.name) })
        }
        db.changes.touch("locked_groups")
    } }

    private fun decode(raw: String?): Set<LockedGroup> = raw.orEmpty().split('\n').mapNotNullTo(HashSet()) { line ->
        val parts = line.split('\t', limit = 3)
        if (parts.size != 3) return@mapNotNullTo null
        val kind = GroupKind.entries.firstOrNull { it.name == parts[1] } ?: return@mapNotNullTo null
        LockedGroup(parts[0].toLongOrNull() ?: return@mapNotNullTo null, kind, parts[2])
    }

    private fun encode(groups: Set<LockedGroup>) = groups.joinToString("\n") { "${it.playlistId}\t${it.kind.name}\t${it.name}" }
}
