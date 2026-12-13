package top.wsdx233.r2droid.feature.project.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class NativeSnapshotTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `save drops config and commands and preserves absolute unsigned xref addresses`() {
        val snapshot = File(temp.root, "snapshot.rprj")
        val base = Long.MIN_VALUE + 0x4000
        val raw = project(
            entry(MAPS, byteArrayOf(1, 2, 3)),
            entry(MODS, module(base)),
            entry(EVAL, "cmd.seek=unsafe".toByteArray()),
            entry(CMDS, "wx 1122".toByteArray()),
            xrefs(Ref(0, 0x10, -1, 0x7000, CALL), Ref(-1, 0x7000, 0, 0x80, DATA_READ)),
            strings("cmd.seek\u0000wx 1122\u0000".toByteArray())
        )
        assertTrue(NativeSnapshot.save(snapshot, saving(raw, count = 2)))
        assertArrayEquals(
            compact(Ref(-1, base + 0x10, -1, 0x7000, CALL), Ref(-1, 0x7000, -1, base + 0x80, DATA_READ)),
            snapshot.readBytes()
        )
    }

    @Test
    fun `future or inconsistent exports do not replace an existing snapshot`() {
        val snapshot = temp.newFile("existing.rprj")
        val existing = compact(firstRef)
        snapshot.writeBytes(existing)
        val sections = arrayOf(entry(MODS, byteArrayOf()), xrefs(firstRef), strings())
        assertFalse(NativeSnapshot.save(snapshot, saving(project(*sections, version = 7), count = 1)))
        assertFalse(NativeSnapshot.save(snapshot, saving(project(*sections), count = 2)))
        val badAddress = project(entry(MODS, module(0x1000)), xrefs(firstRef.copy(fromMod = 0, from = 0x100)), strings())
        assertFalse(NativeSnapshot.save(snapshot, saving(badAddress, count = 1)))
        assertArrayEquals(existing, snapshot.readBytes())
    }

    @Test
    fun `unknown or truncated files and command-bearing native projects are not loaded`() {
        val snapshot = temp.newFile("snapshot.rprj")
        val bytes = compact(firstRef)
        val incompatible = listOf(
            project(xrefs(firstRef), strings(), version = 7),
            bytes.copyOf(bytes.size - 1),
            project(xrefs(firstRef), entry(CMDS, "o--".toByteArray()), strings()),
            project(xrefs(firstRef), strings(), entry(EVAL, byteArrayOf(0, 0, 0, 0)))
        )
        for (input in incompatible) {
            snapshot.writeBytes(input)
            assertFalse(NativeSnapshot.load(snapshot) { error("Invalid snapshot reached radare2") })
        }
    }

    @Test
    fun `saved references replace rather than merge with ELF startup relocations`() {
        val snapshot = temp.newFile("snapshot.rprj")
        val saved = Ref(-1, 0x2000, -1, 0x5000, CALL)
        snapshot.writeBytes(compact(firstRef, saved))
        val startupOnly = Ref(-1, 0x1200, -1, 0x1230, DATA_READ)
        val database = mutableSetOf(firstRef, startupOnly)

        assertTrue(NativeSnapshot.load(snapshot, loading(database, firstRef, saved)))
        assertTrue(database == setOf(firstRef, saved))
    }

    @Test
    fun `missing project plugin leaves the replay path available`() {
        val snapshot = File(temp.root, "snapshot.rprj")
        val noPlugin: (String) -> String = { command ->
            when (command) {
                "axlc" -> "1"
                "prj?" -> "Usage: p[?]"
                else -> error("Unsupported command reached radare2: $command")
            }
        }
        assertFalse(NativeSnapshot.save(snapshot, noPlugin))
        assertFalse(snapshot.exists())
        snapshot.writeBytes(compact(firstRef))
        assertFalse(NativeSnapshot.load(snapshot, noPlugin))
    }

    @Test
    fun `failed native load clears partial references so the saved script can be replayed`() {
        val snapshot = temp.newFile("snapshot.rprj")
        snapshot.writeBytes(compact(firstRef, Ref(-1, 0x2000, -1, 0x5000, CALL)))
        val startupOnly = Ref(-1, 0x1200, -1, 0x1230, DATA_READ)
        val database = mutableSetOf(startupOnly)

        assertFalse(NativeSnapshot.load(snapshot, loading(database, firstRef)))
        assertTrue(database.isEmpty())
    }

    private fun loading(database: MutableSet<Ref>, vararg refs: Ref): (String) -> String = { command ->
        if (command == "prj?") PLUGIN_HELP else command.split(';').fold("") { output, step ->
            output + when {
                step == "ax-*" -> {
                    database.clear()
                    ""
                }
                step == "axlc" -> database.size.toString()
                step.startsWith("prj load ") -> {
                    database.addAll(refs)
                    database.size.toString()
                }
                else -> error("Unexpected command: $step")
            }
        }
    }

    private fun saving(raw: ByteArray, count: Int): (String) -> String = { command ->
        when {
            command == "prj?" -> PLUGIN_HELP
            command == "axlc" -> count.toString()
            command.startsWith("prj save ") -> {
                val request = command.removePrefix("prj save ")
                File(request.substringBefore(" && ")).writeBytes(raw)
                request.substringAfter(" && ?e ")
            }
            else -> error("Unexpected command: $command")
        }
    }

    private data class Ref(val fromMod: Int, val from: Long, val toMod: Int, val to: Long, val type: Int)

    private fun compact(vararg refs: Ref) = project(xrefs(*refs), strings())

    private fun project(vararg entries: ByteArray, version: Int = 6): ByteArray =
        bytes(8 + entries.sumOf { it.size }) {
            putInt(0x4a525052)
            putInt(version)
            entries.forEach { put(it) }
        }

    private fun module(base: Long): ByteArray = bytes(44) {
        position(24)
        putLong(base)
        putLong(base + 0xff)
    }

    private fun xrefs(vararg refs: Ref) = entry(XREFS, bytes(4 + 28 * refs.size) {
        putInt(refs.size)
        for (ref in refs) {
            putInt(ref.fromMod)
            putLong(ref.from)
            putInt(ref.toMod)
            putLong(ref.to)
            putInt(ref.type)
        }
    })

    private fun strings(table: ByteArray = byteArrayOf(0)) = entry(STRINGS, table)

    private fun entry(type: Int, payload: ByteArray): ByteArray = bytes(8 + payload.size) {
        putInt(8 + payload.size)
        putInt(type)
        put(payload)
    }

    private fun bytes(size: Int, write: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(write).array()

    companion object {
        private const val MAPS = 0
        private const val CMDS = 4
        private const val MODS = 6
        private const val STRINGS = 7
        private const val EVAL = 10
        private const val XREFS = 11
        private const val CALL = 0x43
        private const val DATA_READ = 0x164
        private const val PLUGIN_HELP = "prj save [file]\nprj load [file]\n"
        private val firstRef = Ref(-1, 0x1000, -1, 0x3000, DATA_READ)
    }
}
