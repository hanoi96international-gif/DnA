package de.ayutv.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import de.ayutv.desktop.data.Network
import de.ayutv.desktop.data.Store
import de.ayutv.desktop.data.Sync
import de.ayutv.desktop.input.RemoteInput
import de.ayutv.desktop.ui.App
import de.ayutv.desktop.ui.AppState
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener

/** Fenster beim Öffnen: 1280 × 780, höchstens aber der freie Platz ohne Taskleiste (bei 150 % Anzeigegröße ragte es unten hinaus). */
internal fun startSize(): DpSize {
    val free = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
    return DpSize(minOf(1280, free.width).dp, minOf(780, free.height).dp)
}

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--selftest") return SelfTest.run(args.getOrNull(1))
    if (args.firstOrNull() == "--tour") return Tour.run(args.getOrNull(1))
    // Schlüssel zuerst: Alles, was die App liest und schreibt, ist verschlüsselt.
    try {
        de.ayutv.desktop.data.WindowsVault.install(Store.defaultDir())
    } catch (e: de.ayutv.desktop.data.WindowsVault.Unavailable) {
        javax.swing.JOptionPane.showMessageDialog(
            null, "DnA-TV kann deine Daten gerade nicht öffnen. Verloren ist nichts.\n\n${e.message}", "DnA-TV", javax.swing.JOptionPane.ERROR_MESSAGE,
        )
        return
    }
    Log.init(Store.defaultDir())
    val store = Store(Store.defaultDir())
    de.ayutv.desktop.player.DesktopEngine.contestFile = java.io.File(Store.defaultDir(), "decoder.txt")
    de.ayutv.DispatcherNudge.start { 2_000 }
    // Proxy vor der ersten Verbindung festlegen (sonst wartet jede Verbindung kurz auf die Einstellungen).
    Network.apply(store)
    // Mit 0.47 einmal für alle das neue Design Prestige (wer danach ein anderes wählt, behält es).
    if (store.user.value.designVersion < 1) store.updateUser { it.copy(uiTheme = "PRESTIGE", designVersion = 1) }
    de.ayutv.desktop.ui.Palette.use(store.user.value.uiTheme, store.user.value.accent)
    // Fire-TV-Fernbedienung so früh wie möglich lesen (eigener Thread, nur unter Windows).
    val input = RemoteInput().also { it.start() }
    application {
        // Wie beim letzten Mal: Größe, Platz und maximiert. Das Vollbild schaltet [WindowControl] ein, sobald das Fenster steht.
        val state = store.user.value.let { user ->
            val last = remember { WindowControl.fit(user.windowBounds, WindowControl.screens()) }
            rememberWindowState(
                size = last?.let { DpSize(it.width.dp, it.height.dp) } ?: startSize(),
                position = last?.let { WindowPosition(it.x.dp, it.y.dp) } ?: WindowPosition(Alignment.Center),
                placement = if (user.windowMaximized) WindowPlacement.Maximized else WindowPlacement.Floating,
            )
        }
        val scope = rememberCoroutineScope()
        val app = remember { AppState(store, Sync(store), scope.guarded(), input) }
        val close = { app.window?.saveBounds(); app.close(); exitApplication() }
        Window(
            onCloseRequest = close,
            state = state,
            title = "DnA-TV",
            icon = remember { appIcon() },
        ) {
            val awt = this.window
            DisposableEffect(awt) {
                val control = WindowControl(store, state).also { it.onClose = close }
                app.window = control
                control.attach(awt)
                // Tasten von Fire-TV- und Handy-Fernbedienung gehen an dieses Fenster, solange es vorn ist.
                app.remote.window = awt
                input.window = awt
                input.foreground = awt.isFocused
                val listener = object : WindowFocusListener {
                    override fun windowGainedFocus(e: WindowEvent?) { input.foreground = true }
                    override fun windowLostFocus(e: WindowEvent?) { input.foreground = false }
                }
                awt.addWindowFocusListener(listener)
                onDispose { awt.removeWindowFocusListener(listener); control.detach() }
            }
            // TV-Modus: Mauszeiger verschwindet nach kurzer Ruhe.
            val tv = app.store.user.collectAsState().value.tvMode
            LaunchedEffect(tv) { TvMode.hideIdleCursor(awt, tv) }
            val look = app.store.user.collectAsState().value.let { it.uiTheme to it.accent }
            LaunchedEffect(look) { de.ayutv.desktop.ui.Palette.use(look.first, look.second) }
            androidx.compose.runtime.CompositionLocalProvider(de.ayutv.desktop.player.LocalVideoWindow provides awt) { App(app) }
        }
    }
}

private fun appIcon(): BitmapPainter? = runCatching {
    val bytes = object {}.javaClass.getResourceAsStream("/dna-tv.png")!!.use { it.readBytes() }
    BitmapPainter(org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap())
}.getOrNull()
