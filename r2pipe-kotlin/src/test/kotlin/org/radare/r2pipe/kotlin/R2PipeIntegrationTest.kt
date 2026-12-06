package org.radare.r2pipe.kotlin

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Integration tests against a real local radare2 binary.
 *
 * Skipped automatically when radare2 is not installed unless `R2PIPE_REQUIRE_R2=1` is set
 * (for example, via `make integration` or CI). Override the binary path with `R2` or `R2_TEST_BIN`.
 */
class R2PipeIntegrationTest {
    private val r2Binary: String
        get() = System.getenv("R2_TEST_BIN")?.takeIf { it.isNotBlank() }
            ?: System.getenv("R2")?.takeIf { it.isNotBlank() }
            ?: R2Pipe.DEFAULT_R2_PATH

    private fun requireRadare2(): String {
        val binary = r2Binary
        val available = try {
            val process = ProcessBuilder(binary, "-v").start()
            process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0
        } catch (_: IOException) {
            false
        }
        val required = System.getenv("R2PIPE_REQUIRE_R2") == "1"
        if (required) {
            assertTrue(available, "R2PIPE_REQUIRE_R2=1 is set, but '$binary' could not be executed")
        } else {
            assumeTrue(available, "Skipping integration test: '$binary' is not installed")
        }
        return binary
    }

    @Test
    fun stdioEndToEndCommandsJsonStreamingAndGracefulQuit() {
        val r2Path = requireRadare2()
        R2Pipe.open("malloc://128", flags = listOf("-N"), r2Path = r2Path).use { r2 ->
            assertTrue(r2.cmd("?V").startsWith("radare2 "))
            r2.cmd("wx 41424344 @ 0")
            assertEquals("41424344", r2.cmd("p8 4 @ 0").trim())

            val info = r2.cmdj("ij").asObject()
            assertEquals(128L, info["core"]!!.asObject()["size"]!!.asLong())

            assertEquals("alpha\nbeta\n", r2.cmd("?e alpha\n?e beta"))
            assertEquals("你好\n", r2.cmd("?e 你好"))

            val streamed = r2.cmdStream("p8 4 @ 0").bufferedReader(StandardCharsets.UTF_8).use { it.readText().trim() }
            assertEquals("41424344", streamed)
        }
    }

    @Test
    fun httpSpawnAndConnectEndToEnd() {
        val r2Path = requireRadare2()
        R2PipeHttp.spawn("malloc://128", flags = listOf("-N"), r2Path = r2Path).use { spawned ->
            assertTrue(spawned.cmd("?V").startsWith("radare2 "))
            assertEquals(128L, spawned.cmdj("ij").asObject()["core"]!!.asObject()["size"]!!.asLong())
            assertEquals("a?b#c%20d\n", spawned.cmd("?e a?b#c%20d"))
            // Verify dot command POST handling against real r2 web server.
            spawned.cmd(".")

            R2PipeSession.open(spawned.serverUrl).use { connected ->
                assertEquals(128L, connected.cmdj("ij").asObject()["core"]!!.asObject()["size"]!!.asLong())
                val streamed = connected.cmdStream("?e streamed").bufferedReader(StandardCharsets.UTF_8).use { it.readText().trim() }
                assertEquals("streamed", streamed)
            }
        }
    }

    @Test
    fun inheritedPipeInsideRealRadare2() {
        val r2Path = requireRadare2()
        val javaName = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val javaExe = File(System.getProperty("java.home"), "bin/$javaName").absolutePath
        val classpath = listOf(RealInheritedPipeProbe::class.java, R2Pipe::class.java, Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).absolutePath }
            .distinct()
            .joinToString(File.pathSeparator)

        val pipeCmd = "#!pipe \"$javaExe\" -cp \"$classpath\" ${RealInheritedPipeProbe::class.java.name}"
        val process = ProcessBuilder(r2Path, "-N", "-q", "-c", pipeCmd, "malloc://128").start()
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "radare2 #!pipe command timed out")
            val stdout = process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            val stderr = process.errorStream.bufferedReader(StandardCharsets.UTF_8).readText()
            assertEquals(0, process.exitValue(), "radare2 exited with error. stderr:\n$stderr")
            assertTrue(stdout.contains("INHERITED_OK:128"), "Expected probe marker in stdout, got:\n$stdout\nstderr:\n$stderr")
        } finally {
            process.destroyForcibly()
        }
    }
}

internal object RealInheritedPipeProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        R2PipeSession.open().use { r2 ->
            val version = r2.cmd("?V")
            check(version.startsWith("radare2 ")) { "Unexpected ?V output: $version" }
            val size = r2.cmdj("ij").asObject()["core"]!!.asObject()["size"]!!.asLong()
            println("INHERITED_OK:$size")
        }
    }
}
