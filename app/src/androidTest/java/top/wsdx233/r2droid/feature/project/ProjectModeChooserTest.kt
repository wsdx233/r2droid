package top.wsdx233.r2droid.feature.project

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import top.wsdx233.r2droid.BuildConfig
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.core.data.model.ProjectMode
import top.wsdx233.r2droid.core.data.prefs.SettingsManager
import top.wsdx233.r2droid.feature.home.HomeScreen
import top.wsdx233.r2droid.feature.project.data.SavedProjectRepository
import top.wsdx233.r2droid.ui.theme.R2droidTheme
import top.wsdx233.r2droid.util.R2Installer
import top.wsdx233.r2droid.util.R2PipeManager
import java.io.File

class ProjectModeChooserTest {
    @get:Rule val compose = createComposeRule()

    @Test fun newProjectDefaultsToFastAndRetainsConfirmedChoice() {
        val confirmed = setChooser(databaseAvailable = true)
        openChooser()
        compose.onNodeWithTag("projectMode.fast").assertIsSelected()
        captureIfRequested()
        compose.onNodeWithTag("projectMode.script").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("projectMode.cancel").performClick()
        compose.onNodeWithTag("projectMode.dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<ProjectMode>(), confirmed) }

        openChooser()
        compose.onNodeWithTag("projectMode.fast").assertIsSelected()
        compose.onNodeWithTag("projectMode.compatible").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("projectMode.confirm").performClick()
        compose.onNodeWithTag("projectMode.dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(ProjectMode.COMPATIBLE), confirmed) }

        openChooser()
        compose.onNodeWithTag("projectMode.compatible").assertIsSelected()
    }

    @Test fun unavailableDatabaseModesLeaveScriptAsTheOnlyChoice() {
        val confirmed = setChooser(databaseAvailable = false)
        openChooser()
        compose.onNodeWithTag("projectMode.fast").assertIsNotEnabled()
        compose.onNodeWithTag("projectMode.compatible").assertIsNotEnabled()
        compose.onNodeWithTag("projectMode.script").assertIsSelected()
        compose.onNodeWithTag("projectMode.confirm").performClick()
        compose.runOnIdle { assertEquals(listOf(ProjectMode.SCRIPT), confirmed) }
    }

    @Test fun tappingAnOpenFastProjectResumesItsSessionWithoutAnotherRestore() = runBlocking {
        assumeTrue(BuildConfig.BUNDLED_R2_AVAILABLE && !SettingsManager.useProotMode && !SettingsManager.useHttpMode)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        R2Installer.checkAndInstall(context)
        val repo = SavedProjectRepository(context)
        val binary = File.createTempFile("resume-", ".bin", context.filesDir)
        val previousFile = R2PipeManager.pendingFilePath
        val previousRestore = R2PipeManager.pendingProjectRestore
        val previousSave = R2PipeManager.pendingAutoSaveProject
        var session: R2PipeManager.R2Session? = null
        var other: R2PipeManager.R2Session? = null
        try {
            binary.writeBytes(ByteArray(128))
            val sid = R2PipeManager.createSession(context, binary.path).getOrThrow()
            val first = checkNotNull(R2PipeManager.sessions.value[sid])
            session = first
            repo.saveCurrentProject(first, binary.name).getOrThrow()
            val saved = repo.updateProject(first, checkNotNull(first.currentProjectId)).getOrThrow()
            check(saved.localCheckpoint.isNotBlank())
            val another = R2PipeManager.createSession(context, binary.path).getOrThrow()
            other = checkNotNull(R2PipeManager.sessions.value[another])
            var navigated by mutableStateOf(false)
            compose.setContent {
                R2droidTheme(darkTheme = false, dynamicColor = false) {
                    HomeScreen(onNavigateToProject = { navigated = true }, onNavigateToAbout = {},
                        onNavigateToSettings = {}, onNavigateToFeatures = {}, onNavigateToProotSetup = {})
                }
            }
            compose.waitUntil(5_000) { compose.onAllNodesWithText(binary.name).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(binary.name).performClick()
            compose.waitUntil(5_000) { navigated }
            assertEquals(first.pipe, R2PipeManager.activeSessionPipe)
            assertEquals(null, R2PipeManager.pendingProjectRestore)
            assertEquals(null, R2PipeManager.pendingFilePath)
        } finally {
            other?.let { R2PipeManager.closeSession(it, false) }
            session?.let { current ->
                R2PipeManager.closeSession(current, false)
                current.currentProjectId?.let { repo.deleteProject(it) }
            }
            R2PipeManager.pendingFilePath = previousFile
            R2PipeManager.pendingProjectRestore = previousRestore
            R2PipeManager.pendingAutoSaveProject = previousSave
            binary.delete()
        }
        Unit
    }

    @Test fun savedScriptOpensWithoutChooserAndSettingsStartOnSavedMode() = runBlocking {
        assumeTrue(BuildConfig.BUNDLED_R2_AVAILABLE && !SettingsManager.useProotMode && !SettingsManager.useHttpMode)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        R2Installer.checkAndInstall(context)
        val repo = SavedProjectRepository(context)
        val binary = File.createTempFile("mode-", ".bin", context.filesDir)
        var session: R2PipeManager.R2Session? = null
        var id: String? = null
        val previousFile = R2PipeManager.pendingFilePath
        val previousRestore = R2PipeManager.pendingProjectRestore
        val previousSave = R2PipeManager.pendingAutoSaveProject
        try {
            binary.writeBytes(ByteArray(128))
            val sid = R2PipeManager.createSession(context, binary.path, "-a x86 -b 64").getOrThrow()
            val initial = checkNotNull(R2PipeManager.sessions.value[sid])
            session = initial
            initial.projectMode.value = ProjectMode.SCRIPT
            repo.saveCurrentProject(initial, binary.name).getOrThrow()
            id = checkNotNull(initial.currentProjectId)
            R2PipeManager.closeSession(initial, false)
            var navigating by mutableStateOf(false)
            var restored by mutableStateOf<R2PipeManager.R2Session?>(null)
            var selection: ProjectMode? = null
            compose.setContent {
                R2droidTheme(darkTheme = false, dynamicColor = false) {
                    if (!navigating) {
                        HomeScreen(
                            onNavigateToProject = { navigating = true }, onNavigateToAbout = {},
                            onNavigateToSettings = {}, onNavigateToFeatures = {}, onNavigateToProotSetup = {}
                        )
                    } else restored?.let { current ->
                        ProjectModeDetails(current, saving = false, reconnecting = false) { selection = it }
                    }
                }
            }
            compose.waitUntil(5_000) { compose.onAllNodesWithText(binary.name).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(binary.name).performClick()
            compose.waitUntil(5_000) { navigating }
            compose.onNodeWithTag("projectMode.dialog").assertDoesNotExist()
            val pending = checkNotNull(R2PipeManager.pendingProjectRestore)
            assertEquals(id, pending.projectId)
            suspend fun reopen(): R2PipeManager.R2Session {
                val nextId = R2PipeManager.createSession(context, checkNotNull(R2PipeManager.pendingFilePath), "-a x86 -b 64",
                    currentProjectId = pending.projectId).getOrThrow()
                val next = checkNotNull(R2PipeManager.sessions.value[nextId])
                session = next
                val prepared = repo.prepareReplayScript(pending.projectId).getOrThrow()
                try { repo.restore(next, prepared).getOrThrow() } finally { prepared.prepared.cleanup() }
                compose.runOnIdle { restored = next }
                return next
            }
            val next = reopen()
            assertEquals(ProjectMode.SCRIPT, next.restoreMetrics.value!!.mode)
            openChooser()
            compose.onNodeWithTag("projectMode.script").assertIsSelected()
            compose.onNodeWithTag("projectMode.compatible").performScrollTo().performClick()
            compose.onNodeWithTag("projectMode.confirm").performClick()
            compose.runOnIdle { assertEquals(ProjectMode.COMPATIBLE, selection) }
            repo.updateProject(next, pending.projectId, checkNotNull(selection)).getOrThrow()
            openChooser()
            compose.onNodeWithTag("projectMode.compatible").assertIsSelected()
            compose.onNodeWithTag("projectMode.cancel").performClick()
            R2PipeManager.closeSession(next, false)
            val current = reopen()
            val timing = context.getString(R.string.project_restore_foreground_ms, current.restoreMetrics.value!!.foregroundMs)
            compose.onNodeWithText(timing).assertDoesNotExist()
            compose.onNodeWithTag("projectMode.info").assertIsDisplayed().performClick()
            compose.onNodeWithTag("projectMode.dialog").assertDoesNotExist()
            compose.onNodeWithText(timing).assertIsDisplayed()
            captureIfRequested("projectMode.details", "project-mode-details.png")
            compose.onNodeWithTag("projectMode.closeInfo").performClick()
            compose.onNodeWithText(timing).assertDoesNotExist()
            compose.onNodeWithTag("projectMode.setting").assertIsDisplayed()
            captureIfRequested("projectMode.row", "project-mode-setting.png")
        } finally {
            R2PipeManager.pendingFilePath = previousFile
            R2PipeManager.pendingProjectRestore = previousRestore
            R2PipeManager.pendingAutoSaveProject = previousSave
            session?.let { R2PipeManager.closeSession(it, false) }
            id?.let { repo.deleteProject(it) }
            binary.delete()
        }
        Unit
    }

    private fun openChooser() {
        compose.onNodeWithTag("projectMode.setting").performClick()
    }

    private fun setChooser(databaseAvailable: Boolean): List<ProjectMode> {
        val confirmed = mutableListOf<ProjectMode>()
        compose.setContent {
            R2droidTheme(darkTheme = false, dynamicColor = false) {
                var showDialog by remember { mutableStateOf(false) }
                var mode by remember { mutableStateOf(ProjectMode.FAST) }
                ProjectModeSetting(mode.availableMode(databaseAvailable), databaseAvailable) { showDialog = true }
                if (showDialog) {
                    ProjectModeDialog(
                        initialMode = mode,
                        databaseAvailable = databaseAvailable,
                        onDismiss = { showDialog = false },
                        onConfirm = {
                            mode = it
                            confirmed += it
                            showDialog = false
                        }
                    )
                }
            }
        }
        return confirmed
    }

    private fun captureIfRequested(tag: String = "projectMode.dialog", name: String = "project-mode-chooser.png") {
        if (InstrumentationRegistry.getArguments().getString("projectModeScreenshot") != "true") return
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        try {
            File(instrumentation.targetContext.cacheDir, name).outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }
}
