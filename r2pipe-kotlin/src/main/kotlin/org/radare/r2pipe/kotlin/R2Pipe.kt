package org.radare.r2pipe.kotlin

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.channels.Channels
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.min

class R2Pipe private constructor(
    private val process: Process?,
    private val stdout: StdioFrameSource,
    private val stdin: OutputStream,
    private val inheritedCommandLimit: Int?,
    private val logger: R2PipeLogger?,
    private val processKiller: ProcessKiller
) : R2PipeSession {
    @Volatile
    private var running = true

    private val closed = AtomicBoolean(false)
    private val commandLock = Any()
    private val startupDiagnosticLock = Any()
    private var startupStderr: StringBuilder? = if (process != null) StringBuilder() else null

    @Volatile
    private var activeStream: NullDelimitedInputStream? = null

    private val readChunk = ByteArray(READ_CHUNK_SIZE)
    private var resultBytes = ByteArray(INITIAL_RESULT_BUFFER_SIZE)
    private val stderrThread: Thread?

    init {
        stderrThread = process?.let {
            startDrainThread(
                name = "r2pipe-stderr",
                stream = it.errorStream,
                level = R2PipeLogLevel.WARNING,
                prefix = ""
            )
        }
    }

    override fun cmd(command: String): String = synchronized(commandLock) {
        val payload = prepareCommand(command)
        try {
            val stream = beginResponse()
            writeCommand(payload)
            readUntilNull(stream)
        } catch (e: Exception) {
            forceClose()
            throw if (e is R2PipeException) e else R2PipeException("Cmd execution failed: ${e.message}", e)
        }
    }

    override fun cmdStream(command: String): InputStream = synchronized(commandLock) {
        val payload = prepareCommand(command)
        try {
            val stream = beginResponse()
            writeCommand(payload)
            stream
        } catch (e: Exception) {
            forceClose()
            throw if (e is R2PipeException) e else R2PipeException("Cmd stream failed: ${e.message}", e)
        }
    }

    override fun interrupt() {
        if (!running) return
        val currentProcess = process ?: return
        try {
            processKiller.interrupt(currentProcess)
        } catch (_: Exception) {
        }
    }

    override fun forceClose() {
        shutdown(force = true)
    }

    override fun close() {
        shutdown(force = !running || activeStream != null)
    }

    override fun isRunning(): Boolean {
        if (!running) return false
        val currentProcess = process ?: return true
        return if (currentProcess.isAliveCompat()) {
            true
        } else {
            running = false
            false
        }
    }

    private fun prepareCommand(command: String): ByteArray {
        if (!isRunning()) {
            throw IllegalStateException("R2 process is not running")
        }
        check(activeStream == null) { "The previous R2 response stream is still active" }
        requireNulFreeCommand(command)
        val normalized = normalizeCommand(command)
        val payload = if (inheritedCommandLimit == null || normalized.isEmpty()) "$normalized\n" else normalized
        val bytes = payload.toByteArray(StandardCharsets.UTF_8)
        if (inheritedCommandLimit != null) {
            require(bytes.size <= inheritedCommandLimit) {
                "Inherited R2 command is ${bytes.size} bytes; limit is $inheritedCommandLimit bytes. Use cmdScript() for longer commands."
            }
        }
        return bytes
    }

    private fun beginResponse(): NullDelimitedInputStream {
        return NullDelimitedInputStream(
            source = stdout,
            onComplete = { synchronized(commandLock) { activeStream = null } },
            onIncomplete = ::forceClose
        ).also { activeStream = it }
    }

    private fun shutdown(force: Boolean) {
        running = false
        val currentProcess = process
        if (!closed.compareAndSet(false, true)) {
            if (force && currentProcess != null && currentProcess.isAliveCompat()) {
                processKiller.terminate(currentProcess, true)
            }
            return
        }
        activeStream = null
        if (currentProcess == null) {
            closeStreams()
            return
        }
        try {
            if (force) {
                processKiller.terminate(currentProcess, true)
            } else {
                requestGracefulExit(currentProcess)
            }
        } finally {
            closeStreams()
        }
    }

    private fun requestGracefulExit(currentProcess: Process) {
        if (!currentProcess.isAliveCompat()) return
        try {
            stdin.write(QUIT_COMMAND_BYTES)
            stdin.flush()
        } catch (_: Exception) {
        }
        try {
            stdin.close()
        } catch (_: Exception) {
        }
        if (currentProcess.waitForExitCompat(GRACEFUL_SHUTDOWN_TIMEOUT_MS)) return
        processKiller.terminate(currentProcess, false)
    }

    private fun awaitReadyMarker(timeoutMs: Long) {
        val preReadyStdout = ByteArrayOutputStream()
        var preReadyStdoutTruncated = false
        val ready = FutureTask<Unit> {
            while (true) {
                when (val byte = stdout.readByte()) {
                    -1 -> throw EOFException("R2 process terminated before initial ready marker")
                    0 -> break
                    else -> synchronized(startupDiagnosticLock) {
                        if (preReadyStdout.size() < MAX_STARTUP_DIAGNOSTIC_CHARS) {
                            preReadyStdout.write(byte)
                        } else {
                            preReadyStdoutTruncated = true
                        }
                    }
                }
            }
        }
        thread(name = "r2pipe-handshake", isDaemon = true, block = ready::run)
        try {
            ready.get(timeoutMs, TimeUnit.MILLISECONDS)
            val preStdout = decodePreReadyStdout(preReadyStdout, preReadyStdoutTruncated)
            if (preStdout.isNotBlank()) {
                logger?.log(R2PipeLogLevel.INFO, "[r2pipe-startup-stdout] $preStdout")
            }
        } catch (e: TimeoutException) {
            val preStdout = decodePreReadyStdout(preReadyStdout, preReadyStdoutTruncated)
            if (preStdout.isNotBlank()) {
                logger?.log(R2PipeLogLevel.WARNING, "[r2pipe-startup-stdout] $preStdout")
            }
            throw IOException(
                buildStartupFailureMessage(
                    baseMessage = "Timed out after ${timeoutMs}ms waiting for the initial R2 ready marker (-q0)",
                    preReadyStdout = preStdout
                ),
                e
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Interrupted while waiting for the initial R2 ready marker").apply { initCause(e) }
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            if (cause is EOFException) {
                awaitStartupDrainOnFailure()
                val preStdout = decodePreReadyStdout(preReadyStdout, preReadyStdoutTruncated)
                if (preStdout.isNotBlank()) {
                    logger?.log(R2PipeLogLevel.WARNING, "[r2pipe-startup-stdout] $preStdout")
                }
                throw EOFException(
                    buildStartupFailureMessage(
                        baseMessage = cause.message ?: "R2 process terminated before initial ready marker",
                        preReadyStdout = preStdout
                    )
                ).apply { initCause(cause) }
            }
            throw cause
        } finally {
            synchronized(startupDiagnosticLock) {
                startupStderr = null
            }
            // open() terminates the child and closes stdout on failure; interrupt alone cannot cancel a pipe read.
            ready.cancel(true)
        }
    }

    private fun awaitStartupDrainOnFailure() {
        val currentProcess = process ?: return
        currentProcess.waitForExitCompat(STARTUP_DRAIN_TIMEOUT_MS)
        try {
            stderrThread?.join(STARTUP_DRAIN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
        }
    }

    private fun decodePreReadyStdout(buffer: ByteArrayOutputStream, truncated: Boolean): String {
        val raw = synchronized(startupDiagnosticLock) {
            buffer.toByteArray()
        }
        if (raw.isEmpty()) return ""
        val decoded = String(raw, StandardCharsets.UTF_8).trim()
        if (decoded.isEmpty()) return ""
        return if (truncated) "$decoded ... (truncated)" else decoded
    }

    private fun buildStartupFailureMessage(baseMessage: String, preReadyStdout: String): String {
        val exitCode = process?.let {
            try {
                it.exitValue()
            } catch (_: IllegalThreadStateException) {
                null
            }
        }
        val capturedStderr = synchronized(startupDiagnosticLock) {
            startupStderr?.toString()?.trim().orEmpty()
        }
        return buildString {
            append(baseMessage)
            if (exitCode != null) {
                append(" (exit code ").append(exitCode).append(')')
            }
            if (capturedStderr.isNotEmpty()) {
                append("\nstderr:\n").append(capturedStderr)
            }
            if (preReadyStdout.isNotEmpty()) {
                append("\nstdout:\n").append(preReadyStdout)
            }
        }
    }

    private fun writeCommand(payload: ByteArray) {
        // Inherited #!pipe hosts treat each read() as a complete command.
        stdin.write(payload)
        stdin.flush()
    }

    private fun normalizeCommand(command: String): String {
        if ('\n' !in command && '\r' !in command) return command
        return buildString(command.length) {
            var previousWasCarriageReturn = false
            for (character in command) {
                if (character != '\n' || !previousWasCarriageReturn) {
                    append(if (character == '\n' || character == '\r') ';' else character)
                }
                previousWasCarriageReturn = character == '\r'
            }
        }
    }

    private fun readUntilNull(stream: InputStream): String {
        var length = 0
        var buffer = resultBytes
        while (true) {
            val count = stream.read(readChunk, 0, readChunk.size)
            if (count == -1) break
            if (count == 0) continue
            val needed = length.toLong() + count.toLong()
            if (needed > MAX_ARRAY_SIZE) {
                throw IOException("R2 command output is too large: $needed bytes")
            }
            if (needed > buffer.size) {
                buffer = growBuffer(buffer, needed.toInt())
            }
            System.arraycopy(readChunk, 0, buffer, length, count)
            length += count
        }
        resultBytes = if (buffer.size <= MAX_RETAINED_RESULT_BUFFER_SIZE) {
            buffer
        } else {
            ByteArray(INITIAL_RESULT_BUFFER_SIZE)
        }
        return if (length == 0) "" else String(buffer, 0, length, StandardCharsets.UTF_8)
    }

    private fun growBuffer(current: ByteArray, needed: Int): ByteArray {
        var newSize = current.size.toLong()
        while (newSize < needed) {
            newSize = min(newSize * 2, MAX_ARRAY_SIZE.toLong())
        }
        return current.copyOf(newSize.toInt())
    }

    private fun closeStreams() {
        try {
            stdin.close()
        } catch (_: Exception) {
        }
        try {
            stdout.close()
        } catch (_: Exception) {
        }
        process?.let {
            try {
                it.errorStream.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun startDrainThread(
        name: String,
        stream: InputStream,
        level: R2PipeLogLevel,
        prefix: String
    ): Thread {
        return thread(name = name, isDaemon = true) {
            try {
                stream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        synchronized(startupDiagnosticLock) {
                            startupStderr?.let { buf ->
                                if (buf.length < MAX_STARTUP_DIAGNOSTIC_CHARS) {
                                    if (buf.isNotEmpty()) buf.append('\n')
                                    val remaining = MAX_STARTUP_DIAGNOSTIC_CHARS - buf.length
                                    buf.append(line.take(remaining))
                                }
                            }
                        }
                        logger?.log(level, if (prefix.isEmpty()) line else "$prefix$line")
                    }
                }
            } catch (e: Exception) {
                if (!closed.get() && running) {
                    logger?.log(R2PipeLogLevel.ERROR, "Failed to read $name: ${e.message}")
                }
            }
        }
    }

    companion object {
        const val DEFAULT_R2_PATH = "radare2"
        const val DEFAULT_STARTUP_TIMEOUT_MS = 30_000L

        /**
         * Spawns a local `radare2 -q0` process for [target].
         *
         * Pass `"-"` for a scratch session or an IO URI such as `"malloc://512"`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun open(
            target: String,
            flags: List<String> = emptyList(),
            r2Path: String = DEFAULT_R2_PATH,
            workingDirectory: File? = null,
            environment: Map<String, String> = emptyMap(),
            startupTimeoutMs: Long = DEFAULT_STARTUP_TIMEOUT_MS,
            logger: R2PipeLogger? = null,
            processKiller: ProcessKiller = ProcessKiller.DEFAULT
        ): R2Pipe {
            require(target.isNotEmpty()) {
                "target must not be empty; use R2Pipe.openInherited() for #!pipe sessions or \"-\" for a scratch session"
            }
            requireNulFreeArgument("target", target)
            require(r2Path.isNotBlank()) { "r2Path must not be blank" }
            requireNulFreeArgument("r2Path", r2Path)
            flags.forEach { requireNulFreeArgument("flag", it) }

            val command = buildList(flags.size + 3) {
                add(r2Path)
                add("-q0")
                addAll(flags)
                add(target)
            }
            return open(
                launchSpec = LaunchSpec(
                    command = command,
                    workingDirectory = workingDirectory,
                    environment = environment
                ),
                startupTimeoutMs = startupTimeoutMs,
                logger = logger,
                processKiller = processKiller
            )
        }

        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun open(
            launchSpec: LaunchSpec,
            logger: R2PipeLogger? = null,
            processKiller: ProcessKiller = ProcessKiller.DEFAULT
        ): R2Pipe = open(launchSpec, DEFAULT_STARTUP_TIMEOUT_MS, logger, processKiller)

        /** Limits only the wait for the first NUL after spawning, not subsequent command execution. */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun open(
            launchSpec: LaunchSpec,
            startupTimeoutMs: Long,
            logger: R2PipeLogger? = null,
            processKiller: ProcessKiller = ProcessKiller.DEFAULT
        ): R2Pipe {
            require(launchSpec.command.isNotEmpty()) { "LaunchSpec command must not be empty" }
            require(startupTimeoutMs > 0) { "startupTimeoutMs must be positive" }
            val builder = ProcessBuilder(launchSpec.command)
            launchSpec.workingDirectory?.let(builder::directory)
            stripInheritedPipeEnvironment(builder.environment(), launchSpec.environment)
            builder.environment().putAll(launchSpec.environment)
            builder.redirectErrorStream(false)
            val process = builder.start()
            val stdout = StdioFrameSource(process.inputStream)
            var pipe: R2Pipe? = null
            return try {
                R2Pipe(
                    process = process,
                    stdout = stdout,
                    stdin = process.outputStream,
                    inheritedCommandLimit = null,
                    logger = logger,
                    processKiller = processKiller
                ).also {
                    pipe = it
                    it.awaitReadyMarker(startupTimeoutMs)
                }
            } catch (e: Exception) {
                pipe?.let {
                    it.running = false
                    it.closed.set(true)
                }
                try {
                    processKiller.terminate(process, true)
                } catch (cleanupError: Exception) {
                    e.addSuppressed(cleanupError)
                }
                try {
                    stdout.close()
                } catch (_: Exception) {
                }
                try {
                    process.outputStream.close()
                } catch (_: Exception) {
                }
                try {
                    process.errorStream.close()
                } catch (_: Exception) {
                }
                throw e
            }
        }

        /**
         * Attaches to an inherited `#!pipe` session exported by radare2 via `R2PIPE_IN`/`R2PIPE_OUT`
         * (POSIX) or `R2PIPE_PATH` / `r2pipe_path` (Windows named pipe).
         *
         * Closing an inherited session releases only the local stream handles and does not stop
         * the host radare2 process. Commands exceeding the transport's single-write limit are
         * rejected before dispatch; see [R2PipeSession.cmdScript] for larger requests.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun openInherited(
            logger: R2PipeLogger? = null,
            environment: Map<String, String> = System.getenv()
        ): R2Pipe {
            val pipePath = lookupEnvIgnoreCase(environment, "R2PIPE_PATH")?.trim()
            if (!pipePath.isNullOrEmpty()) {
                val fullPath = if (pipePath.startsWith("\\\\.\\pipe\\", ignoreCase = true)) {
                    pipePath
                } else {
                    "\\\\.\\pipe\\$pipePath"
                }
                val raf = RandomAccessFile(fullPath, "rw")
                val channel = raf.channel
                return try {
                    openStreams(
                        input = Channels.newInputStream(channel),
                        output = Channels.newOutputStream(channel),
                        inheritedCommandLimit = HOST_COMMAND_LIMIT,
                        logger = logger
                    )
                } catch (e: Exception) {
                    try {
                        raf.close()
                    } catch (cleanupError: Exception) {
                        e.addSuppressed(cleanupError)
                    }
                    throw e
                }
            }

            val inFdRaw = lookupEnvIgnoreCase(environment, "R2PIPE_IN")?.trim()
            val outFdRaw = lookupEnvIgnoreCase(environment, "R2PIPE_OUT")?.trim()
            if (inFdRaw.isNullOrEmpty() || outFdRaw.isNullOrEmpty()) {
                throw IOException("Not running inside a radare2 #!pipe session: R2PIPE_IN and R2PIPE_OUT are not set")
            }
            val inFd = parsePositiveFd("R2PIPE_IN", inFdRaw)
            val outFd = parsePositiveFd("R2PIPE_OUT", outFdRaw)

            val input = openPosixFdInput(inFd)
            val output = try {
                openPosixFdOutput(outFd)
            } catch (e: Exception) {
                try {
                    input.close()
                } catch (cleanupError: Exception) {
                    e.addSuppressed(cleanupError)
                }
                throw e
            }
            return openStreams(input = input, output = output, logger = logger)
        }

        internal fun openStreams(
            input: InputStream,
            output: OutputStream,
            inheritedCommandLimit: Int = posixInheritedCommandLimit(),
            logger: R2PipeLogger? = null
        ): R2Pipe {
            return R2Pipe(
                process = null,
                stdout = StdioFrameSource(input),
                stdin = output,
                inheritedCommandLimit = inheritedCommandLimit,
                logger = logger,
                processKiller = ProcessKiller.DEFAULT
            )
        }

        private fun lookupEnvIgnoreCase(env: Map<String, String>, key: String): String? {
            return env[key] ?: env.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
        }

        private fun parsePositiveFd(name: String, raw: String): Int {
            val fd = raw.toIntOrNull()
            if (fd == null || fd <= 0) {
                throw IOException("$name must be a positive integer file descriptor, got '$raw'")
            }
            return fd
        }

        private fun openPosixFdInput(fd: Int): InputStream {
            val candidates = listOf(File("/dev/fd/$fd"), File("/proc/self/fd/$fd"))
            var lastError: IOException? = null
            for (candidate in candidates) {
                try {
                    return FileInputStream(candidate)
                } catch (e: IOException) {
                    lastError = e
                }
            }
            throw IOException("Failed to open inherited pipe descriptor R2PIPE_IN=$fd", lastError)
        }

        private fun openPosixFdOutput(fd: Int): OutputStream {
            val candidates = listOf(File("/dev/fd/$fd"), File("/proc/self/fd/$fd"))
            var lastError: IOException? = null
            for (candidate in candidates) {
                try {
                    return FileOutputStream(candidate)
                } catch (e: IOException) {
                    lastError = e
                }
            }
            throw IOException("Failed to open inherited pipe descriptor R2PIPE_OUT=$fd", lastError)
        }

        // Linux (including Android) fixes PIPE_BUF at 4096. Without native fpathconf on other
        // POSIX JVMs, use the portable POSIX minimum. Windows uses message-mode named pipes.
        private fun posixInheritedCommandLimit(): Int =
            if (System.getProperty("os.name").equals("Linux", ignoreCase = true)) 4096 else 512

        private const val HOST_COMMAND_LIMIT = 8191
        private val QUIT_COMMAND_BYTES = "q\n".toByteArray(StandardCharsets.UTF_8)
        private const val GRACEFUL_SHUTDOWN_TIMEOUT_MS = 500L
        private const val STARTUP_DRAIN_TIMEOUT_MS = 500L
        private const val MAX_STARTUP_DIAGNOSTIC_CHARS = 4096
        private const val READ_CHUNK_SIZE = 16 * 1024
        private const val INITIAL_RESULT_BUFFER_SIZE = 8 * 1024
        private const val MAX_RETAINED_RESULT_BUFFER_SIZE = 256 * 1024
        private const val MAX_ARRAY_SIZE = Int.MAX_VALUE - 8
    }
}
