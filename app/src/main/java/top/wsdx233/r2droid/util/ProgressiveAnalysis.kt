package top.wsdx233.r2droid.util

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.wsdx233.r2droid.core.data.model.Section

/** One instance per live pipe. The r2 function database itself is the function cache. */
internal class ProgressiveAnalysis(
    private val execute: suspend (command: String, markDirty: Boolean) -> Result<String>
) {
    companion object {
        const val LEVEL = "progressive"
        fun localFunctionCommand(hex: String) = "af @ $hex @e:anal.depth=1"
        private const val CHUNK = 64L * 1024
    }

    enum class Status { Pending, Running, Complete, Failed }

    @Volatile var enabled = false
    private val full = MutableStateFlow(Status.Pending)
    val status = full.asStateFlow()
    private val changes = MutableStateFlow(0L)
    val functionChanges = changes.asStateFlow()
    private val functions = Mutex()
    private val references = Mutex()
    private var sectionIndex = 0
    private var consumed = 0L
    @Volatile private var scanned = false
    @Volatile private var interrupts = 0L
    private val pending get() = enabled && full.value != Status.Complete && full.value != Status.Running
    val needsReferences get() = pending && !scanned

    // SIGINT can return ordinary stdout from an incomplete analysis.
    fun interrupt() { interrupts++ }

    suspend fun ensureFunction(address: Long) {
        if (!pending) return
        functions.withLock {
            if (!pending) return
            val hex = R2Sanitizer.formatHexAddress(address)
            val info = execute("afij @ $hex", false).getOrNull()?.trim() ?: return
            if (info.isNotEmpty() && info != "[]") return
            // Plain af can recursively walk the entire call graph. Override only for this command.
            if (pending && execute(localFunctionCommand(hex), true).isSuccess) {
                changes.update { it + 1 }
            }
        }
    }

    private fun Section.executableBase(virtual: Boolean): Long? {
        val base = if (virtual) vAddr else pAddr
        if ('x' !in perm || size <= 0 || base.toULong() + size.toULong() <= base.toULong()) return null
        return base
    }

    // aar* prints references without adding them to r2. Only request direct CALL rows for this block.
    suspend fun scanCallTargets(sections: List<Section>, virtual: Boolean, publish: suspend (String) -> Unit) {
        val startInterrupts = interrupts
        for (section in sections) {
            val base = section.executableBase(virtual) ?: continue
            var offset = 0L
            while (offset < section.size) {
                if (!pending || interrupts != startInterrupts) return
                val size = minOf(CHUNK / 2, section.size - offset)
                val address = R2Sanitizer.formatHexAddress(base + offset)
                val output = execute("aar* $size @ $address @e:anal.strings=false~^axC", false).getOrNull() ?: return
                if (!pending || interrupts != startInterrupts) return
                if (output.isNotBlank()) publish(output)
                offset += size
                delay(5)
            }
        }
    }

    /** Each chunk releases the pipe mutex. A foreground request can join an ongoing scan. */
    suspend fun scanReferences(sections: List<Section>?, background: Boolean = false) {
        if (!needsReferences) return
        references.withLock {
            if (!needsReferences) return
            val startInterrupts = interrupts
            if (sections.isNullOrEmpty() || sections.none { 'x' in it.perm && it.size > 0 }) {
                // No bounded executable ranges (e.g. raw input): never run unbounded aar at startup.
                if (!background) scanned = execute("aar", false).isSuccess && interrupts == startInterrupts
                return
            }
            val virtual = when (execute("e io.va", false).getOrNull()?.trim()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> return
            }
            while (sectionIndex < sections.size) {
                val section = sections[sectionIndex]
                val base = section.executableBase(virtual)
                if (base != null) {
                    while (consumed < section.size) {
                        if (!pending || interrupts != startInterrupts) return
                        val size = minOf(CHUNK, section.size - consumed)
                        val start = R2Sanitizer.formatHexAddress(base + consumed)
                        if (execute("aar $size @ $start", false).isFailure || interrupts != startInterrupts) return
                        consumed += size
                        if (background) delay(5)
                    }
                }
                sectionIndex++
                consumed = 0
            }
            scanned = true
        }
    }

    suspend fun runFull(analyze: suspend () -> Unit) {
        val previous = full.value
        if (!enabled || previous == Status.Running || previous == Status.Complete ||
            !full.compareAndSet(previous, Status.Running)) return
        val startInterrupts = interrupts
        try {
            analyze()
            if (interrupts == startInterrupts) full.value = Status.Complete
        } finally {
            full.compareAndSet(Status.Running, Status.Failed)
            // Interrupted runs may also have added functions.
            changes.update { it + 1 }
        }
    }
}
