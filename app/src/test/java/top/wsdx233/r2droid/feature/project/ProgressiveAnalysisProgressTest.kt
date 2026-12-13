package top.wsdx233.r2droid.feature.project

import android.app.Application
import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.util.ProgressiveAnalysis

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w390dp-h844dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ProgressiveAnalysisProgressTest {
    @get:Rule val compose = createComposeRule()

    @Test fun fullAnalysisReplacesPausedBackgroundProgressWithAnIndeterminateIndicator() = runBlocking {
        val analysis = engine().apply { setPaused(true) }
        compose.setContent {
            MaterialTheme { ProgressiveAnalysisStatus(analysis, analysis.progress.collectAsState()) }
        }
        val paused = compose.onNodeWithText(label(R.string.progressive_status_paused))
        paused.assertIsDisplayed()

        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val full = launch {
            analysis.runFull {
                started.complete(Unit)
                finish.await()
            }
        }
        started.await()
        try {
            paused.assertDoesNotExist()
            compose.onNodeWithText(label(R.string.progressive_running)).assertIsDisplayed()
            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        } finally {
            finish.complete(Unit)
            full.join()
        }
        compose.onNodeWithText(label(R.string.progressive_phase_complete)).assertIsDisplayed()
        Unit
    }

    @Test fun failedPreparationOffersRetryInsteadOfWaitingForBackgroundAnalysis() {
        val analysis = engine()
        val preparationFailed = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                val retry: (() -> Unit)? = if (preparationFailed.value) ({ preparationFailed.value = false }) else null
                ProgressiveAnalysisStatus(analysis, analysis.progress.collectAsState(), onRetryPreparation = retry)
            }
        }
        val waiting = compose.onNodeWithText(label(R.string.progressive_phase_waiting))
        waiting.assertDoesNotExist()
        compose.onNodeWithText(label(R.string.progressive_phase_failed)).assertIsDisplayed().performClick()
        compose.onNodeWithText(label(R.string.common_retry)).assertIsDisplayed().performClick()
        waiting.assertIsDisplayed()
    }

    private fun engine() = ProgressiveAnalysis { error("Unexpected progressive command") }.apply { enabled = true }

    private fun label(@StringRes id: Int): String = ApplicationProvider.getApplicationContext<Application>().getString(id)
}
