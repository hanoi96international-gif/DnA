package de.ayutv.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import com.sun.jna.Native
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import de.ayutv.desktop.data.Store
import java.awt.Dimension
import java.awt.Frame
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyEvent
import java.awt.event.WindowStateListener
import javax.swing.Timer

/**
 * Das Fenster von DnA-TV: Vollbild an und aus, Größe und Platz merken, Tasten dafür.
 *
 * Vollbild ist unter Windows ein rahmenloses Fenster in der Größe des Monitors, wie bei Browsern: Alt+Tab, Dialoge und ein
 * zweiter Monitor funktionieren weiter, die Bildwiederholrate darf wechseln, und danach ist das Fenster genau wie vorher
 * (auch wieder maximiert). Das Vollbild von Java nimmt dagegen den Bildschirm für sich allein und liegt über allem.
 */
class WindowControl(private val store: Store, private val state: WindowState = WindowState()) {
    var fullscreen by mutableStateOf(false); private set
    /** Eben mit der Maus gearbeitet: Im Vollbild stehen dann oben rechts die Knöpfe des Fensters, sonst verschwindet beim Schauen der Zeiger. */
    var mouseActive by mutableStateOf(false); internal set
    /** Vollbild nur für das laufende Video („Videos im Vollbild öffnen“): Danach ist das Fenster wieder wie vorher. */
    private var forPlayback = false
    private var frame: Frame? = null
    private var native: BorderlessFullscreen? = null
    private var before = WindowPlacement.Floating
    /** DnA-TV beenden (Schließen-Knopf im Vollbild). */
    var onClose: () -> Unit = {}

    private val keeper = Timer(1_000) { native?.keep() }
    private val saver = Timer(500) { saveBounds() }.apply { isRepeats = false }

    private val mouseRest = Timer(2_500) { mouseActive = false }.apply { isRepeats = false }

    /** [overButtons]: Der Zeiger steht auf den Knöpfen, dann bleiben sie. */
    fun mouseMoved(overButtons: Boolean) {
        mouseActive = true
        if (overButtons) mouseRest.stop() else mouseRest.restart()
    }

    fun toggle() { if (fullscreen) leave() else enter() }

    /** [playback]: nur für das laufende Video, wird nicht gemerkt. */
    fun enter(playback: Boolean = false) {
        if (fullscreen) return
        saveBounds()
        fullscreen = true
        forPlayback = playback
        val borderless = native
        if (borderless != null && borderless.enter()) keeper.start()
        else {
            before = state.placement.takeIf { it != WindowPlacement.Fullscreen } ?: WindowPlacement.Floating
            state.placement = WindowPlacement.Fullscreen
        }
        if (!playback) store.updateUser { it.copy(fullscreen = true) }
    }

    fun leave() {
        if (!fullscreen) return
        keeper.stop()
        if (native?.leave() != true) state.placement = before
        fullscreen = false
        if (!forPlayback) store.updateUser { it.copy(fullscreen = false) }
        forPlayback = false
        saver.restart()
    }

    /** Ein Video beginnt oder endet. */
    fun onPlayback(playing: Boolean) {
        if (playing) { if (store.user.value.playFullscreen) enter(playback = true) } else if (forPlayback) leave()
    }

    fun minimize() { frame?.let { it.extendedState = it.extendedState or Frame.ICONIFIED } }

    /** Esc führt aus dem Vollbild, außer im TV-Modus: Dort gibt es kein Fenster, zu dem man zurück wollte. */
    val escapeLeaves: Boolean get() = fullscreen && !store.user.value.tvMode

    fun attach(window: Frame) {
        frame = window
        window.minimumSize = Dimension(MIN_WIDTH, MIN_HEIGHT)
        if (TvMode.isWindows) native = BorderlessFullscreen(window)
        window.addComponentListener(object : ComponentAdapter() {
            override fun componentMoved(e: ComponentEvent?) { saver.restart() }
            override fun componentResized(e: ComponentEvent?) { saver.restart() }
        })
        window.addWindowStateListener(WindowStateListener { saver.restart() })
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(keys)
        de.ayutv.desktop.player.DisplayRate.monitor = { native?.monitorName() }
        if (store.user.value.fullscreen || store.user.value.tvMode) enter()
    }

    fun detach() {
        keeper.stop()
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(keys)
        frame = null
    }

    /** Größe und Platz merken, wie das Fenster ohne Vollbild steht. */
    fun saveBounds() {
        val window = frame ?: return
        if (fullscreen || window.extendedState and Frame.ICONIFIED != 0 || !window.isShowing) return
        val maximized = window.extendedState and Frame.MAXIMIZED_BOTH == Frame.MAXIMIZED_BOTH
        val b = window.bounds
        val user = store.user.value
        // Maximiert: Die Größe davor bleibt gemerkt, dorthin führt „Verkleinern“.
        val bounds = if (maximized) user.windowBounds else listOf(b.x, b.y, b.width, b.height)
        if (user.windowMaximized != maximized || user.windowBounds != bounds) store.updateUser { it.copy(windowBounds = bounds, windowMaximized = maximized) }
    }

    /** F11 und Alt+Enter gelten überall, auch in Textfeldern und offenen Menüs. */
    private var held = false
    private val keys = KeyEventDispatcher { e ->
        val ours = e.keyCode == KeyEvent.VK_F11 && e.modifiersEx and MODIFIERS == 0 || e.keyCode == KeyEvent.VK_ENTER && e.isAltDown
        when {
            e.id == KeyEvent.KEY_PRESSED && ours -> { if (!held) toggle(); held = true; true }
            e.id == KeyEvent.KEY_RELEASED && held && (e.keyCode == KeyEvent.VK_F11 || e.keyCode == KeyEvent.VK_ENTER) -> { held = false; true }
            e.id == KeyEvent.KEY_TYPED && held -> true
            else -> false
        }
    }

    companion object {
        const val MIN_WIDTH = 860
        const val MIN_HEIGHT = 540
        private const val MODIFIERS = KeyEvent.CTRL_DOWN_MASK or KeyEvent.ALT_DOWN_MASK or KeyEvent.SHIFT_DOWN_MASK or KeyEvent.META_DOWN_MASK

        /**
         * Gemerkter Platz des Fensters, passend zu den Bildschirmen von heute: Ist der Monitor von damals weg oder kleiner,
         * rückt das Fenster ganz auf den, auf dem am meisten davon liegt. null = nichts gemerkt oder nichts davon sichtbar.
         */
        fun fit(saved: List<Int>, screens: List<Rectangle>): Rectangle? {
            if (saved.size != 4 || saved[2] < 200 || saved[3] < 200) return null
            val window = Rectangle(saved[0], saved[1], saved[2], saved[3])
            val screen = screens.maxByOrNull { s -> s.intersection(window).let { if (it.isEmpty) 0L else it.width.toLong() * it.height } } ?: return null
            if (screen.intersection(window).let { it.isEmpty || it.width < 80 || it.height < 40 }) return null
            val width = window.width.coerceAtMost(screen.width)
            val height = window.height.coerceAtMost(screen.height)
            return Rectangle(window.x.coerceIn(screen.x, screen.x + screen.width - width), window.y.coerceIn(screen.y, screen.y + screen.height - height), width, height)
        }

        /** Freie Flächen aller Bildschirme, ohne Taskleiste. */
        fun screens(): List<Rectangle> = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { device ->
            val config = device.defaultConfiguration
            val insets = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(config)
            config.bounds.let { Rectangle(it.x + insets.left, it.y + insets.top, it.width - insets.left - insets.right, it.height - insets.top - insets.bottom) }
        }
    }
}

/** Rahmenloses Vollbild unter Windows: Titelleiste und Rand weg, Fenster so groß wie der Monitor, auf dem es steht. */
internal class BorderlessFullscreen(private val window: Window) {
    private class Saved(val style: Int, val exStyle: Int, val placement: WinUser.WINDOWPLACEMENT)

    private var saved: Saved? = null
    private val user32: User32 get() = User32.INSTANCE
    private fun handle(): WinDef.HWND? = if (window.isDisplayable) WinDef.HWND(Native.getComponentPointer(window)) else null

    /** false = ging nicht, dann bleibt alles, wie es war. */
    fun enter(): Boolean = attempt("Vollbild") {
        val hwnd = handle() ?: return@attempt false
        val placement = WinUser.WINDOWPLACEMENT().apply { length = size() }
        if (!user32.GetWindowPlacement(hwnd, placement).booleanValue()) return@attempt false
        // Ein maximiertes Fenster bliebe an der Taskleiste hängen; danach wird es wieder maximiert.
        if (placement.showCmd == SW_SHOWMAXIMIZED) user32.ShowWindow(hwnd, WinUser.SW_RESTORE)
        val style = user32.GetWindowLong(hwnd, WinUser.GWL_STYLE)
        val exStyle = user32.GetWindowLong(hwnd, WinUser.GWL_EXSTYLE)
        saved = Saved(style, exStyle, placement)
        user32.SetWindowLong(hwnd, WinUser.GWL_STYLE, style and (WinUser.WS_CAPTION or WinUser.WS_THICKFRAME).inv())
        user32.SetWindowLong(hwnd, WinUser.GWL_EXSTYLE, exStyle and EDGES.inv())
        fill(hwnd)
        refresh(hwnd)
        true
    }

    fun leave(): Boolean = attempt("Fenster") {
        val old = saved ?: return@attempt false
        saved = null
        val hwnd = handle() ?: return@attempt false
        user32.SetWindowLong(hwnd, WinUser.GWL_STYLE, old.style)
        user32.SetWindowLong(hwnd, WinUser.GWL_EXSTYLE, old.exStyle)
        // Minimiert verlassen (Taskleiste): sichtbar zurückkommen.
        if (old.placement.showCmd == WinUser.SW_SHOWMINIMIZED) old.placement.showCmd = WinUser.SW_SHOWNORMAL
        user32.SetWindowPlacement(hwnd, old.placement)
        refresh(hwnd)
        true
    }

    /** Anderer Monitor, neue Auflösung oder von Windows verschoben: Das Vollbild füllt den Monitor wieder ganz. */
    fun keep() {
        if (saved == null) return
        attempt("Vollbild halten") {
            val hwnd = handle() ?: return@attempt false
            val now = WinDef.RECT()
            if (user32.GetWindowLong(hwnd, WinUser.GWL_STYLE) and WS_MINIMIZE != 0 || !user32.GetWindowRect(hwnd, now)) return@attempt false
            val monitor = monitor(hwnd) ?: return@attempt false
            if (now.toRectangle() != monitor.rcMonitor.toRectangle()) fill(hwnd)
            true
        }
    }

    /** Gerätename des Monitors, auf dem das Fenster steht („\\.\DISPLAY2“). */
    fun monitorName(): String? = runCatching { handle()?.let(::monitor)?.let { Native.toString(it.szDevice) }?.ifEmpty { null } }.getOrNull()

    /** Fenster, Innenfläche und Monitor (für den Selbsttest). */
    fun measure(): Triple<Rectangle, Rectangle, Rectangle>? {
        val hwnd = handle() ?: return null
        val outer = WinDef.RECT().also { user32.GetWindowRect(hwnd, it) }
        val inner = WinDef.RECT().also { user32.GetClientRect(hwnd, it) }
        return Triple(outer.toRectangle(), inner.toRectangle(), (monitor(hwnd) ?: return null).rcMonitor.toRectangle())
    }

    private fun monitor(hwnd: WinDef.HWND): WinUser.MONITORINFOEX? =
        WinUser.MONITORINFOEX().takeIf { user32.GetMonitorInfo(user32.MonitorFromWindow(hwnd, WinUser.MONITOR_DEFAULTTONEAREST), it).booleanValue() }

    private fun fill(hwnd: WinDef.HWND) {
        val r = monitor(hwnd)?.rcMonitor ?: return
        user32.SetWindowPos(hwnd, null, r.left, r.top, r.right - r.left, r.bottom - r.top, WinUser.SWP_NOZORDER or WinUser.SWP_NOACTIVATE or WinUser.SWP_FRAMECHANGED)
    }

    /** Java liest die Breite des Rahmens nur bei dieser Nachricht neu; danach den Inhalt auf die neue Fläche legen. */
    private fun refresh(hwnd: WinDef.HWND) {
        user32.SetWindowPos(
            hwnd, null, 0, 0, 0, 0,
            WinUser.SWP_NOMOVE or WinUser.SWP_NOSIZE or WinUser.SWP_NOZORDER or WinUser.SWP_NOACTIVATE or WinUser.SWP_FRAMECHANGED,
        )
        for (delay in listOf(0, 150)) Timer(delay) { window.invalidate(); window.validate(); window.repaint() }.apply { isRepeats = false; start() }
    }

    private fun attempt(what: String, block: () -> Boolean): Boolean =
        runCatching(block).onFailure { Log.warn("$what: ${it.message}", it) }.getOrDefault(false)

    private companion object {
        const val SW_SHOWMAXIMIZED = 3
        const val WS_MINIMIZE = 0x20000000
        /** Zierränder aus den erweiterten Fensterstilen (Dialograhmen, erhabener und versenkter Rand). */
        const val EDGES = 0x00000001 or 0x00000100 or 0x00000200 or 0x00020000
    }
}
