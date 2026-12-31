package de.ayutv.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * QR-Code zum Abfotografieren mit dem Handy (schwarz auf weiß, scharf skaliert). Gerechnet wird im Hintergrund, so lange ist die Fläche weiß:
 * Auf einem Stick hielt das beim Öffnen der Einstellungen den Hauptfaden rund 0,3 s auf (BigListTest).
 */
@Composable
fun QrCode(text: String, size: Dp = 180.dp, modifier: Modifier = Modifier) {
    val picture by produceState<ImageBitmap?>(null, text) {
        value = null
        value = withContext(Dispatchers.Default) { qrPicture(text) }
    }
    Box(modifier.size(size).background(Color.White, RoundedCornerShape(8.dp)).padding(6.dp).semantics { contentDescription = text }) {
        picture?.let { Image(it, contentDescription = null, filterQuality = FilterQuality.None, modifier = Modifier.fillMaxSize()) }
    }
}

private fun qrPicture(text: String): ImageBitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 1))
    val pixels = IntArray(matrix.width * matrix.height) { i ->
        if (matrix.get(i % matrix.width, i / matrix.width)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888).asImageBitmap()
}
