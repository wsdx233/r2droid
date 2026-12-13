package top.wsdx233.r2droid.feature.project.data

import android.database.sqlite.SQLiteDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.wsdx233.r2droid.util.R2PipeManager
import top.wsdx233.r2droid.util.ProgressiveAnalysis
import top.wsdx233.r2droid.util.R2Sanitizer

/** One cursor per pipe. Every method issuing commands runs inside its session's mutex. */
internal class SessionReplay(
    private val index: AnalysisIndex,
    val nativeRefs: Boolean,
    scriptBase: Boolean = false,
    private val replayScript: ((File) -> String)? = null
) {
    var nativeFunctions = 0
        private set
    private val lastFunction = index.maximumRow("functions", "blocks>=0")
    private val lastReference = index.maximumRow("xrefs", "1")
    private val savedThrough = if (nativeRefs || scriptBase) index.maximumRow("functions", "saved=1") else 0L
    private var functionCursor = if (scriptBase) savedThrough else 0L
    private var referenceCursor = when {
        scriptBase -> index.value("scriptRefs").toLongOrNull() ?: 0L
        nativeRefs -> index.value("snapshotRefs").toLongOrNull() ?: 0L
        else -> 0L
    }
    private val ahead = HashSet<Long>()
    private val scratch = File(index.directory, "batch.r2")
    private val binaryBatch = File(index.directory, "batch.prj")
    private var useNative = nativeRefs
    private var batchSize = 24
    private var delivered = false
    var onComplete: (() -> Unit)? = null
    // Only edits predating this pipe need replay. Live edits were applied after materialization.
    private val edited = index.access<Set<Long>> { db ->
        db.rawQuery("SELECT DISTINCT function_addr FROM edit_journal WHERE function_addr IS NOT NULL${index.editFilter}", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getLong(0)) }
        }
    } ?: error("Cannot read project edits")
    val total = index.access { db ->
        db.compileStatement("SELECT (SELECT count(*) FROM functions WHERE blocks>=0 AND rowid>$functionCursor) + (SELECT count(*) FROM xrefs WHERE rowid>$referenceCursor)")
            .use { it.simpleQueryForLong().toInt() }
    } ?: error("Missing restore index")
    @Volatile var restored = 0
        private set
    val active get() = restored < total
    val referencesComplete get() = referenceCursor >= lastReference
    init { check(index.value("identity").isNotEmpty()) }

    fun restoreNewEdits(command: (String) -> String) {
        val newEntries = index.access { db ->
            db.rawQuery("""SELECT DISTINCT function_addr FROM edit_journal
                WHERE function_addr IS NOT NULL${index.editFilter} AND NOT EXISTS
                (SELECT 1 FROM functions WHERE addr=function_addr AND blocks>=0)""", null).use { c ->
                buildList<Long> { while (c.moveToNext()) add(c.getLong(0)) }
            }
        } ?: error("Cannot read project edits")
        for (address in newEntries) {
            if (!index.savedOnly && EditJournal.isFunctionDeleted(index, address)) continue
            command(ProgressiveAnalysis.localFunctionCommand(R2Sanitizer.formatHexAddress(address)))
            EditJournal.replayFunction(index, address, command)
        }
    }

    private data class UnitOfWork(val id: Long, val addr: Long, val body: String, val jump: AnalysisRef? = null)

    // In 6.2.6 even an explicit axj command creates a NULL ref. Merge just these typed
    // edges via the data-only project format, also for checkpoints without a base image.
    private fun loadJumps(jumps: Sequence<AnalysisRef>, command: (String) -> String): Boolean {
        if (replayScript != null) return false // A sandboxed HTTP server cannot open local images.
        val image = ReplayImage()
        for (ref in jumps) if (!image.addJump(ref.source, ref.target)) return false
        if (image.empty || !command("prj?").contains("prj load")) return false
        image.write(binaryBatch)
        return ReplayImage.load(binaryBatch, command)
    }

    fun materializeReferences(refs: List<AnalysisRef>, command: (String) -> String) {
        val loaded = refs.any { it.kind == "axj" } && loadJumps(refs.asSequence().filter { it.kind == "axj" }, command)
        val remaining = if (loaded) refs.filterNot { it.kind == "axj" } else refs
        if (remaining.isNotEmpty()) command(remaining.joinToString(";") { it.command() })
    }

    private fun execute(rows: List<UnitOfWork>, command: (String) -> String, functions: Boolean) {
        if (rows.isEmpty()) return
        val remaining = if (functions && useNative) {
            val image = ReplayImage()
            val others = rows.filterNot { image.addFunction(it.addr, it.body, it.id <= savedThrough) }
            if (image.empty) rows else {
                val written = try { image.write(binaryBatch); true } catch (_: java.io.IOException) { false }
                if (written && ReplayImage.load(binaryBatch, command)) {
                    nativeFunctions += rows.size - others.size
                    others
                } else {
                    useNative = false
                    rows
                }
            }
        } else if (!functions && rows.any { it.jump != null } && loadJumps(rows.asSequence().mapNotNull { it.jump }, command)) {
            rows.filter { it.jump == null }
        } else rows
        if (remaining.isNotEmpty()) {
            scratch.bufferedWriter().use { out ->
                if (functions) out.appendLine("fs+functions")
                for (row in remaining) {
                    if (functions && nativeRefs && row.id <= savedThrough) {
                        // Replaying afi*'s lossy ax commands would overwrite the loaded types.
                        for (line in row.body.lineSequence()) if (AnalysisRef.parse(line) == null) out.appendLine(line)
                    } else out.appendLine(row.body)
                }
                if (functions) out.appendLine("fs-")
                out.appendLine("?e R2DROID_BATCH_END")
            }
            val result = replayScript?.invoke(scratch) ?: command("'. ${scratch.absolutePath}")
            check(result.trimEnd().endsWith("R2DROID_BATCH_END")) { "Incomplete analysis replay" }
        }
        if (functions && edited.isNotEmpty()) rows.forEach {
            if (it.addr in edited) EditJournal.replayFunction(index, it.addr, command)
        }
        restored += rows.size
        if (!active && !delivered) {
            delivered = true
            onComplete?.invoke()
        }
    }

    fun ensureFunction(address: Long, command: (String) -> String) {
        if (functionCursor >= lastFunction) return
        val rows = index.access { db ->
            val key = address.toString()
            val owners = mutableSetOf(address)
            db.rawQuery("SELECT owner FROM basic_blocks WHERE start<=? AND CAST(? AS INTEGER)-start<size ORDER BY start DESC LIMIT 1",
                arrayOf(key, key)).use { if (it.moveToFirst()) owners.add(it.getLong(0)) }
            val primary = owners.mapNotNull { find(db, it) }
            val targets = primary.asSequence().flatMap { it.body.lineSequence() }
                .filter { it.startsWith("'axC ") }.mapNotNull { AnalysisRef.parse(it)?.target }
                .filterNot(owners::contains).distinct().take(16)
            primary + targets.mapNotNull { find(db, it) }
        } ?: error("Stale analysis index")
        execute(rows, command, true)
        rows.forEach { ahead.add(it.id) }
    }

    /** Budget time in the pipe, not the queueing delay of a busy foreground command. */
    fun backgroundStep(command: (String) -> String, accelerated: Boolean, throttled: Boolean) {
        val budget = if (accelerated) 55_000_000L else 18_000_000L
        val max = if (accelerated) 256 else 128
        val start = System.nanoTime()
        step(command, if (throttled) 8 else batchSize.coerceAtMost(max))
        val elapsed = System.nanoTime() - start
        if (!throttled) batchSize = when {
            elapsed > budget -> (batchSize / 2).coerceAtLeast(1)
            elapsed < budget / 2 -> (batchSize * 2).coerceAtMost(max)
            else -> batchSize
        }
    }

    private fun find(db: SQLiteDatabase, address: Long): UnitOfWork? =
        db.rawQuery("SELECT rowid,addr,body FROM functions WHERE addr=? AND blocks>=0 AND rowid>? AND rowid<=?",
            arrayOf(address.toString(), functionCursor.toString(), lastFunction.toString())).use { c ->
            if (c.moveToFirst() && c.getLong(0) !in ahead) UnitOfWork(c.getLong(0), c.getLong(1), c.getString(2)) else null
        }

    fun step(command: (String) -> String, limit: Int = 16) {
        if (!active) return
        if (functionCursor < lastFunction) {
            var end = functionCursor
            val rows = index.access { db ->
                db.rawQuery("SELECT rowid,addr,body FROM functions WHERE blocks>=0 AND rowid>? AND rowid<=? ORDER BY rowid LIMIT $limit",
                    arrayOf(functionCursor.toString(), lastFunction.toString())).use { c ->
                    buildList<UnitOfWork> {
                        var chars = 0
                        while (chars < 128 * 1024 && c.moveToNext()) {
                            end = c.getLong(0)
                            if (end !in ahead) {
                                val body = c.getString(2)
                                add(UnitOfWork(end, c.getLong(1), body))
                                chars += body.length
                            }
                        }
                    }
                }
            } ?: error("Stale analysis index")
            check(end > functionCursor)
            execute(rows, command, true)
            if (ahead.isNotEmpty()) ahead.removeAll { it <= end }
            functionCursor = end
        } else {
            val rows = index.access { db ->
                db.rawQuery("SELECT rowid,kind,dst,src FROM xrefs WHERE rowid>? AND rowid<=? ORDER BY rowid LIMIT ${minOf(1024, limit * 16)}",
                    arrayOf(referenceCursor.toString(), lastReference.toString())).use { c ->
                    buildList<UnitOfWork> {
                        while (c.moveToNext()) {
                            val ref = AnalysisRef(c.getString(1), c.getLong(2), c.getLong(3))
                            add(UnitOfWork(c.getLong(0), ref.source, ref.command(), ref.takeIf { it.kind == "axj" }))
                        }
                    }
                }
            } ?: error("Stale analysis index")
            check(rows.isNotEmpty())
            execute(rows, command, false)
            referenceCursor = rows.last().id
        }
    }

    fun mergeCheckpoint(command: (String) -> String) {
        EditJournal.replayGlobal(index, command)
        restoreNewEdits(command)
        for (addr in edited) {
            val saved = index.access { db ->
                db.rawQuery("SELECT 1 FROM functions WHERE saved=1 AND addr=?", arrayOf(addr.toString())).use { it.moveToFirst() }
            } ?: error("Stale project checkpoint")
            if (saved) EditJournal.replayFunction(index, addr, command)
        }
        finish(command)
    }

    // Saving or running a whole-program operation on a partial pipe would silently drop data.
    fun finish(command: (String) -> String) {
        while (active) step(command, 128)
    }
}

internal fun AnalysisIndex.maximumRow(table: String, condition: String): Long = access { db ->
    db.compileStatement("SELECT coalesce(max(rowid),0) FROM $table WHERE $condition").use { it.simpleQueryForLong() }
} ?: error("Missing restore index")

/** Materialize just the requested edges so the existing rich xref renderer still supplies opcodes. */
internal suspend fun prepareIndexedReferences(address: Long) {
    val session = R2PipeManager.activeSession() ?: return
    val replay = session.replay ?: return
    if (!replay.active || replay.nativeRefs && replay.referencesComplete) return
    val index = session.analysisIndex ?: return
    withContext(Dispatchers.IO) {
        val rows = index.references(address)
        var offset = 0
        while (offset < rows.size && session.replay?.active == true && session.analysisIndex === index) {
            val end = minOf(rows.size, offset + 64)
            val group = rows.subList(offset, end)
            if (R2PipeManager.analysisTransaction(session) { replay.materializeReferences(group, it) }.isFailure) return@withContext
            offset = end
        }
    }
}
