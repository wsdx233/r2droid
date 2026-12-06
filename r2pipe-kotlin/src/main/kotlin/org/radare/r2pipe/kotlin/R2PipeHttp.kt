package org.radare.r2pipe.kotlin

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class R2PipeHttp private constructor(
    private val baseUrl: HttpUrl,
    private val process: Process?,
    private val options: R2PipeHttpOptions,
    private val logger: R2PipeLogger?,
    private val processKiller: ProcessKiller
) : R2PipeSession {
    /** Normalized base URL of the radare2 HTTP server. */
    val serverUrl: String
        get() = baseUrl.toString()

    @Volatile
    private var running = true

    private val commandEndpoint = run {
        val trimmed = baseUrl.encodedPath.trimEnd('/')
        val cmdPath = if (trimmed.endsWith("/cmd")) "$trimmed/" else "$trimmed/cmd/"
        baseUrl.newBuilder().encodedPath(cmdPath).build()
    }
    private val requestLock = Any()
    private val startupDiagnosticLock = Any()
    private var startupStderr: StringBuilder? = StringBuilder()
    private var startupStdout: StringBuilder? = StringBuilder()
    @Volatile
    private var stdoutThread: Thread? = null
    @Volatile
    private var stderrThread: Thread? = null
    @Volatile
    private var closed = false
    private val activeRequests = mutableMapOf<Call, HttpResponseInputStream?>()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(options.connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(options.readTimeoutMs, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            // Fail at the wire response, before OkHttp can redirect or replay a 503 (Retry-After: 0).
            val response = chain.proceed(chain.request())
            if (response.code != 200) {
                response.close()
                throw IOException("HTTP ${response.code} from r2 server")
            }
            response
        }
        .build()

    override fun cmd(command: String): String {
        val call = registerCommand(command)
        return try {
            openResponse(call).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            updateRunningState()
            throw if (e is R2PipeException) e else R2PipeException("HTTP cmd failed: ${e.message}", e)
        }
    }

    override fun cmdStream(command: String): InputStream {
        val call = registerCommand(command)
        return try {
            openResponse(call)
        } catch (e: Exception) {
            updateRunningState()
            throw if (e is R2PipeException) e else R2PipeException("HTTP cmd stream failed: ${e.message}", e)
        }
    }

    override fun interrupt() {
        val currentProcess = process ?: return
        try {
            processKiller.interrupt(currentProcess)
        } catch (_: Exception) {
        }
    }

    override fun forceClose() {
        try {
            closeRequests()
            process?.let { proc ->
                closeProcessStreams(proc)
                processKiller.terminate(proc, true)
            }
        } finally {
            shutdownHttpClient()
        }
    }

    override fun close() {
        if (!closeRequests()) return
        try {
            val currentProcess = process ?: return
            if (currentProcess.isAliveCompat()) {
                try {
                    httpClient.newBuilder()
                        .connectTimeout(1, TimeUnit.SECONDS)
                        .readTimeout(1, TimeUnit.SECONDS)
                        .callTimeout(1, TimeUnit.SECONDS)
                        .build()
                        .newCall(commandRequest("q"))
                        .execute().use { }
                } catch (_: Exception) {
                }
                if (!currentProcess.waitForExitCompat(GRACEFUL_SHUTDOWN_TIMEOUT_MS)) {
                    processKiller.terminate(currentProcess, false)
                }
            }
            closeProcessStreams(currentProcess)
        } finally {
            shutdownHttpClient()
        }
    }

    private fun closeProcessStreams(proc: Process) {
        try { proc.outputStream.close() } catch (_: Exception) {}
        try { proc.inputStream.close() } catch (_: Exception) {}
        try { proc.errorStream.close() } catch (_: Exception) {}
    }

    private fun shutdownHttpClient() {
        try { httpClient.dispatcher.cancelAll() } catch (_: Exception) {}
        try { httpClient.connectionPool.evictAll() } catch (_: Exception) {}
        try { httpClient.dispatcher.executorService.shutdown() } catch (_: Exception) {}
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

    private fun ensureRunning() {
        if (!isRunning()) {
            throw IllegalStateException("R2 HTTP server is not running")
        }
    }

    private fun updateRunningState() {
        val currentProcess = process ?: return
        if (!currentProcess.isAliveCompat()) {
            running = false
        }
    }

    private fun commandRequest(command: String): Request {
        requireNulFreeCommand(command)
        val request = Request.Builder()
        options.headers.forEach { (name, value) ->
            request.header(name, value)
        }
        return when (command) {
            // Even percent-encoded dot segments normalize away in HTTP URLs. r2 also accepts raw command bodies.
            ".", ".." -> request.url(commandEndpoint).post(command.toRequestBody(COMMAND_TEXT))
            else -> {
                val url = commandEndpoint.newBuilder().addEncodedPathSegment(encodeR2Command(command)).build()
                request.url(url).get()
            }
        }.build()
    }

    private fun registerCommand(command: String): Call = synchronized(requestLock) {
        ensureRunning()
        httpClient.newCall(commandRequest(command)).also { activeRequests[it] = null }
    }

    private fun openResponse(call: Call): HttpResponseInputStream {
        var response: Response? = null
        try {
            response = call.execute()
            val stream = HttpResponseInputStream(call, response) {
                synchronized(requestLock) { activeRequests.remove(call) }
            }
            val accepted = synchronized(requestLock) {
                if (closed) {
                    false
                } else {
                    activeRequests[call] = stream
                    true
                }
            }
            if (!accepted) throw IOException("R2 HTTP session closed during request")
            return stream
        } catch (e: Exception) {
            call.cancel()
            try {
                response?.close()
            } catch (cleanupError: Exception) {
                e.addSuppressed(cleanupError)
            } finally {
                synchronized(requestLock) { activeRequests.remove(call) }
            }
            throw e
        }
    }

    private fun closeRequests(): Boolean {
        val requests = synchronized(requestLock) {
            if (closed) return false
            closed = true
            running = false
            activeRequests.toList().also { activeRequests.clear() }
        }
        // Cancel sockets before closing streams: a stream may be blocked in read().
        requests.forEach { (call, _) -> call.cancel() }
        requests.forEach { (_, stream) ->
            try {
                stream?.close()
            } catch (_: Exception) {
            }
        }
        return true
    }

    private fun waitForHttpReady(maxRetries: Int, intervalMs: Long) {
        val currentProcess = requireNotNull(process)
        val probeClient = httpClient.newBuilder()
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(500, TimeUnit.MILLISECONDS)
            .callTimeout(1, TimeUnit.SECONDS)
            .build()
        try {
            repeat(maxRetries) { attempt ->
                val ready = try {
                    probeClient.newCall(commandRequest("?V")).execute().use { response ->
                        response.body.byteStream().bufferedReader(StandardCharsets.UTF_8).use { reader ->
                            reader.readLine()?.startsWith("radare2 ") == true
                        }
                    }
                } catch (_: IOException) {
                    false
                }
                val exitCode = try {
                    currentProcess.exitValue()
                } catch (_: IllegalThreadStateException) {
                    null
                }
                if (exitCode != null) {
                    running = false
                    awaitStartupDrainOnFailure()
                    throw IllegalStateException(
                        buildStartupFailureMessage("R2 HTTP process exited before becoming ready (exit code $exitCode)")
                    )
                }
                if (ready) {
                    logger?.log(R2PipeLogLevel.INFO, "R2 HTTP server ready at $baseUrl")
                    return
                }
                if (attempt + 1 < maxRetries && intervalMs > 0) Thread.sleep(intervalMs)
            }
            throw IllegalStateException(
                buildStartupFailureMessage("R2 HTTP server did not become ready within ${maxRetries * intervalMs}ms")
            )
        } finally {
            synchronized(startupDiagnosticLock) {
                startupStderr = null
                startupStdout = null
            }
        }
    }

    private fun awaitStartupDrainOnFailure() {
        try {
            stderrThread?.join(STARTUP_DRAIN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        } catch (_: Exception) {
        }
        try {
            stdoutThread?.join(STARTUP_DRAIN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
        }
    }

    private fun buildStartupFailureMessage(baseMessage: String): String {
        val (capturedStderr, capturedStdout) = synchronized(startupDiagnosticLock) {
            startupStderr?.toString()?.trim().orEmpty() to startupStdout?.toString()?.trim().orEmpty()
        }
        return buildString {
            append(baseMessage)
            if (capturedStderr.isNotEmpty()) {
                append("\nstderr:\n").append(capturedStderr)
            }
            if (capturedStdout.isNotEmpty()) {
                append("\nstdout:\n").append(capturedStdout)
            }
        }
    }

    private fun startDrainThread(
        name: String,
        stream: InputStream,
        level: R2PipeLogLevel,
        prefix: String,
        isStderr: Boolean
    ): Thread {
        return thread(name = name, isDaemon = true) {
            try {
                InputStreamReader(stream, StandardCharsets.UTF_8).buffered().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(startupDiagnosticLock) {
                            val target = if (isStderr) startupStderr else startupStdout
                            target?.let { buf ->
                                if (buf.length < MAX_STARTUP_DIAGNOSTIC_CHARS) {
                                    if (buf.isNotEmpty()) buf.append('\n')
                                    val remaining = MAX_STARTUP_DIAGNOSTIC_CHARS - buf.length
                                    buf.append(line.take(remaining))
                                }
                            }
                        }
                        logger?.log(level, "$prefix$line")
                    }
                }
            } catch (e: Exception) {
                if (!closed && running) {
                    logger?.log(R2PipeLogLevel.ERROR, "Failed to read $name: ${e.message}")
                }
            }
        }
    }

    companion object {
        private val COMMAND_TEXT = "text/plain; charset=utf-8".toMediaType()
        private const val HEX_DIGITS = "0123456789ABCDEF"
        private const val GRACEFUL_SHUTDOWN_TIMEOUT_MS = 500L
        private const val STARTUP_DRAIN_TIMEOUT_MS = 500L
        private const val MAX_STARTUP_DIAGNOSTIC_CHARS = 4096

        /**
         * Connects to an existing radare2 HTTP(S) server.
         *
         * Accepts an optional path prefix and optional trailing `/cmd` or `/cmd/` suffix,
         * but rejects queries and fragments.
         */
        @JvmStatic
        @JvmOverloads
        fun connect(
            baseUrl: String,
            logger: R2PipeLogger? = null,
            processKiller: ProcessKiller = ProcessKiller.DEFAULT,
            options: R2PipeHttpOptions = R2PipeHttpOptions.DEFAULT
        ): R2PipeHttp {
            val url = baseUrl.toHttpUrl()
            require(url.encodedQuery == null && url.encodedFragment == null) {
                "The r2 HTTP base URL must not contain a query or fragment"
            }
            return R2PipeHttp(
                baseUrl = url,
                process = null,
                options = options,
                logger = logger,
                processKiller = processKiller
            )
        }

        /**
         * Spawns a local `radare2 -qc=H` HTTP server for [target].
         *
         * Pass `port = 0` to automatically select an available loopback port (inspectable via [serverUrl]).
         */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun spawn(
            target: String,
            port: Int = 0,
            flags: List<String> = emptyList(),
            r2Path: String = R2Pipe.DEFAULT_R2_PATH,
            workingDirectory: File? = null,
            environment: Map<String, String> = emptyMap(),
            logger: R2PipeLogger? = null,
            processKiller: ProcessKiller = ProcessKiller.DEFAULT,
            maxRetries: Int = 30,
            intervalMs: Long = 200,
            options: R2PipeHttpOptions = R2PipeHttpOptions.DEFAULT
        ): R2PipeHttp {
            require(target.isNotEmpty()) { "target must not be empty" }
            requireNulFreeArgument("target", target)
            require(r2Path.isNotBlank()) { "r2Path must not be blank" }
            requireNulFreeArgument("r2Path", r2Path)
            flags.forEach { requireNulFreeArgument("flag", it) }
            require(port in 0..65535) { "HTTP port must be between 0 and 65535" }

            val resolvedPort = if (port == 0) allocateLoopbackPort() else port
            val command = buildList(flags.size + 5) {
                add(r2Path)
                add("-qc=H")
                add("-e")
                add("http.port=$resolvedPort")
                addAll(flags)
                add(target)
            }
            return spawn(
                launchSpec = LaunchSpec(
                    command = command,
                    workingDirectory = workingDirectory,
                    environment = environment
                ),
                port = resolvedPort,
                logger = logger,
                processKiller = processKiller,
                maxRetries = maxRetries,
                intervalMs = intervalMs,
                options = options
            )
        }

        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun spawn(
            launchSpec: LaunchSpec,
            port: Int,
            logger: R2PipeLogger? = null,
            processKiller: ProcessKiller = ProcessKiller.DEFAULT,
            maxRetries: Int = 30,
            intervalMs: Long = 200,
            options: R2PipeHttpOptions = R2PipeHttpOptions.DEFAULT
        ): R2PipeHttp {
            require(launchSpec.command.isNotEmpty()) { "LaunchSpec command must not be empty" }
            require(port in 1..65535) { "HTTP port must be between 1 and 65535" }
            require(maxRetries > 0) { "maxRetries must be positive" }
            require(intervalMs >= 0) { "intervalMs must not be negative" }
            try {
                ServerSocket().use { socket ->
                    socket.bind(InetSocketAddress("127.0.0.1", port))
                }
            } catch (e: BindException) {
                throw IllegalStateException("R2 HTTP port $port is already in use", e)
            }
            val builder = ProcessBuilder(launchSpec.command)
            launchSpec.workingDirectory?.let(builder::directory)
            stripInheritedPipeEnvironment(builder.environment(), launchSpec.environment)
            builder.environment().putAll(launchSpec.environment)
            builder.redirectErrorStream(false)
            val process = builder.start()
            val client = R2PipeHttp(
                baseUrl = "http://127.0.0.1:$port".toHttpUrl(),
                process = process,
                options = options,
                logger = logger,
                processKiller = processKiller
            )
            try {
                client.stdoutThread = client.startDrainThread(
                    name = "r2pipe-http-stdout",
                    stream = process.inputStream,
                    level = R2PipeLogLevel.INFO,
                    prefix = "[r2-http-stdout] ",
                    isStderr = false
                )
                client.stderrThread = client.startDrainThread(
                    name = "r2pipe-http-stderr",
                    stream = process.errorStream,
                    level = R2PipeLogLevel.WARNING,
                    prefix = "",
                    isStderr = true
                )
                client.waitForHttpReady(maxRetries, intervalMs)
                return client
            } catch (e: Exception) {
                try {
                    client.forceClose()
                } catch (cleanupError: Exception) {
                    e.addSuppressed(cleanupError)
                }
                throw e
            }
        }

        private fun allocateLoopbackPort(): Int {
            return ServerSocket().use { socket ->
                socket.bind(InetSocketAddress("127.0.0.1", 0))
                socket.localPort
            }
        }

        private fun encodeR2Command(command: String): String {
            val output = StringBuilder(command.length)
            for (byte in command.toByteArray(StandardCharsets.UTF_8)) {
                val code = byte.toInt() and 0xFF
                if (code in 'A'.code..'Z'.code || code in 'a'.code..'z'.code ||
                    code in '0'.code..'9'.code || code == '-'.code || code == '_'.code ||
                    code == '.'.code || code == '~'.code
                ) {
                    output.append(code.toChar())
                } else {
                    output.append('%')
                    output.append(HEX_DIGITS[code ushr 4])
                    output.append(HEX_DIGITS[code and 0x0F])
                }
            }
            return output.toString()
        }
    }
}
