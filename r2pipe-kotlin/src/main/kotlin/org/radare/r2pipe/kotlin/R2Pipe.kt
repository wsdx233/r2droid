package org.radare.r2pipe.kotlin

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.min

class R2Pipe private constructor(
    private val process: Process,
    private val stdout: StdioFrameSource,
    private val stdin: OutputStream,
    private val logger: R2PipeLogger?,
    private val processKiller: ProcessKiller
) : R2PipeSession {
    @Volatile
    private var running = true

    private val closed = AtomicBoolean(false)
    private val commandLock = Any()
    private val startupDiagnosticLock = Any()
    private var startupStderr: StringBuilder? = StringBuilder()

    @Volatile
    private var activeStream: NullDelimitedInputStream? = null

    private val readBuffer: ByteBuffer = ByteBuffer.allocate(StdioFrameSource.BUFFER_SIZE)
    private var resultBuffer: ByteBuffer = ByteBuffer.allocateDirect(INITIAL_RESULT_BUFFER_SIZE)
    private var overflowChunks: MutableList<ByteArray>? = null
    private var overflowSize: Int = 0
    private val stderrThread: Thread

    init {
        stderrThread = startDrainThread(
            name = "r2pipe-stderr",
            stream = process.errorStream,
            level = R2PipeLogLevel.WARNING,
            prefix = ""
        )
    }

    override fun cmd(command: String): String = synchronized(commandLock) {
        ensureCommandAvailable(command)
        try {
            val stream = beginResponse()
            writeCommand(command)
            readUntilNull(stream)
        } catch (e: Exception) {
            forceClose()
            throw RuntimeException("Cmd execution failed: ${e.message}", e)
        }
    }

    override fun cmdStream(command: String): InputStream = synchronized(commandLock) {
        ensureCommandAvailable(command)
        try {
            val stream = beginResponse()
            writeCommand(command)
            stream
        } catch (e: Exception) {
            forceClose()
            throw RuntimeException("Cmd stream failed: ${e.message}", e)
        }
    }

    override fun interrupt() {
        if (!running) return
        try {
            processKiller.interrupt(process)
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
        return try {
            process.exitValue()
            running = false
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    private fun ensureCommandAvailable(command: String) {
        if (!isRunning()) {
            throw IllegalStateException("R2 process is not running")
        }
        check(activeStream == null) { "The previous R2 response stream is still active" }
        requireNulFreeCommand(command)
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
        if (!closed.compareAndSet(false, true)) {
            if (force) {
                try {
                    process.exitValue()
                } catch (_: IllegalThreadStateException) {
                    processKiller.terminate(process, true)
                }
            }
            return
        }
        activeStream = null
        try {
            processKiller.terminate(process, force)
        } finally {
            closeStreams()
        }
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
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STARTUP_DRAIN_TIMEOUT_MS)
        while (System.nanoTime() < deadline) {
            try {
                process.exitValue()
                break
            } catch (_: IllegalThreadStateException) {
                try {
                    Thread.sleep(15L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
        try {
            stderrThread.join(STARTUP_DRAIN_TIMEOUT_MS)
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
        val exitCode = try {
            process.exitValue()
        } catch (_: IllegalThreadStateException) {
            null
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


    private fun writeCommand(command: String) {
        val request = if ('\n' in command || '\r' in command) {
            buildString(command.length) {
                var previousWasCarriageReturn = false
                for (character in command) {
                    if (character != '\n' || !previousWasCarriageReturn) {
                        append(if (character == '\n' || character == '\r') ';' else character)
                    }
                    previousWasCarriageReturn = character == '\r'
                }
            }
        } else {
            command
        }
        stdin.write(request.toByteArray(StandardCharsets.UTF_8))
        stdin.write('\n'.code)
        stdin.flush()
    }

    private fun readUntilNull(stream: InputStream): String {
        resetResultBuffer()
        while (true) {
            val count = stream.read(readBuffer.array(), 0, readBuffer.capacity())
            if (count == -1) break
            readBuffer.clear()
            readBuffer.limit(count)
            appendResult(readBuffer)
        }
        return finishResult()
    }

    private fun resetResultBuffer() {
        resultBuffer.clear()
        overflowChunks = null
        overflowSize = 0
    }


    private fun appendResult(source: ByteBuffer) {
        val length = source.remaining()
        if (length == 0) return

        val needed = resultBuffer.position() + length
        if (overflowChunks == null && needed <= MAX_RETAINED_RESULT_BUFFER_SIZE) {
            ensureResultCapacity(needed)
            resultBuffer.put(source)
            return
        }

        val chunks = overflowChunks ?: mutableListOf<ByteArray>().also { overflowChunks = it }
        while (source.hasRemaining()) {
            val chunkSize = min(source.remaining(), OVERFLOW_CHUNK_SIZE)
            val chunk = ByteArray(chunkSize)
            source.get(chunk)
            chunks += chunk
            overflowSize += chunkSize
        }
    }

    private fun ensureResultCapacity(needed: Int) {
        if (needed <= resultBuffer.capacity()) return

        var newSize = resultBuffer.capacity()
        while (newSize < needed && newSize < MAX_RETAINED_RESULT_BUFFER_SIZE) {
            newSize *= 2
        }
        newSize = min(newSize, MAX_RETAINED_RESULT_BUFFER_SIZE)

        val newBuffer = ByteBuffer.allocateDirect(newSize)
        resultBuffer.flip()
        newBuffer.put(resultBuffer)
        resultBuffer = newBuffer
    }

    private fun finishResult(): String {
        val retainedSize = resultBuffer.position()
        val totalSize = retainedSize.toLong() + overflowSize.toLong()
        if (totalSize == 0L) return ""
        if (totalSize > Int.MAX_VALUE) {
            throw IOException("R2 command output is too large: $totalSize bytes")
        }

        val bytes = ByteArray(totalSize.toInt())
        resultBuffer.flip()
        resultBuffer.get(bytes, 0, retainedSize)

        var offset = retainedSize
        overflowChunks?.forEach { chunk ->
            System.arraycopy(chunk, 0, bytes, offset, chunk.size)
            offset += chunk.size
        }
        overflowChunks = null
        overflowSize = 0

        return String(bytes, StandardCharsets.UTF_8)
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
        try {
            process.errorStream.close()
        } catch (_: Exception) {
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
            require(startupTimeoutMs > 0) { "startupTimeoutMs must be positive" }
            val builder = ProcessBuilder(launchSpec.command)
            launchSpec.workingDirectory?.let(builder::directory)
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

        private const val DEFAULT_STARTUP_TIMEOUT_MS = 30_000L
        private const val STARTUP_DRAIN_TIMEOUT_MS = 500L
        private const val MAX_STARTUP_DIAGNOSTIC_CHARS = 4096
        private const val INITIAL_RESULT_BUFFER_SIZE = 512 * 1024
        private const val MAX_RETAINED_RESULT_BUFFER_SIZE = 4 * 1024 * 1024
        private const val OVERFLOW_CHUNK_SIZE = 256 * 1024

    }
}
