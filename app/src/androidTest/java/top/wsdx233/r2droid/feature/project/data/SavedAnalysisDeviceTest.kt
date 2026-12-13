package top.wsdx233.r2droid.feature.project.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import top.wsdx233.r2droid.BuildConfig
import top.wsdx233.r2droid.core.data.prefs.SettingsManager
import top.wsdx233.r2droid.core.data.model.ProjectMode
import top.wsdx233.r2droid.core.data.model.RestoreFallback
import top.wsdx233.r2droid.core.data.model.SavedProject
import top.wsdx233.r2droid.core.data.model.Section
import top.wsdx233.r2droid.util.AnalysisPhase
import top.wsdx233.r2droid.util.R2Installer
import top.wsdx233.r2droid.util.R2PipeManager
import java.io.File

@RunWith(AndroidJUnit4::class)
class SavedAnalysisDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun pausedReplayAllowsRandomAccessAndFallsBackOnCorruptSnapshot() = runBlocking {
        assumeTrue(BuildConfig.BUNDLED_R2_AVAILABLE && !SettingsManager.useProotMode && !SettingsManager.useHttpMode)
        R2Installer.checkAndInstall(context)
        val repo = SavedProjectRepository(context)
        val input = File.createTempFile("replay-", ".bin", context.filesDir)
        val fixture = File.createTempFile("batch-", ".r2", context.cacheDir)
        var session: R2PipeManager.R2Session? = null
        var id: String? = null
        suspend fun open(scriptOnly: Boolean = false): R2PipeManager.R2Session {
            session?.let { R2PipeManager.closeSession(it, false) }
            val sid = R2PipeManager.createSession(context, input.path, "-a x86 -b 64", currentProjectId = id).getOrThrow()
            val next = checkNotNull(R2PipeManager.sessions.value[sid])
            session = next
            id?.let { key ->
                val prepared = repo.prepareReplayScript(key).getOrThrow()
                // Compare the same saved bytes without rewriting the snapshot under test.
                val replay = if (scriptOnly) prepared.copy(project = prepared.project.copy(projectMode = ProjectMode.SCRIPT))
                    else prepared
                try { repo.restore(next, replay).getOrThrow() } finally { prepared.prepared.cleanup() }
            }
            return next
        }
        try {
            input.writeBytes(ByteArray(8192) { if (it % 2 == 0) 0x50 else 0xc3.toByte() })
            fixture.bufferedWriter().use { out ->
                for (i in 1..512) {
                    val hex = "0x" + (i * 8).toString(16)
                    out.appendLine("af+ $hex item_$i")
                    out.appendLine("afb+ $hex $hex 2")
                }
                out.appendLine("axC 0x10 0x8")
                out.appendLine("CCa 0x18 noted")
            }
            val initial = open()
            R2PipeManager.execute(initial, "'. ${fixture.absolutePath}").getOrThrow()
            repo.saveCurrentProject(initial, "many-functions").getOrThrow()
            id = checkNotNull(initial.currentProjectId)
            val fast = open()
            val replay = checkNotNull(fast.replay)
            assertTrue(fast.restoreMetrics.value!!.quickCheck)
            assertTrue(fast.restoreMetrics.value!!.snapshotLoaded)
            assertEquals(512, replay.total)
            fast.progressiveAnalysis.setPaused(true)
            fast.progressiveAnalysis.restoreAddress(0x1001)
            val restored = org.json.JSONArray(R2PipeManager.execute(fast, "afij @ 0x1000", markDirty = false).getOrThrow()).getJSONObject(0)
            assertEquals("item_512", restored.getString("name"))
            assertEquals(64, restored.getInt("bits"))
            assertEquals(1, restored.getInt("nbbs"))
            assertEquals(2, restored.getInt("size"))
            assertTrue(replay.active)
            fast.progressiveAnalysis.setPaused(false)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                fast.progressiveAnalysis.restorePending({ true }, { false })
            }
            assertFalse(replay.active)
            assertEquals(512, org.json.JSONArray(R2PipeManager.execute(fast, "aflj").getOrThrow()).length())
            assertTrue(R2PipeManager.execute(fast, "CC. @ 0x18").getOrThrow().contains("noted"))
            val index = checkNotNull(fast.analysisIndex)
            val count = replay.nativeFunctions
            val metrics = fast.restoreMetrics.value
            val direct = open(scriptOnly = true)
            android.util.Log.i("RestoreTiming", "512 functions: $metrics; native=$count; script=${direct.restoreMetrics.value}")
            assertTrue(R2PipeManager.execute(direct, "afij @ 0x1000").getOrThrow().contains("item_512"))
            index.native.writeText("corrupted")
            val fallback = open()
            assertEquals(RestoreFallback.SNAPSHOT_INVALID, fallback.restoreMetrics.value!!.fallback)
            fallback.progressiveAnalysis.restorePending({ true }, { false })
            assertTrue(R2PipeManager.execute(fallback, "axtj @ 0x10").getOrThrow().contains("8"))
            assertTrue("Expected native function batches", count > 0)
        } finally {
            session?.let { R2PipeManager.closeSession(it, false) }
            id?.let { repo.deleteProject(it) }
            fixture.delete()
            input.delete()
        }
        Unit
    }

    @Test fun importReadsSavedCheckpointEvenWhileProjectHasNewerUnsavedChanges() = runBlocking {
        assumeTrue(BuildConfig.BUNDLED_R2_AVAILABLE && !SettingsManager.useProotMode && !SettingsManager.useHttpMode)
        R2Installer.checkAndInstall(context)
        val repo = SavedProjectRepository(context)
        val input = File.createTempFile("saved-import-", ".bin", context.filesDir)
        var session: R2PipeManager.R2Session? = null
        var id: String? = null
        try {
            input.writeBytes(ByteArray(128))
            val sid = R2PipeManager.createSession(context, input.path).getOrThrow()
            val first = checkNotNull(R2PipeManager.sessions.value[sid])
            session = first
            repo.saveCurrentProject(first, input.name).getOrThrow()
            val key = checkNotNull(first.currentProjectId)
            id = key
            val edits = EditRecorder(checkNotNull(first.analysisIndex))
            edits.record(ProjectEdit(ProjectEdit.Kind.FLAG_NAME, 16, "saved_flag"))
            val checkpoint = repo.updateProject(first, key).getOrThrow()
            assertTrue(checkpoint.localCheckpoint.isNotEmpty())
            edits.record(ProjectEdit(ProjectEdit.Kind.FLAG_NAME, 24, "draft_flag"))
            assertTrue(R2PipeManager.resumeProject(key, input.path))
            assertFalse(R2PipeManager.resumeProject(key, input.path + ".other"))
            val original = File(checkpoint.scriptPath).readText()
            val exported = repo.withSavedScript(key) { file ->
                assertTrue(file.readText().contains("saved_flag"))
                assertFalse(file.readText().contains("draft_flag"))
                file
            }
            assertFalse(exported.exists())
            assertEquals(original, File(checkpoint.scriptPath).readText())
            assertEquals(first.pipe, R2PipeManager.activeSessionPipe)
            assertTrue(R2PipeManager.closeSession(first, true, discardEdits = true))
            val nextId = R2PipeManager.createSession(context, input.path, currentProjectId = key).getOrThrow()
            val next = checkNotNull(R2PipeManager.sessions.value[nextId])
            session = next
            val prepared = repo.prepareReplayScript(key).getOrThrow()
            try { repo.restore(next, prepared).getOrThrow() } finally { prepared.prepared.cleanup() }
            // User flags are global; a restored script can leave a different flagspace selected.
            val flags = org.json.JSONArray(R2PipeManager.execute(next, "fj @F:*", markDirty = false).getOrThrow())
            val rows = (0 until flags.length()).map(flags::getJSONObject)
            val saved = rows.single { it.getString("name") == "saved_flag" }
            assertEquals(16L, saved.getLong(if (saved.has("addr")) "addr" else "offset"))
            assertFalse(rows.any { it.getString("name") == "draft_flag" })
            assertFalse(next.isDirtyAfterSave)
        } finally {
            session?.let { R2PipeManager.closeSession(it, false) }
            id?.let { repo.deleteProject(it) }
            input.delete()
        }
        Unit
    }

    @Test(timeout = 20_000) fun saveDuringScanKeepsBaselineAndReplaysNewReferences() = runBlocking {
        assumeTrue(BuildConfig.BUNDLED_R2_AVAILABLE && !SettingsManager.useProotMode && !SettingsManager.useHttpMode)
        R2Installer.checkAndInstall(context)
        val repo = SavedProjectRepository(context)
        val input = File.createTempFile("scan-save-", ".bin", context.filesDir)
        var session: R2PipeManager.R2Session? = null
        var id: String? = null
        suspend fun open(): R2PipeManager.R2Session {
            val sid = R2PipeManager.createSession(context, input.path, "-a x86 -b 64", currentProjectId = id).getOrThrow()
            return checkNotNull(R2PipeManager.sessions.value[sid]).also { session = it }
        }
        try {
            // First scan chunk: 512 relative calls to one target in the next chunk.
            val bytes = ByteArray(32768) { 0xc3.toByte() }
            for (at in 8 until 16384 step 32) {
                bytes[at] = 0xe8.toByte()
                val relative = 0x5000 - at - 5
                for (i in 0..3) bytes[at + 1 + i] = (relative ushr (8 * i)).toByte()
            }
            input.writeBytes(bytes)
            val first = open()
            val analysis = first.progressiveAnalysis
            analysis.enabled = true
            R2PipeManager.execute(first, "axC 0x7000 0x10").getOrThrow()
            repo.saveCurrentProject(first, "scan-save").getOrThrow()
            val projectId = checkNotNull(first.currentProjectId)
            id = projectId
            val index = checkNotNull(first.analysisIndex)
            val baseline = index.value("snapshot")
            assertTrue(baseline.isNotBlank())
            var saved = false
            analysis.work(
                listOf(Section("code", input.length(), input.length(), "r-x", 0, 0)),
                available = { true }, throttled = { false }, discover = { _, _ -> },
                insert = {
                    if (!saved) {
                        assertEquals(AnalysisPhase.Scanning, analysis.progress.value.phase)
                        assertEquals(512, index.references(0x5000).size)
                        val start = System.nanoTime()
                        val update = repo.updateProject(first, projectId).getOrThrow()
                        android.util.Log.i("SaveTiming", "512 new references: ${(System.nanoTime() - start) / 1_000_000} ms")
                        assertTrue(update.localCheckpoint.isNotEmpty())
                        assertEquals(baseline, AnalysisIndex.digest(index.native))
                        saved = true
                    }
                }
            )
            assertTrue(saved)
            assertEquals(AnalysisPhase.Complete, analysis.progress.value.phase)
            R2PipeManager.closeSession(first, false)
            val next = open()
            val prepared = repo.prepareReplayScript(projectId).getOrThrow()
            try { repo.restore(next, prepared).getOrThrow() } finally { prepared.prepared.cleanup() }
            assertTrue(next.restoreMetrics.value!!.snapshotLoaded)
            next.progressiveAnalysis.restorePending({ true }, { false })
            fun count(json: String) = org.json.JSONArray(json).length()
            assertEquals(1, count(R2PipeManager.execute(next, "axtj @ 0x7000", markDirty = false).getOrThrow()))
            assertEquals(512, count(R2PipeManager.execute(next, "axtj @ 0x5000", markDirty = false).getOrThrow()))
        } finally {
            session?.let { R2PipeManager.closeSession(it, false) }
            id?.let { repo.deleteProject(it) }
            input.delete()
        }
        Unit
    }

    @Test fun replaySurvivesEarlySaveAndProtectsRenames() = runBlocking {
        assumeTrue(BuildConfig.BUNDLED_R2_AVAILABLE && !SettingsManager.useProotMode && !SettingsManager.useHttpMode)
        R2Installer.checkAndInstall(context)
        val repo = SavedProjectRepository(context)
        val input = File.createTempFile("analysis-test-", ".bin", context.filesDir)
        // Use real instruction bytes; r2 skips leading NOPs when defining a function.
        input.writeBytes(ByteArray(128) { if (it % 2 == 0) 0x50 else 0xc3.toByte() })
        var id: String? = null
        var session: R2PipeManager.R2Session? = null
        suspend fun start(): R2PipeManager.R2Session {
            val sid = R2PipeManager.createSession(context, input.path, "-a x86 -b 64", currentProjectId = id).getOrThrow()
            return checkNotNull(R2PipeManager.sessions.value[sid]).also { session = it }
        }
        suspend fun restore(mode: ProjectMode = ProjectMode.FAST, legacy: Boolean = false): R2PipeManager.R2Session {
            session?.let { R2PipeManager.closeSession(it, false) }
            val next = start()
            val prepared = repo.prepareReplayScript(checkNotNull(id)).getOrThrow()
            val replay = if (legacy) {
                val json = prepared.project.toJson().apply { remove("projectMode") }
                prepared.copy(project = SavedProject.fromJson(json))
            } else prepared
            try { repo.restore(next, replay).getOrThrow() } finally { prepared.prepared.cleanup() }
            assertEquals(mode, next.projectMode.value)
            assertEquals(mode, next.restoreMetrics.value!!.mode)
            if (mode != ProjectMode.SCRIPT) checkNotNull(next.replay) { "Expected a valid indexed restore" }
            return next
        }
        try {
            val first = start()
            first.progressiveAnalysis.enabled = true
            R2PipeManager.execute(first, "af+ 0x10 first;afb+ 0x10 0x10 2;af+ 0x20 second;afb+ 0x20 0x20 2;axC 0x20 0x10;CCa 0x10 before").getOrThrow()
            repo.saveCurrentProject(first, "analysis-test").getOrThrow()
            id = checkNotNull(first.currentProjectId)
            val index = checkNotNull(first.analysisIndex)
            val rows = index.rows(0, 32)!!
            assertTrue("Missing function in $rows", rows.any { it.row.addr == 0x10L })
            assertTrue(index.references(0x20).any { it.source == 0x10L })
            if (R2PipeManager.execute(first, "prj?").getOrThrow().contains("prj save")) {
                assertTrue("Native xref snapshot missing", index.native.isFile)
            }
            first.progressiveAnalysis.work(
                listOf(top.wsdx233.r2droid.core.data.model.Section("code", 128, 128, "r-x", 0, 0)),
                available = { true }, throttled = { false },
                discover = { _, insert ->
                    insert(listOf(top.wsdx233.r2droid.core.data.db.FunctionEntity(48, "test", 2, -1, "")))
                }, insert = {}
            )
            assertEquals(128L, first.progressiveAnalysis.progress.value.scannedBytes)
            assertTrue(index.rows(0, 32)!!.any { it.row.addr == 48L && it.row.nbbs >= 0 })
            EditRecorder(index).record(ProjectEdit(ProjectEdit.Kind.FUNCTION_NAME, 0x10, "edited"), name = "edited")
            val second = restore()
            assertEquals("128", second.analysisIndex!!.value("scanned"))
            assertTrue(second.replay!!.active)
            second.progressiveAnalysis.ensureFunction(0x10)
            assertTrue(R2PipeManager.execute(second, "afij @ 0x10", markDirty = false).getOrThrow().contains("edited"))
            assertTrue(R2PipeManager.execute(second, "CC. @ 0x10", markDirty = false).getOrThrow().contains("before"))
            val update = repo.updateProject(second, checkNotNull(id)).getOrThrow()
            assertTrue(update.localCheckpoint.isNotBlank())
            assertTrue(second.replay!!.active)
            val third = restore()
            R2PipeManager.analysisTransaction(third) { third.replay!!.finish(it) }.getOrThrow()
            assertFalse(third.replay!!.active)
            assertTrue(R2PipeManager.execute(third, "afij @ 0x10").getOrThrow().contains("edited"))
            assertTrue(R2PipeManager.execute(third, "afij @ 0x20").getOrThrow().trim() != "[]")
            assertTrue(R2PipeManager.execute(third, "afij @ 0x30").getOrThrow().contains("48"))
            assertTrue(R2PipeManager.execute(third, "axtj @ 0x20").getOrThrow().contains("16"))
            val scriptSave = repo.updateProject(third, checkNotNull(id), ProjectMode.SCRIPT).getOrThrow()
            assertTrue(scriptSave.localCheckpoint.isEmpty())
            assertTrue(third.analysisIndex == null)
            val script = restore(ProjectMode.SCRIPT)
            assertTrue(script.analysisIndex == null)
            assertTrue(R2PipeManager.execute(script, "afij @ 0x10").getOrThrow().contains("edited"))
            assertTrue(R2PipeManager.execute(script, "afij @ 0x30").getOrThrow().contains("48"))
            val legacy = restore(legacy = true)
            assertFalse(legacy.restoreMetrics.value!!.quickCheck)
            val portable = repo.updateProject(legacy, checkNotNull(id), ProjectMode.COMPATIBLE).getOrThrow()
            assertTrue(portable.localCheckpoint.isEmpty())
            assertTrue(File(portable.scriptPath).readText().contains("edited"))
            val compatible = restore(ProjectMode.COMPATIBLE)
            val incremental = repo.updateProject(compatible, checkNotNull(id), ProjectMode.FAST).getOrThrow()
            assertTrue(incremental.localCheckpoint.isNotEmpty())
            val raw = restore()
            raw.progressiveAnalysis.restorePending({ true }, { false })
            R2PipeManager.execute(raw, "CCa 0x20 console_edit").getOrThrow()
            val complete = repo.updateProject(raw, checkNotNull(id)).getOrThrow()
            assertTrue(complete.localCheckpoint.isEmpty())
            repo.updateProject(raw, checkNotNull(id), ProjectMode.SCRIPT).getOrThrow()
            assertTrue(R2PipeManager.execute(restore(ProjectMode.SCRIPT), "CC. @ 0x20").getOrThrow().contains("console_edit"))
        } finally {
            session?.let { R2PipeManager.closeSession(it, false) }
            id?.let { repo.deleteProject(it) }
            input.delete()
        }
        Unit
    }
}
