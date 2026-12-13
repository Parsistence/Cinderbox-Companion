package com.sdvsync.ui.components

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.sdvsync.R
import com.sdvsync.play.ConflictChoice
import com.sdvsync.play.PlayConflict
import com.sdvsync.saves.SaveMetadata
import com.sdvsync.ui.viewmodels.PlayViewModel
import java.util.concurrent.TimeUnit

/** The Play button with its progress, questions and errors. */
@Composable
fun PlayPanel(viewModel: PlayViewModel, onSynced: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsState()
    val sessionActive by viewModel.sessionActive.collectAsState()

    // Only shows the upload status; playing works the same if the player says no.
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { viewModel.play() }

    LaunchedEffect(state.syncCount) { if (state.syncCount > 0) onSynced() }
    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        viewModel.clearMessage()
    }
    LifecycleResumeEffect(state.launchGame) {
        viewModel.launchNow()
        onPauseOrDispose {}
    }

    StardewCard(modifier = modifier) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val progress = state.progress
            if (sessionActive) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StardewButton(
                        onClick = { viewModel.finish() },
                        modifier = Modifier.weight(1f),
                        variant = StardewButtonVariant.Action,
                        enabled = progress == null
                    ) { Text(stringResource(R.string.play_finish)) }
                    StardewOutlinedButton(
                        onClick = { viewModel.resume() },
                        modifier = Modifier.weight(1f),
                        enabled = progress == null
                    ) { Text(stringResource(R.string.play_resume)) }
                }
            } else {
                StardewButton(
                    onClick = {
                        val ask = Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                            PackageManager.PERMISSION_GRANTED
                        if (ask) {
                            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            viewModel.play()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    variant = StardewButtonVariant.Action,
                    enabled = progress == null
                ) { Text(stringResource(R.string.play_button)) }
            }
            Text(
                progress ?: stringResource(if (sessionActive) R.string.play_hint_active else R.string.play_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (state.needsStoragePermission) {
        StoragePermissionDialog(
            onPermissionResult = { viewModel.onStoragePermissionGranted() },
            onDismiss = { viewModel.dismissStoragePermission() }
        )
    }

    state.conflict?.let { conflict ->
        ConflictDialog(conflict, viewModel::resolveConflict, viewModel::cancelConflict)
    }

    state.problem?.let { problem ->
        StardewDialog(
            onDismissRequest = { viewModel.dismissProblem() },
            title = stringResource(R.string.play_problem_title),
            text = problem,
            confirmButton = {
                StardewButton(onClick = { viewModel.retry() }) { Text(stringResource(R.string.action_retry)) }
            },
            dismissButton = {
                if (state.canPlayAnyway) {
                    StardewOutlinedButton(onClick = { viewModel.playAnyway() }) {
                        Text(stringResource(R.string.play_anyway))
                    }
                } else {
                    StardewOutlinedButton(onClick = { viewModel.dismissProblem() }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }
        )
    }
}

@Composable
private fun ConflictDialog(conflict: PlayConflict, onChoose: (ConflictChoice) -> Unit, onCancel: () -> Unit) {
    Dialog(onDismissRequest = onCancel) {
        Surface(
            modifier = Modifier.fillMaxWidth().pixelBorder().padding(8.dp),
            shape = RectangleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    stringResource(R.string.play_conflict_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    stringResource(
                        R.string.play_conflict_message,
                        conflict.saveFolderName.substringBeforeLast('_')
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                StardewButton(onClick = { onChoose(ConflictChoice.KEEP_DEVICE) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.play_keep_device, describe(conflict.device)))
                }
                StardewButton(onClick = { onChoose(ConflictChoice.KEEP_CLOUD) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.play_keep_cloud, describe(conflict.cloud)))
                }
                StardewOutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        }
    }
}

@Composable
private fun describe(save: SaveMetadata?): String {
    if (save == null) return stringResource(R.string.play_unreadable_save)
    val minutes = TimeUnit.MILLISECONDS.toMinutes(save.millisecondsPlayed)
    return stringResource(R.string.play_save_summary, save.displayDate, minutes / 60, minutes % 60)
}
