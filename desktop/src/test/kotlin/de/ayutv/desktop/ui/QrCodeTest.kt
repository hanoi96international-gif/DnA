package de.ayutv.desktop.ui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.unit.Density
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.jetbrains.skia.Bitmap
import org.junit.Test
import kotlin.test.assertEquals

/** Der QR-Code wird im Hintergrund gerechnet: Er muss trotzdem erscheinen, und ein Handy muss ihn lesen können. */
class QrCodeTest {
    @Test
    fun theCodeAppearsAndCanBeRead() {
        val text = "http://192.0.2.7:8787/#123456"
        val scene = ImageComposeScene(150, 150, Density(1f)) { QrCode(text) }
        try {
            var read: String? = null
            val end = System.nanoTime() + 10_000_000_000
            while (read == null && System.nanoTime() < end) {
                val picture = Bitmap.makeFromImage(scene.render(System.nanoTime())).asComposeImageBitmap().toAwtImage()
                val pixels = picture.getRGB(0, 0, picture.width, picture.height, null, 0, picture.width)
                read = runCatching { QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(picture.width, picture.height, pixels)))).text }.getOrNull()
                Thread.sleep(20)
            }
            assertEquals(text, read)
        } finally {
            scene.close()
        }
    }
}
