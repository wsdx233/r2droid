package top.wsdx233.r2droid.feature.annotations

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import top.wsdx233.r2droid.core.data.model.Section
import top.wsdx233.r2droid.core.data.prefs.SettingsManager
import top.wsdx233.r2droid.core.ui.components.ListItemActions
import top.wsdx233.r2droid.feature.bininfo.ui.SectionItem
import top.wsdx233.r2droid.ui.theme.R2droidTheme
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w390dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AnnotationIndexUiTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var hostView: View

    @Before
    fun setUp() {
        SettingsManager.initialize(ApplicationProvider.getApplicationContext<Application>())
    }

    private fun fakeActions(
        visitedAddrs: Set<Long>,
        onQuickJump: (Long) -> Unit = {},
        onMarkVisited: (Long) -> Unit = {}
    ) = ListItemActions(
        onCopy = {},
        onJumpToHex = {},
        onJumpToDisasm = {},
        onQuickJump = onQuickJump,
        onShowXrefs = {},
        onMarkVisited = onMarkVisited,
        isVisited = { it in visitedAddrs }
    )

    private fun renderTheme(darkTheme: Boolean, screenshotName: String) {
        val jumped = mutableListOf<Long>()
        val markedVisited = mutableListOf<Long>()
        val actions = fakeActions(
            visitedAddrs = setOf(0x401000L, 0x402000L, 0x403000L, 0x404000L),
            onQuickJump = { jumped += it },
            onMarkVisited = { markedVisited += it }
        )
        compose.setContent {
            R2droidTheme(darkTheme = darkTheme, dynamicColor = false) {
                val view = LocalView.current
                SideEffect { hostView = view }
                Column(
                    modifier = Modifier
                        .width(390.dp)
                        .height(840.dp)
                        .background(MaterialTheme.colorScheme.background)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Bookmarks:", color = MaterialTheme.colorScheme.onBackground)
                    Box(Modifier.testTag("bm_unvisited")) {
                        AnnotationIndexItem(AnnotationIndex.Bookmarks, AnnotationRow(0x401004L, "0x401004"), actions)
                    }
                    Box(Modifier.testTag("bm_visited")) {
                        AnnotationIndexItem(AnnotationIndex.Bookmarks, AnnotationRow(0x401000L, "0x401000"), actions)
                    }
                    Box(Modifier.testTag("bm_64bit")) {
                        AnnotationIndexItem(AnnotationIndex.Bookmarks, AnnotationRow(-0x7edcba9fL, "0xffffffff81234561"), actions)
                    }
                    Text("Comments:", color = MaterialTheme.colorScheme.onBackground)
                    Box(Modifier.testTag("cm_unvisited")) {
                        AnnotationIndexItem(AnnotationIndex.Comments, AnnotationRow(0x402004L, "check auth token"), actions)
                    }
                    Box(Modifier.testTag("cm_visited")) {
                        AnnotationIndexItem(
                            AnnotationIndex.Comments,
                            AnnotationRow(0x402000L, "Verify decrypted payload length before copying to stack buffer"),
                            actions
                        )
                    }
                    Text("Names:", color = MaterialTheme.colorScheme.onBackground)
                    Box(Modifier.testTag("nm_unvisited")) {
                        AnnotationIndexItem(AnnotationIndex.Names, AnnotationRow(0x403004L, "sym.main"), actions)
                    }
                    Box(Modifier.testTag("nm_visited")) {
                        AnnotationIndexItem(AnnotationIndex.Names, AnnotationRow(0x403000L, "sym.validate_license_key"), actions)
                    }
                    Text("SectionItem (comparison):", color = MaterialTheme.colorScheme.onBackground)
                    SectionItem(Section(".text", 4096, 4096, "r-x", 0x404004L, 0x1004L), actions)
                    SectionItem(Section(".rodata", 2048, 2048, "r--", 0x404000L, 0x1000L), actions)
                }
            }
        }
        compose.waitForIdle()

        val bmUnvisitedBounds = compose.onNodeWithTag("bm_unvisited").getBoundsInRoot()
        val bmVisitedBounds = compose.onNodeWithTag("bm_visited").getBoundsInRoot()
        val bmTextBounds = compose.onNodeWithText("0x401004", useUnmergedTree = true).getBoundsInRoot()
        val cmUnvisitedBounds = compose.onNodeWithTag("cm_unvisited").getBoundsInRoot()
        val cmTextBounds = compose.onNodeWithText("check auth token", useUnmergedTree = true).getBoundsInRoot()
        val nmUnvisitedBounds = compose.onNodeWithTag("nm_unvisited").getBoundsInRoot()
        val nmTextBounds = compose.onNodeWithText("sym.main", useUnmergedTree = true).getBoundsInRoot()

        compose.onNodeWithText("0x401004").assertIsDisplayed()
        compose.onNodeWithText("0x401000").assertIsDisplayed()

        // Bookmark card should have comfortable vertical/horizontal padding and touch-friendly height
        assertTrue("Expected bookmark card height >= 48.dp, got ${bmUnvisitedBounds.height}", bmUnvisitedBounds.height >= 48.dp)
        assertTrue("Expected visited bookmark card height >= 48.dp, got ${bmVisitedBounds.height}", bmVisitedBounds.height >= 48.dp)
        assertTrue("Expected bookmark top padding >= 12.dp, got ${bmTextBounds.top - bmUnvisitedBounds.top}", bmTextBounds.top - bmUnvisitedBounds.top >= 12.dp)
        assertTrue("Expected bookmark bottom padding >= 12.dp, got ${bmUnvisitedBounds.bottom - bmTextBounds.bottom}", bmUnvisitedBounds.bottom - bmTextBounds.bottom >= 12.dp)
        assertTrue("Expected bookmark left inset >= 16.dp, got ${bmTextBounds.left - bmUnvisitedBounds.left}", bmTextBounds.left - bmUnvisitedBounds.left >= 16.dp)

        // Comment and Name cards should also have comfortable card height and padding
        assertTrue("Expected comment card height >= 48.dp, got ${cmUnvisitedBounds.height}", cmUnvisitedBounds.height >= 48.dp)
        assertTrue("Expected comment top padding >= 12.dp, got ${cmTextBounds.top - cmUnvisitedBounds.top}", cmTextBounds.top - cmUnvisitedBounds.top >= 12.dp)
        assertTrue("Expected comment left padding >= 16.dp, got ${cmTextBounds.left - cmUnvisitedBounds.left}", cmTextBounds.left - cmUnvisitedBounds.left >= 16.dp)
        assertTrue("Expected name card height >= 48.dp, got ${nmUnvisitedBounds.height}", nmUnvisitedBounds.height >= 48.dp)
        assertTrue("Expected name top padding >= 12.dp, got ${nmTextBounds.top - nmUnvisitedBounds.top}", nmTextBounds.top - nmUnvisitedBounds.top >= 12.dp)
        assertTrue("Expected name left padding >= 16.dp, got ${nmTextBounds.left - nmUnvisitedBounds.left}", nmTextBounds.left - nmUnvisitedBounds.left >= 16.dp)

        maybeSaveScreenshot(screenshotName)

        compose.onNodeWithText("0x401004").performClick()
        compose.runOnIdle {
            assertEquals(listOf(0x401004L), jumped)
            assertEquals(listOf(0x401004L), markedVisited)
        }
    }

    @Test
    fun bookmarkAndAnnotationCardsHaveComfortablePaddingInLightTheme() {
        renderTheme(darkTheme = false, screenshotName = "after_light_v2.png")
    }

    @Test
    fun bookmarkAndAnnotationCardsHaveComfortablePaddingInDarkTheme() {
        renderTheme(darkTheme = true, screenshotName = "after_dark_v2.png")
    }

    private fun maybeSaveScreenshot(name: String) {
        val dir = (System.getProperty("annotationScreenshotDir") ?: System.getenv("ANNOTATION_SCREENSHOT_DIR"))
            ?.takeIf { it.isNotBlank() } ?: return
        compose.runOnIdle {
            val outDir = File(dir).apply { mkdirs() }
            val bitmap = Bitmap.createBitmap(hostView.width.coerceAtLeast(1), hostView.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            hostView.draw(Canvas(bitmap))
            File(outDir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
