package de.ayutv.desktop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import de.ayutv.data.parse.EpgMatcher
import de.ayutv.desktop.data.Channel
import de.ayutv.desktop.data.display
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Ein Programm zur Auswahl: der Sender, der es zeigt, und was dort gerade läuft. */
private class Choice(val key: String, val name: String, val running: String?)

/**
 * „TV-Guide zuordnen“: Zeigt ein Sender das falsche oder kein Programm, von Hand das eines anderen Senders nehmen (ähnliche Namen
 * zuerst). Gilt dauerhaft, auch nach dem Neuladen des TV-Guides, bis „Automatisch“ gewählt wird.
 */
@Composable
fun GuideChoiceDialog(app: AppState, channel: Channel, onDismiss: () -> Unit) {
    val user by app.store.user.collectAsState()
    var filter by remember { mutableStateOf("") }
    val chosen = user.guideChoices[channel.key]
    val all by produceState<List<Choice>?>(null, channel.key) {
        value = withContext(Dispatchers.Default) {
            val guide = app.store.rawGuide
            val now = System.currentTimeMillis()
            // Fassungen eines Senders haben dasselbe Programm: einmal genügt.
            val others = app.store.channels().filter { it.key != channel.key && it.key in guide }
                .distinctBy { guide.getValue(it.key) }
                .map { c -> Choice(c.key, c.name, app.store.programmes(c).let { nowOf(it, now) }?.display()) }
            EpgMatcher.rank(channel.name, others, { it.key }, { it.name })
        }
    }
    val field = remember { FocusRequester() }
    fun pick(source: String?, name: String?) {
        app.store.setGuideSource(channel.key, source)
        app.toast(if (name == null) "„${channel.name}“ zeigt wieder das automatisch zugeordnete Programm" else "„${channel.name}“ zeigt jetzt das Programm von „$name“")
        onDismiss()
    }
    Overlay(app, onDismiss, width = 620) {
        Column {
            Label("TV-Guide für „${channel.name}“", Type.heading, maxLines = 2)
            Label("Den Sender wählen, dessen Programm stimmt. Gilt dauerhaft.", Type.small)
            Spacer(Modifier.height(8.dp))
            Field("Sender oder laufende Sendung suchen", filter, { filter = it }, focusRequester = field)
            Spacer(Modifier.height(8.dp))
            val list = all
            when {
                list == null -> Label("Wird sortiert …", Type.small)
                list.isEmpty() -> Label("Noch kein TV-Guide geladen.", Type.small)
                else -> {
                    val shown = remember(list, filter) {
                        val f = filter.trim()
                        list.asSequence().filter { f.isEmpty() || it.name.contains(f, ignoreCase = true) || it.running?.contains(f, ignoreCase = true) == true }.take(200).toList()
                    }
                    LazyColumn {
                        if (chosen != null) item(key = "auto") { ListRow("↺  Automatisch zuordnen", { pick(null, null) }) }
                        items(shown, key = { it.key }) { c ->
                            ListRow(c.name, { pick(c.key, c.name) }, subtitle = c.running?.let { "Läuft: $it" }, selected = c.key == chosen)
                        }
                    }
                }
            }
        }
    }
    FocusOnShow(field)
}
