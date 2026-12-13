package top.wsdx233.r2droid.feature.project

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.util.AnalysisPhase
import top.wsdx233.r2droid.util.AnalysisProgress
import top.wsdx233.r2droid.util.ProgressiveAnalysis

@Composable
internal fun ProgressiveAnalysisStatus(
    analysis: ProgressiveAnalysis,
    state: State<AnalysisProgress>,
    onRetryPreparation: (() -> Unit)? = null
) {
    val fullStatus by analysis.status.collectAsState()
    if (fullStatus == ProgressiveAnalysis.Status.Running) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).widthIn(max = 440.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(stringResource(R.string.progressive_running), style = MaterialTheme.typography.labelMedium)
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        return
    }
    val progress by state
    var showDetails by remember(analysis) { mutableStateOf(false) }
    val enabled = analysis.enabled
    val restoring = progress.phase == AnalysisPhase.Restoring ||
        (progress.toRestore > 0 && progress.restored < progress.toRestore)
    if (!enabled && !restoring && !showDetails) return
    val retryPreparation = onRetryPreparation.takeIf { enabled && fullStatus != ProgressiveAnalysis.Status.Complete }

    val phase = when {
        retryPreparation != null || progress.phase == AnalysisPhase.Failed -> AnalysisPhase.Failed
        restoring && (!enabled || progress.phase == AnalysisPhase.Waiting ||
            progress.phase == AnalysisPhase.Complete) -> AnalysisPhase.Restoring
        !enabled && !restoring -> AnalysisPhase.Complete
        else -> progress.phase
    }
    val displayPhase = if (phase == AnalysisPhase.Analyzing && progress.scannedBytes < progress.totalBytes) {
        AnalysisPhase.Scanning
    } else phase
    val phaseLabel = displayPhase.label(restoreOnly = !enabled)
    val failed = phase == AnalysisPhase.Failed
    val complete = phase == AnalysisPhase.Complete
    val dismissible = complete && !restoring && progress.pending == 0
    if (dismissible && progress.completionDismissed) return
    val paused = progress.paused && !failed && !complete
    val scanFraction = progressFraction(progress.scannedBytes, progress.totalBytes)
    val restoreFraction = progressFraction(progress.restored.toLong(), progress.toRestore.toLong())
    if (enabled || restoring) {
        val colors = MaterialTheme.colorScheme
        val contentColor = if (failed) colors.onErrorContainer else colors.onSurfaceVariant
        val fraction = when (displayPhase) {
            AnalysisPhase.Restoring -> restoreFraction
            AnalysisPhase.Scanning -> scanFraction
            else -> null
        }
        Row(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .widthIn(max = 440.dp)
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .clip(MaterialTheme.shapes.small)
                .background(if (failed) colors.errorContainer else colors.surfaceContainerLow)
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.progressive_status_details),
                    onClick = { showDetails = true }
                )
                .padding(start = 12.dp, end = if (dismissible) 0.dp else 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (fraction != null && !paused) {
                Canvas(Modifier.size(18.dp)) {
                    val stroke = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
                    drawCircle(colors.primary.copy(alpha = .16f), style = stroke)
                    drawArc(colors.primary, -90f, (360 * fraction).toFloat(), false, style = stroke)
                }
            } else {
                Icon(
                    imageVector = when {
                        failed -> Icons.Filled.ErrorOutline
                        complete -> Icons.Filled.CheckCircle
                        paused -> Icons.Filled.Pause
                        phase == AnalysisPhase.Restoring -> Icons.Filled.Restore
                        else -> Icons.Filled.Layers
                    },
                    contentDescription = null,
                    tint = if (complete) colors.primary else contentColor,
                    modifier = Modifier.size(18.dp)
                )
            }
            Text(
                text = stringResource(if (paused) R.string.progressive_status_paused else phaseLabel),
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (fraction != null) {
                Text(
                    text = formatProgressPercent(fraction),
                    style = MaterialTheme.typography.labelMedium,
                    color = contentColor,
                    maxLines = 1
                )
            } else if (enabled && progress.analyzed > 0) {
                val locale = LocalConfiguration.current.locales[0]
                val number = remember(locale) { NumberFormat.getIntegerInstance(locale) }
                Text(number.formatCount(progress.analyzed.toLong()), style = MaterialTheme.typography.labelMedium,
                    color = contentColor, maxLines = 1)
            }
            if (dismissible) {
                IconButton(onClick = analysis::dismissCompletion, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Filled.Close, stringResource(R.string.func_close), Modifier.size(18.dp), tint = contentColor)
                }
            } else {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp), tint = contentColor)
            }
        }
    }

    if (showDetails) {
        ProgressiveAnalysisDetails(
            analysis = analysis,
            progress = progress,
            enabled = enabled,
            phase = phase,
            phaseLabel = phaseLabel,
            scanFraction = scanFraction,
            restoreFraction = restoreFraction,
            onRetry = {
                if (retryPreparation != null) {
                    showDetails = false
                    retryPreparation()
                } else {
                    analysis.retry()
                }
            },
            onDismiss = { showDetails = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProgressiveAnalysisDetails(
    analysis: ProgressiveAnalysis,
    progress: AnalysisProgress,
    enabled: Boolean,
    phase: AnalysisPhase,
    @StringRes phaseLabel: Int,
    scanFraction: Double?,
    restoreFraction: Double?,
    onRetry: () -> Unit,
    onDismiss: () -> Unit
) {
    val failed = phase == AnalysisPhase.Failed
    val active = !failed && phase != AnalysisPhase.Complete
    val locale = LocalConfiguration.current.locales[0]
    val numberFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = stringResource(if (enabled) R.string.progressive_status_title else R.string.progressive_status_saved_title),
                style = MaterialTheme.typography.headlineSmall
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(phaseLabel),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                )
                if (active && (progress.paused || progress.throttled)) {
                    Text(
                        text = stringResource(
                            if (progress.paused) R.string.progressive_status_paused
                            else R.string.progressive_status_throttled
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (enabled || restoreFraction != null) {
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (enabled) {
                        if (scanFraction != null) {
                            AnalysisMetric(R.string.progressive_metric_scan, formatProgressPercent(scanFraction), scanFraction)
                        }
                        AnalysisMetric(R.string.progressive_metric_functions, numberFormat.formatCount(progress.analyzed.toLong()))
                        AnalysisMetric(R.string.progressive_metric_pending, numberFormat.formatCount(progress.pending.toLong()))
                        AnalysisMetric(R.string.progressive_metric_references, numberFormat.formatCount(progress.references))
                    }
                    if (restoreFraction != null) {
                        AnalysisMetric(
                            label = R.string.progressive_metric_restored,
                            value = stringResource(
                                R.string.progressive_metric_fraction,
                                numberFormat.formatCount(progress.restored.toLong()),
                                numberFormat.formatCount(progress.toRestore.toLong())
                            ),
                            fraction = restoreFraction
                        )
                    }
                }
            }

            if (active) {
                HorizontalDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .toggleable(
                            value = progress.accelerated,
                            role = Role.Switch,
                            onValueChange = { analysis.setAccelerated(it) }
                        )
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.progressive_control_accelerate), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            stringResource(R.string.progressive_control_accelerate_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = progress.accelerated, onCheckedChange = null)
                }
            }
            if (active || failed) {
                val action = when {
                    failed -> R.string.common_retry
                    progress.paused -> R.string.progressive_control_resume
                    else -> R.string.progressive_control_pause
                }
                FilledTonalButton(
                    onClick = {
                        if (failed) onRetry() else analysis.setPaused(!progress.paused)
                    },
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Icon(
                        imageVector = when {
                            failed -> Icons.Filled.Refresh
                            progress.paused -> Icons.Filled.PlayArrow
                            else -> Icons.Filled.Pause
                        },
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(stringResource(action), modifier = Modifier.padding(start = 8.dp))
                }
            }
        }
    }
}

@Composable
private fun AnalysisMetric(@StringRes label: Int, value: String, fraction: Double? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(label),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(0.85f)
            )
        }
        if (fraction != null) {
            LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun formatProgressPercent(fraction: Double): String {
    val locale = LocalConfiguration.current.locales[0]
    val formatter = remember(locale) { NumberFormat.getPercentInstance(locale) }
    // Leave 100% for the point at which every byte (or function) is accounted for.
    val visibleFraction = if (fraction < 1.0) fraction.coerceAtMost(0.99) else fraction
    return remember(formatter, visibleFraction) { formatter.format(visibleFraction) }
}

@Composable
private fun NumberFormat.formatCount(count: Long): String = remember(this, count) { format(count) }

private fun progressFraction(completed: Long, total: Long): Double? =
    if (total > 0L) (completed.toDouble() / total).coerceIn(0.0, 1.0) else null

@StringRes
private fun AnalysisPhase.label(restoreOnly: Boolean): Int = when (this) {
    AnalysisPhase.Waiting -> R.string.progressive_phase_waiting
    AnalysisPhase.Discovering -> R.string.progressive_phase_discovering
    AnalysisPhase.Scanning -> R.string.progressive_phase_scanning
    AnalysisPhase.Analyzing -> R.string.progressive_phase_analyzing
    AnalysisPhase.Restoring -> R.string.progressive_phase_restoring
    AnalysisPhase.Complete -> if (restoreOnly) R.string.progressive_restore_complete else R.string.progressive_phase_complete
    AnalysisPhase.Failed -> if (restoreOnly) R.string.progressive_restore_failed else R.string.progressive_phase_failed
}
