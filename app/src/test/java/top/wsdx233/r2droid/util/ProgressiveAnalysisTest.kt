package top.wsdx233.r2droid.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import top.wsdx233.r2droid.core.data.model.Section
import top.wsdx233.r2droid.feature.project.data.AnalysisRef

class ProgressiveAnalysisTest {
    private val sections = listOf(
        Section("data", 100, 100, "rw-", 0, 0),
        Section("code", 16396, 90000, "r-x", 0x5000, 0x1000)
    )

    private fun engine(command: (String) -> String) = ProgressiveAnalysis { block ->
        Result.success(block(command))
    }

    private suspend fun ProgressiveAnalysis.scan() = work(sections, { true }, { false }, { _, _ -> }, {})

    @Test fun disabledSessionsDoNothingAndExistingFunctionsArePreserved() = runTest {
        val commands = mutableListOf<String>()
        val analysis = engine { command ->
            commands += command
            if (command == "afij @ 0x24") "[{\"addr\":32}]" else "[]"
        }
        analysis.ensureFunction(32)
        analysis.scan()
        analysis.runFull { error("unexpected full analysis") }
        assertTrue(commands.isEmpty())
        analysis.enabled = true
        analysis.ensureFunction(32)
        analysis.ensureFunction(36)
        assertEquals(listOf("af @ 0x20 @e:anal.depth=1"), commands.filter { it.startsWith("af ") })
    }

    @Test fun onePassFindsCallsAndAddsOnlyValidatedReferences() = runTest {
        val commands = mutableListOf<String>()
        val analysis = engine { cmd ->
            commands += cmd
            when {
                cmd == "e io.va" -> "true"
                cmd.startsWith("aar* 16384") -> "axC 0x5200 0x5000\naxd 0x60 0x5004\naxC 0x20 0x5008;!invalid\naxC 0x5400 0x10"
                cmd.startsWith("afij") -> "[]"
                else -> ""
            }
        }.apply { enabled = true }
        val job = launch { analysis.scan() }
        analysis.scan()
        job.join()
        assertEquals(2, commands.count { it.startsWith("aar") })
        assertEquals(2L, analysis.progress.value.references)
        assertTrue(commands.contains("axC 0x5200 0x5000;axd 0x60 0x5004"))
        assertFalse(commands.any { it.contains("invalid") })
        assertEquals(listOf("af @ 0x5200 @e:anal.depth=1"), commands.filter { it.startsWith("af ") })
        assertEquals(16396, analysis.progress.value.scannedBytes)
        assertEquals(AnalysisPhase.Complete, analysis.progress.value.phase)
        assertEquals(-2L, AnalysisRef.parse("axC 0xfffffffffffffffe 0x10")?.target)
    }

    @Test fun interruptedPhysicalScanResumesAtUnfinishedChunkAndForegroundDoesNotWait() = runTest {
        val scans = mutableListOf<String>()
        val paused = CompletableDeferred<Unit>()
        lateinit var analysis: ProgressiveAnalysis
        analysis = engine { command ->
            if (command.startsWith("aar")) {
                scans += command
                if (scans.size == 2) {
                    analysis.interrupt()
                    paused.complete(Unit)
                }
            }
            if (command == "e io.va") "false" else "[]"
        }.apply { enabled = true }
        val job = launch { analysis.scan() }
        paused.await()
        analysis.ensureFunction(0x1050)
        assertTrue(analysis.progress.value.paused)
        assertEquals(16384L, analysis.progress.value.scannedBytes)
        analysis.setPaused(false)
        job.join()
        assertEquals(3, scans.size)
        assertEquals(scans[1], scans[2])
        assertTrue(scans[2].contains("12 @ 0x5000"))
    }

    @Test fun interruptedFullPassIsRetryableAndSuccessfulPassStopsFurtherWork() = runTest {
        val analysis = engine { cmd -> error("unexpected $cmd") }.apply { enabled = true }
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var refreshes = 0
        val refresh: () -> Unit = { refreshes++ }
        val job = launch { analysis.runFull(onFinished = refresh) { started.complete(Unit); finish.await() } }
        started.await()
        analysis.runFull(onFinished = refresh) { error("duplicate run") }
        analysis.interrupt()
        finish.complete(Unit)
        job.join()
        assertEquals(ProgressiveAnalysis.Status.Failed, analysis.status.value)
        assertEquals(1, refreshes)
        analysis.runFull(onFinished = refresh) { }
        assertEquals(ProgressiveAnalysis.Status.Complete, analysis.status.value)
        analysis.scan()
        analysis.ensureFunction(16)
        analysis.runFull(onFinished = refresh) { error("duplicate run") }
        assertEquals(2, refreshes)
    }

    @Test fun canceledFullPassRefreshesOnceAndLaterFunctionsArriveAsDeltas() = runTest {
        val defined = mutableSetOf<String>()
        val analysis = engine { command ->
            val address = command.substringAfter(" @ ").substringBefore(' ')
            when {
                command.startsWith("af @ ") -> {
                    defined += address
                    ""
                }
                command.startsWith("afij @ ") && address in defined -> "[{\"addr\":\"$address\",\"name\":\"fcn\"}]"
                command.startsWith("afij @ ") -> "[]"
                else -> ""
            }
        }.apply { enabled = true }
        analysis.ensureFunction(16)
        val before = analysis.functionChanges.value
        var refreshes = 0
        val started = CompletableDeferred<Unit>()
        val job = launch {
            analysis.runFull(onFinished = { refreshes++ }) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()

        assertEquals(ProgressiveAnalysis.Status.Failed, analysis.status.value)
        assertEquals(1, refreshes)
        assertEquals(before, analysis.functionChanges.value)
        assertTrue(analysis.drainChanges().isEmpty())
        assertTrue(analysis.consumeFullRefresh())

        for (address in listOf(32L, 48L)) {
            analysis.ensureFunction(address)
            assertEquals(listOf(address), analysis.drainChanges().map { it.addr })
        }
        assertEquals(before + 2, analysis.functionChanges.value)
        assertEquals(1, refreshes)
        assertFalse(analysis.consumeFullRefresh())
    }

    @Test fun failedFullPassPublishesOneRefreshAndPropagatesTheFailure() = runTest {
        val analysis = engine { error("unexpected $it") }.apply { enabled = true }
        val failure = IllegalStateException("analysis failed")
        var refreshes = 0
        try {
            analysis.runFull(onFinished = { refreshes++ }) { throw failure }
            fail("Expected full analysis failure")
        } catch (error: IllegalStateException) {
            assertEquals(failure, error)
        }
        assertEquals(ProgressiveAnalysis.Status.Failed, analysis.status.value)
        assertEquals(1, refreshes)
        assertEquals(0L, analysis.functionChanges.value)
    }
}
