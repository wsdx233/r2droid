package top.wsdx233.r2droid.util

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONTokener
import org.radare.r2pipe.kotlin.R2PipeLogger
import org.radare.r2pipe.kotlin.R2PipeSession
import top.wsdx233.r2droid.core.data.model.Xref
import top.wsdx233.r2droid.feature.project.patches.WriteCacheFormat

internal fun parseXrefRows(raw: String): JSONArray {
    val tokenizer = JSONTokener(R2Sanitizer.preserveUnsignedJsonIntegers(raw))
    val rows = JSONArray(tokenizer)
    check(tokenizer.nextClean() == '\u0000') { "Unexpected trailing output in the xref query" }
    return rows
}

/** Only reuse hits from a pipe with the same file, decode configuration and address layout. */
internal fun xrefScanConfiguration(path: String, command: (String) -> String): String {
    val descriptors = parseXrefRows(command("oj"))
    val file = (0 until descriptors.length()).firstNotNullOfOrNull { index ->
        descriptors.getJSONObject(index).takeIf { it.getBoolean("raised") }
    } ?: error("No open binary for reference search")
    val uri = File(file.getString("uri"))
    check(uri.isAbsolute && uri.canonicalPath == File(path).canonicalPath && !file.getBoolean("writable"))
    check(command("e io.cache").trim() == "false")
    val layers = command("wcl").trim()
    if (layers.isNotEmpty()) check(WriteCacheFormat.parseLayers(layers).all { it == 0 })
    return command("e asm.arch;e asm.bits;e cfg.bigendian;e io.va;e io.pcache;e anal.ptrdepth;e anal.stateful;omj").trim().also {
        check(it.isNotEmpty())
    }
}

/** /r in r2 6.2.6 unconditionally writes hits, including retyping existing direct jumps as calls. */
internal suspend fun scanIsolatedXrefs(
    path: String,
    address: Long,
    configuration: String,
    open: (R2PipeLogger) -> R2PipeSession
): List<Xref> = coroutineScope {
    ensureActive()
    val console = R2CommandConsole { _, _ -> }
    open(console).use { pipe ->
        val running = AtomicBoolean(true)
        // Never signal the viewer pipe. This private process can be terminated even with a partial
        // stdout frame, but still finish termination before releasing the viewer's transaction.
        val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (running.get()) pipe.forceClose()
            }
        }
        try {
            ensureActive()
            check(xrefScanConfiguration(path, pipe::cmd) == configuration)
            val hex = R2Sanitizer.formatHexAddress(address)
            val scan = "/r $hex @e:search.in=bin.sections.x,search.from=-1,search.to=-1,search.maxhits=0"
            val stream = object : R2PipeSession by pipe {
                override fun cmd(command: String): String {
                    if (command != scan) return pipe.cmd(command)
                    // Consume the frame without buffering /r's redundant, human-readable hit list.
                    StdioResponseStream(pipe.cmdStream(command)).close()
                    return ""
                }
            }
            console.execute(stream, scan, requireStderr = true).checkedStdout()
            ensureActive()
            val rows = parseXrefRows(console.execute(pipe, "axtj @ $hex", requireStderr = true).checkedStdout())
            List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val from = checkNotNull(R2Sanitizer.toUnsignedLongOrNull(row.get("from")))
                val type = row.getString("type").also { check(it.isNotBlank()) }
                Xref(type, from, address)
            }
        } finally {
            running.set(false)
            watcher.cancel()
        }
    }
}
