package top.wsdx233.r2droid.util

import android.content.Context
import android.os.Build
import android.util.Log
import org.radare.r2pipe.kotlin.LaunchSpec
import org.radare.r2pipe.kotlin.ProcessKiller
import org.radare.r2pipe.kotlin.R2Pipe
import org.radare.r2pipe.kotlin.R2PipeHttp
import org.radare.r2pipe.kotlin.R2PipeLogLevel
import org.radare.r2pipe.kotlin.R2PipeLogger
import top.wsdx233.r2droid.BuildConfig
import top.wsdx233.r2droid.core.data.prefs.SettingsManager
import java.io.File
import java.io.IOException

internal object AndroidR2PipeSupport {
    val processKiller: ProcessKiller = object : ProcessKiller {
        override fun interrupt(process: Process) {
            val pid = getProcessId(process)
            if (pid <= 0) return
            signalProcessTree(pid, 2)
            LogManager.log(LogType.INFO, "Sent SIGINT to R2 process group (pid=$pid)")
        }

        override fun terminate(process: Process, force: Boolean) {
            val pid = getProcessId(process)
            if (pid > 0) {
                val signal = if (force) 9 else 15
                signalProcessTree(pid, signal)
            }
            try {
                if (force && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    process.destroyForcibly()
                } else {
                    process.destroy()
                }
            } catch (_: Throwable) {
            }
        }

        private fun signalProcessTree(pid: Int, signal: Int) {
            // Walk descendant PIDs recursively so nested proot -> sh -> r2 processes receive the signal too.
            runShellCommand(
                "kill_tree() { local p=\$1 s=\$2; for c in \$(pgrep -P \"\$p\" 2>/dev/null); do kill_tree \"\$c\" \"\$s\"; done; kill -\$s \"\$p\" 2>/dev/null; }; " +
                    "kill -$signal -$pid 2>/dev/null; kill_tree $pid $signal"
            )
        }
    }

    fun toCoreLaunchSpec(spec: R2Runtime.LaunchSpec): LaunchSpec {
        return LaunchSpec(
            command = spec.command,
            workingDirectory = spec.workingDirectory,
            environment = spec.environment
        )
    }

    fun openStdio(
        context: Context,
        filePath: String? = null,
        flags: String = "",
        rawArgs: String? = null,
        logger: R2PipeLogger
    ): R2Pipe {
        val appCtx = context.applicationContext
        val runtimeSpec = try {
            R2Runtime.buildStdioLaunch(appCtx, filePath, flags, rawArgs)
        } catch (e: Exception) {
            LogManager.log(LogType.ERROR, "Failed to prepare R2 stdio launch: ${e.message}")
            throw e
        }
        logLaunchContext(appCtx, transport = "stdio", filePath = filePath, flags = flags, rawArgs = rawArgs, port = null, spec = runtimeSpec)
        return try {
            R2Pipe.open(
                launchSpec = toCoreLaunchSpec(runtimeSpec),
                logger = logger,
                processKiller = processKiller
            )
        } catch (e: Exception) {
            throw recordAndEnrichStartupFailure(appCtx, filePath, flags, rawArgs, e)
        }
    }

    fun openHttp(
        context: Context,
        filePath: String? = null,
        flags: String = "",
        rawArgs: String? = null,
        port: Int,
        logger: R2PipeLogger
    ): R2PipeHttp {
        val appCtx = context.applicationContext
        val runtimeSpec = try {
            R2Runtime.buildHttpLaunch(appCtx, filePath, flags, rawArgs, port)
        } catch (e: Exception) {
            LogManager.log(LogType.ERROR, "Failed to prepare R2 HTTP launch (port=$port): ${e.message}")
            throw e
        }
        logLaunchContext(appCtx, transport = "http", filePath = filePath, flags = flags, rawArgs = rawArgs, port = port, spec = runtimeSpec)
        return try {
            R2PipeHttp.spawn(
                launchSpec = toCoreLaunchSpec(runtimeSpec),
                port = port,
                logger = logger,
                processKiller = processKiller
            )
        } catch (e: Exception) {
            throw recordAndEnrichStartupFailure(appCtx, filePath, flags, rawArgs, e)
        }
    }

    private fun logLaunchContext(
        context: Context,
        transport: String,
        filePath: String?,
        flags: String,
        rawArgs: String?,
        port: Int?,
        spec: R2Runtime.LaunchSpec
    ) {
        val useProot = SettingsManager.useProotMode
        val modeDesc = if (useProot) {
            "proot(mode=${SettingsManager.prootBuildMode}, alias=${SettingsManager.prootRootfsAlias}, ready=${ProotInstaller.isEnvironmentReady(context)})"
        } else {
            "direct(bundledR2=${AppVariant.bundledR2Available})"
        }
        val transportDesc = if (port != null) "$transport(port=$port)" else transport
        val targetDesc = when {
            filePath != null -> {
                val f = File(filePath)
                "file=$filePath (exists=${f.exists()}, isFile=${f.isFile}, canRead=${f.canRead()}, size=${if (f.exists()) f.length() else -1}B)"
            }
            !rawArgs.isNullOrBlank() -> "rawArgs=$rawArgs"
            else -> "empty(-)"
        }
        val flagsDesc = if (flags.isNotBlank()) ", flags=$flags" else ""
        LogManager.log(
            LogType.INFO,
            "[R2Launch] transport=$transportDesc, runtime=$modeDesc, $targetDesc$flagsDesc, cwd=${spec.workingDirectory.absolutePath}"
        )
        LogManager.log(LogType.COMMAND, spec.command.joinToString(" "))
    }

    private fun recordAndEnrichStartupFailure(
        context: Context,
        filePath: String?,
        flags: String,
        rawArgs: String?,
        error: Exception
    ): Exception {
        val hints = collectStartupDiagnosticHints(context, filePath, flags, rawArgs)
        hints.forEach { hint ->
            LogManager.log(LogType.WARNING, "[Diagnostic] $hint")
        }
        val baseMessage = error.message ?: error.javaClass.simpleName
        val fullErrorLog = buildString {
            append("[R2StartupError] ").append(error.javaClass.name).append(": ").append(baseMessage)
            error.cause?.let { cause ->
                append("\nCaused by: ").append(cause.javaClass.name).append(": ").append(cause.message)
            }
        }
        LogManager.log(LogType.ERROR, fullErrorLog)

        if (hints.isEmpty()) return error
        val enrichedMessage = buildString {
            append(baseMessage)
            append("\n\n[Diagnostics]\n")
            hints.forEachIndexed { index, hint ->
                if (index > 0) append('\n')
                append("• ").append(hint)
            }
        }
        return IOException(enrichedMessage, error)
    }

    internal fun collectStartupDiagnosticHints(
        context: Context,
        filePath: String? = null,
        flags: String = "",
        rawArgs: String? = null
    ): List<String> {
        val hints = mutableListOf<String>()
        if (filePath != null) {
            val f = File(filePath)
            when {
                !f.exists() -> hints += "Target file does not exist: $filePath"
                !f.isFile -> hints += "Target path is not a regular file: $filePath"
                !f.canRead() -> hints += "Target file is not readable (permission denied): $filePath"
                f.length() == 0L -> hints += "Target file is empty (0 bytes): $filePath"
            }
        }
        if (SettingsManager.useProotMode) {
            val buildMode = SettingsManager.prootBuildMode
            if (buildMode == "custom") {
                val customCmd = SettingsManager.prootCustomCommand
                if (customCmd.isBlank()) {
                    hints += "Custom Proot command is empty in Settings."
                }
            } else {
                val prootBin = ProotInstaller.getProotBinary(context)
                val rootfsDir = ProotInstaller.getRootfsDir(context)
                if (!prootBin.exists() || !prootBin.canExecute()) {
                    hints += "Proot binary is missing or not executable: ${prootBin.absolutePath}"
                }
                if (!ProotInstaller.isEnvironmentReady(context)) {
                    hints += "Proot Ubuntu environment is not marked ready. Complete setup in Settings -> Proot."
                }
                val guestR2Candidates = listOf(
                    File(rootfsDir, "usr/local/bin/r2"),
                    File(rootfsDir, "usr/bin/r2"),
                    File(rootfsDir, "bin/r2")
                )
                if (rootfsDir.isDirectory && guestR2Candidates.none { it.exists() }) {
                    hints += "radare2 (r2) was not found inside the Proot rootfs (/usr/local/bin/r2 or /usr/bin/r2). If using Manual Proot setup, make sure radare2 is installed in the container."
                }
            }
        } else {
            val hostR2 = File(context.filesDir, "radare2/bin/r2")
            val hostLibDir = File(context.filesDir, "radare2/lib")
            if (!AppVariant.bundledR2Available) {
                hints += "This APK is a prootOnly build without bundled host radare2, but Proot mode is disabled."
            } else {
                if (!hostR2.exists()) {
                    hints += "Bundled radare2 binary is missing: ${hostR2.absolutePath}"
                } else if (!hostR2.canExecute()) {
                    hints += "Bundled radare2 binary is not executable: ${hostR2.absolutePath}"
                }
                if (!hostLibDir.isDirectory) {
                    hints += "Bundled radare2 library directory is missing: ${hostLibDir.absolutePath}"
                }
            }
        }
        if (rawArgs?.contains("frida://") == true) {
            hints += "r2frida session failed to attach/spawn. Check that frida-server is running, the target app/PID exists, and the r2frida plugin is installed."
        }
        if (flags.isNotBlank()) {
            hints += "Custom startup flags were used: '$flags'. Verify that the flags are valid radare2 arguments."
        }
        return hints
    }

    fun logger(tag: String, suppressKnownR2FridaWarnings: Boolean = false): R2PipeLogger {
        return R2PipeLogger { level, message ->
            if (suppressKnownR2FridaWarnings && shouldSuppressR2FridaRegisterWarning(message)) {
                Log.d(tag, "Suppressed r2frida register warning: $message")
                return@R2PipeLogger
            }

            when (level) {
                R2PipeLogLevel.DEBUG -> Log.d(tag, message)
                R2PipeLogLevel.INFO -> Log.i(tag, message)
                R2PipeLogLevel.WARNING -> Log.w(tag, message)
                R2PipeLogLevel.ERROR -> Log.e(tag, message)
            }

            val logType = when (level) {
                R2PipeLogLevel.DEBUG, R2PipeLogLevel.INFO -> LogType.INFO
                R2PipeLogLevel.WARNING -> LogType.WARNING
                R2PipeLogLevel.ERROR -> LogType.ERROR
            }
            LogManager.log(logType, message)
        }
    }

    private fun shouldSuppressR2FridaRegisterWarning(message: String): Boolean {
        val trimmed = message.trim()
        if (trimmed == "ERROR: Register not found") return true
        if (!trimmed.startsWith("ERROR: ar: Unknown register ")) return false
        val name = trimmed.substringAfter("'").substringBefore("'")
        return name in setOf(
            "sb", "sl", "fp", "ip", "lr", "sp", "pc", "cpsr", "apsr", "xpsr",
            "r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "r10", "r11", "r12", "r13", "r14", "r15"
        ) || Regex("[wx]\\d+").matches(name)
    }

    private fun runShellCommand(command: String) {
        var process: Process? = null
        try {
            process = Runtime.getRuntime().exec(arrayOf("/system/bin/sh", "-c", command))
            process.outputStream.close()
            process.inputStream.close()
            process.errorStream.close()
            waitForProcessBounded(process, 1_000L)
        } catch (e: Exception) {
            LogManager.log(LogType.WARNING, "Failed to run shell command: ${e.message}")
        } finally {
            try {
                process?.destroy()
            } catch (_: Exception) {
            }
        }
    }

    private fun waitForProcessBounded(process: Process, timeoutMs: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            return
        }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            try {
                process.exitValue()
                return
            } catch (_: IllegalThreadStateException) {
                try {
                    Thread.sleep(20L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    private fun getProcessId(process: Process): Int {
        return try {
            val field = process.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            field.getInt(process)
        } catch (_: Exception) {
            -1
        }
    }
}
