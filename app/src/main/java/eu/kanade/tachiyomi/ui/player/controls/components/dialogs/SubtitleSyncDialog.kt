package eu.kanade.tachiyomi.ui.player.controls.components.dialogs

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.ActiveSubtitleSyncUi
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.SubtitleSyncDisplayMode
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.SubtitleSyncReference
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.SubtitleSyncSource
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.SubtitleSyncState
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.VideoTrack
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.getTrackTitle
import eu.kanade.tachiyomi.ui.player.utils.AlignmentMode
import eu.kanade.tachiyomi.ui.player.utils.formatSignedOffsetMs
import eu.kanade.tachiyomi.ui.player.utils.isImageSubtitleCodec
import kotlinx.collections.immutable.ImmutableList
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun SubtitleSyncDialog(
    state: SubtitleSyncState,
    activeSync: ActiveSubtitleSyncUi?,
    tracks: ImmutableList<VideoTrack>,
    onSelectTargetTrack: (Int) -> Unit,
    onSelectReferenceTrack: (Int) -> Unit,
    onSelectReferenceFile: (Uri) -> Unit,
    onSelectReferenceAudio: () -> Unit,
    onSelectMode: (AlignmentMode) -> Unit,
    onRunAndApply: () -> Unit,
    onCycleMode: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    val openState = state as? SubtitleSyncState.Open ?: return
    val textTracks = remember(tracks) {
        tracks.filterNot { isImageSubtitleCodec(it.codec) }
    }
    val referenceTracks = remember(textTracks, openState.targetTrackId) {
        textTracks.filter { it.id != openState.targetTrackId }
    }

    val referenceFilePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            onSelectReferenceFile(uri)
        }
    }

    var targetMenuExpanded by remember { mutableStateOf(false) }
    var referenceMenuExpanded by remember { mutableStateOf(false) }

    val selectedTargetTrack = textTracks.firstOrNull { it.id == openState.targetTrackId }
    val targetLabel = selectedTargetTrack?.let { getTrackTitle(it) }
        ?: stringResource(MR.strings.player_subtitle_sync_no_text_tracks)

    val isAudioReference = openState.reference is SubtitleSyncReference.VideoAudio
    val referenceLabel = when (val ref = openState.reference) {
        is SubtitleSyncReference.Track -> {
            referenceTracks.firstOrNull { it.id == ref.trackId }?.let { getTrackTitle(it) }
                ?: stringResource(MR.strings.player_subtitle_sync_select_reference)
        }
        is SubtitleSyncReference.LocalFile -> ref.displayName
        SubtitleSyncReference.VideoAudio -> stringResource(MR.strings.player_subtitle_sync_video_audio)
        null -> stringResource(MR.strings.player_subtitle_sync_select_reference)
    }

    val canSync = !openState.isWorking && selectedTargetTrack != null && openState.reference != null

    AlertDialog(
        onDismissRequest = { if (!openState.isWorking) onDismissRequest() },
        icon = {
            Icon(
                imageVector = if (isAudioReference) Icons.Default.GraphicEq else Icons.Default.Sync,
                contentDescription = null,
            )
        },
        title = { Text(stringResource(MR.strings.player_subtitle_sync_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            ) {
                // Active sync banner with 1-tap mode rotation
                if (activeSync != null && !openState.isWorking) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f))
                            .padding(horizontal = MaterialTheme.padding.small, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = activeSyncStatusLabel(activeSync),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onCycleMode) {
                            Text(stringResource(MR.strings.player_subtitle_sync_cycle_mode))
                        }
                    }
                }

                // Target subtitle track selector
                Text(
                    text = stringResource(MR.strings.player_subtitle_sync_target_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Box {
                    SyncDropdownSelector(
                        label = targetLabel,
                        enabled = !openState.isWorking && textTracks.isNotEmpty(),
                        onClick = { targetMenuExpanded = true },
                    )
                    DropdownMenu(
                        expanded = targetMenuExpanded,
                        onDismissRequest = { targetMenuExpanded = false },
                    ) {
                        textTracks.forEach { track ->
                            DropdownMenuItem(
                                text = { Text(getTrackTitle(track)) },
                                onClick = {
                                    targetMenuExpanded = false
                                    onSelectTargetTrack(track.id)
                                },
                            )
                        }
                    }
                }

                // Reference source selector (other subtitle track, file, or video audio)
                Text(
                    text = stringResource(MR.strings.player_subtitle_sync_reference_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Box {
                    SyncDropdownSelector(
                        label = referenceLabel,
                        enabled = !openState.isWorking,
                        onClick = { referenceMenuExpanded = true },
                    )
                    DropdownMenu(
                        expanded = referenceMenuExpanded,
                        onDismissRequest = { referenceMenuExpanded = false },
                    ) {
                        referenceTracks.forEach { track ->
                            DropdownMenuItem(
                                leadingIcon = {
                                    Icon(imageVector = Icons.Default.Subtitles, contentDescription = null)
                                },
                                text = { Text(getTrackTitle(track)) },
                                onClick = {
                                    referenceMenuExpanded = false
                                    onSelectReferenceTrack(track.id)
                                },
                            )
                        }
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(imageVector = Icons.Default.UploadFile, contentDescription = null)
                            },
                            text = { Text(stringResource(MR.strings.player_subtitle_sync_choose_file)) },
                            onClick = {
                                referenceMenuExpanded = false
                                referenceFilePicker.launch(arrayOf("*/*"))
                            },
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(imageVector = Icons.Default.GraphicEq, contentDescription = null)
                            },
                            text = { Text(stringResource(MR.strings.player_subtitle_sync_video_audio)) },
                            onClick = {
                                referenceMenuExpanded = false
                                onSelectReferenceAudio()
                            },
                        )
                    }
                }

                // Timing mode chips (subtitle references) or audio sync hint
                if (isAudioReference) {
                    Text(
                        text = stringResource(MR.strings.player_subtitle_sync_video_audio_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = stringResource(MR.strings.player_subtitle_sync_mode_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                    ) {
                        FilterChip(
                            selected = openState.mode == AlignmentMode.Auto,
                            enabled = !openState.isWorking,
                            onClick = { onSelectMode(AlignmentMode.Auto) },
                            label = { Text(stringResource(MR.strings.player_subtitle_sync_mode_auto)) },
                        )
                        FilterChip(
                            selected = openState.mode == AlignmentMode.Constant,
                            enabled = !openState.isWorking,
                            onClick = { onSelectMode(AlignmentMode.Constant) },
                            label = { Text(stringResource(MR.strings.player_subtitle_sync_mode_constant)) },
                        )
                    }
                }

                // Working progress indicator
                if (openState.isWorking) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = MaterialTheme.padding.extraSmall),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                        Text(
                            text = openState.workingMessage
                                ?: stringResource(MR.strings.player_subtitle_sync_aligning),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                // Inline error banner
                openState.errorMessage?.let { error ->
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onRunAndApply,
                enabled = canSync,
            ) {
                Text(
                    stringResource(
                        if (isAudioReference) {
                            MR.strings.player_subtitle_sync_action_audio
                        } else {
                            MR.strings.player_subtitle_sync_action_subtitle
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(MR.strings.player_subtitle_sync_close))
            }
        },
    )
}

@Composable
fun activeSyncStatusLabel(activeSync: ActiveSubtitleSyncUi): String {
    return when (activeSync.mode) {
        SubtitleSyncDisplayMode.Auto -> stringResource(
            MR.strings.player_subtitle_sync_active_cuts,
            activeSync.segmentCount,
        )
        SubtitleSyncDisplayMode.Constant -> {
            val offset = formatSignedOffsetMs(activeSync.constantOffsetMs)
            if (activeSync.source == SubtitleSyncSource.Audio) {
                stringResource(MR.strings.player_subtitle_sync_active_audio, offset)
            } else {
                stringResource(MR.strings.player_subtitle_sync_active_constant, offset)
            }
        }
        SubtitleSyncDisplayMode.Off -> stringResource(MR.strings.player_subtitle_sync_active_off)
    }
}

@Composable
private fun SyncDropdownSelector(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = Icons.Default.ArrowDropDown,
                contentDescription = null,
            )
        }
    }
}
