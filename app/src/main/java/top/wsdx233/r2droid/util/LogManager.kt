package top.wsdx233.r2droid.util

import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import top.wsdx233.r2droid.BuildConfig
import top.wsdx233.r2droid.core.data.prefs.SettingsManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class LogType {
    COMMAND, OUTPUT, INFO, WARNING, ERROR
}

private val logIdGenerator = AtomicLong(0L)

data class LogEntry(
    val id: Long = logIdGenerator.incrementAndGet(),
    val timestamp: Long = System.currentTimeMillis(),
    val type: LogType,
    val message: String
)

object LogManager {
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs = _logs.asStateFlow()

    private const val MAX_LOG_MESSAGE_LENGTH = 2000

    fun log(type: LogType, message: String) {
        val truncatedMessage = if (message.length > MAX_LOG_MESSAGE_LENGTH) {
            message.take(MAX_LOG_MESSAGE_LENGTH) + "... (truncated ${message.length - MAX_LOG_MESSAGE_LENGTH} chars)"
        } else {
            message
        }
        val entry = LogEntry(type = type, message = truncatedMessage)
        val maxEntries = SettingsManager.maxLogEntries.coerceAtLeast(1)
        _logs.update { currentLogs ->
            if (currentLogs.size >= maxEntries) {
                currentLogs.drop(currentLogs.size - maxEntries + 1) + entry
            } else {
                currentLogs + entry
            }
        }
    }

    fun clear() {
        _logs.value = emptyList()
    }

    fun buildDiagnosticReport(
        context: Context,
        errorMessage: String? = null,
        logEntries: List<LogEntry> = _logs.value
    ): String {
        val appCtx = context.applicationContext
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val nowStr = timeFmt.format(Date())
        val useProot = runCatching { SettingsManager.useProotMode }.getOrDefault(false)
        val prootBuildMode = runCatching { SettingsManager.prootBuildMode }.getOrDefault("unknown")
        val prootAlias = runCatching { SettingsManager.prootRootfsAlias }.getOrDefault("unknown")
        val prootReady = runCatching { ProotInstaller.isEnvironmentReady(appCtx) }.getOrDefault(false)
        val useHttp = runCatching { SettingsManager.useHttpMode }.getOrDefault(false)
        val httpPort = runCatching { SettingsManager.httpPort }.getOrDefault(0)
        val hostR2 = File(appCtx.filesDir, "radare2/bin/r2")
        val prootBin = ProotInstaller.getProotBinary(appCtx)
        val rootfsDir = ProotInstaller.getRootfsDir(appCtx)
        val guestR2Exists = listOf("usr/local/bin/r2", "usr/bin/r2", "bin/r2").any {
            File(rootfsDir, it).exists()
        }

        return buildString {
            appendLine("=== R2Droid Diagnostic Report ===")
            appendLine("Generated: $nowStr")
            appendLine("App Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) [${BuildConfig.BUILD_TYPE}]")
            appendLine("Variant: prootOnly=${AppVariant.isProotOnlyBuild}, forceProot=${AppVariant.forceProotMode}, bundledR2=${AppVariant.bundledR2Available}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.PRODUCT})")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
            appendLine("Runtime Mode: useProot=$useProot (buildMode=$prootBuildMode, alias=$prootAlias, ready=$prootReady)")
            appendLine("Transport: useHttp=$useHttp (port=$httpPort)")
            appendLine("Binaries: hostR2(exists=${hostR2.exists()}, exec=${hostR2.canExecute()}), proot(exists=${prootBin.exists()}, exec=${prootBin.canExecute()}), guestR2(exists=$guestR2Exists)")
            R2PipeManager.currentFilePath?.let { path ->
                appendLine("Active Target: $path")
            }
            if (!errorMessage.isNullOrBlank()) {
                appendLine()
                appendLine("--- Error ---")
                appendLine(errorMessage.trim())
            }
            appendLine()
            appendLine("--- Session Logs (${logEntries.size}) ---")
            if (logEntries.isEmpty()) {
                appendLine("(No log entries recorded)")
            } else {
                val entryTimeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
                logEntries.forEach { entry ->
                    val ts = entryTimeFmt.format(Date(entry.timestamp))
                    val tag = when (entry.type) {
                        LogType.COMMAND -> "CMD"
                        LogType.OUTPUT -> "OUT"
                        LogType.INFO -> "INF"
                        LogType.WARNING -> "WRN"
                        LogType.ERROR -> "ERR"
                    }
                    appendLine("[$ts][$tag] ${entry.message}")
                }
            }
        }.trimEnd()
    }
}
