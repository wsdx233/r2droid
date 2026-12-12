package top.wsdx233.r2droid.feature.project.data

import android.app.Application
import androidx.paging.PagingSource
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import top.wsdx233.r2droid.core.data.db.FunctionEntity
import top.wsdx233.r2droid.core.data.db.FunctionOverviewRow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AnalysisIndexFunctionsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun filteredPagesAndOverviewReflectEditsInUnsignedAddressOrder() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val binary = folder.newFile().apply { writeText("binary") }
        val script = folder.newFile().apply { writeText("# functions\n# registers\n") }
        val first = FunctionEntity(0x10, "first%_\\", 8, 1, "int first(void)")
        val deleted = FunctionEntity(0x20, "deleted%_\\", 16, 1, "")
        val renamed = FunctionEntity(0x30, "oldName", 16, 1, "")
        val resized = FunctionEntity(0x40, "resized%_\\", 32, 2, "")
        val candidate = FunctionEntity(0x50, "pending%_\\", 0, FunctionEntity.CANDIDATE, "")
        val high = FunctionEntity(Long.MIN_VALUE, "high%_\\", 1, 0, "")
        val last = FunctionEntity(-2, "last%_\\", 32, 2, "")
        val decoys = listOf(
            FunctionEntity(0x60, "noPercent_\\", 8, 1, ""),
            FunctionEntity(0x70, "noUnderscore%X\\", 8, 1, ""),
            FunctionEntity(0x80, "noBackslash%_", 8, 1, "")
        )
        try {
            checkNotNull(AnalysisIndex.open(context, binary, script, script, "test")).use { index ->
                val records = (listOf(last, first, high, deleted, resized, renamed) + decoys).map { row ->
                    FunctionRecord(row, "'af+ 0x${row.addr.toULong().toString(16)} ${row.name} f n")
                }
                index.commitFunctions(records, emptyList())
                index.discover(listOf(candidate))
                val recorder = EditRecorder(index)
                val editedName = "renamed%_\\"
                recorder.record(ProjectEdit(ProjectEdit.Kind.FUNCTION_NAME, renamed.addr, editedName), name = editedName)
                recorder.record(ProjectEdit(ProjectEdit.Kind.FUNCTION_RESIZE, resized.addr), size = 64)
                recorder.record(ProjectEdit(ProjectEdit.Kind.FUNCTION_DELETE, deleted.addr))

                val source = index.functionPages("%_\\")
                val middle = source.page(PagingSource.LoadParams.Refresh(1, 3, true))
                assertEquals(listOf(renamed.copy(name = editedName), resized.copy(size = 64), candidate), middle.data)
                assertEquals(1, middle.itemsBefore)
                assertEquals(2, middle.itemsAfter)
                val start = source.page(PagingSource.LoadParams.Prepend(checkNotNull(middle.prevKey), 2, true))
                assertEquals(listOf(first), start.data)
                assertNull(start.prevKey)
                assertEquals(0, start.itemsBefore)
                val end = source.page(PagingSource.LoadParams.Append(checkNotNull(middle.nextKey), 2, true))
                assertEquals(listOf(high, last), end.data)
                assertNull(end.nextKey)
                assertEquals(0, end.itemsAfter)
                assertEquals(emptyList<FunctionEntity>(), index.functionPages("oldName")
                    .page(PagingSource.LoadParams.Refresh(null, 3, true)).data)

                val overview = (listOf(first, renamed.copy(name = editedName), resized.copy(size = 64)) + decoys + high + last)
                    .map { FunctionOverviewRow(it.addr, it.size, it.name, it.nbbs) }
                assertEquals(overview, index.functionOverview())
            }
        } finally {
            AnalysisIndex.delete(context, script)
        }
    }

    private suspend fun PagingSource<Int, FunctionEntity>.page(params: PagingSource.LoadParams<Int>) =
        load(params) as PagingSource.LoadResult.Page<Int, FunctionEntity>
}
