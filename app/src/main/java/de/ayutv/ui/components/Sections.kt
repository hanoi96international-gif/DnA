package de.ayutv.ui.components

import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable

/**
 * Abschnitte einer langen Seite, von denen immer nur einer offen ist. OK auf einer Überschrift klappt sie auf und den vorigen Abschnitt zu.
 * Liegt der darüber, rückt alles um seine Zeilen nach oben. Die Liste merkt sich aber nur die Nummer der obersten Zeile: Stand die im
 * zugeklappten Abschnitt, war danach viel weiter unten zu sehen und die gewählte Überschrift über den Rand hinaus verschwunden
 * (SettingsPagesTest 26.12., „TV-Guide“ bei offenen „Doppelten Sendern“). Hier bleibt sie, wo sie ist.
 *
 * Überschriften tragen den Schlüssel [keyOf], die Zeilen darunter stehen in [section].
 */
class Sections(private val list: LazyListState, private val current: () -> String?, private val change: (String?) -> Unit) {
    // Beides beim Aufbau der Liste gezählt, also immer der Stand, der gerade zu sehen ist.
    internal val order = ArrayList<String>()
    internal val rows = HashMap<String, Int>()

    internal fun isOpen(name: String) = current() == name

    fun toggle(name: String) {
        val open = current()
        val header = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == keyOf(name) }
        if (header != null && open != null && order.indexOf(open) in 0 until order.indexOf(name)) {
            list.requestScrollToItem((header.index - (rows[open] ?: 0)).coerceAtLeast(0), -header.offset)
        }
        change(if (open == name) null else name)
    }

    companion object {
        fun keyOf(name: String) = "group-$name"
    }
}

/** Zeilen des Abschnitts [name], nur wenn er offen ist. */
fun LazyListScope.section(sections: Sections, name: String, content: LazyListScope.() -> Unit) {
    if (name !in sections.order) sections.order += name
    if (sections.isOpen(name)) sections.rows[name] = Counting(this).apply(content).rows
}

private class Counting(private val scope: LazyListScope) : LazyListScope by scope {
    var rows = 0
        private set

    override fun item(key: Any?, contentType: Any?, content: @Composable LazyItemScope.() -> Unit) {
        rows++
        scope.item(key, contentType, content)
    }

    override fun items(count: Int, key: ((index: Int) -> Any)?, contentType: (index: Int) -> Any?, itemContent: @Composable LazyItemScope.(index: Int) -> Unit) {
        rows += count
        scope.items(count, key, contentType, itemContent)
    }
}
