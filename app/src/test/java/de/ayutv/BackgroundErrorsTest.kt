package de.ayutv

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class BackgroundErrorsTest {
    /** Wie in Compose und Activities: Der ursprüngliche Bereich stürbe mit der ersten gescheiterten Aufgabe. */
    @Test
    fun oneFailedTaskLeavesTheOthersRunning() = runBlocking {
        val outer = CoroutineScope(Dispatchers.Default + Job())
        val scope = outer.guarded()
        var done = 0
        val failing = scope.launch { throw IOException("Test: write failed: ENOSPC (No space left on device)") }
        failing.join()
        scope.launch { done++ }.join()
        assertEquals(1, done)
        assertTrue(outer.isActive)
        assertTrue(BackgroundErrors.recent().last(), "ENOSPC" in BackgroundErrors.recent().last() && "BackgroundErrorsTest.kt" in BackgroundErrors.recent().last())
        // Endet die Seite, enden auch ihre Aufgaben.
        val waiting = scope.launch { delay(60_000) }
        outer.cancel()
        joinAll(waiting)
        assertFalse(scope.isActive)
    }

    @Test
    fun fullStorageIsRecognised() {
        var cleaned = 0
        BackgroundErrors.onStorageFull = { cleaned++ }
        try {
            BackgroundErrors.record(RuntimeException("Speichern", IOException("write failed: ENOSPC (No space left on device)")))
            BackgroundErrors.record(IllegalStateException("database or disk is full (code 13 SQLITE_FULL)"))
            BackgroundErrors.record(IOException("timeout"))
        } finally {
            BackgroundErrors.onStorageFull = {}
        }
        assertEquals(2, cleaned)
    }

    @Test
    fun theWatchdogStartsAgainAfterAnError() = runBlocking {
        var rounds = 0
        BackgroundErrors.restarting(pauseMs = 1) {
            rounds++
            if (rounds < 4) error("Runde $rounds")
        }
        assertEquals(4, rounds)
        val job = launch { BackgroundErrors.restarting(pauseMs = 1) { delay(60_000) } }
        delay(20)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
    }
}
