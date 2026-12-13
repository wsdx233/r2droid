package top.wsdx233.r2droid.feature.project.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.core.database.sqlite.transaction
import androidx.paging.PagingSource
import kotlinx.coroutines.CancellationException
import top.wsdx233.r2droid.core.data.db.FunctionEntity
import top.wsdx233.r2droid.util.R2Sanitizer
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.io.IOException
import java.security.MessageDigest

internal data class AnalysisRef(val kind: String, val target: Long, val source: Long) {
    fun command() = "$kind ${R2Sanitizer.formatHexAddress(target)} ${R2Sanitizer.formatHexAddress(source)}"

    companion object {
        // aar* output must not become a general-purpose command channel.
        fun parse(line: String): AnalysisRef? {
            val text = line.removePrefix("'")
            val first = text.indexOf(' ')
            if (first !in 2..3 || !text.startsWith("ax")) return null
            val kind = text.substring(0, first)
            if (first == 3 && kind.last() !in "Ccdisj") return null
            // ax* prints a space for the NULL type, whereas afi* omits the type byte.
            val arg = if (first == 2 && text.startsWith("ax  ")) 4 else first + 1
            val second = text.indexOf(' ', arg)
            if (second <= arg || !text.startsWith("0x", arg) || !text.startsWith("0x", second + 1)) return null
            val target = text.substring(arg + 2, second).toULongOrNull(16)?.toLong() ?: return null
            val source = text.substring(second + 3).toULongOrNull(16)?.toLong() ?: return null
            return AnalysisRef(kind, target, source)
        }
    }
}

internal data class FunctionRecord(val row: FunctionEntity, val body: String)

/** PS emits one flag followed by an independent af+ / afb+ / variables group per function. */
internal fun parseFunctionRecord(body: String, size: Long): FunctionRecord {
    val header = body.substringBefore('\n').removePrefix("'")
    require(header.startsWith("af+ 0x"))
    val addr = header.substring(6).substringBefore(' ').toULong(16).toLong()
    val name = header.substringAfter(' ', "").substringAfter(' ').substringBefore(' ')
    val blocks = body.lineSequence().count { it.startsWith("afb+ ") }
    return FunctionRecord(FunctionEntity(addr, name, size, blocks, ""), body)
}

/** Private index. Never open a database or native image supplied by a project directory. */
internal class AnalysisIndex private constructor(
    private val db: SQLiteDatabase,
    val directory: File,
    private val binary: File,
    private val script: File,
    val savedOnly: Boolean = false
) : Closeable {
    // Export readers see committed edits only, even with a dirty live session.
    val editFilter: String by lazy {
        if (!savedOnly) "" else value("savedEdits").toLongOrNull()?.let { " AND sequence<=$it" }.orEmpty()
    }

    fun hasPendingEdits() = access { sql ->
        sql.compileStatement("SELECT EXISTS(SELECT 1 FROM edit_journal WHERE sequence>(SELECT v FROM metadata WHERE k='savedEdits'))")
            .use { it.simpleQueryForLong() != 0L }
    } == true

    @Synchronized fun publishCheckpoint(publish: () -> Unit) {
        check(current() && reliable)
        db.transaction {
            EditJournal.markSaved(this)
            publish()
        }
    }

    fun discardEdits(): Boolean = access { sql ->
        sql.transaction { EditJournal.discard(this) }
        true
    } == true

    val bootstrap = File(directory, "bootstrap.r2")
    val native = File(directory, "analysis.prj")
    var bootstrapMs = 0L
        private set
    var snapshotMs = 0L
        private set
    var snapshotRejected = false
        private set
    var quickCheck = false
        private set
    var editRevision = 0L
        private set
    fun edited() {
        editRevision++
        invalidatePages()
    }
    fun requireFullSave() { reliable = false }
    @Volatile var reliable = true
        private set
    @Volatile var directPages = true
    private val pages = mutableSetOf<PagingSource<Int, FunctionEntity>>()

    fun trackPages(source: PagingSource<Int, FunctionEntity>) {
        synchronized(pages) { pages.add(source) }
        source.registerInvalidatedCallback { synchronized(pages) { pages.remove(source) } }
    }

    fun invalidatePages() {
        val stale = synchronized(pages) { pages.toList().also { pages.clear() } }
        stale.forEach { it.invalidate() }
    }

    fun checkpointId(): String = access {
        check(reliable)
        check(fingerprintStamp(binary, script) == value("inputStamp"))
        value("checkpointId").ifEmpty { UUID.randomUUID().toString().also { set("checkpointId", it) } }
    }.orEmpty()

    private val stamp = listOf(binary.length(), binary.lastModified(), script.length(), script.lastModified())
    private fun current() = db.isOpen && binary.length() == stamp[0] && binary.lastModified() == stamp[1] &&
        script.length() == stamp[2] && script.lastModified() == stamp[3]

    @Synchronized fun <T : Any> access(block: (SQLiteDatabase) -> T): T? {
        if (!current()) return null
        return try { block(db) } catch (e: Exception) {
            if (e is CancellationException) throw e
            reliable = false
            Log.w(TAG, "Analysis index unavailable", e)
            null
        }
    }

    @Synchronized override fun close() {
        directPages = false
        invalidatePages()
        db.close()
        synchronized(open) { open.remove(directory, this) }
    }

    fun value(key: String) = access { sql ->
        sql.rawQuery("SELECT v FROM metadata WHERE k=?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else ""
        }
    }.orEmpty()

    private fun set(key: String, value: String) = db.execSQL(
        "INSERT OR REPLACE INTO metadata VALUES (?,?)", arrayOf(key, value)
    )

    fun configure(layout: String): Long = access {
        val old = value("layout")
        if (old != layout) db.transaction {
            set("layout", layout)
            set("scanned", "0")
            set("discovered", "0")
        }
        value("scanned").toLongOrNull() ?: 0L
    } ?: 0L

    fun markDiscovered() = access { set("discovered", "1") }

    fun checkpoint(refs: List<AnalysisRef>, candidates: List<FunctionEntity>, scanned: Long) = access {
        db.transaction {
            insertRefs(refs)
            insertCandidates(candidates)
            set("scanned", scanned.toString())
        }
    }

    fun discover(rows: Collection<FunctionEntity>) = access { db.transaction { insertCandidates(rows) } }

    private fun insertCandidates(rows: Collection<FunctionEntity>) {
        if (rows.isEmpty()) return
        db.compileStatement("INSERT OR IGNORE INTO functions(addr,name,size,blocks) VALUES(?,?,?,-1)").use { put ->
            for (row in rows) {
                put.bindLong(1, row.addr)
                put.bindString(2, row.name)
                put.bindLong(3, row.size)
                put.executeInsert()
            }
        }
    }

    // r2 has one type per directed pair. Insert before retiring an older classification:
    // a replacement must get a new rowid beyond the script and native snapshot cursors.
    private fun installReferenceTrigger() = db.execSQL("""
        CREATE TRIGGER IF NOT EXISTS replace_xref_type AFTER INSERT ON xrefs BEGIN
            DELETE FROM xrefs WHERE src=NEW.src AND dst=NEW.dst AND kind<>NEW.kind;
        END
    """)

    private fun insertRefs(refs: List<AnalysisRef>) {
        if (refs.isEmpty()) return
        db.compileStatement("INSERT OR IGNORE INTO xrefs(kind,dst,src) VALUES(?,?,?)").use { put ->
            for (ref in refs) {
                put.bindString(1, ref.kind)
                put.bindLong(2, ref.target)
                put.bindLong(3, ref.source)
                put.executeInsert()
            }
        }
    }

    /** Only used when af created more functions than requested. Never re-export a live edit. */
    fun unindexedEntries(entries: MutableSet<Long>) = access { sql ->
        sql.rawQuery("SELECT addr FROM functions WHERE blocks>=0", null).use { rows ->
            while (rows.moveToNext()) entries.remove(rows.getLong(0))
        }
        sql.rawQuery("SELECT address FROM edit_function_overrides", null).use { rows ->
            while (rows.moveToNext()) entries.remove(rows.getLong(0))
        }
        entries
    }

    fun commitFunctions(completed: List<FunctionRecord>, attempted: Collection<Long>) = access {
        db.transaction {
            completed.forEach { insertFunction(it, false) }
            attempted.forEach { execSQL("UPDATE functions SET tried=1 WHERE addr=? AND blocks<0", arrayOf(it)) }
        }
    }

    private fun insertFunction(record: FunctionRecord, saved: Boolean) {
        val row = record.row
        db.execSQL("INSERT OR REPLACE INTO functions(addr,name,size,blocks,signature,body,saved) VALUES(?,?,?,?,?,?,?)",
            arrayOf<Any>(row.addr, row.name, row.size, row.nbbs, row.signature, record.body, if (saved) 1 else 0))
        val refs = mutableListOf<AnalysisRef>()
        for (line in record.body.lineSequence()) {
            if (line.startsWith("afb+ ")) {
                val parts = line.split(' ', limit = 5)
                val start = parts[2].removePrefix("0x").toULong(16).toLong()
                val length = parts[3].toLong()
                db.execSQL("INSERT OR REPLACE INTO basic_blocks VALUES(?,?,?)", arrayOf(start, length, row.addr))
            } else if (line.startsWith("'ax") || line.startsWith("ax")) {
                AnalysisRef.parse(line)?.let(refs::add)
            }
        }
        insertRefs(refs)
    }

    fun rows(after: Long, limit: Int) = access<List<IndexedRow>> {
        db.rawQuery("SELECT rowid,addr,name,size,blocks,signature,tried FROM functions WHERE rowid>? ORDER BY rowid LIMIT $limit",
            arrayOf(after.toString())).use { c ->
            buildList {
                while (c.moveToNext()) add(IndexedRow(c.getLong(0), FunctionEntity(c.getLong(1), c.getString(2),
                    c.getLong(3), c.getInt(4), c.getString(5)), c.getInt(6) != 0))
            }
        }
    }
    data class IndexedRow(val id: Long, val row: FunctionEntity, val tried: Boolean)

    fun references(address: Long) = access<List<AnalysisRef>> {
        db.rawQuery("SELECT kind,dst,src FROM xrefs WHERE dst=? OR src=?", arrayOf(address.toString(), address.toString())).use { c ->
            buildList { while (c.moveToNext()) add(AnalysisRef(c.getString(0), c.getLong(1), c.getLong(2))) }
        }
    }.orEmpty()

    fun countRefs() = access { db.compileStatement("SELECT count(*) FROM xrefs").use { it.simpleQueryForLong() } } ?: 0L

    fun saveSnapshot(command: (String) -> String) {
        if (!NativeSnapshot.save(native, command)) return
        val globals = try { BootstrapImage(directory).build(bootstrap) } catch (_: IOException) { "" }
        val checksum = digest(native)
        access {
            db.transaction {
                set("snapshotRefs", maximumRow("xrefs", "1").toString())
                set("snapshot", checksum)
                set("globals", globals)
            }
        }
    }

    fun restore(command: (String) -> String): SessionReplay {
        val start = System.nanoTime()
        val expected = value("snapshot")
        val valid = try { expected.isNotEmpty() && native.isFile && expected == digest(native) }
            catch (_: IOException) { false }
        val globals = value("globals")
        val compact = valid && command("prj?").contains("prj load") && BootstrapImage(directory).load(globals, command)
        if (!compact) check(command("'. ${bootstrap.absolutePath}").trimEnd().endsWith("R2DROID_BOOTSTRAP_END"))
        val ready = System.nanoTime()
        bootstrapMs = (ready - start) / 1_000_000
        val loaded = valid && NativeSnapshot.load(native, command)
        snapshotMs = (System.nanoTime() - ready) / 1_000_000
        snapshotRejected = expected.isNotEmpty() && !loaded || globals.isNotEmpty() && !compact
        val replay = SessionReplay(this, loaded)
        EditJournal.replayGlobal(this, command)
        replay.restoreNewEdits(command)
        return replay
    }

    // Keep the original order in each section; the global flag spaces, settings, types, comments,
    // maps and seek remain in bootstrap. An unknown functions layout uses the full script instead.
    private fun build(source: File, fingerprint: String) {
        db.transaction {
            execSQL("CREATE TABLE metadata(k TEXT PRIMARY KEY,v TEXT NOT NULL)")
            execSQL("CREATE TABLE functions(addr INTEGER UNIQUE,name TEXT,size INTEGER,blocks INTEGER,signature TEXT DEFAULT '',body TEXT,saved INTEGER DEFAULT 0,tried INTEGER DEFAULT 0)")
            execSQL("CREATE TABLE xrefs(kind TEXT,dst INTEGER,src INTEGER,UNIQUE(src,dst,kind))")
            execSQL("CREATE INDEX incoming ON xrefs(dst)")
            installReferenceTrigger()
            execSQL("CREATE TABLE basic_blocks(start INTEGER,size INTEGER,owner INTEGER,PRIMARY KEY(start,owner))")
            var functions = false
            var size = 0L
            var flag: Long? = null
            val body = StringBuilder()
            val refs = ArrayList<AnalysisRef>(1024)
            fun flush() {
                if (body.isEmpty()) return
                val record = parseFunctionRecord(body.toString(), size)
                require(flag == null || flag == record.row.addr)
                insertFunction(record, true)
                flag = null
                size = 0
                body.setLength(0)
            }
            bootstrap.bufferedWriter(bufferSize = 65536).use { writer ->
                source.bufferedReader(bufferSize = 65536).useLines { lines ->
                    for (line in lines) {
                        when {
                            line == "# functions" -> functions = true
                            line == "# registers" -> { flush(); functions = false }
                            functions && line.startsWith("'f ") -> {
                                flush()
                                size = line.substringBeforeLast(' ').substringAfterLast(' ').toLong()
                                flag = line.substringAfterLast(' ').removePrefix("0x").toULong(16).toLong()
                            }
                            functions && (line.startsWith("'af+ ") || line.startsWith("af+ ")) -> {
                                flush()
                                body.appendLine(line)
                                continue
                            }
                            functions && body.isNotEmpty() -> { body.appendLine(line); continue }
                            functions -> require(line == "fs functions" || line.isBlank())
                            line.startsWith("ax") || line.startsWith("'ax") -> {
                                val ref = AnalysisRef.parse(line)
                                if (ref != null) {
                                    refs.add(ref)
                                    if (refs.size == 1024) { insertRefs(refs); refs.clear() }
                                    continue
                                }
                            }
                        }
                        writer.appendLine(line)
                    }
                }
                writer.appendLine("?e R2DROID_BOOTSTRAP_END")
            }
            require(!functions)
            insertRefs(refs)
            set("scriptRefs", maximumRow("xrefs", "1").toString())
            set("bootstrap", digest(bootstrap))
            set("identity", fingerprint)
        }
    }

    companion object {
        private const val TAG = "AnalysisIndex"
        private val open = mutableMapOf<File, AnalysisIndex>()
        private fun directory(context: Context, script: File) =
            File(context.noBackupFilesDir, "analysis/${hash(script.canonicalPath.toByteArray())}")

        fun delete(context: Context, script: File) {
            val dir = directory(context, script)
            synchronized(open) { if (!open.containsKey(dir)) dir.deleteRecursively() }
        }

        /** An independent read-only handle and scratch directory; never replace the live index. */
        fun openSaved(context: Context, binary: File, script: File, checkpoint: String, scratch: File): AnalysisIndex? {
            val file = File(directory(context, script), "analysis.db")
            if (!file.isFile || checkpoint.isEmpty()) return null
            val reader = AnalysisIndex(SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY),
                scratch, binary, script, savedOnly = true)
            try {
                val valid = reader.value("checkpointId") == checkpoint &&
                    (reader.value("inputStamp") == fingerprintStamp(binary, script) ||
                        reader.value("identity").endsWith(":${digest(binary)}:${digest(script)}"))
                if (valid && reader.current()) return reader
                reader.close()
                return null
            } catch (e: Exception) {
                reader.close()
                throw e
            }
        }

        fun open(context: Context, binary: File, script: File, source: File, version: String,
                 requiredCheckpoint: String = ""): AnalysisIndex? {
            var result: AnalysisIndex? = null
            try {
                val dir = directory(context, script)
                val stamp = fingerprintStamp(binary, script)
                val file = File(dir, "analysis.db")
                fun create() = AnalysisIndex(SQLiteDatabase.openOrCreateDatabase(file, null), dir, binary, script)
                synchronized(open) {
                    if (dir in open) return null
                    check(dir.isDirectory || dir.mkdirs())
                    if (requiredCheckpoint.isNotEmpty() && !file.isFile) return null
                    val index = create()
                    result = index
                    open[dir] = index
                }
                var index = checkNotNull(result)
                val existing = index.db.version == 1
                val known = if (existing) index.value("identity") else ""
                val prefix = "v1:$version:"
                val quick = known.startsWith(prefix) && stamp == index.value("inputStamp")
                val hashes = if (quick) known.removePrefix(prefix) else "${digest(binary)}:${digest(script)}"
                // A plugin version change invalidates native acceleration, not the user's SQLite edits.
                val reuseEdits = requiredCheckpoint.isNotEmpty() && known.endsWith(":$hashes")
                val key = if (reuseEdits) known else "$prefix$hashes"
                check(index.current()) { "Project files changed during validation" }
                val valid = existing && key == known && index.bootstrap.isFile &&
                    index.value("bootstrap") == digest(index.bootstrap)
                if (requiredCheckpoint.isNotEmpty() &&
                    (!valid || index.value("checkpointId") != requiredCheckpoint)) {
                    index.close()
                    return null
                }
                if (!valid) {
                    if (index.db.version != 0 || index.db.compileStatement("SELECT count(*) FROM sqlite_master WHERE name='metadata'").use { it.simpleQueryForLong() } > 0) {
                        index.db.close()
                        SQLiteDatabase.deleteDatabase(file)
                        index = create()
                        result = index
                        synchronized(open) { open[dir] = index }
                    }
                    index.native.delete()
                    index.build(source, key)
                }
                if (valid) index.installReferenceTrigger()
                if (reuseEdits && !known.startsWith(prefix)) {
                    index.db.transaction {
                        index.set("identity", "$prefix$hashes")
                        index.set("snapshot", "")
                        index.set("globals", "")
                        index.set("snapshotRefs", "0")
                    }
                }
                EditJournal.createSchema(index.db, requiredCheckpoint.isNotEmpty())
                index.db.execSQL("CREATE INDEX IF NOT EXISTS functions_unsigned_addr ON functions((addr < 0), addr)")
                index.db.execSQL("CREATE INDEX IF NOT EXISTS analyzed_blocks ON functions(blocks)")
                if (!quick || !valid) {
                    check(index.current() && stamp == fingerprintStamp(binary, script))
                    index.set("inputStamp", stamp)
                }
                index.quickCheck = quick && valid
                index.db.version = 1
                return index
            } catch (e: Exception) {
                result?.close()
                Log.w(TAG, "Using full project script", e)
                return null
            }
        }
        // A touch or replacement forces full SHA-256; unchanged inputs cost bounded I/O. Include
        // inode/ctime and samples for storage providers with coarse timestamps or preserved mtime.
        private fun fingerprintStamp(vararg files: File): String = buildString {
            val sample = ByteArray(4096)
            for (file in files) {
                val size = file.length()
                append(size).append(':').append(file.lastModified()).append(':')
                val stat = android.system.Os.stat(file.path)
                append(stat.st_dev).append(':').append(stat.st_ino).append(':').append(stat.st_ctime)
                if (android.os.Build.VERSION.SDK_INT >= 27) append(':').append(stat.st_ctim?.tv_nsec)
                val hash = MessageDigest.getInstance("SHA-256")
                RandomAccessFile(file, "r").use { input ->
                    val last = (size - sample.size).coerceAtLeast(0)
                    val n = minOf(size, sample.size.toLong()).toInt()
                    for (offset in if (last == 0L) longArrayOf(0) else longArrayOf(0, last / 2, last)) {
                        input.seek(offset)
                        input.readFully(sample, 0, n)
                        hash.update(sample, 0, n)
                    }
                }
                append(':').append(hex(hash.digest())).append(';')
            }
        }


        fun digest(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return hex(digest.digest())
        }

        private fun hash(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }
}
