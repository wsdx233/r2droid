package top.wsdx233.r2droid.feature.project

import android.app.Application
import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.core.data.model.Xref
import top.wsdx233.r2droid.core.data.model.XrefWithDisasm
import top.wsdx233.r2droid.core.data.model.XrefsData
import top.wsdx233.r2droid.core.ui.dialogs.FunctionXrefsDialog
import top.wsdx233.r2droid.core.ui.dialogs.XrefsDialog
import top.wsdx233.r2droid.util.ProgressiveAnalysis.Status

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w390dp-h844dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ProgressiveAnalysisUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun fullAnalysisActionDisablesWhileRunningAndAllowsRetryAfterFailure() {
        val status = mutableStateOf<Status?>(null)
        compose.setContent {
            MaterialTheme {
                ProgressiveFullAnalysisAction(status.value) { status.value = Status.Running }
            }
        }

        val run = compose.onNodeWithText(label(R.string.progressive_run_full))
        run.assertDoesNotExist()
        compose.runOnIdle { status.value = Status.Pending }
        run.assertIsEnabled().performClick()

        run.assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.progressive_running)).assertIsDisplayed()
        compose.runOnIdle { status.value = Status.Failed }

        compose.onNodeWithText(label(R.string.progressive_failed)).assertIsDisplayed()
        run.assertIsEnabled().performClick()
        run.assertIsNotEnabled()
        compose.runOnIdle { status.value = Status.Complete }
        run.assertDoesNotExist()
    }

    @Test
    fun addressXrefsShowProgressInsteadOfNoResultsUntilScanFinishes() {
        val loading = mutableStateOf(true)
        val scanning = mutableStateOf(false)
        val incomplete = mutableStateOf(true)
        val data = mutableStateOf(XrefsData())
        compose.setContent {
            MaterialTheme {
                XrefsDialog(
                    xrefsData = data.value,
                    isLoading = loading.value,
                    isScanning = scanning.value,
                    targetAddress = 0x1000L,
                    showProgressiveWarning = !loading.value && incomplete.value,
                    onDismiss = {},
                    onJump = {}
                )
            }
        }

        val progress = compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
        val empty = compose.onNodeWithText(label(R.string.xrefs_no_found))
        val warning = compose.onNodeWithText(label(R.string.progressive_xref_warning))
        progress.assertIsDisplayed()
        empty.assertDoesNotExist()
        val footer = compose.onNodeWithText(label(R.string.xrefs_scanning))
        footer.assertDoesNotExist()

        compose.runOnIdle { loading.value = false; scanning.value = true }
        progress.assertIsDisplayed()
        footer.assertIsDisplayed()
        warning.assertDoesNotExist()
        empty.assertDoesNotExist()

        compose.runOnIdle {
            data.value = XrefsData(refsTo = listOf(XrefWithDisasm(Xref("CALL", 0x2000, 0x1000))))
        }
        compose.onNodeWithText("0x2000").assertIsDisplayed()
        footer.assertIsDisplayed()
        compose.runOnIdle { scanning.value = false }
        compose.onNodeWithText("0x2000").assertIsDisplayed()
        warning.assertIsDisplayed()
        progress.assertDoesNotExist()
        footer.assertDoesNotExist()

        compose.runOnIdle { incomplete.value = false; data.value = XrefsData() }
        progress.assertDoesNotExist()
        empty.assertIsDisplayed()
        footer.assertDoesNotExist()
        warning.assertDoesNotExist()
    }

    @Test
    fun functionXrefsWarnThatEvenAnEmptyResultMayBeIncomplete() {
        compose.setContent {
            MaterialTheme {
                FunctionXrefsDialog(
                    xrefs = emptyList(),
                    isLoading = false,
                    targetAddress = 0x1000L,
                    showProgressiveWarning = true,
                    onDismiss = {},
                    onJump = {}
                )
            }
        }

        compose.onNodeWithText(label(R.string.func_xrefs_no_found)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.progressive_xref_warning)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.func_close)).assertIsDisplayed()
    }

    private fun label(@StringRes id: Int): String = ApplicationProvider.getApplicationContext<Application>().getString(id)
}
