package de.ayutv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnrTraceTest {
    private val binderTrace = """
        Subject: Input dispatching timed out (de.ayutv/de.ayutv.player.PlayerActivity is not responding. Waited 5003ms for KeyEvent(deviceId=3, eventTime=1234))
        ----- pid 4711 at 2026-12-04 18:41:02 -----
        Cmd line: de.ayutv

        DALVIK THREADS (52):
        "main" prio=5 tid=1 Native
          | group="main" sCount=1 dsCount=0 flags=1 obj=0x71b3c5b8 self=0xeb0f1e10
          | sysTid=4711 nice=-10 cgrp=top-app sched=0/0 handle=0xf06ad470
          native: #00 pc 0005e2a8  /apex/com.android.runtime/lib/bionic/libc.so (__ioctl+8)
          native: #01 pc 0003b0a1  /system/lib/libbinder.so (android::IPCThreadState::talkWithDriver(bool)+192)
          at android.os.BinderProxy.transactNative(Native method)
          at android.os.BinderProxy.transact(BinderProxy.java:540)
          at android.app.IActivityManager${'$'}Stub${'$'}Proxy.getHistoricalProcessExitReasons(IActivityManager.java:11027)
          at android.app.ActivityManager.getHistoricalProcessExitReasons(ActivityManager.java:3608)
          at de.ayutv.data.translate.RemoteTranslator.exitReason(RemoteTranslator.kt:206)
          at de.ayutv.data.translate.RemoteTranslator.access${'$'}exitReason(RemoteTranslator.kt:34)
          at de.ayutv.data.translate.RemoteTranslator${'$'}connect${'$'}2${'$'}conn${'$'}1.onServiceDisconnected(RemoteTranslator.kt:174)
          at android.app.LoadedApk${'$'}ServiceDispatcher.doConnected(LoadedApk.java:2019)
          at android.os.Handler.handleCallback(Handler.java:938)
          at android.os.Looper.loop(Looper.java:223)
          at android.app.ActivityThread.main(ActivityThread.java:7660)

        "Signal Catcher" daemon prio=10 tid=7 Runnable
          | group="system" sCount=0 dsCount=0 flags=0 obj=0x12c401a0 self=0xd2a4b210
          native: #00 pc 0035a2b1  /apex/com.android.art/lib/libart.so (art::DumpNativeStack+96)
    """.trimIndent()

    @Test
    fun mainThreadWithOwnFramesAndWhatTimedOut() {
        val summary = AnrTrace.summary(binderTrace)!!
        val lines = summary.lines()
        assertTrue(summary, lines[0].startsWith("Input dispatching timed out"))
        assertEquals("Hauptthread (Native):", lines[1])
        assertEquals("  android.os.BinderProxy.transactNative(Native method)", lines[2])
        // Die obersten fünf Stellen, dann die weiteren eigenen (nicht die des Systems dazwischen).
        assertTrue(summary, summary.contains("de.ayutv.data.translate.RemoteTranslator.exitReason(RemoteTranslator.kt:206)"))
        assertTrue(summary, summary.contains("onServiceDisconnected(RemoteTranslator.kt:174)"))
        assertTrue(summary, !summary.contains("ActivityThread.main"))
        assertTrue(summary, !summary.contains("Signal Catcher"))
    }

    @Test
    fun lockHolderIsShownToo() {
        val trace = """
            "main" prio=5 tid=1 Blocked
              | group="main" sCount=1 dsCount=0 flags=1
              at de.ayutv.player.dna.engine.DnaEngineCore.checkEnded(DnaEngineCore.kt:772)
              - waiting to lock <0x0b8c4d21> (a java.lang.Object) held by thread 31
              at de.ayutv.player.dna.engine.DnaEnginePlayer${'$'}ticker${'$'}1.run(DnaEnginePlayer.kt:197)
              at android.os.Handler.handleCallback(Handler.java:938)

            "DnaFeeder" prio=5 tid=31 Runnable
              | group="main" sCount=0 dsCount=0 flags=0
              at java.net.SocketInputStream.socketRead0(Native method)
              at okio.InputStreamSource.read(JvmOkio.kt:94)
              at de.ayutv.player.dna.engine.DnaEngineCore.readLoop(DnaEngineCore.kt:1020)
              - locked <0x0b8c4d21> (a java.lang.Object)
        """.trimIndent()
        val summary = AnrTrace.summary(trace)!!
        assertTrue(summary, summary.startsWith("Hauptthread (Blocked):"))
        assertTrue(summary, summary.contains("- waiting to lock <0x0b8c4d21> (a java.lang.Object) held by thread 31"))
        assertTrue(summary, summary.contains("wartet auf Thread „DnaFeeder“ (Runnable):"))
        assertTrue(summary, summary.contains("DnaEngineCore.readLoop(DnaEngineCore.kt:1020)"))
    }

    @Test
    fun idleMainThreadAndMissingMainThread() {
        val idle = """
            "main" prio=5 tid=1 Native
              native: #00 pc 0005e2a8  /apex/com.android.runtime/lib/bionic/libc.so (__epoll_pwait+20)
              at android.os.MessageQueue.nativePollOnce(Native method)
              at android.os.MessageQueue.next(MessageQueue.java:335)
              at android.os.Looper.loop(Looper.java:183)
        """.trimIndent()
        assertTrue(AnrTrace.summary(idle)!!.contains("Hauptthread war frei"))
        assertNull(AnrTrace.summary("Cmd line: de.ayutv\n\"Binder:1_1\" prio=5 tid=12 Native\n  at x.y(Native method)"))
    }

    @Test
    fun nativeOnlyStack() {
        val trace = """
            "main" prio=5 tid=1 Native
              native: #00 pc 0005e2a8  /apex/com.android.runtime/lib/bionic/libc.so (syscall+28)
              native: #01 pc 0001a2b3  /data/app/~~x/de.ayutv-y/lib/arm/libdna.so (decode+12)
        """.trimIndent()
        val summary = AnrTrace.summary(trace)!!
        assertTrue(summary, summary.contains("  libc.so (syscall+28)"))
        assertTrue(summary, summary.contains("  libdna.so (decode+12)"))
    }
}
