package top.wsdx233.r2droid.feature.project.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.AssumptionViolatedException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.radare.r2pipe.kotlin.LaunchSpec
import org.radare.r2pipe.kotlin.R2Pipe
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import top.wsdx233.r2droid.core.data.model.Section
import top.wsdx233.r2droid.util.AnalysisPhase
import top.wsdx233.r2droid.util.ProgressiveAnalysis
import top.wsdx233.r2droid.util.R2CommandConsole
import top.wsdx233.r2droid.util.R2Sanitizer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ProgressiveCheckpointTest {
    @get:Rule val folder = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val console = R2CommandConsole { _, _ -> }

    private fun open(input: File): R2Pipe {
        val r2 = System.getenv("R2_TEST_BIN") ?: "r2"
        try {
            ProcessBuilder(r2, "-v").start().waitFor()
        } catch (e: IOException) {
            throw AssumptionViolatedException("Host radare2 not installed", e)
        }
        return R2Pipe.open(LaunchSpec(listOf(r2, "-N", "-q0", "-a", "arm", "-b", "64", "-e", "scr.color=false", input.path)), logger = console)
    }

    private fun R2Pipe.state(): Pair<Set<String>, Set<String>> {
        val entries = cmd("aflq").lineSequence().filter(String::isNotBlank).toSet()
        val edges = R2Sanitizer.parseJsonArray(cmd("axlj"))
        return entries to (0 until edges.length()).map { i ->
            val edge = edges.getJSONObject(i)
            "${edge.getLong("from")}:${edge.getLong("addr")}:${edge.getString("type")}"
        }.toSet()
    }

    @Test fun tailCallAndTypedEdgesSurvivePartialAndCompleteReopen() = runBlocking {
        val binary = folder.newFile("tail.bin")
        // ARM64: a branch to a standard function prelude makes af analyze a second
        // function even with anal.calls off and anal.depth=1. Only request the first.
        val code = ByteBuffer.allocate(32768).order(ByteOrder.LITTLE_ENDIAN)
        code.position(16)
        code.putInt(0x52800020).putInt(0x1400000b) // mov w0, 1; b 0x40
        code.position(64)
        code.putInt(0xd503233f.toInt()) // paciasp: r2 checks the literal prelude, not the STP mask.
        code.putInt(0xa9bf7bfd.toInt()).putInt(0x910003fd.toInt())
        code.putInt(0xa8c17bfd.toInt()).putInt(0xd65f03c0.toInt())
        binary.writeBytes(code.array())
        val sections = listOf(Section("code", binary.length(), binary.length(), "r-x", 0, 0))
        val script = folder.newFile("project.r2")
        var key = ""
        fun index() = checkNotNull(AnalysisIndex.open(context, binary, script, script, "test", key))
        fun worker(pipe: R2Pipe, db: AnalysisIndex) = ProgressiveAnalysis { block ->
            Result.success(block(pipe::cmd))
        }.apply { index = db; enabled = true; setAccelerated(true) }
        suspend fun ProgressiveAnalysis.scan(available: () -> Boolean) = work(sections, available, { false }, { _, _ -> }, {})
        try {
            val partial = open(binary).use { pipe ->
                script.bufferedWriter().use { writeProjectReplay(pipe.cmd("PS /dev/stdout").reader().buffered(), it) }
                index().use { db ->
                    val engine = worker(pipe, db)
                    engine.scan { db.value("scanned").isEmpty() || db.value("scanned") == "0" }
                    assertEquals("16384", db.value("scanned"))
                    engine.ensureFunction(16)
                    key = db.checkpointId()
                    db.publishCheckpoint { }
                    pipe.state().also { (functions, edges) ->
                        assertEquals(setOf(16L, 64L), functions.map { it.removePrefix("0x").toLong(16) }.toSet())
                        assertTrue(edges.toString(), "20:64:JUMP" in edges)
                    }
                }
            }
            val complete = open(binary).use { pipe ->
                index().use { db ->
                    db.restore(pipe::cmd).finish(pipe::cmd)
                    assertEquals(partial, pipe.state())
                    val engine = worker(pipe, db)
                    engine.scan { true }
                    assertEquals(AnalysisPhase.Complete, engine.progress.value.phase)
                    assertEquals(binary.length(), engine.progress.value.scannedBytes)
                    db.publishCheckpoint { }
                    pipe.state()
                }
            }
            open(binary).use { pipe ->
                index().use { db ->
                    db.restore(pipe::cmd).finish(pipe::cmd)
                    assertEquals(complete, pipe.state())
                }
            }
        } finally {
            AnalysisIndex.delete(context, script)
        }
    }

    @Test fun staticCheckpointIncludesSavedCommentOnlyAndKeepsStrictCommandChecking() {
        val binary = folder.newFile("input.bin").apply { writeBytes(ByteArray(256)) }
        val script = folder.newFile("project.r2")
        val source = folder.newFile("static.r2")
        try {
            val key = open(binary).use { pipe ->
                script.bufferedWriter().use { writeProjectReplay(pipe.cmd("PS /dev/stdout").reader().buffered(), it) }
                checkNotNull(AnalysisIndex.open(context, binary, script, script, "test")).use { db ->
                    val edits = EditRecorder(db)
                    edits.record(ProjectEdit(ProjectEdit.Kind.COMMENT, 80, "saved"))
                    val checkpoint = db.checkpointId()
                    db.publishCheckpoint { }
                    edits.record(ProjectEdit(ProjectEdit.Kind.COMMENT, 88, "draft"))
                    checkpoint
                }
            }
            script.bufferedReader().use { input -> source.bufferedWriter().use { writeProjectReplay(input, it, staticOnly = true) } }
            open(binary).use { pipe ->
                checkNotNull(AnalysisIndex.openSaved(context, binary, script, key, folder.newFolder())).use { db ->
                    fun checked(command: String) = console.execute(pipe, command).checkedStdout()
                    checked("'. ${source.path}")
                    SessionReplay(db, false, scriptBase = true).mergeCheckpoint(::checked)
                    assertEquals("saved", pipe.cmd("CC. @ 80").trim())
                    assertFalse(pipe.cmd("CC. @ 88").contains("draft"))
                }
            }
        } finally {
            AnalysisIndex.delete(context, script)
        }
    }
}
