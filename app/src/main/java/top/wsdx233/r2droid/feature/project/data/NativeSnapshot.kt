package top.wsdx233.r2droid.feature.project.data

import java.io.DataInput
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.Channels
import java.util.UUID

/** Optional xref acceleration. The matching project script remains the source of truth. */
internal object NativeSnapshot {
    // radare2 libr/core/p/newprj/{newprj.h,format.inc.c}. Only its v6 xref layout is audited.
    private const val MAGIC = 0x4a525052
    private const val VERSION = 6
    private const val MODS = 6
    private const val STRINGS = 7
    private const val XREFS = 11
    private const val ENTRY_HEADER_BYTES = 8
    private const val MODULE_BYTES = 44
    private const val MODULE_VMIN_OFFSET = 24
    private const val XREF_BYTES = 28
    private const val ABSOLUTE = -1
    private const val INVALID_ADDRESS = -1L
    private const val SAVED = "r2droid_native_snapshot_saved"
    private val safePath = Regex("/[a-zA-Z0-9_./-]+")

    fun save(file: File, command: (String) -> String): Boolean {
        val target = fileOrNull { file.canonicalFile } ?: return false
        val parent = target.parentFile ?: return false
        val workspace = File(parent, ".snapshot-${UUID.randomUUID()}")
        val raw = File(workspace, "raw.rprj")
        val compact = File(workspace, "xref.rprj")
        val path = raw.path.takeIf(safePath::matches) ?: return false
        val count = xrefCount(command("axlc"))?.takeIf { it > 0 } ?: return false
        if (!hasProjectPlugin(command) || !workspace.mkdir()) return false
        try {
            // The output path does not exist, so prj cannot prompt to overwrite it.
            if (command("prj save $path && ?e $SAVED").trim() != SAVED) return false
            return fileOrNull { extractXrefs(raw, compact, count) && compact.renameTo(target) } == true
        } finally {
            raw.delete()
            compact.delete()
            workspace.delete()
        }
    }

    /** Replace startup xrefs after restoring maps on a fresh pipe. On a partial load, the
     * caller replays the saved xrefs from the project index. */
    fun load(file: File, command: (String) -> String): Boolean {
        val source = fileOrNull { file.canonicalFile } ?: return false
        val path = source.path.takeIf(safePath::matches) ?: return false
        if (!source.isFile) return false
        val count = fileOrNull { compactXrefCount(source) } ?: return false
        if (!hasProjectPlugin(command)) return false
        // Opening an ELF can already create relocation refs. Clear them so the count checks
        // this snapshot alone, not the union of its refs with the ones created at startup.
        if (xrefCount(command("ax-*;prj load $path && axlc")) == count) return true
        command("ax-*") // Discard any partial merge before replaying the saved refs.
        return false
    }

    private fun hasProjectPlugin(command: (String) -> String): Boolean {
        val help = command("prj?")
        return help.contains("prj save") && help.contains("prj load")
    }

    private fun xrefCount(output: String): Long? = output.trim().toLongOrNull()

    private inline fun <T> fileOrNull(read: () -> T): T? = try {
        read()
    } catch (_: IOException) {
        null
    }

    private data class Entry(val type: Int, val offset: Long, val bytes: Long) {
        val end: Long get() = offset + bytes
    }

    private fun RandomAccessFile.readEntry(length: Long): Entry? {
        if (length - filePointer < ENTRY_HEADER_BYTES) return null
        val bytes = readUnsignedLeInt() - ENTRY_HEADER_BYTES
        val type = readLeInt()
        val offset = filePointer
        if (bytes !in 0..(length - offset)) return null
        return Entry(type, offset, bytes)
    }

    private fun extractXrefs(raw: File, compact: File, count: Long): Boolean =
        RandomAccessFile(raw, "r").use { input ->
            if (!input.readHeader()) return false
            val length = input.length()
            var xrefs: Entry? = null
            var modules: Entry? = null
            var strings: Entry? = null
            while (input.filePointer < length) {
                val entry = input.readEntry(length) ?: return false
                when (entry.type) {
                    XREFS -> if (xrefs == null) xrefs = entry else return false
                    MODS -> if (modules == null) modules = entry else return false
                    STRINGS -> if (strings == null) strings = entry else return false
                }
                input.seek(entry.end)
            }
            val refs = xrefs ?: return false
            val mods = modules ?: return false
            val text = strings ?: return false
            if (text.bytes == 0L || mods.bytes % MODULE_BYTES != 0L) return false
            input.seek(text.end - 1)
            if (input.read() != 0) return false
            input.seek(refs.offset)
            if (input.readXrefCount(refs) != count) return false
            val ranges = LongArray((mods.bytes / MODULE_BYTES).toInt() * 2)
            for (i in ranges.indices step 2) {
                input.seek(mods.offset + (i / 2L) * MODULE_BYTES + MODULE_VMIN_OFFSET)
                ranges[i] = input.readLeLong()
                ranges[i + 1] = input.readLeLong()
            }

            // Keep only xrefs. Even prj's merge mode restores EVALs (including config
            // callbacks), and a complete snapshot may contain embedded commands and maps.
            // Resolve MODS using the saved addresses to match PS's absolute address replay.
            input.seek(refs.offset + Int.SIZE_BYTES)
            val records = DataInputStream(Channels.newInputStream(input.channel).buffered())
            DataOutputStream(compact.outputStream().buffered()).use { out ->
                out.writeLeInt(MAGIC)
                out.writeLeInt(VERSION)
                out.writeLeInt((refs.bytes + ENTRY_HEADER_BYTES).toInt())
                out.writeLeInt(XREFS)
                out.writeLeInt(count.toInt())
                repeat(count.toInt()) {
                    val from = records.readAddress(ranges)
                    val to = records.readAddress(ranges)
                    if (from == INVALID_ADDRESS || to == INVALID_ADDRESS || from == to) return false
                    out.writeLeInt(ABSOLUTE)
                    out.writeLeLong(from)
                    out.writeLeInt(ABSOLUTE)
                    out.writeLeLong(to)
                    out.writeLeInt(records.readLeInt())
                }
                // Even when no section references a string, prj requires a valid string table.
                out.writeLeInt(ENTRY_HEADER_BYTES + 1)
                out.writeLeInt(STRINGS)
                out.writeByte(0)
            }
            true
        }

    private fun compactXrefCount(file: File): Long? = RandomAccessFile(file, "r").use { input ->
        if (!input.readHeader()) return null
        val length = input.length()
        val refs = input.readEntry(length)?.takeIf { it.type == XREFS } ?: return null
        val count = input.readXrefCount(refs)?.takeIf { it > 0 } ?: return null
        input.seek(refs.end)
        val strings = input.readEntry(length) ?: return null
        if (strings.type != STRINGS || strings.bytes != 1L || strings.end != length || input.read() != 0) return null
        count
    }

    private fun DataInput.readHeader(): Boolean = readLeInt() == MAGIC && readLeInt() == VERSION

    private fun DataInput.readXrefCount(entry: Entry): Long? {
        if (entry.bytes < Int.SIZE_BYTES) return null
        val count = readUnsignedLeInt()
        return count.takeIf { entry.bytes == Int.SIZE_BYTES + count * XREF_BYTES }
    }

    private fun DataInput.readAddress(ranges: LongArray): Long {
        val module = readLeInt()
        val delta = readLeLong()
        if (module == ABSOLUTE) return delta
        if (module !in 0 until ranges.size / 2) return INVALID_ADDRESS
        val min = ranges[2 * module].toULong()
        val max = ranges[2 * module + 1].toULong()
        if (max < min || delta.toULong() > max - min) return INVALID_ADDRESS
        return (min + delta.toULong()).toLong()
    }

    private fun DataInput.readUnsignedLeInt(): Long = readLeInt().toLong() and 0xffffffffL
    private fun DataInput.readLeInt(): Int = Integer.reverseBytes(readInt())
    private fun DataInput.readLeLong(): Long = java.lang.Long.reverseBytes(readLong())
    private fun DataOutputStream.writeLeInt(value: Int) = writeInt(Integer.reverseBytes(value))
    private fun DataOutputStream.writeLeLong(value: Long) = writeLong(java.lang.Long.reverseBytes(value))
}
