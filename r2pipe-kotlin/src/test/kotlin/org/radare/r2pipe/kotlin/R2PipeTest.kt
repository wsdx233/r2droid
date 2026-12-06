package org.radare.r2pipe.kotlin

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class R2PipeTest {
    @Test
    fun missingReadyMarkerTimesOutAndKillsTheChild() {
        var terminated: Process? = null
        val killer = object : ProcessKiller {
            override fun terminate(process: Process, force: Boolean) {
                ProcessKiller.DEFAULT.terminate(process, force)
                if (force) terminated = process
            }
        }
        val error = assertFailsWith<IOException> {
            R2Pipe.open(peerLaunch("no-marker"), startupTimeoutMs = 250, processKiller = killer).use { }
        }
        assertIs<TimeoutException>(error.cause)
        val child = assertNotNull(terminated)
        child.onExit().get(5, TimeUnit.SECONDS)
        assertFalse(child.isAlive)
    }

    @Test
    fun eofBeforeReadyIsNotATimeout() {
        assertFailsWith<EOFException> {
            R2Pipe.open(peerLaunch("early-eof")).use { }
        }
    }

    @Test
    fun eofBeforeReadyIncludesExitCodeStderrAndStdout() {
        val logged = mutableListOf<String>()
        val error = assertFailsWith<EOFException> {
            R2Pipe.open(
                peerLaunch("early-eof-with-diagnostics"),
                logger = R2PipeLogger { _, msg -> synchronized(logged) { logged += msg } }
            ).use { }
        }
        val msg = error.message.orEmpty()
        assertTrue(msg.contains("exit code 42"), "Expected exit code in: $msg")
        assertTrue(msg.contains("Cannot open target binary"), "Expected stderr in: $msg")
        assertTrue(msg.contains("pre-ready banner"), "Expected stdout in: $msg")
        synchronized(logged) {
            assertTrue(logged.any { it.contains("Cannot open target binary") }, "Expected stderr logged: $logged")
        }
    }

    @Test
    fun nonPositiveHandshakeTimeoutIsRejectedBeforeLaunching() {
        assertFailsWith<IllegalArgumentException> {
            R2Pipe.open(LaunchSpec(listOf("not-a-real-r2-executable")), startupTimeoutMs = 0)
        }
    }

    @Test
    fun targetOpenValidatesArgumentsBeforeLaunching() {
        assertFailsWith<IllegalArgumentException> { R2Pipe.open("") }
        assertFailsWith<IllegalArgumentException> { R2Pipe.open("bin\u0000name") }
        assertFailsWith<IllegalArgumentException> { R2Pipe.open("malloc://16", r2Path = "  ") }
        assertFailsWith<IllegalArgumentException> { R2Pipe.open("malloc://16", flags = listOf("-e", "a\u0000b")) }
        assertFailsWith<IllegalArgumentException> { R2Pipe.open(LaunchSpec(emptyList())) }
    }

    @Test
    fun activeStreamRejectsCommandsWithoutInvalidatingItsResponse() = withPeer { pipe, _ ->
        pipe.cmdStream("response").use { stream ->
            assertEquals('r'.code, stream.read())
            assertFailsWith<IllegalStateException> { pipe.cmd("response") }
            assertFailsWith<IllegalStateException> { pipe.cmdStream("response") }
            assertEquals("esponse中文", stream.readBytes().decodeToString())
        }
        assertEquals("response中文", pipe.cmd("response"))
    }

    @Test
    fun closingAnOldCompletedStreamDoesNotAbortTheNextResponse() = withPeer { pipe, _ ->
        val completed = pipe.cmdStream("response")
        assertEquals("response中文", completed.readBytes().decodeToString())
        pipe.cmdStream("response").use { next ->
            completed.close()
            assertEquals("response中文", next.readBytes().decodeToString())
        }
        assertTrue(pipe.isRunning())
    }

    @Test
    fun closingAnIncompleteStreamInvalidatesTheSessionAndStopsItsProcess() = withPeer { pipe, process ->
        val stream = pipe.cmdStream("slow")
        assertEquals('O'.code, stream.read())

        stream.close()
        stream.close()
        pipe.close()
        pipe.forceClose()

        assertFalse(pipe.isRunning())
        assertFailsWith<IllegalStateException> { pipe.cmd("fresh") }
        process.onExit().get(5, TimeUnit.SECONDS)
        assertFalse(process.isAlive)
    }

    @Test
    fun truncatedCommandFailsWithR2PipeExceptionAndCloseReleasesProcess() = withPeer { pipe, process ->
        val error = assertFailsWith<R2PipeException> { pipe.cmd("truncated") }
        assertIs<EOFException>(error.cause)

        pipe.close()
        pipe.close()

        assertFalse(pipe.isRunning())
        process.onExit().get(5, TimeUnit.SECONDS)
        assertFalse(process.isAlive)
    }

    @Test
    fun truncatedStreamFailsAndReleasesItsProcess() = withPeer { pipe, process ->
        pipe.cmdStream("truncated").use { stream ->
            assertFailsWith<EOFException> { stream.readBytes() }
        }

        assertFalse(pipe.isRunning())
        process.onExit().get(5, TimeUnit.SECONDS)
        assertFalse(process.isAlive)
    }

    @Test
    fun gracefulCloseAndQuitExitCleanlyWithoutCallingTerminate() {
        val terminated = AtomicBoolean(false)
        val killer = object : ProcessKiller {
            override fun terminate(process: Process, force: Boolean) {
                terminated.set(true)
                ProcessKiller.DEFAULT.terminate(process, force)
            }
        }
        withPeer(processKiller = killer) { pipe, process ->
            assertEquals("response中文", pipe.cmd("response"))
            pipe.quit()

            assertFalse(pipe.isRunning())
            assertFalse(process.isAlive)
            assertFalse(terminated.get(), "Graceful quit should let the peer exit before calling terminate()")
        }
    }

    @Test
    fun forceCloseCanEscalateAfterGracefulClose() {
        val deferredTermination = object : ProcessKiller {
            override fun terminate(process: Process, force: Boolean) {
                if (force) process.destroyForcibly()
            }
        }
        withPeer(processKiller = deferredTermination) { pipe, process ->
            pipe.cmd("deferred")
            pipe.close()
            assertTrue(process.isAlive)

            pipe.forceClose()

            process.onExit().get(5, TimeUnit.SECONDS)
            assertFalse(process.isAlive)
        }
    }

    @Test
    fun jsonCommandParsesResponseAndSupportsCustomParser() = withPeer { pipe, _ ->
        val parsed = pipe.cmdj("pdj 1 @ 0x1000").asArray()
        assertEquals(1, parsed.size)
        assertEquals(4096L, parsed[0].asObject()["addr"]!!.asLong())

        val raw = pipe.cmdj("pdj 1 @ 0x1000") { text -> text.trim() }
        assertEquals("""[{"addr":4096}]""", raw)

        assertFailsWith<R2PipeJsonException> { pipe.cmdj("response") }
        // JSON decode errors do not invalidate a healthy transport session.
        assertEquals("response中文", pipe.cmd("response"))
    }

    @Test
    fun multilineCommandsAreNormalizedToSingleFrame() = withPeer { pipe, _ ->
        assertEquals("first;second;third;fourth", pipe.cmd("first\nsecond\r\nthird\rfourth"))
        assertEquals("response中文", pipe.cmd("response"))
    }

    @Test
    fun largeResponsesGrowBufferAndKeepSessionHealthy() = withPeer { pipe, _ ->
        val large = pipe.cmd("large")
        assertEquals(600_000, large.length)
        assertTrue(large.startsWith("A".repeat(128)))
        assertTrue(large.endsWith("Z"))
        assertEquals("response中文", pipe.cmd("response"))
    }

    @Test
    fun spawnedProcessStripsInheritedPipeEnvUnlessExplicitlySet() = withPeer { pipe, _ ->
        assertEquals("unset", pipe.cmd("env-r2pipe"))
    }

    @Test
    fun invalidRequestDoesNotInvalidateAHealthySession() = withPeer { pipe, _ ->
        assertFailsWith<IllegalArgumentException> { pipe.cmd("response\u0000response") }
        assertEquals("response中文", pipe.cmd("response"))
    }

    @Test
    fun forceCloseUnblocksAnExecutingCommand() {
        val blocked = CountDownLatch(1)
        val logger = R2PipeLogger { _, message ->
            if (message == "peer-blocked") blocked.countDown()
        }
        withPeer(logger) { pipe, process ->
            val workers = Executors.newFixedThreadPool(2)
            try {
                val command = workers.submit<String> { pipe.cmd("blocked") }
                assertTrue(blocked.await(5, TimeUnit.SECONDS))
                workers.submit { pipe.forceClose() }.get(5, TimeUnit.SECONDS)
                val error = assertFailsWith<java.util.concurrent.ExecutionException> {
                    command.get(5, TimeUnit.SECONDS)
                }
                assertIs<R2PipeException>(error.cause)
                process.onExit().get(5, TimeUnit.SECONDS)
                assertFalse(process.isAlive)
            } finally {
                process.destroyForcibly()
                workers.shutdownNow()
            }
        }
    }

    @Test
    fun inheritedPipeUsesSingleWritePerCommandWithoutStartupMarker() {
        val childToHostIn = PipedInputStream(4096)
        val childToHostOut = PipedOutputStream(childToHostIn)
        val hostToChildIn = PipedInputStream(4096)
        val hostToChildOut = PipedOutputStream(hostToChildIn)

        val received = mutableListOf<String>()
        val host = Executors.newSingleThreadExecutor()
        val hostTask = host.submit {
            val buf = ByteArray(1024)
            repeat(3) {
                val n = childToHostIn.read(buf)
                val cmd = String(buf, 0, n, StandardCharsets.UTF_8)
                received += cmd
                val reply = when (cmd) {
                    "ij" -> """{"core":{"size":128}}"""
                    "\n" -> ""
                    else -> "echo:$cmd"
                }
                hostToChildOut.write(reply.toByteArray(StandardCharsets.UTF_8))
                hostToChildOut.write(0)
                hostToChildOut.flush()
            }
        }

        try {
            R2Pipe.openStreams(hostToChildIn, childToHostOut).use { pipe ->
                assertEquals(128L, pipe.cmdj("ij").asObject()["core"]!!.asObject()["size"]!!.asLong())
                assertEquals("echo:a;b", pipe.cmd("a\nb"))
                assertEquals("", pipe.cmd(""))
            }
            hostTask.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("ij", "a;b", "\n"), received)
        } finally {
            host.shutdownNow()
            runCatching { childToHostIn.close() }
            runCatching { hostToChildOut.close() }
        }
    }

    @Test
    fun inheritedOversizedRequestsNeverWriteAndLeaveSessionUsable() {
        val replies = "ok\u0000next\u0000".byteInputStream()
        val sent = java.io.ByteArrayOutputStream()
        R2Pipe.openStreams(replies, sent, inheritedCommandLimit = 4).use { pipe ->
            val oversized = "ééx"
            val error = assertFailsWith<IllegalArgumentException> { pipe.cmd(oversized) }
            assertTrue(error.message.orEmpty().contains("5 bytes"))
            assertFailsWith<IllegalArgumentException> { pipe.cmdStream(oversized) }
            assertEquals(0, sent.size())
            assertTrue(pipe.isRunning())

            assertEquals("ok", pipe.cmdStream("éé").bufferedReader().use { it.readText() })
            assertEquals("next", pipe.cmd("?V"))
            assertEquals("éé?V", sent.toString("UTF-8"))
        }
    }

    @Test
    fun openInheritedRejectsMissingOrInvalidEnvironmentVariables() {
        assertFailsWith<IOException> {
            R2Pipe.openInherited(environment = emptyMap())
        }
        assertFailsWith<IOException> {
            R2Pipe.openInherited(environment = mapOf("R2PIPE_IN" to "0", "R2PIPE_OUT" to "4"))
        }
        assertFailsWith<IOException> {
            R2Pipe.openInherited(environment = mapOf("R2PIPE_IN" to "abc", "R2PIPE_OUT" to "4"))
        }
        assertFailsWith<IOException> {
            R2PipeSession.open("")
        }
        assertFailsWith<IOException> {
            R2PipeSession.open("#!pipe")
        }
    }

    @Test
    fun openInheritedWorksWithPosixFileDescriptors() {
        if (System.getProperty("os.name").startsWith("Windows")) return
        val tmpDir = Files.createTempDirectory("r2pipe-inherited")
        val r2ToChild = tmpDir.resolve("r2_to_child.fifo").toFile()
        val childToR2 = tmpDir.resolve("child_to_r2.fifo").toFile()
        assertEquals(0, ProcessBuilder("mkfifo", r2ToChild.absolutePath, childToR2.absolutePath).start().waitFor())

        val javaExe = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = listOf(InheritedFdProbe::class.java, R2Pipe::class.java, Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).absolutePath }
            .distinct()
            .joinToString(File.pathSeparator)

        // Open both FIFOs in read-write mode in shell so child inherits fds 3 (read) and 4 (write) without open() deadlock.
        val script = """
            exec 3<>"${r2ToChild.absolutePath}"
            exec 4<>"${childToR2.absolutePath}"
            export R2PIPE_IN=3
            export R2PIPE_OUT=4
            exec "$javaExe" -cp "$classpath" ${InheritedFdProbe::class.java.name}
        """.trimIndent()
        val child = ProcessBuilder("/bin/sh", "-c", script).start()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val hostDone = executor.submit {
                java.io.FileInputStream(childToR2).use { fromChild ->
                    java.io.FileOutputStream(r2ToChild).use { toChild ->
                        val buf = ByteArray(1024)
                        val count = fromChild.read(buf)
                        val cmd = String(buf, 0, count, StandardCharsets.UTF_8)
                        assertEquals("ij", cmd)
                        toChild.write("""{"core":{"file":"inherited-ok"}}""".toByteArray(StandardCharsets.UTF_8))
                        toChild.write(0)
                        toChild.flush()
                    }
                }
            }
            hostDone.get(5, TimeUnit.SECONDS)
            assertTrue(child.waitFor(5, TimeUnit.SECONDS), "Child process did not exit")
            val output = child.inputStream.bufferedReader(StandardCharsets.UTF_8).readText().trim()
            val err = child.errorStream.bufferedReader(StandardCharsets.UTF_8).readText().trim()
            assertEquals(0, child.exitValue(), "Child stderr: $err")
            assertEquals("inherited-ok", output)
        } finally {
            child.destroyForcibly()
            executor.shutdownNow()
            tmpDir.toFile().deleteRecursively()
        }
    }

    private fun peerLaunch(vararg args: String): LaunchSpec {
        val javaName = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val java = File(System.getProperty("java.home"), "bin/$javaName")
        val classpath = listOf(StdioProtocolPeer::class.java, Unit::class.java).joinToString(File.pathSeparator) {
            File(it.protectionDomain.codeSource.location.toURI()).absolutePath
        }
        return LaunchSpec(listOf(java.absolutePath, "-cp", classpath, StdioProtocolPeer::class.java.name, *args))
    }

    private fun withPeer(
        logger: R2PipeLogger? = null,
        processKiller: ProcessKiller = ProcessKiller.DEFAULT,
        block: (R2Pipe, ProcessHandle) -> Unit
    ) {
        val pipe = R2Pipe.open(
            peerLaunch(),
            logger = logger,
            processKiller = processKiller
        )
        var process: ProcessHandle? = null
        try {
            val peer = ProcessHandle.of(pipe.cmd("pid").toLong()).orElseThrow()
            process = peer
            block(pipe, peer)
        } finally {
            process?.destroyForcibly()
            pipe.forceClose()
        }
    }
}

internal object InheritedFdProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        R2PipeSession.open().use { pipe ->
            val file = pipe.cmdj("ij").asObject()["core"]!!.asObject()["file"]!!.asString()
            println(file)
        }
    }
}

internal object StdioProtocolPeer {
    @JvmStatic
    fun main(args: Array<String>) {
        val input = System.`in`.bufferedReader(StandardCharsets.UTF_8)
        when (args.singleOrNull()) {
            "no-marker" -> {
                print("starting")
                System.out.flush()
                Thread.sleep(10_000)
                return
            }
            "early-eof" -> return
            "early-eof-with-diagnostics" -> {
                System.out.println("pre-ready banner")
                System.out.flush()
                System.err.println("ERROR: Cannot open target binary")
                System.err.flush()
                kotlin.system.exitProcess(42)
            }
        }
        System.out.write(0)
        System.out.flush()
        while (true) {
            when (val command = input.readLine() ?: return) {
                "q" -> return
                "pid" -> respond(ProcessHandle.current().pid().toString())
                "response" -> respond("response中文")
                "pdj 1 @ 0x1000" -> respond("""[{"addr":4096}]""")
                "large" -> respond("A".repeat(599_999) + "Z")
                "env-r2pipe" -> {
                    val v = System.getenv("R2PIPE_IN") ?: System.getenv("R2PIPE_OUT") ?: "unset"
                    respond(v)
                }
                "slow" -> {
                    System.out.write("OLD-".toByteArray())
                    System.out.flush()
                    if (input.readLine() == null) return
                    respond("TAIL")
                    respond("FRESH")
                }
                "truncated" -> {
                    System.out.write("TRUNCATED".toByteArray())
                    System.out.flush()
                    System.out.close()
                    input.readLine()
                    return
                }
                "blocked" -> {
                    System.err.println("peer-blocked")
                    input.readLine()
                    return
                }
                "deferred" -> {
                    respond("waiting")
                    Thread.sleep(30_000)
                    return
                }
                else -> respond(command)
            }
        }
    }

    private fun respond(text: String) {
        System.out.write(text.toByteArray(StandardCharsets.UTF_8))
        System.out.write(0)
        System.out.flush()
    }
}
