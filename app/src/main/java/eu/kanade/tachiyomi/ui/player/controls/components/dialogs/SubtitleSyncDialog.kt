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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.SubtitleSyncReference
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.SubtitleSyncState
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.VideoTrack
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.getTrackTitle
import eu.kanade.tachiyomi.ui.player.utils.AlignmentMode
import eu.kanade.tachiyomi.ui.player.utils.AlignmentSegment
import eu.kanade.tachiyomi.ui.player.utils.formatSignedOffsetMs
import eu.kanade.tachiyomi.ui.player.utils.formatSyncTimelineMs
import eu.kanade.tachiyomi.ui.player.utils.isImageSubtitleCodec
import kotlinx.collections.immutable.ImmutableList
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import kotlin.math.roundToInt

private const val LOW_CONFIDENCE_THRESHOLD = 0.45

@Composable
fun SubtitleSyncDialog(
    state: SubtitleSyncState,
    tracks: ImmutableList<VideoTrack>,
    onSelectTargetTrack: (Int) -> Unit,
    onSelectReferenceTrack: (Int) -> Unit,
    onSelectReferenceFile: (Uri) -> Unit,
    onSelectMode: (AlignmentMode) -> Unit,
    onDetect: () -> Unit,
    onApply: () -> Unit,
    onUndo: () -> Unit,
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

    val referenceLabel = when (val ref = openState.reference) {
        is SubtitleSyncReference.Track -> {
            referenceTracks.firstOrNull { it.id == ref.trackId }?.let { getTrackTitle(it) }
                ?: stringResource(MR.strings.player_subtitle_sync_select_reference)
        }
        is SubtitleSyncReference.LocalFile -> ref.displayName
        null -> stringResource(MR.strings.player_subtitle_sync_select_reference)
    }

    val canDetect = !openState.isWorking && selectedTargetTrack != null && openState.reference != null
    val preview = openState.preview
    val hasValidPreview = preview != null && preview.result.confidence > 0.0 && preview.result.segments.isNotEmpty()
    val canApply = !openState.isWorking && hasValidPreview && openState.appliedMessage == null

    AlertDialog(
        onDismissRequest = onDismissRequest,
        icon = { Icon(imageVector = Icons.Default.Sync, contentDescription = null) },
        title = { Text(stringResource(MR.strings.player_subtitle_sync_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            ) {
                // Target track selector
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

                // Reference source selector (video track or external file)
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
                                text = { Text(getTrackTitle(track)) },
                                onClick = {
                                    referenceMenuExpanded = false
                                    onSelectReferenceTrack(track.id)
                                },
                            )
                        }
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.UploadFile,
                                    contentDescription = null,
                                )
                            },
                            text = { Text(stringResource(MR.strings.player_subtitle_sync_choose_file)) },
                            onClick = {
                                referenceMenuExpanded = false
                                referenceFilePicker.launch(arrayOf("*/*"))
                            },
                        )
                    }
                }

                // Mode chips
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

                // Progress indicator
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

                // Error banner
                openState.errorMessage?.let { error ->
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                // Detection preview
                if (!openState.isWorking && preview != null && openState.appliedMessage == null) {
                    val result = preview.result
                    if (result.confidence > 0.0 && result.segments.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                                .padding(MaterialTheme.padding.small),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (result.usedSplits && preview.canRewriteSplits) {
                                Text(
                                    text = stringResource(
                                        MR.strings.player_subtitle_sync_detected_splits,
                                        result.segments.size,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 120.dp)
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    result.segments.forEach { segment ->
                                        Text(
                                            text = formatSegmentLine(
                                                segment = segment,
                                                startLabel = stringResource(MR.strings.player_subtitle_sync_segment_start),
                                                endLabel = stringResource(MR.strings.player_subtitle_sync_segment_end),
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            } else {
                                Text(
                                    text = stringResource(
                                        MR.strings.player_subtitle_sync_detected_offset,
                                        formatSignedOffsetMs(result.offsetMs),
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            Text(
                                text = stringResource(
                                    MR.strings.player_subtitle_sync_confidence,
                                    (result.confidence * 100.0).roundToInt(),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (result.confidence < LOW_CONFIDENCE_THRESHOLD) {
                                Text(
                                    text = stringResource(MR.strings.player_subtitle_sync_low_confidence),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    } else {
                        Text(
                            text = stringResource(MR.strings.player_subtitle_sync_no_match),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                // Applied confirmation
                openState.appliedMessage?.let { applied ->
                    Text(
                        text = applied,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall)) {
                if (openState.canUndo) {
                    OutlinedButton(
                        enabled = !openState.isWorking,
                        onClick = onUndo,
                    ) {
                        Text(stringResource(MR.strings.player_subtitle_sync_undo))
                    }
                }
                if (canApply) {
                    Button(onClick = onApply) {
                        Text(stringResource(MR.strings.player_subtitle_sync_apply))
                    }
                } else {
                    Button(
                        enabled = canDetect,
                        onClick = onDetect,
                    ) {
                        Text(stringResource(MR.strings.player_subtitle_sync_detect))
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(MR.strings.action_close))
            }
        },
    )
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

private fun formatSegmentLine(
    segment: AlignmentSegment,
    startLabel: String,
    endLabel: String,
): String {
    val from = segment.fromOriginalMs?.let { formatSyncTimelineMs(it) } ?: startLabel
    val to = segment.toOriginalMs?.let { formatSyncTimelineMs(it) } ?: endLabel
    return "$from → $to: ${formatSignedOffsetMs(segment.offsetMs)}"
}
