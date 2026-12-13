package top.wsdx233.r2droid.feature.bininfo.data

import android.database.sqlite.SQLiteDatabase
import android.util.JsonReader
import android.util.JsonToken
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.radare.r2pipe.kotlin.R2PipeSession
import top.wsdx233.r2droid.core.data.db.*
import top.wsdx233.r2droid.core.data.model.*
import top.wsdx233.r2droid.core.data.source.R2DataSource
import top.wsdx233.r2droid.util.R2PipeManager
import top.wsdx233.r2droid.util.R2Sanitizer
import java.io.File
import top.wsdx233.r2droid.feature.project.data.AnalysisIndex
import java.io.InputStream
import java.io.InputStreamReader
import java.lang.ref.WeakReference

import javax.inject.Inject

/** Read a JSON number that may overflow signed Long (e.g. 0xFFFFFFFFFFFFFFFF from r2) or be null. */
private fun JsonReader.nextSafeAddr(default: Long = 0L): Long = nextSectionNumber() ?: default

private fun JsonReader.nextSafeString(default: String = ""): String {
    val token = peek()
    return when (token) {
        JsonToken.STRING, JsonToken.NUMBER -> nextString()
        JsonToken.BOOLEAN -> nextBoolean().toString()
        else -> {
            skipValue()
            default
        }
    }
}

private fun JsonReader.nextSafeInt(default: Int = 0): Int {
    val token = peek()
    if (token != JsonToken.NUMBER && token != JsonToken.STRING) {
        skipValue()
        return default
    }
    return nextString().trim().toIntOrNull() ?: default
}

private fun JsonReader.nextSectionNumber(): Long? {
    if (peek() != JsonToken.NUMBER && peek() != JsonToken.STRING) {
        skipValue()
        return null
    }
    val raw = nextString().trim()
    return if (raw.startsWith("0x", ignoreCase = true)) raw.drop(2).toULongOrNull(16)?.toLong()
    else raw.toLongOrNull() ?: raw.toULongOrNull()?.toLong()
}

private fun candidate(address: Long, name: String, size: Long = 0L) =
    FunctionEntity(address, name, size, FunctionEntity.CANDIDATE, "")

internal fun callCandidates(output: String): List<FunctionEntity> {
    val seen = HashSet<Long>()
    return buildList {
        for (line in output.lineSequence()) {
            if (!line.startsWith("axC 0x")) continue
            val end = line.indexOf(' ', 6)
            if (end < 0) continue
            val addr = line.substring(6, end).toULongOrNull(16)?.toLong() ?: continue
            if (addr != -1L && seen.add(addr)) add(candidate(addr, "fcn.${addr.toULong().toString(16)}"))
        }
    }
}

internal suspend fun JsonReader.readCandidates(
    virtual: Boolean, insert: suspend (List<FunctionEntity>) -> Unit
) {
    val batch = ArrayList<FunctionEntity>(1024)
    beginArray()
    while (hasNext()) {
        beginObject()
        var address: Long? = null
        var type = ""
        var name = ""
        var size = 0L
        var imported = false
        while (hasNext()) {
            when (nextName()) {
                "type" -> type = nextSafeString()
                "name" -> name = nextSafeString()
                "vaddr" -> if (virtual) address = nextSectionNumber() else skipValue()
                "paddr" -> if (!virtual) address = nextSectionNumber() else skipValue()
                "size" -> size = nextSafeAddr()
                "is_imported" -> imported = when (peek()) {
                    JsonToken.BOOLEAN -> nextBoolean()
                    else -> nextSafeString().let { it == "1" || it.equals("true", true) }
                }
                else -> skipValue()
            }
        }
        endObject()
        val addr = address ?: continue
        if (addr == -1L || imported) continue
        if (!type.equals("FUNC", true) && !type.equals("IFUNC", true)) continue
        batch.add(candidate(addr, name.ifBlank { "fcn.${addr.toULong().toString(16)}" }, size))
        if (batch.size == 1024) {
            insert(batch)
            batch.clear()
        }
    }
    endArray()
    check(peek() == JsonToken.END_DOCUMENT) { "Unexpected data after function candidates" }
    if (batch.isNotEmpty()) insert(batch)
}

private const val LIST_BATCH_SIZE = 4096

private fun JsonReader.nextImported(): Boolean = when (peek()) {
    JsonToken.BOOLEAN -> nextBoolean()
    JsonToken.NUMBER -> nextSafeInt() != 0
    else -> nextSafeString().let { it == "1" || it.equals("true", ignoreCase = true) }
}

private suspend inline fun <T> InputStream.readBinList(
    readRow: (JsonReader) -> T, consume: (T) -> Unit
) {
    JsonReader(InputStreamReader(this, Charsets.UTF_8)).use { reader ->
        reader.isLenient = true
        reader.beginArray()
        while (reader.hasNext()) {
            reader.beginObject()
            val row = readRow(reader)
            reader.endObject()
            consume(row)
        }
        reader.endArray()
        check(reader.peek() == JsonToken.END_DOCUMENT) { "Unexpected data after binary list" }
    }
}

private fun readStringRow(reader: JsonReader): StringEntity {
    var vAddr = 0L; var text = ""; var type = ""; var section = ""
    while (reader.hasNext()) {
        when (reader.nextName()) {
            "vaddr" -> vAddr = reader.nextSafeAddr()
            "string" -> text = reader.nextSafeString()
            "type" -> type = reader.nextSafeString()
            "section" -> section = reader.nextSafeString()
            else -> reader.skipValue()
        }
    }
    return StringEntity(vAddr = vAddr, string = text, type = type, section = section)
}

private fun readSectionRow(reader: JsonReader): SectionRecord {
    var name = ""; var size = 0L; var vSize = 0L; var perm = ""
    var vAddr: Long? = null; var pAddr: Long? = null; var type = ""; var flags: Long? = null
    while (reader.hasNext()) {
        when (reader.nextName()) {
            "name" -> name = reader.nextSafeString()
            "size" -> size = reader.nextSafeAddr()
            "vsize" -> vSize = reader.nextSafeAddr()
            "perm" -> perm = reader.nextSafeString()
            "vaddr" -> vAddr = reader.nextSectionNumber()
            "paddr" -> pAddr = reader.nextSectionNumber()
            "type" -> type = reader.nextSafeString()
            "flags" -> flags = reader.nextSectionNumber()
            else -> reader.skipValue()
        }
    }
    return SectionRecord(name, size, vSize, perm, vAddr, pAddr, type, flags)
}

private fun readSymbolRow(reader: JsonReader): SymbolEntity {
    var name = ""; var type = ""; var vAddr = 0L; var pAddr = 0L
    var isImported = false; var realname: String? = null
    while (reader.hasNext()) {
        when (reader.nextName()) {
            "name" -> name = reader.nextSafeString()
            "type" -> type = reader.nextSafeString()
            "vaddr" -> vAddr = reader.nextSafeAddr()
            "paddr" -> pAddr = reader.nextSafeAddr()
            "is_imported" -> isImported = reader.nextImported()
            "realname" -> realname = reader.nextSafeString().ifEmpty { null }
            else -> reader.skipValue()
        }
    }
    return SymbolEntity(name = name, type = type, vAddr = vAddr, pAddr = pAddr, isImported = isImported, realname = realname)
}

private fun readImportRow(reader: JsonReader): ImportEntity {
    var name = ""; var ordinal = 0; var type = ""; var plt = 0L
    while (reader.hasNext()) {
        when (reader.nextName()) {
            "name" -> name = reader.nextSafeString()
            "ordinal" -> ordinal = reader.nextSafeInt()
            "type" -> type = reader.nextSafeString()
            "plt" -> plt = reader.nextSafeAddr()
            else -> reader.skipValue()
        }
    }
    return ImportEntity(name = name, ordinal = ordinal, type = type, plt = plt)
}

private fun readRelocationRow(reader: JsonReader): RelocationEntity {
    var name = ""; var type = ""; var vAddr = 0L; var pAddr = 0L
    while (reader.hasNext()) {
        when (reader.nextName()) {
            "name" -> name = reader.nextSafeString()
            "type" -> type = reader.nextSafeString()
            "vaddr" -> vAddr = reader.nextSafeAddr()
            "paddr" -> pAddr = reader.nextSafeAddr()
            else -> reader.skipValue()
        }
    }
    return RelocationEntity(name = name, type = type, vAddr = vAddr, pAddr = pAddr)
}

private class ListCacheUnavailable : Exception()

private fun R2PipeManager.R2Session.listIndex(): AnalysisIndex? =
    if (writeCacheEnabled || isFridaSession) null else analysisIndex

private inline fun <T : Any> AnalysisIndex.readListCache(crossinline read: (SQLiteDatabase) -> T?): T? =
    access { Result.success(read(it)) }?.getOrNull()

internal class InactiveListSession : IllegalStateException("Session changed during binary list sync")

private fun R2PipeManager.R2Session.isActiveListSession(generation: Int): Boolean =
    R2PipeManager.activeSessionPipe === pipe && isConnected.get() && R2PipeManager.sessionId == generation

private fun R2PipeManager.R2Session.requireActiveListSession(generation: Int = R2PipeManager.sessionId) {
    if (!isActiveListSession(generation)) throw InactiveListSession()
}

internal suspend inline fun AppDatabase.updateActiveFunctionRows(
    crossinline isCurrent: () -> Boolean,
    crossinline write: suspend () -> Unit
) {
    try {
        withTransaction {
            if (!isCurrent()) return@withTransaction
            write()
            if (!isCurrent()) throw InactiveListSession()
        }
    } catch (_: InactiveListSession) {
        // The check must throw inside the transaction to roll back an in-flight DAO write.
    }
}

private suspend inline fun <T> listIo(crossinline block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}

class BinInfoRepository @Inject constructor(
    private val r2DataSource: R2DataSource,
    private val database: AppDatabase,
    private val stringDao: StringDao,
    private val sectionDao: SectionDao,
    private val symbolDao: SymbolDao,
    private val importDao: ImportDao,
    private val relocationDao: RelocationDao,
    private val functionDao: FunctionDao
) {
    private companion object {
        // Each Room cache table belongs to the active session; old and new writers must not interleave.
        val sectionSyncMutex = Mutex()
        val stringSyncMutex = Mutex()
        val symbolSyncMutex = Mutex()
        val importSyncMutex = Mutex()
        val relocationSyncMutex = Mutex()
        val exportSyncMutex = Mutex()
        val functionSyncMutex = Mutex()
        var roomSectionOwner: WeakReference<R2PipeSession>? = null
        var roomFunctionOwner: WeakReference<R2PipeSession>? = null
    }

    suspend fun getOverview(): Result<BinInfo> {
        return r2DataSource.executeJson("ij").mapCatching { output ->
            if (output.isBlank()) throw RuntimeException("Empty response from r2")
            val json = R2Sanitizer.parseJsonObject(output)
            BinInfo.fromJson(json)
        }
    }

    suspend fun getSections(): Result<List<Section>> {
        return r2DataSource.executeJson("iSj").mapCatching { output ->
            if (output.isBlank()) return@mapCatching emptyList()
            val jsonArray = R2Sanitizer.parseJsonArray(output)
            val list = mutableListOf<Section>()
            for (i in 0 until jsonArray.length()) {
                list.add(Section.fromJson(jsonArray.getJSONObject(i)))
            }
            list
        }
    }

    suspend fun getSymbols(): Result<List<Symbol>> {
        return r2DataSource.executeJson("isj").mapCatching { output ->
             if (output.isBlank()) return@mapCatching emptyList()
            val jsonArray = R2Sanitizer.parseJsonArray(output)
            val list = mutableListOf<Symbol>()
            for (i in 0 until jsonArray.length()) {
                list.add(Symbol.fromJson(jsonArray.getJSONObject(i)))
            }
            list
        }
    }

    suspend fun getImports(): Result<List<ImportInfo>> {
        return r2DataSource.executeJson("iij").mapCatching { output ->
             if (output.isBlank()) return@mapCatching emptyList()
            val jsonArray = R2Sanitizer.parseJsonArray(output)
            val list = mutableListOf<ImportInfo>()
            for (i in 0 until jsonArray.length()) {
                list.add(ImportInfo.fromJson(jsonArray.getJSONObject(i)))
            }
            list
        }
    }

    suspend fun getExports(session: R2PipeManager.R2Session, forceRefresh: Boolean = false): Result<List<ExportInfo>> =
        exportSyncMutex.withLock {
            listIo {
                session.requireActiveListSession()
                val table = ProjectListTables.exports
                val index = session.listIndex()
                if (forceRefresh) {
                    index?.access { table.invalidate(it) }
                } else {
                    index?.readListCache { table.readAll(it) }?.let { rows ->
                        session.requireActiveListSession()
                        return@listIo rows
                    }
                }
                val output = R2PipeManager.execute(session, "iEj", markDirty = false).getOrThrow()
                session.requireActiveListSession()
                if (output.isBlank()) return@listIo emptyList()
                val json = R2Sanitizer.parseJsonArray(output)
                val rows = List(json.length()) { ExportInfo.fromJson(json.getJSONObject(it)) }
                index?.access { table.replace(it, rows) }
                session.requireActiveListSession()
                rows
            }
        }

    suspend fun getRelocations(): Result<List<Relocation>> {
        return r2DataSource.executeJson("irj").mapCatching { output ->
             if (output.isBlank()) return@mapCatching emptyList()
            val jsonArray = R2Sanitizer.parseJsonArray(output)
            val list = mutableListOf<Relocation>()
            for (i in 0 until jsonArray.length()) {
                list.add(Relocation.fromJson(jsonArray.getJSONObject(i)))
            }
            list
        }
    }

    suspend fun getStrings(useFullRange: Boolean = false): Result<List<StringInfo>> {
        val command = if (useFullRange) "izzj" else "izj"
        return r2DataSource.executeJson(command).mapCatching { output ->
            if (output.isBlank()) return@mapCatching emptyList()
            val jsonArray = R2Sanitizer.parseJsonArray(output)
            val list = mutableListOf<StringInfo>()
            for (i in 0 until jsonArray.length()) {
                list.add(StringInfo.fromJson(jsonArray.getJSONObject(i)))
            }
            list
        }
    }

    suspend fun syncStringsToDb(
        useFullRange: Boolean = false,
        session: R2PipeManager.R2Session? = R2PipeManager.activeSession(),
        forceRefresh: Boolean = false
    ): Result<Unit> = stringSyncMutex.withLock {
        val active = session ?: return@withLock Result.failure(IllegalStateException("No active session"))
        val normal = ProjectListTables.strings
        val full = ProjectListTables.fullRangeStrings
        syncPagedList(active, if (useFullRange) "izzj" else "izj", if (useFullRange) full else normal,
            forceRefresh, ::readStringRow, stringDao::clearAll, stringDao::insertAll,
            alsoInvalidate = if (useFullRange) normal else full)
    }

    suspend fun syncSectionsToDb(
        session: R2PipeManager.R2Session,
        captureSnapshot: Boolean,
        forceRefresh: Boolean = false
    ): Result<List<Section>> = sectionSyncMutex.withLock {
        val writeRoom = R2PipeManager.activeSessionPipe === session.pipe &&
            (forceRefresh || roomSectionOwner?.get() !== session.pipe)
        if (!writeRoom && !captureSnapshot) return@withLock Result.success(emptyList())
        listIo {
            val index = session.listIndex()
            val table = ProjectListTables.sections
            val cached = if (forceRefresh) {
                index?.access { table.invalidate(it) }
                null
            } else {
                index?.readListCache { table.readAll(it) }
            }
            val rows = cached ?: R2PipeManager.executeStream(session, "iSj", markDirty = false) { stream ->
                val live = ArrayList<SectionRecord>()
                stream.readBinList(::readSectionRow) { live.add(it) }
                index?.access { table.replace(it, live) }
                live
            }.getOrThrow()
            if (writeRoom && R2PipeManager.activeSessionPipe === session.pipe && session.isConnected.get()) {
                database.withTransaction {
                    session.requireActiveListSession()
                    sectionDao.clearAll()
                    if (rows.isNotEmpty()) sectionDao.insertAll(rows.map(SectionRecord::roomRow))
                    session.requireActiveListSession()
                }
                roomSectionOwner = WeakReference(session.pipe)
            }
            if (captureSnapshot) rows.map(SectionRecord::snapshot) else emptyList()
        }
    }

    suspend fun syncSymbolsToDb(
        session: R2PipeManager.R2Session? = R2PipeManager.activeSession(),
        forceRefresh: Boolean = false
    ): Result<Unit> = symbolSyncMutex.withLock {
        val active = session ?: return@withLock Result.failure(IllegalStateException("No active session"))
        syncPagedList(active, "isj", ProjectListTables.symbols, forceRefresh,
            ::readSymbolRow, symbolDao::clearAll, symbolDao::insertAll)
    }

    suspend fun syncImportsToDb(
        session: R2PipeManager.R2Session? = R2PipeManager.activeSession(),
        forceRefresh: Boolean = false
    ): Result<Unit> = importSyncMutex.withLock {
        val active = session ?: return@withLock Result.failure(IllegalStateException("No active session"))
        syncPagedList(active, "iij", ProjectListTables.imports, forceRefresh,
            ::readImportRow, importDao::clearAll, importDao::insertAll)
    }

    suspend fun syncRelocationsToDb(
        session: R2PipeManager.R2Session? = R2PipeManager.activeSession(),
        forceRefresh: Boolean = false
    ): Result<Unit> = relocationSyncMutex.withLock {
        val active = session ?: return@withLock Result.failure(IllegalStateException("No active session"))
        syncPagedList(active, "irj", ProjectListTables.relocations, forceRefresh,
            ::readRelocationRow, relocationDao::clearAll, relocationDao::insertAll)
    }

    private suspend fun <T : Any> syncPagedList(
        session: R2PipeManager.R2Session,
        command: String,
        table: ProjectListTable<T>,
        forceRefresh: Boolean,
        readRow: (JsonReader) -> T,
        clear: suspend () -> Unit,
        insert: suspend (List<T>) -> Unit,
        alsoInvalidate: ProjectListTable<*>? = null
    ): Result<Unit> = listIo {
        session.requireActiveListSession()
        val index = session.listIndex()
        if (index != null) {
            if (forceRefresh) {
                index.access { table.invalidate(it, alsoInvalidate) }
            } else if (restorePagedList(session, index, table, clear, insert)) {
                return@listIo
            }
        }
        session.requireActiveListSession()
        R2PipeManager.executeStream(session, command, markDirty = false) { stream ->
            var publish = index?.access { table.begin(it) } != null
            database.withTransaction {
                session.requireActiveListSession()
                clear()
                val rows = ArrayList<T>(LIST_BATCH_SIZE)
                suspend fun flush() {
                    if (rows.isEmpty()) return
                    currentCoroutineContext().ensureActive()
                    session.requireActiveListSession()
                    insert(rows)
                    if (publish) publish = index?.access { table.append(it, rows) } != null
                    rows.clear()
                }
                stream.readBinList(readRow) { row ->
                    rows.add(row)
                    if (rows.size == LIST_BATCH_SIZE) flush()
                }
                flush()
                session.requireActiveListSession()
            }
            if (publish) index?.access { table.finish(it) }
            Unit
        }.getOrThrow()
    }

    private suspend fun <T : Any> restorePagedList(
        session: R2PipeManager.R2Session,
        index: AnalysisIndex,
        table: ProjectListTable<T>,
        clear: suspend () -> Unit,
        insert: suspend (List<T>) -> Unit
    ): Boolean {
        val first = index.readListCache { table.readPage(it, 0, LIST_BATCH_SIZE) } ?: return false
        return try {
            database.withTransaction {
                session.requireActiveListSession()
                clear()
                var page = first
                while (page.rows.isNotEmpty()) {
                    currentCoroutineContext().ensureActive()
                    session.requireActiveListSession()
                    insert(page.rows)
                    if (page.rows.size < LIST_BATCH_SIZE) break
                    page = index.readListCache { table.readPage(it, page.lastRowId, LIST_BATCH_SIZE) }
                        ?: throw ListCacheUnavailable()
                }
                session.requireActiveListSession()
            }
            true
        } catch (_: ListCacheUnavailable) {
            false
        }
    }

    suspend fun syncFunctionsToDb(
        session: R2PipeManager.R2Session? = R2PipeManager.activeSession(),
        preserveCandidates: Boolean = false,
        forceRefresh: Boolean = false
    ): Result<Unit> = functionSyncMutex.withLock {
        val activeSession = session ?: return@withLock Result.failure(IllegalStateException("No active session"))
        val generation = R2PipeManager.sessionId
        if (!activeSession.isActiveListSession(generation)) return@withLock Result.failure(InactiveListSession())
        val refresh = activeSession.progressiveAnalysis.consumeFullRefresh() || forceRefresh
        val index = activeSession.analysisIndex
        if (index != null && index.directPages && index.access { true } == true &&
            (!refresh || index.reliable || activeSession.replay?.active == true)) {
            if (refresh) index.invalidatePages()
            return@withLock Result.success(Unit)
        }
        // A manual analysis or arbitrary console edit can create functions outside the journal.
        index?.directPages = false
        R2PipeManager.executeStream(activeSession, "aflj", markDirty = false) { inputStream ->
            database.withTransaction {
                activeSession.requireActiveListSession(generation)
                if (roomFunctionOwner?.get() !== activeSession.pipe) {
                    functionDao.clearAll()
                } else if (activeSession.replay?.active != true) {
                    if (preserveCandidates) functionDao.clearAnalyzed() else functionDao.clearAll()
                }
                JsonReader(InputStreamReader(inputStream, "UTF-8")).use { reader ->
                    reader.isLenient = true
                    val buffer = mutableListOf<FunctionEntity>()
                    reader.beginArray()
                    while (reader.hasNext()) {
                        reader.beginObject()
                        var name = ""; var addr = 0L; var size = 0L; var nbbs = 0; var signature = ""
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "name" -> name = reader.nextSafeString()
                                "addr", "offset" -> addr = reader.nextSafeAddr()
                                "size" -> size = reader.nextSafeAddr()
                                "nbbs" -> nbbs = reader.nextSafeInt()
                                "signature" -> signature = reader.nextSafeString()
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        buffer.add(FunctionEntity(addr, name, size, nbbs, signature))
                        if (buffer.size >= 10000) {
                            activeSession.requireActiveListSession(generation)
                            functionDao.insertAll(buffer)
                            buffer.clear()
                        }
                    }
                    reader.endArray()
                    check(reader.peek() == JsonToken.END_DOCUMENT)
                    if (buffer.isNotEmpty()) {
                        activeSession.requireActiveListSession(generation)
                        functionDao.insertAll(buffer)
                    }
                }
                activeSession.requireActiveListSession(generation)
            }
            roomFunctionOwner = WeakReference(activeSession.pipe)
        }
    }

    internal suspend fun insertFunctions(session: R2PipeManager.R2Session, rows: List<FunctionEntity>, candidates: Boolean) {
        val generation = R2PipeManager.sessionId
        if (rows.isEmpty() || !session.isActiveListSession(generation)) return
        session.analysisIndex?.takeIf { it.directPages }?.let {
            it.invalidatePages()
            return
        }
        functionSyncMutex.withLock {
            if (roomFunctionOwner?.get() !== session.pipe) return@withLock
            database.updateActiveFunctionRows({ session.isActiveListSession(generation) }) {
                if (candidates) functionDao.insertCandidates(rows) else functionDao.insertAll(rows)
            }
        }
    }

    internal suspend fun discoverFunctions(
        session: R2PipeManager.R2Session,
        info: BinInfo?,
        virtual: Boolean,
        cacheDir: File,
        insert: suspend (List<FunctionEntity>) -> Unit
    ) {
        if (R2PipeManager.activeSessionPipe !== session.pipe) return
        run {
            val entries = buildList {
                info?.mainAddr?.let {
                    val addr = if (virtual) it.vaddr else it.paddr
                    if (addr != 0L && addr != -1L) add(candidate(addr, "main"))
                }
                info?.entryPoints?.forEachIndexed { i, entry ->
                    val addr = if (virtual) entry.vAddr else entry.pAddr
                    if (addr != -1L) add(candidate(addr, "entry$i"))
                }
            }
            insert(entries)
        }
        // Do not acquire the Room writer while holding the pipe: refresh takes the locks in reverse.
        val spool = File.createTempFile("analysis-symbols-", ".json", cacheDir)
        try {
            val result = R2PipeManager.executeStream(session, "isj", markDirty = false) { stream ->
                spool.outputStream().use { stream.copyTo(it, 65536) }
            }
            if (result.isSuccess) JsonReader(spool.bufferedReader()).use { reader ->
                reader.isLenient = true
                reader.readCandidates(virtual, insert)
            }
        } finally {
            spool.delete()
        }
    }

    suspend fun getFunctions(): Result<List<FunctionInfo>> {
        return r2DataSource.executeJson("aflj").mapCatching { output ->
            if (output.isBlank()) return@mapCatching emptyList()
            val jsonArray = JSONArray(output)
            val list = mutableListOf<FunctionInfo>()
            for (i in 0 until jsonArray.length()) {
                list.add(FunctionInfo.fromJson(jsonArray.getJSONObject(i)))
            }
            list
        }
    }

    suspend fun getEntryPoints(): Result<List<EntryPoint>> {
        return r2DataSource.executeJson("iej").mapCatching { output ->
            if (output.isBlank()) return@mapCatching emptyList()
            val jsonArray = JSONArray(output)
            val list = mutableListOf<EntryPoint>()
            for (i in 0 until jsonArray.length()) {
                list.add(EntryPoint.fromJson(jsonArray.getJSONObject(i)))
            }
            list
        }
    }
}
