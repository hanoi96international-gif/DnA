package de.ayutv

import android.provider.Settings
import android.view.ViewGroup
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.ComposeView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.ayutv.ui.MotionScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

/** Das Tempo der Animationen kommt von der App und nicht mitten in der ersten Animation vom System ([MotionScale]). Es bleibt trotzdem das des Geräts. */
@RunWith(AndroidJUnit4::class)
class MotionScaleTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val resolver = ApplicationProvider.getApplicationContext<AyuApp>().contentResolver

    private fun waitFor(value: Float) {
        val end = System.currentTimeMillis() + 10_000
        while (MotionScale.scaleFactor != value && System.currentTimeMillis() < end) Thread.sleep(50)
        assertEquals(value, MotionScale.scaleFactor, 0f)
    }

    private fun set(value: Float) = inst.uiAutomation.executeShellCommand("settings put global animator_duration_scale $value").close()

    @Test
    fun everyWindowUsesTheValueOfTheDevice() {
        val before = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        waitFor(before)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var used: MotionDurationScale? = null
                scenario.onActivity { activity ->
                    val view = ComposeView(activity).apply { setContent { used = rememberCoroutineScope().coroutineContext[MotionDurationScale] } }
                    activity.addContentView(view, ViewGroup.LayoutParams(1, 1))
                }
                val end = System.currentTimeMillis() + 10_000
                while (used == null && System.currentTimeMillis() < end) Thread.sleep(50)
                assertSame(MotionScale, used)
                set(0.5f)
                waitFor(0.5f)
                set(2f)
                waitFor(2f)
            }
        } finally {
            set(before)
        }
        waitFor(before)
    }

    /** Darf nicht fehlschlagen, sonst bliebe der Start des ersten Senders unbemerkt langsam. */
    @Test
    fun thePlayerCanBePreparedBesideTheMainThread() = de.ayutv.player.dna.engine.DnaEnginePlayer.warmUp()
}
