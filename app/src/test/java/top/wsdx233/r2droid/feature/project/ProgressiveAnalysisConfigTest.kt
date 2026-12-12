package top.wsdx233.r2droid.feature.project

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.core.data.prefs.SettingsManager
import top.wsdx233.r2droid.ui.theme.R2droidTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ProgressiveAnalysisConfigTest {
    @get:Rule val compose = createComposeRule()

    @Test fun progressiveAppearsBetweenNoneAndQuickAndDoesNotReplaceNone() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        SettingsManager.initialize(app)
        SettingsManager.analysisBenchmarkScore = 1f
        SettingsManager.analysisBenchmarkAt = System.currentTimeMillis()
        val choices = mutableListOf<String>()
        compose.setContent {
            R2droidTheme(darkTheme = false, dynamicColor = false) {
                AnalysisConfigScreen("example.so") { cmd, _, _, _, _, _, _, _ -> choices += cmd }
            }
        }
        val none = compose.onNodeWithText("无")
        val progressive = compose.onNodeWithText("渐进式分析")
        val quick = compose.onNodeWithText(app.getString(R.string.proj_analysis_aa))
        val position = progressive.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(position.top > none.fetchSemanticsNode().boundsInRoot.bottom)
        assertTrue(position.bottom < quick.fetchSemanticsNode().boundsInRoot.top)
        progressive.performClick()
        compose.onNodeWithText(app.getString(R.string.analysis_progressive_estimate)).performScrollTo().assertIsDisplayed()
        val start = compose.onNodeWithText(app.getString(R.string.analysis_start_btn))
        start.performScrollTo().performClick()
        none.performScrollTo().performClick()
        start.performScrollTo().performClick()
        assertEquals(listOf("progressive", "none"), choices)
    }
}
