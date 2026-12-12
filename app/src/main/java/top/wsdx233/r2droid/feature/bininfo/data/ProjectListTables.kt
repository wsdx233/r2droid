package top.wsdx233.r2droid.feature.bininfo.data

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import androidx.core.database.sqlite.transaction
import top.wsdx233.r2droid.core.data.db.ImportEntity
import top.wsdx233.r2droid.core.data.db.RelocationEntity
import top.wsdx233.r2droid.core.data.db.SectionEntity
import top.wsdx233.r2droid.core.data.db.StringEntity
import top.wsdx233.r2droid.core.data.db.SymbolEntity
import top.wsdx233.r2droid.core.data.model.ExportInfo
import top.wsdx233.r2droid.core.data.model.Section

internal data class SectionRecord(
    val name: String,
    val size: Long,
    val vSize: Long,
    val perm: String,
    val vAddr: Long?,
    val pAddr: Long?,
    val type: String,
    val flags: Long?
) {
    fun snapshot() = Section(name, size, vSize, perm, vAddr ?: -1, pAddr ?: -1, type, flags)

    fun roomRow() = SectionEntity(
        vAddr = vAddr ?: 0, name = name, size = size, vSize = vSize, perm = perm, pAddr = pAddr ?: 0
    )
}

internal class ProjectListTable<T : Any>(
    private val table: String,
    columns: List<String>,
    private val read: (Cursor) -> T,
    private val bind: SQLiteStatement.(T) -> Unit
) {
    internal data class Page<T>(val rows: List<T>, val lastRowId: Long)

    private val create = "CREATE TABLE IF NOT EXISTS $table (${columns.joinToString()})"
    private val insert = "INSERT INTO $table VALUES (${columns.joinToString { "?" }})"
    private val key = arrayOf(table)

    private fun isPublished(db: SQLiteDatabase): Boolean = db.rawQuery(
        "SELECT 1 FROM lists_ready WHERE name = ?", key
    ).use { it.moveToFirst() }

    fun invalidate(db: SQLiteDatabase, also: ProjectListTable<*>? = null) = db.transaction {
        ensureManifest(db)
        unpublish(db)
        also?.unpublish(db) ?: Unit
    }

    /** Batches may commit independently, but a reader cannot use them until the full list is published. */
    fun begin(db: SQLiteDatabase) = db.transaction {
        ensureManifest(db)
        unpublish(db)
        db.execSQL(create)
        db.execSQL("DELETE FROM $table")
    }

    fun append(db: SQLiteDatabase, rows: List<T>) = db.transaction { insertRows(db, rows) }

    fun finish(db: SQLiteDatabase) {
        db.execSQL("INSERT INTO lists_ready(name) VALUES (?)", key)
    }

    fun replace(db: SQLiteDatabase, rows: List<T>) = db.transaction {
        ensureManifest(db)
        unpublish(db)
        db.execSQL(create)
        db.execSQL("DELETE FROM $table")
        insertRows(db, rows)
        finish(db)
    }

    fun readAll(db: SQLiteDatabase): List<T>? {
        ensureManifest(db)
        if (!isPublished(db)) return null
        return db.rawQuery("SELECT * FROM $table ORDER BY rowid", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(read(cursor)) }
        }
    }

    fun readPage(db: SQLiteDatabase, afterId: Long, limit: Int): Page<T>? {
        if (afterId == 0L) ensureManifest(db)
        if (!isPublished(db)) return null
        return db.rawQuery(
            "SELECT *, rowid FROM $table WHERE rowid > ? ORDER BY rowid LIMIT $limit",
            arrayOf(afterId.toString())
        ).use { cursor ->
            var lastId = afterId
            val rows = buildList {
                while (cursor.moveToNext()) {
                    lastId = cursor.getLong(cursor.columnCount - 1)
                    add(read(cursor))
                }
            }
            Page(rows, lastId)
        }
    }

    private fun unpublish(db: SQLiteDatabase) {
        db.execSQL("DELETE FROM lists_ready WHERE name = ?", key)
    }

    private fun insertRows(db: SQLiteDatabase, rows: List<T>) {
        if (rows.isEmpty()) return
        db.compileStatement(insert).use { stmt ->
            for (row in rows) {
                stmt.bind(row)
                stmt.executeInsert()
            }
        }
    }

    private fun ensureManifest(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS lists_ready (name TEXT PRIMARY KEY NOT NULL)")
    }
}

private fun SQLiteStatement.bindNullableLong(index: Int, value: Long?) =
    if (value == null) bindNull(index) else bindLong(index, value)

private fun SQLiteStatement.bindNullableString(index: Int, value: String?) =
    if (value == null) bindNull(index) else bindString(index, value)

private fun Cursor.nullableLong(index: Int): Long? = if (isNull(index)) null else getLong(index)

internal object ProjectListTables {
    val sections = ProjectListTable(
        "lists_sections",
        listOf("name TEXT NOT NULL", "size INTEGER NOT NULL", "vsize INTEGER NOT NULL", "perm TEXT NOT NULL",
            "vaddr INTEGER", "paddr INTEGER", "type TEXT NOT NULL", "flags INTEGER"),
        { c -> SectionRecord(c.getString(0), c.getLong(1), c.getLong(2), c.getString(3),
            c.nullableLong(4), c.nullableLong(5), c.getString(6), c.nullableLong(7)) }
    ) { row ->
        bindString(1, row.name)
        bindLong(2, row.size)
        bindLong(3, row.vSize)
        bindString(4, row.perm)
        bindNullableLong(5, row.vAddr)
        bindNullableLong(6, row.pAddr)
        bindString(7, row.type)
        bindNullableLong(8, row.flags)
    }

    val symbols = ProjectListTable(
        "lists_symbols",
        listOf("name TEXT NOT NULL", "type TEXT NOT NULL", "vaddr INTEGER NOT NULL", "paddr INTEGER NOT NULL",
            "imported INTEGER NOT NULL", "realname TEXT"),
        { c -> SymbolEntity(name = c.getString(0), type = c.getString(1), vAddr = c.getLong(2),
            pAddr = c.getLong(3), isImported = c.getInt(4) != 0, realname = c.getString(5)) }
    ) { row ->
        bindString(1, row.name)
        bindString(2, row.type)
        bindLong(3, row.vAddr)
        bindLong(4, row.pAddr)
        bindLong(5, if (row.isImported) 1L else 0L)
        bindNullableString(6, row.realname)
    }

    val imports = ProjectListTable(
        "lists_imports",
        listOf("name TEXT NOT NULL", "ordinal INTEGER NOT NULL", "type TEXT NOT NULL", "plt INTEGER NOT NULL"),
        { c -> ImportEntity(name = c.getString(0), ordinal = c.getInt(1), type = c.getString(2), plt = c.getLong(3)) }
    ) { row ->
        bindString(1, row.name)
        bindLong(2, row.ordinal.toLong())
        bindString(3, row.type)
        bindLong(4, row.plt)
    }

    val relocations = ProjectListTable(
        "lists_relocations",
        listOf("name TEXT NOT NULL", "type TEXT NOT NULL", "vaddr INTEGER NOT NULL", "paddr INTEGER NOT NULL"),
        { c -> RelocationEntity(name = c.getString(0), type = c.getString(1), vAddr = c.getLong(2), pAddr = c.getLong(3)) }
    ) { row ->
        bindString(1, row.name)
        bindString(2, row.type)
        bindLong(3, row.vAddr)
        bindLong(4, row.pAddr)
    }

    val strings = stringsTable("lists_strings")
    val fullRangeStrings = stringsTable("lists_full_range_strings")

    val exports = ProjectListTable(
        "lists_exports",
        listOf("name TEXT NOT NULL", "flagname TEXT", "realname TEXT", "ordinal INTEGER NOT NULL", "binding TEXT NOT NULL",
            "size INTEGER NOT NULL", "type TEXT NOT NULL", "vaddr INTEGER NOT NULL", "paddr INTEGER NOT NULL", "imported INTEGER NOT NULL"),
        { c -> ExportInfo(c.getString(0), c.getString(1), c.getString(2), c.getInt(3), c.getString(4),
            c.getLong(5), c.getString(6), c.getLong(7), c.getLong(8), c.getInt(9) != 0) }
    ) { row ->
        bindString(1, row.name)
        bindNullableString(2, row.flagname)
        bindNullableString(3, row.realname)
        bindLong(4, row.ordinal.toLong())
        bindString(5, row.bind)
        bindLong(6, row.size)
        bindString(7, row.type)
        bindLong(8, row.vAddr)
        bindLong(9, row.pAddr)
        bindLong(10, if (row.isImported) 1L else 0L)
    }

    private fun stringsTable(name: String) = ProjectListTable(
        name,
        listOf("vaddr INTEGER NOT NULL", "value TEXT NOT NULL", "type TEXT NOT NULL", "section TEXT NOT NULL"),
        { c -> StringEntity(vAddr = c.getLong(0), string = c.getString(1), type = c.getString(2), section = c.getString(3)) }
    ) { row ->
        bindLong(1, row.vAddr)
        bindString(2, row.string)
        bindString(3, row.type)
        bindString(4, row.section)
    }
}
