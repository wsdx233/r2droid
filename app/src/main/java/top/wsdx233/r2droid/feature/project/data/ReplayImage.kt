package top.wsdx233.r2droid.feature.project.data

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/** A data-only subset of libr/core/p/newprj/newprj.h v6. No maps, evals, aliases or commands.
 * Never feed a full prj export into a running pipe: even merge mode runs configuration callbacks.
 * A record we cannot represent exactly stays in its original script. */
internal class ReplayImage {
    private val strings = ByteArrayOutputStream().apply { write(0) }
    private val flags = ByteArrayOutputStream()
    private val comments = ByteArrayOutputStream()
    private var jumps: ByteArrayOutputStream? = null
    private val functions = ByteArrayOutputStream()
    private val attributes = ByteArrayOutputStream()
    private var flagCount = 0
    private var functionCount = 0

    private fun ByteArrayOutputStream.int(v: Int) {
        write(v); write(v ushr 8); write(v ushr 16); write(v ushr 24)
    }
    private fun ByteArrayOutputStream.long(v: Long) { int(v.toInt()); int((v ushr 32).toInt()) }
    private fun ByteArrayOutputStream.address(v: Long) { int(-1); long(v) }
    private fun text(s: String): Int {
        val pos = strings.size()
        strings.write(s.toByteArray())
        strings.write(0)
        return pos
    }

    private fun String.hex() = if (startsWith("0x")) substring(2).toULongOrNull(16)?.toLong() else null

    /** Only literal flags in a known space, with no additional attributes. */
    fun addFlag(line: String, space: String): Boolean {
        if (space.isEmpty() || !identifier.matches(space) || !line.startsWith("'f ")) return false
        val parts = line.trimEnd().split(' ', limit = 5)
        if (parts.size != 4 || !identifier.matches(parts[1])) return false
        val size = parts[2].toUIntOrNull() ?: return false
        val addr = parts[3].hex()?.takeUnless { it == -1L } ?: return false
        flags.int(text(parts[1])); flags.address(addr); flags.int(size.toInt())
        flags.write(1) // RPRJ_FLAG_SPACE
        flags.int(text(space))
        flagCount++
        return true
    }

    fun addComment(line: String): Boolean {
        val match = comment.matchEntire(line) ?: return false
        val addr = match.groupValues[2].hex()?.takeUnless { it == -1L } ?: return false
        val bytes = try { android.util.Base64.decode(match.groupValues[1], android.util.Base64.DEFAULT) }
            catch (_: IllegalArgumentException) { return false }
        if (bytes.isEmpty() || bytes.contains(0)) return false
        comments.int(strings.size()); strings.write(bytes); strings.write(0)
        comments.address(addr); comments.long(1)
        return true
    }

    fun addJump(from: Long, to: Long): Boolean {
        if (from == -1L || to == -1L || from == to) return false
        val records = jumps ?: ByteArrayOutputStream().also { jumps = it }
        records.address(from); records.address(to); records.int('j'.code) // R_ANAL_REF_TYPE_JUMP
        return true
    }

    // Only simple functions. Keep variables, custom attributes, non-default types and any
    // unfamiliar syntax together in the script path, never apply half of a function.
    fun addFunction(address: Long, body: String, refsLoaded: Boolean): Boolean {
        val header = body.substringBefore('\n').removePrefix("'").split(' ')
        if (header.size != 5 || header[0] != "af+" || header[1].hex() != address ||
            !identifier.matches(header[2]) || header[3] != "f" || header[4] != "n") return false
        val blocks = ByteArrayOutputStream()
        var cc: String? = null
        var bits = 0
        var stack = 0L
        var atEntry = false
        for (line in body.lineSequence().drop(1)) {
            val op = line.removePrefix("'")
            when {
                op.isBlank() -> Unit
                op.startsWith("s ") && op.substring(2).hex() == address -> atEntry = true
                op == "s-" && atEntry -> atEntry = false
                op.startsWith("@0x") && op.substringBefore("'afB ").drop(1).hex() == address -> {
                    bits = op.substringAfter("'afB ").toIntOrNull()?.takeIf { it in 1..128 } ?: return false
                }
                op.startsWith("0x") && op.substringBefore("'afS ").hex() == address -> {
                    stack = op.substringAfter("'afS ").toIntOrNull()?.toLong() ?: return false
                }
                op.startsWith("afc ") && identifier.matches(op.substring(4)) -> cc = op.substring(4)
                op.startsWith("afb+ ") -> {
                    val p = op.split(' ')
                    if (p.size != 6 || p[1].hex() != address) return false
                    blocks.address(p[2].hex() ?: return false)
                    blocks.long(p[3].toIntOrNull()?.takeIf { it > 0 }?.toLong() ?: return false)
                    blocks.address(p[4].hex() ?: return false)
                    blocks.address(p[5].hex() ?: return false)
                    blocks.int(-1)
                }
                !refsLoaded || AnalysisRef.parse(op) == null -> return false
            }
        }
        if (atEntry || blocks.size() == 0) return false
        attributes.int(cc?.let(::text) ?: -1); attributes.int(1) // R_ANAL_FCN_TYPE_FCN
        attributes.int(bits); attributes.int(0); attributes.long(stack)
        functions.int(text(header[2])); functions.address(address); functions.int(functionCount++)
        functions.int(blocks.size() / 48); functions.int(0)
        blocks.writeTo(functions)
        return true
    }

    val size get() = strings.size() + flags.size() + comments.size() + (jumps?.size() ?: 0) + functions.size() + attributes.size()
    val empty get() = flagCount == 0 && comments.size() == 0 && jumps == null && functionCount == 0

    fun write(file: File) {
        DataOutputStream(file.outputStream().buffered()).use { out ->
            fun le(n: Int) = out.writeInt(Integer.reverseBytes(n))
            fun entry(type: Int, size: Int) { le(size + 8); le(type) }
            le(0x4a525052); le(6)
            if (flagCount > 0) {
                entry(2, flags.size() + 4); le(flagCount); flags.writeTo(out)
            }
            if (comments.size() > 0) {
                entry(3, comments.size()); comments.writeTo(out)
            }
            jumps?.let { records ->
                entry(11, records.size() + 4); le(records.size() / 28); records.writeTo(out)
            }
            if (functionCount > 0) {
                entry(12, 12 + attributes.size() + functions.size())
                le(0); le(functionCount); attributes.writeTo(out); le(functionCount); functions.writeTo(out)
            }
            entry(7, strings.size()); strings.writeTo(out)
        }
    }

    companion object {
        private val identifier = Regex("[A-Za-z0-9_.$:]+")
        private val comment = Regex("'?CCu base64:([A-Za-z0-9+/=]+) @ (0x[0-9a-fA-F]+)")
        private val safePath = Regex("/[a-zA-Z0-9_./-]+")

        fun load(file: File, command: (String) -> String): Boolean {
            if (!safePath.matches(file.absolutePath)) return false
            return command("prj load ${file.absolutePath} && ?e R2DROID_IMAGE_END").trimEnd().endsWith("R2DROID_IMAGE_END")
        }
    }
}

/** Prefix sets up the descriptor and maps. Only the middle portion is replaced by a native
 * merge. Keep the original bootstrap intact for older engines or a rejected image. */
internal class BootstrapImage(directory: File) {
    private val prefix = File(directory, "setup.r2")
    private val payload = File(directory, "symbols.prj")
    private val tail = File(directory, "globals.r2")
    private fun checksum() = listOf(prefix, payload, tail).joinToString(":") { AnalysisIndex.digest(it) }

    fun build(bootstrap: File): String {
        val image = ReplayImage()
        var space = ""
        var section = ""
        var split = false
        prefix.bufferedWriter().use { start ->
            tail.bufferedWriter().use { rest ->
                bootstrap.forEachLine { line ->
                    if (line.startsWith("# ")) section = line
                    if (section == "# functions") split = true
                    if (!split) start.appendLine(line) else {
                        val op = line.removePrefix("'")
                        if (op.startsWith("fs")) space = if (op.startsWith("fs ")) op.substring(3) else ""
                        val captured = image.size < 12 * 1024 * 1024 && when (section) {
                            "# functions", "# flags" -> image.addFlag(line, space)
                            "# meta" -> image.addComment(line)
                            else -> false
                        }
                        if (!captured) rest.appendLine(line)
                    }
                }
            }
            start.appendLine("?e R2DROID_SETUP_END")
        }
        if (image.empty) return ""
        image.write(payload)
        return checksum()
    }

    fun load(expected: String, command: (String) -> String): Boolean {
        if (expected.isEmpty()) return false
        val valid = try { expected == checksum() } catch (_: IOException) { false }
        if (!valid || !command("'. ${prefix.absolutePath}").trimEnd().endsWith("R2DROID_SETUP_END")) return false
        return ReplayImage.load(payload, command) &&
            command("'. ${tail.absolutePath}").trimEnd().endsWith("R2DROID_BOOTSTRAP_END")
    }
}
