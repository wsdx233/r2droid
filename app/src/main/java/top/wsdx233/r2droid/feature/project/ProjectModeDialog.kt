package top.wsdx233.r2droid.feature.project

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.core.data.model.ProjectMode
import top.wsdx233.r2droid.core.data.prefs.SettingsManager

internal fun databaseProjectModeAvailable(
    isLocalFile: Boolean,
    writable: Boolean = false,
    writeCacheEnabled: Boolean = false,
    flags: String = ""
): Boolean = isLocalFile && !writable && !writeCacheEnabled && !flags.contains("-w") &&
    !SettingsManager.useHttpMode && !SettingsManager.useProotMode

internal fun ProjectMode.availableMode(databaseAvailable: Boolean): ProjectMode =
    if (databaseAvailable) this else ProjectMode.SCRIPT

@get:StringRes
internal val ProjectMode.titleRes: Int
    get() = when (this) {
        ProjectMode.FAST -> R.string.project_mode_fast
        ProjectMode.COMPATIBLE -> R.string.project_mode_compatible
        ProjectMode.SCRIPT -> R.string.project_mode_script
    }

@get:StringRes
internal val ProjectMode.descriptionRes: Int get() = when (this) {
    ProjectMode.FAST -> R.string.project_mode_fast_description
    ProjectMode.COMPATIBLE -> R.string.project_mode_compatible_description
    ProjectMode.SCRIPT -> R.string.project_mode_script_description
}

@Composable
internal fun ProjectModeDialog(
    databaseAvailable: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (ProjectMode) -> Unit,
    savedProject: Boolean = false,
    initialMode: ProjectMode = ProjectMode.FAST
) {
    var choice by rememberSaveable(initialMode) { mutableStateOf(initialMode) }
    val mode = choice.availableMode(databaseAvailable)
    val saveChange = savedProject && mode != initialMode
    AlertDialog(
        modifier = Modifier.testTag("projectMode.dialog"),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.project_mode_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    ProjectMode.entries.forEach { option ->
                        ProjectModeOption(
                            mode = option,
                            selected = mode == option,
                            enabled = databaseAvailable || option == ProjectMode.SCRIPT,
                            onSelect = { choice = option }
                        )
                    }
                }
                if (!databaseAvailable) {
                    Text(
                        stringResource(R.string.project_mode_database_unavailable),
                        style = MaterialTheme.typography.bodySmall
                    )
                } else if (saveChange) {
                    Text(
                        stringResource(R.string.project_mode_save_hint),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(mode) }, modifier = Modifier.testTag("projectMode.confirm")) {
                Text(stringResource(if (saveChange) R.string.project_mode_save else R.string.project_mode_apply))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("projectMode.cancel")) {
                Text(stringResource(R.string.dialog_cancel))
            }
        }
    )
}

@Composable
private fun ProjectModeOption(
    mode: ProjectMode,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    val tag = when (mode) {
        ProjectMode.FAST -> "projectMode.fast"
        ProjectMode.COMPATIBLE -> "projectMode.compatible"
        ProjectMode.SCRIPT -> "projectMode.script"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) colorScheme.secondaryContainer else Color.Transparent)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .testTag(tag)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val textColor = if (selected) colorScheme.onSecondaryContainer else colorScheme.onSurface
            val descriptionColor = if (selected) colorScheme.onSecondaryContainer else colorScheme.onSurfaceVariant
            Text(
                stringResource(mode.titleRes),
                style = MaterialTheme.typography.titleSmall,
                color = if (enabled) textColor else textColor.copy(alpha = 0.38f)
            )
            Text(
                stringResource(mode.descriptionRes),
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) descriptionColor else descriptionColor.copy(alpha = 0.38f)
            )
        }
    }
}

@Composable
internal fun ProjectModeSetting(mode: ProjectMode, databaseAvailable: Boolean, onClick: () -> Unit) {
    OutlinedCard(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag("projectMode.setting")) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.project_mode_title), style = MaterialTheme.typography.labelMedium)
                Text(stringResource(mode.titleRes), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(
                        if (databaseAvailable) mode.descriptionRes
                        else R.string.project_mode_database_unavailable
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(Icons.Default.ExpandMore, contentDescription = null)
        }
    }
}
