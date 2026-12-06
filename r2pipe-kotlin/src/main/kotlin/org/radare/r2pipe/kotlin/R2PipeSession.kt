package org.radare.r2pipe.kotlin

import java.io.File
import java.io.IOException
import java.io.InputStream

interface R2PipeSession : AutoCloseable {
    fun cmd(command: String): String

    /**
     * Executes a JSON-producing r2 command unchanged and parses the response into an [R2JsonValue].
     *
     * Pass the complete JSON-producing command including `j` (for example, `cmdj("pdj 10 @ 0x1000")`).
     * Throws [R2PipeJsonException] if the output is empty or not valid JSON.
     */
    fun cmdj(command: String): R2JsonValue = R2Json.parse(cmd(command))

    /**
     * Executes a command and decodes its raw response with a caller-supplied parser
     * (for example, `kotlinx.serialization`, Jackson, Gson, or `org.json`).
     */
    fun <T> cmdj(command: String, parse: (String) -> T): T = parse(cmd(command))

    /**
     * Streams the command response. With [R2Pipe], NUL terminates both streamed and buffered
     * responses; request hex text with `p8` rather than raw `pr` output for arbitrary bytes.
     */
    fun cmdStream(command: String): InputStream

    fun interrupt()

    fun forceClose()

    fun isRunning(): Boolean

    /** Alias for [close] matching cross-language r2pipe conventions. */
    fun quit() = close()

    override fun close()

    companion object {
        /**
         * Opens a session by auto-detecting the transport from [target]:
         * - `""` or `"#!pipe"` attaches to an inherited `#!pipe` host (`R2PIPE_IN`/`R2PIPE_OUT`).
         * - `"http://..."` or `"https://..."` connects to an existing radare2 HTTP server.
         * - Any other target spawns a local `radare2 -q0` process.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun open(
            target: String = "",
            flags: List<String> = emptyList(),
            r2Path: String = R2Pipe.DEFAULT_R2_PATH,
            workingDirectory: File? = null,
            environment: Map<String, String> = emptyMap(),
            startupTimeoutMs: Long = R2Pipe.DEFAULT_STARTUP_TIMEOUT_MS,
            logger: R2PipeLogger? = null,
            processKiller: ProcessKiller = ProcessKiller.DEFAULT
        ): R2PipeSession {
            return when {
                target.isEmpty() || target == "#!pipe" -> R2Pipe.openInherited(logger = logger)
                target.startsWith("http://", ignoreCase = true) ||
                    target.startsWith("https://", ignoreCase = true) -> R2PipeHttp.connect(
                    baseUrl = target,
                    logger = logger,
                    processKiller = processKiller
                )
                else -> R2Pipe.open(
                    target = target,
                    flags = flags,
                    r2Path = r2Path,
                    workingDirectory = workingDirectory,
                    environment = environment,
                    startupTimeoutMs = startupTimeoutMs,
                    logger = logger,
                    processKiller = processKiller
                )
            }
        }
    }
}

internal fun requireNulFreeCommand(command: String) {
    require('\u0000' !in command) { "R2 commands must not contain NUL bytes" }
}

internal fun requireNulFreeArgument(name: String, value: String) {
    require('\u0000' !in value) { "$name must not contain NUL bytes" }
}

internal fun stripInheritedPipeEnvironment(
    builderEnv: MutableMap<String, String>,
    explicitEnv: Map<String, String>
) {
    val keysToRemove = builderEnv.keys.filter { key ->
        INHERITED_PIPE_ENV_KEYS.any { it.equals(key, ignoreCase = true) } &&
            explicitEnv.keys.none { it.equals(key, ignoreCase = true) }
    }
    keysToRemove.forEach(builderEnv::remove)
}

internal fun Process.isAliveCompat(): Boolean = try {
    exitValue()
    false
} catch (_: IllegalThreadStateException) {
    true
}

internal fun Process.waitForExitCompat(timeoutMs: Long): Boolean {
    return try {
        waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (_: NoSuchMethodError) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (!isAliveCompat()) return true
            try {
                Thread.sleep(15L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return !isAliveCompat()
            }
        }
        !isAliveCompat()
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        !isAliveCompat()
    }
}

private val INHERITED_PIPE_ENV_KEYS = listOf("R2PIPE_IN", "R2PIPE_OUT", "R2PIPE_PATH")
