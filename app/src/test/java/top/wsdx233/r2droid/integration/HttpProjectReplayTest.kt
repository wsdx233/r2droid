package top.wsdx233.r2droid.integration

import org.junit.Assert.assertEquals
import org.junit.AssumptionViolatedException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.radare.r2pipe.kotlin.LaunchSpec
import org.radare.r2pipe.kotlin.R2PipeHttp
import top.wsdx233.r2droid.util.HttpProjectReplay
import java.io.IOException
import java.net.ServerSocket
import java.util.Base64

class HttpProjectReplayTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun restoresProjectWithoutAllowingHttpFileReads() {
        val binary = System.getenv("R2_TEST_BIN") ?: "r2"
        try {
            check(ProcessBuilder(binary, "-v").start().waitFor() == 0)
        } catch (e: IOException) {
            throw AssumptionViolatedException("Host radare2 not installed", e)
        }
        val port = ServerSocket(0).use { it.localPort }
        val launch = LaunchSpec(listOf(binary, "-N", "-qc=h", "-e", "http.port=$port",
            "-e", "http.sandbox=true", "-e", "http.sandbox.grain=none", "malloc://256"))
        val savedAnnotation = "saved ; # \" % annotation 註" + "x".repeat(2048)
        val script = temp.newFile("saved project.r2").apply {
            bufferedWriter().use { out ->
                out.appendLine("'CCu first_annotation")
                out.appendLine("# ${"padding".repeat(10_000)}") // Cross a POST batch boundary.
                out.appendLine("CCu base64:${encode(savedAnnotation)} @ 0x20")
                out.write("?e PROJECT_REPLAY_END")
            }
        }
        R2PipeHttp.spawn(launch, port).use { http ->
            http.cmd("s 0x18")
            http.cmd("'. ${script.absolutePath}")
            assertEquals("", http.cmd("CC. @ 0x18").trim())
            assertEquals("", http.cmd("CC. @ 0x20").trim())

            val result = HttpProjectReplay.execute(port, script) { check(http.isRunning()) }
            assertEquals("PROJECT_REPLAY_END", result.trim())
            assertEquals("first_annotation", http.cmd("CC. @ 0x18").trim())
            assertEquals(savedAnnotation, http.cmd("CC. @ 0x20").trim())

            val checkpointAnnotation = "checkpoint restored $savedAnnotation"
            HttpProjectReplay.execute(port, "CCu base64:${encode(checkpointAnnotation)} @ 0x28")
            assertEquals(checkpointAnnotation, http.cmd("CC. @ 0x28").trim())

            val privateScript = temp.newFile("private.r2").apply { writeText("CCu forbidden @ 0x30\n") }
            http.cmd("'. ${privateScript.absolutePath}")
            assertEquals("", http.cmd("CC. @ 0x30").trim())
        }
    }

    private fun encode(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray())
}
