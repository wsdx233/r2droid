package top.wsdx233.r2droid.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.wsdx233.r2droid.core.data.model.Section

class ProgressiveAnalysisTest {
    private val sections = listOf(
        Section("data", 100, 100, "rw-", 0, 0),
        Section("code", 65548, 90000, "r-x", 0x5000, 0x1000)
    )

    @Test fun disabledSessionsDoNothingAndExistingFunctionsArePreserved() = runTest {
        val commands = mutableListOf<String>()
        val analysis = ProgressiveAnalysis { command, _ ->
            commands += command
            Result.success(if (command == "afij @ 0x24") "[{\"addr\":32}]" else "[]")
        }
        analysis.ensureFunction(32)
        analysis.scanReferences(sections)
        analysis.runFull { error("unexpected full analysis") }
        assertTrue(commands.isEmpty())
        analysis.enabled = true
        analysis.ensureFunction(32)
        analysis.ensureFunction(36)
        assertEquals(listOf("afij @ 0x20", "af @ 0x20 @e:anal.depth=1", "afij @ 0x24"), commands)
    }

    @Test fun concurrentQueriesShareOneScanWithoutScanningPaddingOrData() = runTest {
        val scans = mutableListOf<String>()
        val analysis = ProgressiveAnalysis { command, _ ->
            if (command.startsWith("aar")) scans += command
            Result.success("true\n")
        }.apply { enabled = true }
        val job = launch { analysis.scanReferences(sections, background = true) }
        val query = launch { analysis.scanReferences(sections) }
        job.join()
        query.join()
        assertEquals(listOf("aar 65536 @ 0x5000", "aar 12 @ 0x15000"), scans)
        assertFalse(analysis.needsReferences)
    }

    @Test fun resumesInterruptedPhysicalScanAtUnfinishedChunk() = runTest {
        val scans = mutableListOf<String>()
        lateinit var analysis: ProgressiveAnalysis
        analysis = ProgressiveAnalysis { command, _ ->
            if (command.startsWith("aar")) {
                scans += command
                if (scans.size == 2) analysis.interrupt()
            }
            Result.success("false")
        }.apply { enabled = true }
        analysis.scanReferences(sections)
        assertTrue(analysis.needsReferences)
        analysis.scanReferences(sections)
        assertEquals(listOf("aar 65536 @ 0x1000", "aar 12 @ 0x11000", "aar 12 @ 0x11000"), scans)
    }

    @Test fun candidateScanPublishesBeforeNextChunkAndStopsOnInterrupt() = runTest {
        val commands = mutableListOf<String>()
        val analysis = ProgressiveAnalysis { command, _ ->
            commands += command
            Result.success("axC 0x6000 0x5000")
        }.apply { enabled = true }
        val results = mutableListOf<String>()
        analysis.scanCallTargets(sections, virtual = true) {
            results += it
            analysis.interrupt()
        }
        assertEquals(listOf("axC 0x6000 0x5000"), results)
        assertEquals(listOf("aar* 32768 @ 0x5000 @e:anal.strings=false~^axC"), commands)
        assertTrue(analysis.needsReferences)
    }

    @Test fun interruptedFullPassIsRetryableAndSuccessfulPassStopsFurtherWork() = runTest {
        val analysis = ProgressiveAnalysis { cmd, _ -> error("unexpected $cmd") }.apply { enabled = true }
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val job = launch { analysis.runFull { started.complete(Unit); finish.await() } }
        started.await()
        analysis.runFull { error("duplicate run") }
        analysis.interrupt()
        finish.complete(Unit)
        job.join()
        assertEquals(ProgressiveAnalysis.Status.Failed, analysis.status.value)
        analysis.runFull { }
        assertEquals(ProgressiveAnalysis.Status.Complete, analysis.status.value)
        analysis.scanReferences(sections)
        analysis.ensureFunction(16)
        analysis.runFull { error("duplicate run") }
    }
}
