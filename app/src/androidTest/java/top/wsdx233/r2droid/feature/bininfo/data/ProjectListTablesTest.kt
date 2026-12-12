package top.wsdx233.r2droid.feature.bininfo.data

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import top.wsdx233.r2droid.core.data.db.StringEntity
import top.wsdx233.r2droid.core.data.db.SymbolEntity
import top.wsdx233.r2droid.core.data.model.ExportInfo
import java.io.File

@RunWith(AndroidJUnit4::class)
class ProjectListTablesTest {
    @get:Rule val folder = TemporaryFolder()

    private fun open(name: String): SQLiteDatabase =
        SQLiteDatabase.openOrCreateDatabase(File(folder.root, name), null)

    @Test
    fun interruptedBatchIsNotAHitAndCompletedEmptyListIsAHit() {
        val strings = ProjectListTables.strings
        open("project.db").use { db ->
            strings.begin(db)
            strings.append(db, listOf(StringEntity(vAddr = 12, string = "partial", type = "ascii", section = "rodata")))
        }
        open("project.db").use { db ->
            assertNull(strings.readPage(db, afterId = 0, limit = 10))
            strings.begin(db)
            strings.finish(db)
        }
        open("project.db").use { db ->
            val page = strings.readPage(db, afterId = 0, limit = 10)
            assertNotNull(page)
            assertEquals(emptyList<StringEntity>(), page!!.rows)
        }
    }

    @Test
    fun pagingAfterReopenPreservesDuplicateRowsAndUnsignedAddresses() {
        val table = ProjectListTables.symbols
        val repeated = SymbolEntity(name = "same", type = "FUNC", vAddr = Long.MIN_VALUE,
            pAddr = -1L, isImported = false, realname = null)
        val final = repeated.copy(name = "import", isImported = true, realname = "actualName")
        open("one.db").use { db ->
            table.begin(db)
            table.append(db, listOf(repeated, repeated))
            table.append(db, listOf(final))
            table.finish(db)
        }
        open("two.db").use { db -> assertNull(table.readPage(db, afterId = 0, limit = 2)) }
        open("one.db").use { db ->
            val first = checkNotNull(table.readPage(db, afterId = 0, limit = 2))
            val next = checkNotNull(table.readPage(db, afterId = first.lastRowId, limit = 2))
            assertEquals(listOf(repeated, repeated), first.rows)
            assertEquals(listOf(final), next.rows)
        }
    }

    @Test
    fun stringRangesAreIndependentUntilExplicitInvalidation() {
        val normal = ProjectListTables.strings
        val full = ProjectListTables.fullRangeStrings
        val data = StringEntity(vAddr = 0x1234, string = "%\\_世界", type = "utf8", section = "data")
        val extra = data.copy(vAddr = 0x5678, string = "outside sections", section = "")
        open("project.db").use { db ->
            normal.replace(db, listOf(data))
            full.replace(db, listOf(data, extra))
            assertEquals(listOf(data), normal.readAll(db))
            assertEquals(listOf(data, extra), full.readAll(db))
            full.invalidate(db, also = normal)
        }
        open("project.db").use { db ->
            assertNull(normal.readAll(db))
            assertNull(full.readAll(db))
            normal.replace(db, listOf(extra))
            assertEquals(listOf(extra), normal.readAll(db))
            assertNull(full.readAll(db))
        }
    }

    @Test
    fun sectionSnapshotAndExportsKeepOptionalMetadataAndAddressBits() {
        val section = SectionRecord("load", 64, 4096, "r-x", null, -1, "PROGBITS", Long.MIN_VALUE)
        val export = ExportInfo("entry", null, "real", 9, "GLOBAL", 64, "FUNC", Long.MIN_VALUE, -1, false)
        open("project.db").use { db ->
            ProjectListTables.sections.replace(db, listOf(section))
            ProjectListTables.exports.replace(db, listOf(export))
        }
        open("project.db").use { db ->
            val restored = checkNotNull(ProjectListTables.sections.readAll(db)).single()
            assertEquals(section.snapshot(), restored.snapshot())
            assertEquals(section.roomRow(), restored.roomRow())
            assertEquals(listOf(export), ProjectListTables.exports.readAll(db))
        }
    }
}
