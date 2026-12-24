package de.ayutv.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import de.ayutv.ui.components.lineShape
import org.junit.Assert.assertEquals
import org.junit.Test

/** Rahmen der sparsamen Zeilen (Fire TV Stick): Ohne eigene Form folgen sie der Zeile – sonst wäre die gewählte nicht umrandet. */
class LineShapeTest {
    private val tile = RoundedCornerShape(8.dp)
    private val stroke = BorderStroke(2.dp, Color.Red)

    @Test
    fun frameWithoutOwnShapeFollowsTheTile() = assertEquals(tile, lineShape(Border(stroke), tile))

    @Test
    fun ownShapeWins() {
        val own = RoundedCornerShape(20.dp)
        assertEquals(own, lineShape(Border(stroke, shape = own), tile))
    }
}
