package de.ayutv.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** QR-Code zum Abfotografieren mit dem Handy, wie auf dem Fire TV (schwarz auf weiß). */
@Composable
fun QrCode(text: String, size: Dp = 150.dp, modifier: Modifier = Modifier) {
    val matrix = remember(text) { QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 1)) }
    Canvas(modifier.size(size).background(Color.White, RoundedCornerShape(8.dp)).padding(6.dp)) {
        // Ganze Bildpunkte je Feld: Sonst bleiben zwischen den Feldern feine helle Linien, an denen manche Handys scheitern.
        val cell = kotlin.math.floor(this.size.minDimension / matrix.width).coerceAtLeast(1f)
        val start = kotlin.math.floor((this.size.minDimension - cell * matrix.width) / 2)
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            if (matrix.get(x, y)) drawRect(Color.Black, Offset(start + x * cell, start + y * cell), Size(cell, cell))
        }
    }
}
