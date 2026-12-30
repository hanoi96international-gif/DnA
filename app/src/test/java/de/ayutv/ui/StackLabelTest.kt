package de.ayutv.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Was im Kurzbericht steht, wenn der Hauptthread lange belegt war. */
class StackLabelTest {
    private fun label(vararg calls: String) =
        UiPerformance.stackLabel(calls.map { StackTraceElement(it.substringBeforeLast('.'), it.substringAfterLast('.'), null, -1) }.toTypedArray())

    @Test
    fun ownCodeIsNamedWithTheSystemCallItWaitsFor() {
        assertEquals("PlayerActivity.playChannel in SimpleBasePlayer.prepare",
            label("androidx.media3.common.SimpleBasePlayer.prepare", "de.ayutv.player.PlayerActivity.playChannel", "android.os.Handler.dispatchMessage"))
        assertEquals("? in Binder IActivityTaskManager.getActivityOptions",
            label("android.os.BinderProxy.transactNative", "android.app.IActivityTaskManager\$Stub\$Proxy.getActivityOptions", "android.app.Activity.performStart"))
    }

    /** Kurzbericht 30.12.: „@ ? in MemoryIntArray.nativeGet“, 471 ms beim Start. Wer fragte da? */
    @Test
    fun withoutOwnCodeTheComponentThatAskedTheSystemIsNamed() {
        assertEquals("Baustein.lies in MemoryIntArray.nativeGet",
            label("android.util.MemoryIntArray.nativeGet", "android.provider.Settings\$Global.getFloat", "androidx.compose.ui.Baustein\$innen.lies",
                "kotlin.coroutines.jvm.internal.BaseContinuationImpl.resumeWith", "kotlinx.coroutines.DispatchedTask.run",
                "androidx.compose.ui.platform.AndroidUiDispatcher.performTrampolineDispatch", "android.os.Handler.handleCallback"))
        assertEquals("Recomposer.runRecomposeAndApplyChanges",
            label("androidx.compose.runtime.Recomposer.runRecomposeAndApplyChanges", "androidx.compose.ui.platform.AndroidUiDispatcher.performFrameDispatch"))
        assertEquals("? in MessageQueue.nativePollOnce", label("android.os.MessageQueue.nativePollOnce", "android.os.Looper.loop"))
    }
}
