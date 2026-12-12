package top.wsdx233.r2droid.feature.bininfo.data

import android.app.Application
import android.util.JsonReader
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.util.concurrent.CancellationException
import top.wsdx233.r2droid.util.StdioResponseStream
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import top.wsdx233.r2droid.core.data.db.AppDatabase
import top.wsdx233.r2droid.core.data.db.FunctionEntity
import top.wsdx233.r2droid.core.data.prefs.SettingsManager
import top.wsdx233.r2droid.core.ui.components.ListItemActions
import top.wsdx233.r2droid.feature.bininfo.ui.PagingFunctionList
import top.wsdx233.r2droid.ui.theme.R2droidTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class FunctionCandidatesTest {
    @get:Rule val compose = createComposeRule()

    @Test fun arrayEndOnBufferBoundaryStillConsumesFrameEnd() = runBlocking {
        val input = ByteArrayInputStream(("[]" + " ".repeat(16384)).toByteArray())
        JsonReader(input.reader()).use { it.readCandidates(true) { error("Unexpected row") } }
        assertEquals(0, input.available())
    }

    @Test fun cancelledCandidateBatchStillFinishesFrameBeforeClose() = runBlocking {
        val row = """{"type":"FUNC","vaddr":64}"""
        val input = ByteArrayInputStream(("[" + "$row,".repeat(2047) + "$row]").toByteArray())
        val response = StdioResponseStream(input)
        val cancelled = CancellationException("list closed")
        val failure = runCatching {
            response.use { stream ->
                JsonReader(stream.reader()).use { reader ->
                    reader.readCandidates(true) { throw cancelled }
                }
            }
        }.exceptionOrNull()
        assertEquals(cancelled, failure)
        assertEquals(0, input.available())
    }

    @Test fun discoveriesDoNotOverwriteConfirmedFunctionsOrPolluteTheOverview() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        SettingsManager.initialize(app)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val rows = try {
            runBlocking(Dispatchers.IO) {
                val dao = db.functionDao()
                suspend fun page() = (dao.getPagingSource().load(
                    PagingSource.LoadParams.Refresh(null, 20, false)
                ) as PagingSource.LoadResult.Page).data
                val confirmed = FunctionEntity(16, "renamed", 16, 2, "")
                dao.insertAll(listOf(confirmed))
                JsonReader("""[
                    {"name":"old","type":"FUNC","vaddr":16},
                    {"name":"named","type":"FUNC","vaddr":32,"size":24,"paddr":10},
                    {"name":"external","type":"FUNC","vaddr":96,"is_imported":true},
                    {"name":"data","type":"OBJECT","vaddr":128}
                ]""".reader()).use { it.readCandidates(true, dao::insertCandidates) }
                val calls = callCandidates("axC 0x20 0x18\naxC 0x40 0x18\naxC 0x40 0x1c\naxd 0x80 0x1c")
                assertEquals(listOf(32L, 64L), calls.map { it.addr })
                dao.insertCandidates(calls)
                assertEquals(listOf("renamed", "named", "fcn.40"), page().map { it.name })
                assertEquals(listOf(16L), dao.getOverviewRows().map { it.addr })
                dao.clearAnalyzed()
                dao.insertAll(listOf(confirmed.copy(addr = 64, name = "resolved")))
                page().also { assertEquals(listOf("named", "resolved"), it.map { row -> row.name }) }
            }
        } finally {
            db.close()
        }
        val flow = flowOf(PagingData.from(rows))
        compose.setContent {
            R2droidTheme(darkTheme = false, dynamicColor = false) {
                PagingFunctionList(flow, ListItemActions({}, {}, {}, onShowXrefs = {}),
                    searchQuery = "", onSearchQueryChange = {})
            }
        }
        compose.onNodeWithText("未分析").assertIsDisplayed()
        compose.onNodeWithText("bbs:2").assertIsDisplayed()
        compose.onNodeWithText("bbs:-1").assertDoesNotExist()
    }
}
