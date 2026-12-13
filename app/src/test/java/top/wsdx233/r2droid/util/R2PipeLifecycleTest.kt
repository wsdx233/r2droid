package top.wsdx233.r2droid.util

import android.app.Application
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.radare.r2pipe.kotlin.R2PipeLogLevel
import org.radare.r2pipe.kotlin.R2PipeLogger
import org.radare.r2pipe.kotlin.R2PipeSession
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.core.data.prefs.SettingsManager
import top.wsdx233.r2droid.core.data.source.R2PipeDataSource
import top.wsdx233.r2droid.feature.ai.data.AiRepository
import top.wsdx233.r2droid.feature.disasm.DisasmViewModel
import top.wsdx233.r2droid.feature.disasm.data.DisasmRepository
import top.wsdx233.r2droid.feature.debug.data.DebugBackend
import top.wsdx233.r2droid.feature.debug.data.DebugSessionConfig
import top.wsdx233.r2droid.feature.debug.data.DebuggerRepository
import top.wsdx233.r2droid.feature.debug.data.EsilDebuggerBackend
import top.wsdx233.r2droid.feature.debug.data.FridaDebuggerBackend
import top.wsdx233.r2droid.feature.debug.data.GdbRemoteDebuggerBackend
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

    @Test fun cancellingAnOwnedScanTerminatesOnlyTheScannerAndWaitsBeforeReusingThePipe() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val killed = CountDownLatch(1)
        val responseClosed = CompletableDeferred<Unit>()
        val finishTermination = CountDownLatch(1)
        val original = session("original", writeCache = false, openXrefPipe = { logger ->
            scanner(logger).apply {
                stream = {
                    object : InputStream() {
                        override fun read(): Int {
                            reading.complete(Unit)
                            check(killed.await(5, TimeUnit.SECONDS))
                            throw IOException("Scanner was closed mid-frame")
                        }
                        override fun close() { responseClosed.complete(Unit) }
                    }
                }
                onForceClose = {
                    killed.countDown()
                    check(finishTermination.await(5, TimeUnit.SECONDS))
                }
            }
        })
        val (session, transport) = original
        install(original)
        transport.command = ::xrefConfiguration
        session.progressiveAnalysis.enabled = true
        val target = R2PipeManager.captureActiveTarget()!!
        val job = launch { target.scanXrefs(0x1000) }
        try {
            withTimeout(5000) { reading.await() }
            install(session("new"), original)
            job.cancel()
            withTimeout(5000) { responseClosed.await() }
            assertTrue(session.mutex.isLocked)
            assertFalse(session.progressiveAnalysis.progress.value.paused)
        } finally {
            finishTermination.countDown()
            job.cancelAndJoin()
        }
        assertFalse(session.mutex.isLocked)
        assertEquals(null, target.cachedXrefs(0x1000))
        assertEquals(0, transport.interrupts)
        assertTrue(transport.isRunning())
    }

    @Test fun queuedCancellationDoesNotOpenAProcessAndCachedHitsNeverRetypeKnownEdges() = runBlocking {
        SettingsManager.initialize(ApplicationProvider.getApplicationContext<Application>())
        var scans = 0
        val entry = session("test", writeCache = false, openXrefPipe = { logger ->
            scans++
            scanner(logger, """[{"from":8192,"type":"CALL"},{"from":12288,"type":"CALL"},{"from":16384,"type":"CALL"}]""")
        })
        val (session, transport) = entry
        install(entry)
        val target = R2PipeManager.captureActiveTarget()!!
        assertEquals(null, target.scanXrefs(0x1000))
        session.progressiveAnalysis.enabled = true
        session.mutex.lock()
        try {
            val queued = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { target.scanXrefs(0x1000) }
            queued.cancelAndJoin()
        } finally {
            session.mutex.unlock()
        }
        assertEquals(0, scans)
        transport.command = { cmd ->
            when (cmd) {
                "axfj @ 0x1000" -> """[{"from":4096,"to":20480,"type":"DATA"}]"""
                "axtj @ 0x1000" -> """[{"from":8192,"type":"CODE","opcode":"jmp 0x1000"}]"""
                "pdj 1 @ 0x3000" -> """[{"type":"cjmp"}]"""
                "pdj 1 @ 0x4000" -> """[{"type":"call"}]"""
                "afij @ 0x3000", "afij @ 0x4000", "afij @ 0x5000", "pdj 1 @ 0x2000", "pdj 1 @ 0x5000" -> "[]"
                else -> xrefConfiguration(cmd)
            }
        }
        val repository = DisasmRepository(R2PipeDataSource())
        val known = repository.getXrefs(target, 0x1000).getOrThrow()
        val hits = checkNotNull(target.scanXrefs(0x1000))
        val refreshed = repository.mergeIncomingXrefs(target, known, hits).getOrThrow()
        assertSame(known.refsFrom, refreshed.refsFrom)
        assertSame(known.refsTo.single(), refreshed.refsTo.first())
        assertEquals(listOf("CODE", "JUMP", "CALL"), refreshed.refsTo.map { it.xref.type })
        assertEquals(known, repository.getXrefs(target, 0x1000).getOrThrow())
        assertSame(hits, target.scanXrefs(0x1000))
        assertEquals(1, scans)
        assertEquals(0, transport.interrupts)
        assertFalse(session.isDirtyAfterSave)
    }

    @Test fun invalidAddressesDiagnosticsAndFailedQueriesDoNotCacheEvenEmptyScans() = runBlocking {
        var attempt = 0
        val (session, transport) = session("failures", writeCache = false, openXrefPipe = { logger ->
            when (++attempt) {
                1 -> scanner(logger).apply {
                    stream = {
                        logger.log(R2PipeLogLevel.WARNING, "ERROR: Failed to read search range")
                        InputStream.nullInputStream()
                    }
                }
                2 -> scanner(logger, "[]\nERROR: failed to list references")
                else -> scanner(logger)
            }
        }).also { install(it) }
        transport.command = ::xrefConfiguration
        session.progressiveAnalysis.enabled = true
        val target = R2PipeManager.captureActiveTarget()!!
        assertEquals(null, target.scanXrefs(0))
        assertEquals(null, target.scanXrefs(-1))
        assertTrue(DisasmRepository(R2PipeDataSource()).getXrefs(target, -1).isFailure)
        assertEquals(0, attempt)
        repeat(2) {
            assertEquals(null, target.scanXrefs(0x1000))
            assertEquals(null, target.cachedXrefs(0x1000))
        }
        assertEquals(emptyList<Any>(), target.scanXrefs(0x1000))
        assertEquals(emptyList<Any>(), target.scanXrefs(0x1000))
        assertEquals(3, attempt)
    }

    @Test fun changedViewerLayoutDoesNotRunOrCacheAReferenceScan() = runBlocking {
        val entry = session("rebased", writeCache = false, openXrefPipe = { logger ->
            scanner(logger).apply { stream = { throw AssertionError("Scan ran against an incompatible layout") } }
        })
        install(entry)
        entry.first.progressiveAnalysis.enabled = true
        entry.second.command = { cmd -> xrefConfiguration(cmd).replace("x86\n64", "x86\n32") }
        val target = R2PipeManager.captureActiveTarget()!!
        assertEquals(null, target.scanXrefs(0x1000))
        assertEquals(null, target.cachedXrefs(0x1000))
    }

    @Test fun disconnectClearsTheOwnedDialogProgressAndKeepsAlreadyLoadedRows() = runBlocking {
        SettingsManager.initialize(ApplicationProvider.getApplicationContext<Application>())
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            Dispatchers.setMain(main)
            try {
                val entry = session("loading")
                install(entry)
                entry.second.command = {
                    entry.second.forceClose()
                    throw IOException("Viewer disconnected while reading known references")
                }
                val vm = withContext(Dispatchers.Main) {
                    val runner = R2DebugCommandRunner()
                    val debugger = DebuggerRepository(runner, EsilDebuggerBackend(runner), NativeR2DebuggerBackend(null, runner),
                        FridaDebuggerBackend(runner), GdbRemoteDebuggerBackend(null, runner))
                    DisasmViewModel(DisasmRepository(R2PipeDataSource()), AiRepository(), debugger)
                }
                try {
                    withContext(Dispatchers.Main) { vm.fetchXrefs(0x1000) }
                    val loadingFailure = withTimeout(5000) { vm.xrefsState.first { it.visible && !it.isLoading } }
                    assertFalse(loadingFailure.isScanning)
                    assertFalse(loadingFailure.scanComplete)

                    lateinit var live: FakeTransport
                    val next = session("scanning", writeCache = false, openXrefPipe = { logger ->
                        scanner(logger).apply {
                            stream = {
                                live.forceClose()
                                InputStream.nullInputStream()
                            }
                        }
                    })
                    live = next.second
                    live.command = { cmd ->
                        when (cmd) {
                            "axfj @ 0x1001", "pdj 1 @ 0x2000" -> "[]"
                            "axtj @ 0x1001" -> """[{"from":8192,"type":"CODE","opcode":"jmp 0x1001"}]"""
                            else -> xrefConfiguration(cmd)
                        }
                    }
                    next.first.progressiveAnalysis.enabled = true
                    withContext(Dispatchers.Main) {
                        install(next, entry)
                        vm.fetchXrefs(0x1001)
                    }
                    val scanningFailure = withTimeout(5000) {
                        vm.xrefsState.first { it.targetAddress == 0x1001L && !it.isLoading && !it.isScanning }
                    }
                    assertEquals("CODE", scanningFailure.data.refsTo.single().xref.type)
                    assertFalse(scanningFailure.scanComplete)
                } finally {
                    vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    private fun xrefConfiguration(command: String): String = when (command) {
        "oj" -> """[{"raised":true,"uri":"/unused.bin","writable":false}]"""
        "e io.cache" -> "false"
        "wcl" -> "* 0 cache layer with 0 patches"
        "e asm.arch;e asm.bits;e cfg.bigendian;e io.va;e io.pcache;e anal.ptrdepth;e anal.stateful;omj" ->
            "x86\n64\nfalse\ntrue\nfalse\n1\ntrue\n[]"
        else -> error("Unexpected command on the viewer pipe: $command")
    }

    private fun scanner(logger: R2PipeLogger, rows: String = "[]") = FakeTransport().apply {
        command = { cmd ->
            when {
                cmd.startsWith(".?e ?ee ") -> "".also { logger.log(R2PipeLogLevel.WARNING, cmd.substringAfterLast(' ')) }
                cmd.startsWith("axtj @ ") -> rows
                else -> xrefConfiguration(cmd)
            }
        }
        stream = { cmd ->
            check(cmd.startsWith("/r 0x1000 "))
            "hit".byteInputStream()
        }
    }

    @Test fun resumeMatchesTheSavedProjectAndKeepsItsUncommittedEdits() {
        val current = session("different")
        val saved = session("minimized", writeCache = false)
        saved.first.currentProjectId = "saved"
        saved.first.isDirtyAfterSave = true
        install(current, saved)
        assertFalse(R2PipeManager.resumeProject("saved", "/other.bin"))
        assertSame(current.first, R2PipeManager.activeSession())
        assertTrue(R2PipeManager.resumeProject("saved", "/unused.bin"))
        assertSame(saved.first, R2PipeManager.activeSession())
        assertTrue(R2PipeManager.isDirtyAfterSave)
        val generation = R2PipeManager.sessionId
        assertTrue(R2PipeManager.resumeProject("saved", "/unused.bin"))
        assertEquals(generation, R2PipeManager.sessionId)
        saved.second.closed = true
        assertFalse(R2PipeManager.resumeProject("saved", "/unused.bin"))
    }

    private fun install(vararg entries: Pair<R2PipeManager.R2Session, FakeTransport>) {
        sessions.value = entries.associate { it.first.sessionId to it.first }
        activeSessionId.value = entries.first().first.sessionId
    }

    private fun session(
        id: String,
        writeCache: Boolean = true,
        openXrefPipe: ((R2PipeLogger) -> R2PipeSession)? = null
    ): Pair<R2PipeManager.R2Session, FakeTransport> {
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
            jobScope = CoroutineScope(SupervisorJob()).also { scopes.add(it) },
            openXrefPipe = openXrefPipe
        ) to transport
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> managerFlow(name: String): MutableStateFlow<T> = R2PipeManager::class.java
        .getDeclaredField(name).apply { isAccessible = true }.get(R2PipeManager) as MutableStateFlow<T>

    private class FakeTransport : R2PipeSession {
        @Volatile
        var closed = false
        override fun isRunning() = !closed
        var command: (String) -> String = { error("Unexpected command: $it") }
        var stream: (String) -> InputStream = { error("Unexpected stream command: $it") }
        var onInterrupt: () -> Unit = { error("Unexpected interrupt") }
        var onForceClose: () -> Unit = {}
        var interrupts = 0
        override fun cmd(command: String) = this.command(command)
        override fun cmdStream(command: String) = stream(command)
        override fun interrupt() {
            interrupts++
            onInterrupt()
        }
        override fun forceClose() { closed = true; onForceClose() }
        override fun close() { closed = true }
    }
}
