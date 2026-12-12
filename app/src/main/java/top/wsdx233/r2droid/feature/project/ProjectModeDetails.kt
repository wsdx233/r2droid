package top.wsdx233.r2droid.feature.project

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.core.data.model.ProjectMode
import top.wsdx233.r2droid.core.data.model.RestoreFallback
import top.wsdx233.r2droid.core.data.model.RestoreMetrics
import top.wsdx233.r2droid.util.R2PipeManager
import java.io.File

@Composable
internal fun ProjectModeDetails(
    session: R2PipeManager.R2Session,
    saving: Boolean,
    reconnecting: Boolean,
    onModeChange: (ProjectMode) -> Unit
) {
    val mode by session.projectMode.collectAsState()
    val available = session.supportsProjectDatabase
    val editable = available && !saving && !reconnecting
    var showChooser by remember(session.pipe) { mutableStateOf(false) }
    var showInfo by remember(session.pipe) { mutableStateOf(false) }
    if (showChooser && editable) {
        ProjectModeDialog(
            initialMode = mode,
            savedProject = session.currentProjectId != null,
            databaseAvailable = available,
            onDismiss = { showChooser = false },
            onConfirm = { selected ->
                showChooser = false
                if (selected != mode) onModeChange(selected)
            }
        )
    }
    val effectiveMode = mode.availableMode(available)
    Row(modifier = Modifier.fillMaxWidth().testTag("projectMode.row"), verticalAlignment = Alignment.CenterVertically) {
        Row(
            modifier = Modifier.weight(1f).testTag("projectMode.setting")
                .clickable(enabled = editable) { showChooser = true }.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.project_mode_current, stringResource(effectiveMode.titleRes)),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f)
            )
            if (available) Icon(Icons.Default.ExpandMore, contentDescription = null)
        }
        IconButton(onClick = { showInfo = true }, modifier = Modifier.testTag("projectMode.info")) {
            Icon(Icons.Outlined.Info, contentDescription = stringResource(R.string.project_mode_info))
        }
    }
    if (showInfo) {
        ProjectModeInfoDialog(session, effectiveMode, saving, onDismiss = { showInfo = false })
    }
}

@Composable
private fun ProjectModeInfoDialog(
    session: R2PipeManager.R2Session,
    mode: ProjectMode,
    saving: Boolean,
    onDismiss: () -> Unit
) {
    val metrics by session.restoreMetrics.collectAsState()
    val indexDirectory = session.analysisIndex?.directory
    val context = LocalContext.current
    val dbSize by produceState(0L, indexDirectory, saving) {
        if (!saving) {
            value = indexDirectory?.let { directory ->
                withContext(Dispatchers.IO) { File(directory, "analysis.db").length() }
            } ?: 0L
        }
    }

    AlertDialog(
        modifier = Modifier.testTag("projectMode.details"),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.project_mode_info)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(stringResource(mode.titleRes), style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary)
                if (metrics == null) Text(stringResource(mode.descriptionRes))
                metrics?.let { restore ->
                    HorizontalDivider()
                    RestoreDetails(restore)
                }
                if (dbSize > 0L) {
                    HorizontalDivider()
                    Text(stringResource(R.string.project_restore_db_size, Formatter.formatShortFileSize(context, dbSize)))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("projectMode.closeInfo")) {
                Text(stringResource(R.string.func_close))
            }
        }
    )
}

@Composable
private fun RestoreDetails(restore: RestoreMetrics) {
    val method = if (restore.mode == ProjectMode.SCRIPT) R.string.project_restore_method_script
        else R.string.project_restore_method_database
    Text(stringResource(R.string.project_restore_method, stringResource(method)))
    Text(stringResource(R.string.project_restore_foreground_ms, restore.foregroundMs))
    if (restore.mode != ProjectMode.SCRIPT) {
        Text(
            stringResource(R.string.project_restore_stages_ms, restore.indexMs, restore.bootstrapMs, restore.snapshotMs),
            style = MaterialTheme.typography.bodySmall
        )
        Text(restore.backgroundMs?.let { stringResource(R.string.project_restore_background_ms, it) }
            ?: stringResource(R.string.progressive_phase_restoring))
        HorizontalDivider()
        Text(stringResource(if (restore.quickCheck) R.string.project_restore_files_reused else R.string.project_restore_files_checked))
    }
    val xrefs = when {
        restore.snapshotLoaded -> R.string.project_restore_xrefs_hit
        restore.mode == ProjectMode.SCRIPT &&
            (restore.fallback == null || restore.fallback == RestoreFallback.UNSUPPORTED) ->
            R.string.project_restore_xrefs_not_used
        else -> R.string.project_restore_xrefs_fallback
    }
    Text(stringResource(xrefs))
    restore.fallback?.let { fallback ->
        val reason = when (fallback) {
            RestoreFallback.UNSUPPORTED -> R.string.project_mode_database_unavailable
            RestoreFallback.INDEX_UNAVAILABLE -> R.string.project_restore_index_unavailable
            RestoreFallback.REPLAY_FAILED -> R.string.project_restore_replay_failed
            RestoreFallback.SNAPSHOT_INVALID -> R.string.project_restore_snapshot_invalid
        }
        Text(stringResource(reason), color = MaterialTheme.colorScheme.error)
    }
}
