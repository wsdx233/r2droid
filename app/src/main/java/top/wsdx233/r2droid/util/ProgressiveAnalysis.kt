package top.wsdx233.r2droid.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.wsdx233.r2droid.core.data.db.FunctionEntity
import top.wsdx233.r2droid.core.data.model.Section
import top.wsdx233.r2droid.feature.project.data.AnalysisIndex
import top.wsdx233.r2droid.feature.project.data.AnalysisRef
import top.wsdx233.r2droid.feature.project.data.EditJournal
import top.wsdx233.r2droid.feature.project.data.FunctionRecord
import top.wsdx233.r2droid.feature.project.data.SessionReplay
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal enum class AnalysisPhase { Waiting, Discovering, Scanning, Analyzing, Restoring, Complete, Failed }

internal data class AnalysisProgress(
    val phase: AnalysisPhase = AnalysisPhase.Waiting,
    val scannedBytes: Long = 0,
    val totalBytes: Long = 0,
    val analyzed: Int = 0,
    val pending: Int = 0,
    val references: Long = 0,
    val paused: Boolean = false,
    val accelerated: Boolean = false,
    val throttled: Boolean = false,
    val restored: Int = 0,
    val toRestore: Int = 0,
    val completionDismissed: Boolean = false
)

internal class ProgressiveAnalysis(
    private val transaction: suspend (((String) -> String) -> Unit) -> Result<Unit>
) {
    companion object {
        const val LEVEL = "progressive"
        fun localFunctionCommand(hex: String) = "af @ $hex @e:anal.depth=1"
    }

    enum class Status { Pending, Running, Complete, Failed }

    @Volatile var enabled = false
    private val full = MutableStateFlow(Status.Pending)
    val status = full.asStateFlow()
    private val refreshAfterFull = AtomicBoolean()
    private val state = MutableStateFlow(AnalysisProgress())
    val progress = state.asStateFlow()
    private val changes = MutableStateFlow(0L)
    val functionChanges = changes.asStateFlow()
    private val interrupts = AtomicLong()
    private val worker = Mutex()
    private val pending get() = enabled && full.value != Status.Complete && full.value != Status.Running
    val needsXrefScan get() = pending && state.value.phase != AnalysisPhase.Complete
    val interruptEpoch get() = interrupts.get()
    private val candidates = LinkedHashSet<Long>()
    private val attempted = HashSet<Long>()
    private val changed = LinkedHashMap<Long, FunctionEntity>()
    private val priority = LinkedHashSet<Long>()
    @Volatile private var lastTouch = 0L
    private var chunk = 16384L
    private var initialized = false
    private var discovered = false
    @Volatile private var cursor = 0L
    @Volatile private var layout = ""
    @Volatile var replay: SessionReplay? = null
    @Volatile var index: AnalysisIndex? = null
    fun startReplay(value: SessionReplay) {
        replay = value
        if (value.active) publish(AnalysisPhase.Restoring)
    }

    suspend fun restoreAddress(address: Long) {
        if (replay?.active == true) transaction { run -> replay?.ensureFunction(address, run) }
    }
    @Volatile private var deleted = emptySet<Long>()

    fun carryProgress(destination: AnalysisIndex) {
        if (layout.isEmpty()) return
        destination.configure(layout)
        // PS includes the confirmed functions, but not call targets waiting for analysis. Commit
        // these even if the worker is paused or the session is closed immediately after saving.
        synchronized(candidates) {
            destination.checkpoint(emptyList(), candidates.map(::candidate), cursor)
        }
    }

    fun interrupt() {
        interrupts.incrementAndGet()
        if (full.value != Status.Running) setPaused(true)
    }
    fun dismissCompletion() = state.update {
        if (it.phase == AnalysisPhase.Complete && it.restored >= it.toRestore && it.pending == 0)
            it.copy(completionDismissed = true) else it
    }
    fun setPaused(value: Boolean) = state.update { it.copy(paused = value) }
    fun setAccelerated(value: Boolean) = state.update { it.copy(accelerated = value) }
    fun retry() = state.update { it.copy(phase = AnalysisPhase.Waiting, paused = false) }
    fun interact() { lastTouch = System.nanoTime() }
    fun prioritize(address: Long) {
        interact()
        synchronized(priority) {
            priority.add(address)
            if (priority.size > 64) priority.remove(priority.first())
        }
    }

    private fun publish(phase: AnalysisPhase) = state.update {
        it.copy(phase = phase, pending = candidates.size, scannedBytes = cursor,
            restored = replay?.restored ?: 0, toRestore = replay?.total ?: 0,
            completionDismissed = phase == AnalysisPhase.Complete && it.completionDismissed)
    }

    private fun record(result: FunctionRecord, calls: List<Long>, foreground: Boolean) {
        synchronized(changed) { changed[result.row.addr] = result.row }
        if (foreground) {
            synchronized(priority) { priority.addAll(calls.take(32)) }
            changes.update { it + 1 }
        }
    }

    fun drainChanges(): List<FunctionEntity> = synchronized(changed) {
        changed.values.toList().also { changed.clear() }
    }

    // If the UI switched pipes during a full pass, the first load on return still refreshes.
    fun consumeFullRefresh(): Boolean = refreshAfterFull.getAndSet(false)

    // af, the detail read and its checkpoint share one pipe admission. No user rename can be
    // overwritten between an existence check and af. On cancellation retry the uncommitted item.
    private fun analyze(address: Long, run: (String) -> String, foreground: Boolean): FunctionRecord? {
        if (address in deleted || (foreground && index?.let { EditJournal.isFunctionDeleted(it, address) } == true)) return null
        val hex = R2Sanitizer.formatHexAddress(address)
        val before = run("afij @ $hex").trim()
        if (before != "[]" && before.isNotEmpty()) return null
        run(localFunctionCommand(hex))
        return captureFunction(hex, run, foreground)
    }

    private fun captureFunction(hex: String, run: (String) -> String, foreground: Boolean): FunctionRecord? {
        val json = R2Sanitizer.parseJsonArray(run("afij @ $hex")).optJSONObject(0) ?: return null
        val start = R2Sanitizer.toUnsignedLongOrNull(json.opt("addr") ?: json.opt("offset")) ?: return null
        val row = FunctionEntity(start, json.optString("name"), json.optLong("size"), json.optInt("nbbs"), json.optString("signature"))
        val body = if (index != null || foreground) functionScript(R2Sanitizer.formatHexAddress(start), run) else ""
        if (body.isBlank()) index?.requireFullSave()
        val result = FunctionRecord(row, body)
        val calls = if (foreground) body.lineSequence().mapNotNull { AnalysisRef.parse(it) }
            .filter { it.kind == "axC" }.map { it.target }.take(32).toList() else emptyList()
        record(result, calls, foreground)
        return result
    }

    // r2 6.2.6 emits both JUMP and NULL as 'ax in afi*. Only consult the typed list when
    // necessary, and only replace validated address pairs, never execute text from JSON.
    private fun functionScript(hex: String, run: (String) -> String): String {
        val body = run("afi* @ $hex")
        if (!body.contains("'ax ") || index == null) return body
        val refs = R2Sanitizer.parseJsonArray(run("axffj @ $hex"))
        val jumps = HashSet<AnalysisRef>()
        for (i in 0 until refs.length()) {
            val ref = refs.getJSONObject(i)
            if (ref.optString("type") != "JUMP") continue
            val target = ref.optUnsignedLongOrNull("ref") ?: continue
            val source = ref.optUnsignedLongOrNull("at") ?: continue
            jumps.add(AnalysisRef("ax", target, source))
        }
        if (jumps.isEmpty()) return body
        return body.lineSequence().joinToString("\n") { line ->
            if (line.startsWith("'ax ") && AnalysisRef.parse(line)?.let(jumps::contains) == true) "'axj" + line.drop(3) else line
        }
    }

    // Even at anal.depth=1, af can create additional functions (notably tail calls). Count
    // once per batch and only enumerate addresses on a discrepancy. Keep the entire delta
    // under the pipe lock, including finished work when a pause interrupts the batch.
    private fun analyzeBatch(
        batch: List<Long>, run: (String) -> String, foreground: Boolean, epoch: Long, done: MutableList<Long>
    ): Int {
        val db = index
        val count = if (db != null) run("aflc").trim().toIntOrNull() else null
        val records = mutableListOf<FunctionRecord>()
        val start = System.nanoTime()
        for (address in batch) {
            if (epoch != interrupts.get() || !pending || (!foreground && state.value.paused)) break
            analyze(address, run, foreground)?.let(records::add)
            done.add(address)
            if (System.nanoTime() - start > 35_000_000L) break
        }
        if (db != null && done.isNotEmpty()) {
            val after = run("aflc").trim().toIntOrNull()
            if (count == null || after == null) {
                db.requireFullSave()
            } else if (after - count != records.size) {
                val entries = run("aflq").lineSequence().mapNotNull { it.trim().removePrefix("0x").toULongOrNull(16)?.toLong() }
                    .toMutableSet()
                records.forEach { entries.remove(it.row.addr) }
                db.unindexedEntries(entries)?.forEach { addr ->
                    val extra = captureFunction(R2Sanitizer.formatHexAddress(addr), run, false)
                    if (extra?.row?.addr == addr) records.add(extra)
                }
                if (after - count != records.size) db.requireFullSave()
            }
            db.commitFunctions(records.filter { it.body.isNotBlank() }, done)
        }
        return records.size
    }

    suspend fun ensureFunction(address: Long) {
        if (!pending && replay?.active != true) return
        prioritize(address)
        val epoch = interrupts.get()
        transaction { run ->
            replay?.ensureFunction(address, run)
            if (pending) {
                val added = analyzeBatch(listOf(address), run, true, epoch, mutableListOf())
                if (added != 0) state.update { it.copy(analyzed = it.analyzed + added) }
            }
        }
    }

    private data class Range(val base: Long, val size: Long) {
        operator fun contains(address: Long) = (address - base).toULong() < size.toULong()
    }

    private fun enqueue(rows: List<FunctionEntity>, ranges: List<Range>): List<FunctionEntity> = synchronized(candidates) {
        rows.filter { row ->
            row.addr !in attempted && ranges.any { row.addr in it } && candidates.add(row.addr)
        }
    }

    private suspend fun awaitSlot(throttled: () -> Boolean) {
        state.first { !it.paused && it.phase != AnalysisPhase.Failed }
        while (System.nanoTime() - lastTouch in 1..100_000_000L) delay(60)
        val hot = throttled()
        if (state.value.throttled != hot) state.update { it.copy(throttled = hot) }
        val busy = System.nanoTime() - lastTouch < 170_000_000L
        delay(when {
            hot -> 250L
            busy -> 80L
            replay?.active == true -> 1L
            state.value.accelerated -> 1L
            else -> 8L
        })
    }

    // Can start immediately, before section enumeration or any Room list has completed.
    suspend fun restorePending(available: () -> Boolean, throttled: () -> Boolean) = worker.withLock {
        drainReplay(available, throttled)
        if (available() && (!enabled || full.value == Status.Complete) && replay?.active != true) {
            publish(AnalysisPhase.Complete)
        }
    }

    private suspend fun drainReplay(available: () -> Boolean, throttled: () -> Boolean) {
        while (available() && replay?.active == true) {
            awaitSlot(throttled)
            if (!available() || state.value.paused) continue
            try {
                transaction { run ->
                    if (available() && !state.value.paused && System.nanoTime() - lastTouch >= 100_000_000L) {
                        replay?.backgroundStep(run, state.value.accelerated, state.value.throttled)
                    }
                }.getOrThrow()
                publish(if (replay?.active == true) AnalysisPhase.Restoring else AnalysisPhase.Waiting)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!available()) return
                android.util.Log.w("AutoAnalysis", "Background restore stopped", e)
                publish(AnalysisPhase.Failed)
            }
        }
    }

    /** A single consumer per pipe. A switch cancels only the consumer, not the work queue. */
    suspend fun work(
        sections: List<Section>,
        available: () -> Boolean,
        throttled: () -> Boolean,
        discover: suspend (Boolean, suspend (List<FunctionEntity>) -> Unit) -> Unit,
        insert: suspend (List<FunctionEntity>) -> Unit
    ) = worker.withLock {
        drainReplay(available, throttled)
        while (available() && pending) {
            try {
                awaitSlot(throttled)
                if (!available() || state.value.paused) continue
                if (!pending) break
                var virtual = false
                transaction { run -> virtual = when (run("e io.va").trim()) {
                    "true", "1" -> true
                    "false", "0" -> false
                    else -> error("Unknown address mode")
                } }.getOrThrow()
                val ranges = sections.mapNotNull { section ->
                    val base = if (virtual) section.vAddr else section.pAddr
                    if ('x' in section.perm && section.size > 0 && base.toULong() + section.size.toULong() > base.toULong())
                        Range(base, section.size) else null
                }
                val total = ranges.sumOf { it.size }
                layout = "$virtual:${ranges.joinToString()}"
                if (!initialized) {
                    val db = index
                    deleted = db?.let { EditJournal.functionOverrides(it).filterValues { edit -> edit.deleted }.keys }.orEmpty()
                    cursor = db?.configure(layout)?.takeIf { it in 0..total } ?: 0L
                    discovered = db?.value("discovered") == "1"
                    var after = 0L
                    var count = 0
                    while (db != null) {
                        val rows = db.rows(after, 2048) ?: break
                        if (rows.isEmpty()) break
                        for ((id, row, tried) in rows) {
                            after = id
                            if (row.nbbs >= 0 || tried) attempted.add(row.addr)
                            else synchronized(candidates) { candidates.add(row.addr) }
                            if (row.nbbs >= 0) count++
                        }
                    }
                    val refs = db?.countRefs() ?: 0L
                    state.update { it.copy(totalBytes = total, analyzed = count, references = refs) }
                    initialized = true
                }
                if (!discovered && ranges.isNotEmpty()) {
                    publish(AnalysisPhase.Discovering)
                    discover(virtual) { rows ->
                        val added = enqueue(rows, ranges)
                        index?.discover(added)
                        if (added.isNotEmpty()) insert(added)
                    }
                    discovered = true
                    index?.markDiscovered()
                }
                var slice = 0
                while (available() && pending && (cursor < total || candidates.isNotEmpty())) {
                    awaitSlot(throttled)
                    if (state.value.paused || !pending || !available()) continue
                    val epoch = interrupts.get()
                    val urgent = synchronized(priority) {
                        priority.lastOrNull { it in candidates }?.also { priority.remove(it) }
                    }
                    if (cursor < total && urgent == null && (candidates.isEmpty() || slice++ % 3 == 1)) {
                        publish(AnalysisPhase.Scanning)
                        val rows = scan(ranges, epoch)
                        if (rows.isNotEmpty()) insert(rows)
                    } else {
                        publish(AnalysisPhase.Analyzing)
                        val batch = if (urgent != null) listOf(urgent) else candidates.take(if (state.value.accelerated) 24 else 8)
                        val done = mutableListOf<Long>()
                        var added = 0
                        transaction { run ->
                            added = analyzeBatch(batch, run, false, epoch, done)
                        }.getOrThrow()
                        if (epoch == interrupts.get()) {
                            attempted.addAll(done)
                            synchronized(candidates) { for (address in done) candidates.remove(address) }
                        }
                        if (added != 0) {
                            state.update { it.copy(analyzed = it.analyzed + added) }
                            changes.update { it + 1 }
                        }
                    }
                }
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!available()) return@withLock
                android.util.Log.w("AutoAnalysis", "Analysis stopped at byte $cursor", e)
                publish(AnalysisPhase.Failed)
            }
        }
        if (available() && !state.value.paused && full.value != Status.Running) publish(AnalysisPhase.Complete)
    }

    private fun candidate(address: Long) = FunctionEntity(address, "fcn.${address.toULong().toString(16)}", 0, -1, "")

    private suspend fun scan(ranges: List<Range>, epoch: Long): List<FunctionEntity> {
        var offset = cursor
        val range = ranges.first { if (offset < it.size) true else { offset -= it.size; false } }
        val size = minOf(chunk, range.size - offset)
        val address = R2Sanitizer.formatHexAddress(range.base + offset)
        val refs = ArrayList<AnalysisRef>()
        var added = emptyList<FunctionEntity>()
        val start = System.nanoTime()
        transaction { run ->
            val output = run("aar* $size @ $address @e:anal.strings=false")
            output.lineSequence().mapNotNull(AnalysisRef::parse).filterTo(refs) { (it.source - range.base - offset).toULong() < size.toULong() }
            // Both discovery and native xrefs come from this one scan. Never evaluate raw aar* output.
            for (group in refs.chunked(64)) {
                if (epoch != interrupts.get()) return@transaction
                run(group.joinToString(";") { it.command() })
            }
            if (epoch != interrupts.get()) return@transaction
            // A save can take the pipe as soon as this block returns. Publish the edges and
            // scan position together before it can checkpoint or replace the index.
            added = enqueue(refs.filter { it.kind == "axC" }.map { candidate(it.target) }, ranges)
            cursor += size
            index?.checkpoint(refs, added, cursor)
            state.update { it.copy(references = it.references + refs.size) }
        }.getOrThrow()
        if (epoch != interrupts.get()) return added
        val elapsed = System.nanoTime() - start
        val target = if (state.value.accelerated) 90_000_000L else 35_000_000L
        if (elapsed > target) chunk = maxOf(1024L, chunk / 2)
        else if (elapsed < target / 2) chunk = minOf(65536L, chunk * 2)
        return added
    }

    suspend fun runFull(onFinished: () -> Unit = {}, analyze: suspend () -> Unit) {
        val previous = full.value
        if (!enabled || previous == Status.Running || previous == Status.Complete ||
            !full.compareAndSet(previous, Status.Running)) return
        val epoch = interrupts.get()
        var completed = false
        try {
            analyze()
            currentCoroutineContext().ensureActive()
            completed = interrupts.get() == epoch
            if (completed) {
                state.update { it.copy(phase = AnalysisPhase.Complete, paused = false, pending = 0,
                    restored = it.toRestore, completionDismissed = false) }
            }
        } finally {
            // A full refresh supersedes deltas from before the full pass. Later batches still
            // publish ordinary deltas, even when the full pass failed or was canceled.
            synchronized(changed) { changed.clear() }
            refreshAfterFull.set(true)
            full.value = if (completed) Status.Complete else Status.Failed
            onFinished()
        }
    }
}
