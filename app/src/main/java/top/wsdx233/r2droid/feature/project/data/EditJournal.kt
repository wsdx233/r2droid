package top.wsdx233.r2droid.feature.project.data

import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.core.database.sqlite.transaction
import kotlinx.coroutines.CancellationException
import top.wsdx233.r2droid.feature.annotations.AnnotationAction
import top.wsdx233.r2droid.feature.annotations.applyAddressAnnotation
import top.wsdx233.r2droid.feature.annotations.applyBookmark
import top.wsdx233.r2droid.feature.annotations.applyFlagName
import top.wsdx233.r2droid.feature.annotations.resizeAnnotatedFunction
import top.wsdx233.r2droid.util.ProgressiveAnalysis
import top.wsdx233.r2droid.util.R2Sanitizer
import top.wsdx233.r2droid.util.optUnsignedLongOrNull

/** User intent only: no saved shell/r2 command text or source paths. */
internal data class ProjectEdit(
    val kind: Kind,
    val address: Long = 0,
    val value: String = "",
    val extra: String = ""
) {
    enum class Kind(val function: Boolean = false) {
        COMMENT, ANNOTATION, FLAG_NAME, BOOKMARK, TYPE_DEFINE, TYPE_DELETE, TYPE_LINK, TYPE_UNLINK,
        FUNCTION_NAME(true), VARIABLE_NAME(true), VARIABLE_TYPE(true), SIGNATURE(true), CALLING_CONVENTION(true),
        FUNCTION_DELETE(true), FUNCTION_RESIZE(true), FUNCTION_RECREATE(true)
    }

    /** Only allow grammars for arguments to fixed commands. Then use r2's literal form for C. */
    fun literalCommand(): String {
        require(address != -1L) { "This address is reserved by radare2." }
        val at = R2Sanitizer.formatHexAddress(address)
        return when (kind) {
            Kind.COMMENT -> {
                require('\u0000' !in value) { "Comments cannot contain NUL characters." }
                if (value.isEmpty()) "CC-$at" else "CCa $at base64:${R2Sanitizer.encodeBase64Comment(value)}"
            }
            Kind.FUNCTION_NAME -> {
                require(identifier(value) && !value.startsWith("base64:")) { "Invalid function name." }
                "afn $value @ $at"
            }
            Kind.VARIABLE_NAME -> {
                require(identifier(value) && identifier(extra)) { "Invalid variable name." }
                "afvn $value $extra @ $at"
            }
            Kind.VARIABLE_TYPE -> {
                require(identifier(value)) { "Invalid variable name." }
                require(functionType.matches(extra)) { "Invalid variable type." }
                "'@$at'afvt $value $extra"
            }
            Kind.SIGNATURE -> {
                require(functionType.matches(value) && '(' in value) { "Invalid function signature." }
                "'@$at'afs $value"
            }
            Kind.CALLING_CONVENTION -> {
                require(identifier(value)) { "Invalid calling convention." }
                "afc $value @ $at"
            }
            Kind.FUNCTION_DELETE -> "af- $at"
            Kind.FUNCTION_RECREATE -> ProgressiveAnalysis.localFunctionCommand(at)
            Kind.TYPE_DEFINE -> {
                require(isReplayableDeclaration(value)) { "Invalid C type declaration." }
                "'td $value"
            }
            Kind.TYPE_DELETE -> {
                require(typeName.matches(value) && value.none { it == '*' || it == ' ' }) { "Invalid type name." }
                "'t- $value"
            }
            Kind.TYPE_LINK -> {
                require(typeName.matches(value)) { "Invalid type name." }
                "'tl $value = $at"
            }
            Kind.TYPE_UNLINK -> "tl- $at"
            else -> error("$kind is not a literal edit.")
        }
    }

    private companion object {
        private val functionType = Regex("[\\p{L}\\p{N}_. *(),:+\\-\\[\\]]{1,8192}")
        private val typeName = Regex("[\\p{L}\\p{N}_. *\\-]{1,256}")
        private fun identifier(value: String) = value == value.trim() && R2Sanitizer.isSafeIdentifier(value)
    }
}

/** C that can be sent through r2's non-interpolating `'td` form without filesystem directives. */
internal fun isReplayableDeclaration(declaration: String): Boolean =
    declaration.isNotBlank() && declaration.none { it == '#' || it.isISOControl() } &&
        "%:" !in declaration && "??" !in declaration

/** Runs within the command transaction so the edit cannot race a save or a pipe swap. */
internal class EditRecorder(private val index: AnalysisIndex?, private val onPersistenceFailure: () -> Unit = {}) {
    val enabled: Boolean get() = index != null

    fun record(edit: ProjectEdit, name: String? = null, size: Long? = null) {
        if (enabled) recordAll(listOf(edit), name, size)
    }

    private fun recordAll(edits: List<ProjectEdit>, name: String?, size: Long?) {
        if (index == null || edits.isEmpty()) return
        val persisted = index.access { db ->
            db.transaction {
                val insert = compileStatement(
                    "INSERT INTO edit_journal(function_addr,address,kind,value,extra) VALUES(?,?,?,?,?)"
                )
                insert.use {
                    for (edit in edits) {
                        if (edit.kind.function) insert.bindLong(1, edit.address) else insert.bindNull(1)
                        insert.bindLong(2, edit.address)
                        insert.bindString(3, edit.kind.name)
                        insert.bindString(4, edit.value)
                        insert.bindString(5, edit.extra)
                        insert.executeInsert()
                        if (name != null || size != null || edit.kind == ProjectEdit.Kind.FUNCTION_DELETE) {
                            // Keep only the first before-image since Save, including a missing row.
                            execSQL("""INSERT OR IGNORE INTO edit_override_undo(address,name,size,deleted)
                                SELECT a.addr,e.name,e.size,e.deleted FROM (SELECT ? AS addr) a
                                LEFT JOIN edit_function_overrides e ON e.address=a.addr""", arrayOf(edit.address))
                            execSQL("INSERT OR IGNORE INTO edit_function_overrides(address) VALUES(?)", arrayOf(edit.address))
                            execSQL(
                                "UPDATE edit_function_overrides SET name=coalesce(?,name), size=coalesce(?,size), deleted=? WHERE address=?",
                                arrayOf<Any?>(name, size, if (edit.kind == ProjectEdit.Kind.FUNCTION_DELETE) 1 else 0, edit.address)
                            )
                        }
                    }
                }
            }
            true
        } == true
        if (!persisted) {
            onPersistenceFailure()
            error("The edit was applied, but could not be autosaved. Save the project to keep it.")
        }
        index.edited()
    }

    fun recordAll(edits: List<ProjectEdit>) = recordAll(edits, null, null)
}

internal object EditJournal {
    data class FunctionOverride(val name: String?, val size: Long?, val deleted: Boolean)

    fun createSchema(db: SQLiteDatabase, hasCheckpoint: Boolean) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS edit_journal(
            sequence INTEGER PRIMARY KEY, function_addr INTEGER, address INTEGER NOT NULL,
            kind TEXT NOT NULL, value TEXT NOT NULL, extra TEXT NOT NULL
        )""")
        db.execSQL("CREATE INDEX IF NOT EXISTS edit_journal_by_function ON edit_journal(function_addr,sequence)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS edit_function_overrides(
            address INTEGER PRIMARY KEY, name TEXT, size INTEGER, deleted INTEGER NOT NULL DEFAULT 0
        )""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS edit_override_undo(
            address INTEGER PRIMARY KEY, name TEXT, size INTEGER, deleted INTEGER
        )""")
        // Older databases have no save boundary. Preserve their existing checkpoint.
        val initial = if (hasCheckpoint) "(SELECT coalesce(max(sequence),0) FROM edit_journal)" else "0"
        db.execSQL("INSERT OR IGNORE INTO metadata(k,v) VALUES('savedEdits',$initial)")
    }

    fun markSaved(db: SQLiteDatabase) {
        db.execSQL("UPDATE metadata SET v=(SELECT coalesce(max(sequence),0) FROM edit_journal) WHERE k='savedEdits'")
        db.execSQL("DELETE FROM edit_override_undo")
    }

    fun discard(db: SQLiteDatabase) {
        db.execSQL("DELETE FROM edit_journal WHERE sequence>(SELECT v FROM metadata WHERE k='savedEdits')")
        db.execSQL("DELETE FROM edit_function_overrides WHERE address IN (SELECT address FROM edit_override_undo)")
        db.execSQL("""INSERT INTO edit_function_overrides(address,name,size,deleted)
            SELECT address,name,size,deleted FROM edit_override_undo WHERE deleted IS NOT NULL""")
        db.execSQL("DELETE FROM edit_override_undo")
    }

    fun functionOverrides(index: AnalysisIndex): Map<Long, FunctionOverride> = index.access { db ->
        db.rawQuery("SELECT address,name,size,deleted FROM edit_function_overrides", null).use { rows ->
            buildMap<Long, FunctionOverride> {
                while (rows.moveToNext()) put(rows.getLong(0), FunctionOverride(
                    rows.getString(1), if (rows.isNull(2)) null else rows.getLong(2), rows.getInt(3) != 0
                ))
            }
        }
    }.orEmpty()

    fun functionNameOverrides(index: AnalysisIndex): Map<Long, String> = index.access { db ->
        db.rawQuery("SELECT address,name FROM edit_function_overrides WHERE name IS NOT NULL AND deleted=0", null).use { rows ->
            buildMap<Long, String> { while (rows.moveToNext()) put(rows.getLong(0), rows.getString(1)) }
        }
    }.orEmpty()

    fun isFunctionDeleted(index: AnalysisIndex, entry: Long): Boolean = index.access { db ->
        db.rawQuery("SELECT deleted FROM edit_function_overrides WHERE address=?", arrayOf(entry.toString())).use {
            it.moveToFirst() && it.getInt(0) != 0
        }
    } == true

    fun hasFunctionEdits(index: AnalysisIndex, entry: Long): Boolean = index.access { db ->
        db.rawQuery("SELECT 1 FROM edit_journal WHERE function_addr=? LIMIT 1", arrayOf(entry.toString())).use {
            it.moveToFirst()
        }
    } == true

    fun replayGlobal(index: AnalysisIndex, command: (String) -> String) = replay(index, null, command)

    fun replayFunction(index: AnalysisIndex, entry: Long, command: (String) -> String) = replay(index, entry, command)

    private fun replay(index: AnalysisIndex, entry: Long?, command: (String) -> String) {
        // The pipe lock is held by the caller. Never invoke the pipe while inside index.access.
        val edits = index.access { db ->
            val where = if (entry == null) "function_addr IS NULL" else "function_addr=?"
            db.rawQuery("SELECT address,kind,value,extra FROM edit_journal WHERE $where${index.editFilter} ORDER BY sequence",
                entry?.let { arrayOf(it.toString()) }).use { rows ->
                buildList<ProjectEdit> {
                    while (rows.moveToNext()) {
                        val kind = kinds[rows.getString(1)] ?: continue
                        val address = rows.getLong(0)
                        if (kind.function != (entry != null) || (entry != null && address != entry)) continue
                        add(ProjectEdit(kind, address, rows.getString(2), rows.getString(3)))
                    }
                }
            }
        } ?: error("Cannot read project edits")
        var verifiedEntry = false
        for (edit in edits) {
            try {
                if (entry != null && !verifiedEntry && edit.kind != ProjectEdit.Kind.FUNCTION_RECREATE &&
                    edit.kind != ProjectEdit.Kind.FUNCTION_DELETE) {
                    check(editedFunction(command, entry).entryAddress() == entry) { "Function entry changed before restoring edits." }
                    verifiedEntry = true
                }
                when (edit.kind) {
                    ProjectEdit.Kind.ANNOTATION -> {
                        val action = AnnotationAction.valueOf(edit.value)
                        applyAddressAnnotation(action, edit.address, edit.extra, command)
                    }
                    ProjectEdit.Kind.FLAG_NAME -> applyFlagName(command, edit.address, edit.extra.ifEmpty { null }, edit.value)
                    ProjectEdit.Kind.BOOKMARK -> applyBookmark(command, edit.address, edit.value.toBooleanStrict())
                    ProjectEdit.Kind.FUNCTION_RESIZE -> resizeAnnotatedFunction(command, edit.address,
                        edit.value.toULong().toLong())
                    else -> command(edit.literalCommand())
                }
                if (edit.kind == ProjectEdit.Kind.FUNCTION_DELETE || edit.kind == ProjectEdit.Kind.FUNCTION_RECREATE) verifiedEntry = false
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (index.savedOnly) throw e
                Log.w("EditJournal", "Unable to restore ${edit.kind} at ${R2Sanitizer.formatHexAddress(edit.address)}", e)
            }
        }
    }

    private val kinds = ProjectEdit.Kind.entries.associateBy { it.name }
}

/** A seek inside a function is not a stable journal key; always store its actual start. */
internal fun editedFunction(command: (String) -> String, address: Long): org.json.JSONObject {
    val output = command("afij @ ${R2Sanitizer.formatHexAddress(address)}")
    val functions = R2Sanitizer.parseJsonArray(output.ifBlank { "[]" })
    if (functions.length() == 1) return functions.getJSONObject(0)
    for (i in 0 until functions.length()) {
        val row = functions.getJSONObject(i)
        if (row.entryAddress() == address) return row
    }
    error(if (functions.length() == 0) "No analyzed function contains this address."
        else "Multiple functions contain this address. Select the function entry point.")
}

internal fun org.json.JSONObject.entryAddress(): Long =
    (optUnsignedLongOrNull("addr") ?: optUnsignedLongOrNull("offset"))?.takeUnless { it == -1L }
        ?: error("Radare2 did not return a valid function entry.")
