package de.ayutv.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class TasksTest {
    @Test
    fun oneFailedTaskLeavesTheOthersRunning() = runBlocking {
        val window = CoroutineScope(Dispatchers.Default + Job())
        val scope = window.guarded()
        val refresh = scope.launch { delay(60_000) }
        scope.launch { throw IOException("Test") }.join()
        assertTrue(window.isActive && scope.isActive && refresh.isActive)
        // Fenster zu: Dann enden auch die Aufgaben.
        window.cancel()
        refresh.join()
        assertFalse(scope.isActive)
    }
}
