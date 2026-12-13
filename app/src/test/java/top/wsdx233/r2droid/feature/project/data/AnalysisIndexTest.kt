package top.wsdx233.r2droid.feature.project.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import top.wsdx233.r2droid.core.data.db.FunctionEntity
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AnalysisIndexTest {
    @get:Rule val folder = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun referenceReclassificationReplaysTheLastTypeEvenAcrossBaselineAndCheckpoint() {
        val binary = folder.newFile().apply { writeText("binary") }
        val script = folder.newFile().apply { writeText("# functions\n# registers\nax  0x40 0x14\n") }
        try {
            checkNotNull(AnalysisIndex.open(context, binary, script, script, "test")).use { db ->
                val unknown = AnalysisRef("ax", 64, 20)
                val jump = checkNotNull(AnalysisRef.parse("'axj 0x40 0x14"))
                assertEquals(listOf(unknown), db.references(64))
                db.checkpoint(listOf(jump), emptyList(), 16)
                assertEquals(listOf(jump), db.references(64))
                db.checkpoint(listOf(unknown), emptyList(), 32)
                assertEquals(listOf(unknown), db.references(64))
                val scriptReplay = SessionReplay(db, false, scriptBase = true)
                assertEquals(1, scriptReplay.total)
                assertNull(AnalysisRef.parse("axj 0x40 0x14;!invalid"))
            }
        } finally {
            AnalysisIndex.delete(context, script)
        }
    }

    @Test fun discardAfterReopenRollsBackEditsOnlyAndExportsOnlySavedChanges() {
        val binary = folder.newFile().apply { writeText("binary") }
        val script = folder.newFile().apply { writeText("# functions\n# registers\n") }
        fun open(key: String = "") = checkNotNull(AnalysisIndex.open(context, binary, script, script, "v1", key))
        val saved = ProjectEdit(ProjectEdit.Kind.COMMENT, 8, "saved")
        val draft = saved.copy(value = "draft")
        val rename = ProjectEdit(ProjectEdit.Kind.FUNCTION_NAME, 16, "saved_name")
        try {
            val key = open().use { index ->
                val edits = EditRecorder(index)
                edits.record(saved)
                edits.record(rename, name = rename.value)
                val key = index.checkpointId()
                index.publishCheckpoint { }
                assertFalse(index.hasPendingEdits())
                edits.record(draft)
                edits.record(rename.copy(value = "draft_name"), name = "draft_name")
                edits.record(ProjectEdit(ProjectEdit.Kind.FUNCTION_DELETE, 16))
                edits.record(ProjectEdit(ProjectEdit.Kind.FUNCTION_RESIZE, 24), size = 4)
                assertThrows(IllegalStateException::class.java) { index.publishCheckpoint { error("save failed") } }
                index.configure("layout")
                index.checkpoint(listOf(AnalysisRef("axC", 16, 8)), emptyList(), 32)
                key
            }
            open(key).use { live ->
                assertTrue(live.hasPendingEdits())
                assertTrue(EditJournal.isFunctionDeleted(live, 16))
                val temp = folder.newFolder()
                assertNull(AnalysisIndex.openSaved(context, binary, script, "stale", temp))
                checkNotNull(AnalysisIndex.openSaved(context, binary, script, key, temp)).use { reader ->
                    val commands = mutableListOf<String>()
                    EditJournal.replayGlobal(reader) { commands.add(it); "" }
                    assertEquals(listOf(saved.literalCommand()), commands)
                }
                val commands = mutableListOf<String>()
                EditJournal.replayGlobal(live) { commands.add(it); "" }
                assertEquals(listOf(saved.literalCommand(), draft.literalCommand()), commands)
                assertTrue(live.discardEdits())
            }
            open(key).use { restored ->
                assertFalse(restored.hasPendingEdits())
                assertEquals(mapOf(16L to EditJournal.FunctionOverride("saved_name", null, false)),
                    EditJournal.functionOverrides(restored))
                val commands = mutableListOf<String>()
                EditJournal.replayGlobal(restored) { commands.add(it); "" }
                assertEquals(listOf(saved.literalCommand()), commands)
                assertEquals(32L, restored.configure("layout"))
                assertEquals(1L, restored.countRefs())
            }
        } finally {
            AnalysisIndex.delete(context, script)
        }
    }

    @Test fun restoreAnInteriorAddressOnceAndInvalidateSameSizeBinary() {
        val binary = folder.newFile().apply { writeText("abc") }
        val source = folder.newFile().apply {
            writeText("""
                # functions
                fs functions
                'f first 32 0x10
                'af+ 0x10 first f n
                afb+ 0x10 0x10 32 0xffffffffffffffff 0xffffffffffffffff
                'axC 0x90 0x15
                'f second 16 0x90
                'af+ 0x90 second f n
                afb+ 0x90 0x90 16 0xffffffffffffffff 0xffffffffffffffff
                # registers
                # meta
                axC 0x90 0x15
            """.trimIndent())
        }
        fun open() = checkNotNull(AnalysisIndex.open(context, binary, source, source, "v1"))
        open().use { index ->
            assertFalse(index.bootstrap.readText().contains("afb+"))
            assertEquals(1, index.references(0x90).size)
            index.configure("layout")
            index.checkpoint(listOf(AnalysisRef("axd", 0x100, 0x11)), listOf(FunctionEntity(100, "pending", 0, -1, "")), 256)
        }
        open().use { index ->
            assertTrue(index.quickCheck)
            assertEquals(256, index.configure("layout"))
            assertEquals("pending", index.rows(0, 10)?.last()?.row?.name)
            assertEquals(2, index.countRefs())
            val replay = SessionReplay(index, false)
            val commands = mutableListOf<String>()
            fun apply(script: String): String {
                commands += File(script.removePrefix("'. ")).readLines()
                return "R2DROID_BATCH_END\n"
            }
            replay.ensureFunction(0x16, ::apply)
            assertTrue(commands.any { it.contains("af+ 0x10") })
            assertTrue(commands.any { it.contains("af+ 0x90") })
            replay.finish(::apply)
            assertEquals(2, commands.count { it.startsWith("'af+") })
            assertTrue(commands.any { it.contains("axd 0x100 0x11") })
        }
        val checkpoint = open().use { it.checkpointId() }
        assertTrue(checkpoint.isNotBlank())
        AnalysisIndex.open(context, binary, source, source, "v2", checkpoint)!!.use {
            assertEquals(256L, it.configure("layout"))
        }
        val originalTime = binary.lastModified()
        binary.writeText("xyz")
        binary.setLastModified(originalTime)
        assertNull(AnalysisIndex.open(context, binary, source, source, "v2", checkpoint))
        binary.writeText("abc")
        AnalysisIndex.open(context, binary, source, source, "v2", checkpoint)!!.use {
            assertEquals(256L, it.configure("layout"))
        }
        binary.writeText("xyz")
        open().use { index ->
            assertEquals(0, index.configure("layout"))
            assertEquals(1, index.countRefs())
        }
        AnalysisIndex.delete(context, source)
    }
}
