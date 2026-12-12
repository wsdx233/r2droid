package top.wsdx233.r2droid.util

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.radare.r2pipe.kotlin.R2PipeSession
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.core.data.prefs.SettingsManager
import top.wsdx233.r2droid.core.data.source.R2PipeDataSource
import top.wsdx233.r2droid.feature.disasm.data.DisasmRepository
import top.wsdx233.r2droid.feature.debug.data.DebugBackend
import top.wsdx233.r2droid.feature.debug.data.DebugSessionConfig
import top.wsdx233.r2droid.feature.debug.data.NativeR2DebuggerBackend
import top.wsdx233.r2droid.feature.debug.data.R2DebugCommandRunner

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class R2PipeLifecycleTest {
    // Install fake transports without launching the bundled Android radare2 runtime.
    private val transportClass = R2PipeManager::class.java.declaredClasses.single { it.simpleName == "ManagedPipe" }
    private val sessions = managerFlow<Map<String, R2PipeManager.R2Session>>("_sessions")
    private val activeSessionId = managerFlow<String?>("_activeSessionId")
    private val activeState = managerFlow<R2PipeManager.State>("_state")
    private val originalSessions = sessions.value
    private val originalSelection = activeSessionId.value
    private val originalActiveState = activeState.value
    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun restoreManager() {
        activeSessionId.value = originalSelection
        sessions.value = originalSessions
        activeState.value = originalActiveState
        scopes.forEach { it.cancel() }
    }

    @Test fun inactiveCacheRequiresConsentAndOnlySelectedPipeCloses() = runBlocking {
        val active = session("active", writeCache = false)
        val inactive = session("inactive")
        install(active, inactive)

        assertFalse(R2PipeManager.closeSession(inactive.first, requireActive = false))
        assertFalse(R2PipeManager.closeSession(inactive.first, requireActive = true, discardWriteCache = true))
        assertTrue(R2PipeManager.closeSession(inactive.first, requireActive = false, discardWriteCache = true))
        assertTrue(inactive.second.closed)
        assertFalse(active.second.closed)
        assertSame(active.first, R2PipeManager.activeSession())
    }

    @Test fun staleConsentCannotCloseOrReplaceReusedDrawerEntry() = runBlocking {
        val old = session("shared")
        val replacement = session("shared")
        install(replacement)

        assertFalse(R2PipeManager.closeSession(old.first, requireActive = false, discardWriteCache = true))
        assertTrue(R2PipeManager.replaceActiveSession(
            context = ApplicationProvider.getApplicationContext<Application>(),
            expectedSession = old.first,
            discardWriteCache = true
        ).isFailure)
        assertSame(replacement.first, R2PipeManager.activeSession())
        assertFalse(replacement.second.closed)
    }

    @Test fun cacheIsNotReplacedOrClosedByUnapprovedActions() = runBlocking {
        val active = session("active")
        install(active)
        val context = ApplicationProvider.getApplicationContext<Application>()

        val unapproved = R2PipeManager.replaceActiveSession(context, expectedSession = active.first)
        val noTarget = R2PipeManager.replaceActiveSession(context, discardWriteCache = true)
        assertEquals(context.getString(R.string.write_cache_replace_blocked), unapproved.exceptionOrNull()?.message)
        assertEquals(context.getString(R.string.write_cache_replace_blocked), noTarget.exceptionOrNull()?.message)
        R2PipeManager.closeOwnedNonCacheSession(active.first.pipe)
        assertSame(active.first, R2PipeManager.activeSession())
        assertFalse(active.second.closed)
    }

    @Test fun nativeDebugDoesNotReopenAWriteCacheTarget() = runBlocking {
        val active = session("active")
        install(active)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val backend = NativeR2DebuggerBackend(context, R2DebugCommandRunner())

        val result = backend.start(DebugSessionConfig(DebugBackend.NATIVE_GDB))

        assertEquals(context.getString(R.string.write_cache_replace_blocked), result.exceptionOrNull()?.message)
        assertSame(active.first, R2PipeManager.activeSession())
        assertFalse(active.second.closed)
    }

    @Test fun cancellingAnOwnedScanDrainsAndWaitsForSignalBeforeReusingThePipe() = runBlocking {
        val original = session("original")
        val (session, transport) = original
        install(original)
        session.progressiveAnalysis.enabled = true
        val target = R2PipeManager.captureActiveTarget()!!
        val reading = CompletableDeferred<Unit>()
        val signal = CountDownLatch(1)
        val drained = CompletableDeferred<Unit>()
        val finishSignal = CountDownLatch(1)
        transport.stream = {
            object : InputStream() {
                override fun read(): Int {
                    reading.complete(Unit)
                    check(signal.await(5, TimeUnit.SECONDS))
                    return -1
                }
                override fun close() { drained.complete(Unit) }
            }
        }
        transport.onInterrupt = {
            signal.countDown()
            check(finishSignal.await(5, TimeUnit.SECONDS))
        }
        val job = launch { target.scanXrefs(0x1000) }
        try {
            withTimeout(5000) { reading.await() }
            install(session("new"), original)
            job.cancel()
            withTimeout(5000) { drained.await() }
            assertTrue(session.mutex.isLocked)
            assertFalse(session.progressiveAnalysis.progress.value.paused)
        } finally {
            finishSignal.countDown()
            job.cancelAndJoin()
        }
        assertFalse(session.mutex.isLocked)
        assertFalse(target.hasScannedXrefs(0x1000))
        assertEquals(1, transport.interrupts)
    }

    @Test fun queuedCancellationNeverSignalsAndSuccessfulScanRefreshesOnlyOnce() = runBlocking {
        SettingsManager.initialize(ApplicationProvider.getApplicationContext<Application>())
        val entry = session("test")
        val (session, transport) = entry
        install(entry)
        val target = R2PipeManager.captureActiveTarget()!!
        assertFalse(target.scanXrefs(0x1000))
        session.progressiveAnalysis.enabled = true
        session.mutex.lock()
        try {
            val queued = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { target.scanXrefs(0x1000) }
            queued.cancelAndJoin()
        } finally {
            session.mutex.unlock()
        }
        var scans = 0
        transport.stream = { command ->
            check(command.startsWith("/r 0x1000 "))
            scans++
            "hit".byteInputStream()
        }
        transport.command = { cmd ->
            when (cmd) {
                "axtj @ 0x1000" -> if (scans == 0) "[]" else """[{"from":8192,"type":"CALL"}]"""
                else -> "[]"
            }
        }
        val repository = DisasmRepository(R2PipeDataSource())
        val known = repository.getXrefs(target, 0x1000).getOrThrow()
        assertTrue(known.refsTo.isEmpty())
        assertTrue(target.scanXrefs(0x1000))
        val refreshed = repository.getXrefs(target, 0x1000, known).getOrThrow()
        assertEquals(0x2000L, refreshed.refsTo.single().xref.from)
        assertTrue(target.scanXrefs(0x1000))
        assertEquals(1, scans)
        assertEquals(0, transport.interrupts)
        assertFalse(session.isDirtyAfterSave)
    }

    private fun install(vararg entries: Pair<R2PipeManager.R2Session, FakeTransport>) {
        sessions.value = entries.associate { it.first.sessionId to it.first }
        activeSessionId.value = entries.first().first.sessionId
    }

    private fun session(id: String, writeCache: Boolean = true): Pair<R2PipeManager.R2Session, FakeTransport> {
        val transport = FakeTransport()
        val pipe = transportClass.getDeclaredConstructor(R2PipeSession::class.java).apply { isAccessible = true }
            .newInstance(transport) as R2PipeSession
        return R2PipeManager.R2Session(
            sessionId = id,
            pipe = pipe,
            console = R2CommandConsole { _, _ -> },
            isHttpMode = false,
            projectPath = "/unused.bin",
            launchFlags = "",
            writeCacheEnabled = writeCache,
            customCommand = null,
            projectInfo = R2PipeManager.SessionProjectInfo(id),
            isFridaSession = false,
            jobScope = CoroutineScope(SupervisorJob()).also { scopes.add(it) }
        ) to transport
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> managerFlow(name: String): MutableStateFlow<T> = R2PipeManager::class.java
        .getDeclaredField(name).apply { isAccessible = true }.get(R2PipeManager) as MutableStateFlow<T>

    private class FakeTransport : R2PipeSession {
        var closed = false
        override fun isRunning() = !closed
        var command: (String) -> String = { error("Unexpected command: $it") }
        var stream: (String) -> InputStream = { error("Unexpected stream command: $it") }
        var onInterrupt: () -> Unit = { error("Unexpected interrupt") }
        var interrupts = 0
        override fun cmd(command: String) = this.command(command)
        override fun cmdStream(command: String) = stream(command)
        override fun interrupt() {
            interrupts++
            onInterrupt()
        }
        override fun forceClose() { closed = true }
        override fun close() { closed = true }
    }
}
