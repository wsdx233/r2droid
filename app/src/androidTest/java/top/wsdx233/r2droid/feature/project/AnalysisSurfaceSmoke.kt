package top.wsdx233.r2droid.feature.project

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancelAndJoin
import org.junit.Rule
import org.junit.Test
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.ui.theme.R2droidTheme
import top.wsdx233.r2droid.util.ProgressiveAnalysis
import top.wsdx233.r2droid.core.data.model.Section
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse

class AnalysisSurfaceSmoke {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun dismissOnlyCompletedAnalysis() = runBlocking {
        val analysis = ProgressiveAnalysis { block -> Result.success(block { "true" }) }
        analysis.enabled = true
        compose.setContent {
            R2droidTheme(darkTheme = false, dynamicColor = false) {
                ProgressiveAnalysisStatus(analysis, analysis.progress.collectAsState())
            }
        }
        val close = compose.onNodeWithContentDescription(app.getString(R.string.func_close))
        close.assertDoesNotExist()
        analysis.work(emptyList(), { true }, { false }, { _, _ -> }, {})
        val label = compose.onNodeWithText(app.getString(R.string.progressive_phase_complete))
        label.assertIsDisplayed()
        close.assertIsDisplayed().performClick()
        label.assertDoesNotExist()
        close.assertDoesNotExist()
        analysis.runFull { }
        label.assertIsDisplayed()
        Unit
    }

    @Test fun pauseAndResumeFromProgressSheet() = runBlocking {
        val analysis = ProgressiveAnalysis { block -> Result.success(block { if (it == "e io.va") "true" else "" }) }
        analysis.enabled = true
        val job = launch {
            analysis.work(listOf(Section("test", 20000000L, 20000000L, "r-x", 0, 0)),
                available = { true }, throttled = { false }, discover = { _, _ -> }, insert = {})
        }
        analysis.progress.first { it.scannedBytes > 0 }
        compose.setContent {
            R2droidTheme(darkTheme = false, dynamicColor = false) { ProgressiveAnalysisStatus(analysis, analysis.progress.collectAsState()) }
        }
        val strip = compose.onNode(hasClickAction() and hasText(app.getString(R.string.progressive_phase_scanning)))
        strip.performClick()
        val pause = compose.onNodeWithText(app.getString(R.string.progressive_control_pause))
        pause.assertIsDisplayed()
        pause.performClick()
        assertTrue(analysis.progress.value.paused)
        compose.onNodeWithText(app.getString(R.string.progressive_control_resume)).assertIsDisplayed().performClick()
        assertFalse(analysis.progress.value.paused)
        job.cancelAndJoin()
    }
}
