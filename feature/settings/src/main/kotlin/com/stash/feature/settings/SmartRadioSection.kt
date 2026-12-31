package com.stash.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.radio.intelligence.RadioDiscoveryLevel
import com.stash.core.data.radio.intelligence.RadioLearningMode
import com.stash.core.data.radio.intelligence.RadioLearningSource
import com.stash.core.data.radio.intelligence.RadioLearningSourceId
import com.stash.core.data.radio.intelligence.RadioQueueSizeMode
import com.stash.core.data.radio.intelligence.RadioSourceStatus
import com.stash.core.ui.components.StashSwitch
import com.stash.feature.settings.R
import com.stash.feature.settings.components.SettingsChoice
import com.stash.feature.settings.components.SettingsChoiceSheet
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.SettingsToggleRow
import com.stash.feature.settings.components.SettingsValueRow

/**
 * The Smart Radio's own section in Settings > Playback (2026-12-31): the master switch carries the
 * section — with it off the card folds to the switch alone and the stations run exactly as they
 * always did — and with it on: the two intelligence switches (the personalization of the queue,
 * the collection of the listening events), the station's own learning/discovery/queue rows, and
 * the learning summary, the sources and the privacy of everything the stations stored.
 *
 * The learning, queue size and discovery rows are the same rows the screen always had (the same
 * sheets open); what changes is where they live: under the master, with the summary, the sources
 * and the privacy that were missing.
 */
@Composable
fun SmartRadioSection(
    learning: RadioLearningMode,
    queueSize: RadioQueueSizeMode,
    discovery: RadioDiscoveryLevel,
    onLearningChange: (RadioLearningMode) -> Unit,
    onQueueSizeChange: (RadioQueueSizeMode) -> Unit,
    onDiscoveryChange: (RadioDiscoveryLevel) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SmartRadioSettingsViewModel = hiltViewModel(),
) {
    val enabled by viewModel.enabled.collectAsStateWithLifecycle()
    val personalization by viewModel.personalization.collectAsStateWithLifecycle()
    val collection by viewModel.collection.collectAsStateWithLifecycle()
    val summary by viewModel.summary.collectAsStateWithLifecycle()
    val sourceRows by viewModel.sourceRows.collectAsStateWithLifecycle()

    var learningSheetOpen by remember { mutableStateOf(false) }
    var queueSizeSheetOpen by remember { mutableStateOf(false) }
    var discoverySheetOpen by remember { mutableStateOf(false) }
    var summaryOpen by remember { mutableStateOf(false) }
    var sourcesOpen by remember { mutableStateOf(false) }
    var privacyOpen by remember { mutableStateOf(false) }
    var confirmDeleteAllOpen by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri -> uri?.let(viewModel::exportTo) }

    SettingsSectionLabel(stringResource(R.string.settings_smart_radio_section_title), modifier = modifier)
    SettingsGroupCard(
        rows = buildList {
            add {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_smart_radio_master_title),
                    subtitle = stringResource(R.string.settings_smart_radio_master_desc),
                    checked = enabled,
                    onCheckedChange = viewModel::setEnabled,
                )
            }
            if (enabled) {
                add {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_smart_radio_personalization_title),
                        subtitle = stringResource(R.string.settings_smart_radio_personalization_desc),
                        checked = personalization,
                        onCheckedChange = viewModel::setPersonalization,
                    )
                }
                add {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_smart_radio_collection_title),
                        subtitle = stringResource(R.string.settings_smart_radio_collection_desc),
                        checked = collection,
                        onCheckedChange = viewModel::setCollection,
                    )
                }
                add {
                    SettingsValueRow(
                        title = stringResource(R.string.settings_smart_radio_learning_title),
                        subtitle = stringResource(R.string.settings_smart_radio_learning_desc),
                        value = stringResource(learning.labelRes()),
                        onClick = { learningSheetOpen = true },
                    )
                }
                add {
                    SettingsValueRow(
                        title = stringResource(R.string.settings_smart_radio_discovery_title),
                        subtitle = stringResource(R.string.settings_smart_radio_discovery_desc),
                        value = stringResource(discovery.labelRes()),
                        onClick = { discoverySheetOpen = true },
                    )
                }
                add {
                    SettingsValueRow(
                        title = stringResource(R.string.settings_smart_radio_queue_size_title),
                        subtitle = stringResource(R.string.settings_smart_radio_queue_size_desc),
                        value = stringResource(queueSize.labelRes()),
                        onClick = { queueSizeSheetOpen = true },
                    )
                }
                add {
                    SettingsValueRow(
                        title = stringResource(R.string.settings_smart_radio_summary_title),
                        subtitle = stringResource(R.string.settings_smart_radio_summary_desc),
                        value = "",
                        onClick = { viewModel.refresh(); summaryOpen = true },
                    )
                }
                add {
                    SettingsValueRow(
                        title = stringResource(R.string.settings_smart_radio_sources_title),
                        subtitle = stringResource(R.string.settings_smart_radio_sources_desc),
                        value = "",
                        onClick = { viewModel.refresh(); sourcesOpen = true },
                    )
                }
                add {
                    SettingsValueRow(
                        title = stringResource(R.string.settings_smart_radio_privacy_title),
                        subtitle = stringResource(R.string.settings_smart_radio_privacy_desc),
                        value = "",
                        onClick = { privacyOpen = true },
                    )
                }
            }
        },
    )

    if (learningSheetOpen) {
        SettingsChoiceSheet(
            title = stringResource(R.string.settings_smart_radio_learning_title),
            choices = RadioLearningMode.entries.map { mode ->
                SettingsChoice(value = mode, title = stringResource(mode.labelRes()), subtitle = stringResource(mode.noteRes()))
            },
            selected = learning,
            onSelect = onLearningChange,
            onDismiss = { learningSheetOpen = false },
        )
    }

    if (discoverySheetOpen) {
        SettingsChoiceSheet(
            title = stringResource(R.string.settings_smart_radio_discovery_title),
            choices = RadioDiscoveryLevel.entries.map { level ->
                SettingsChoice(value = level, title = stringResource(level.labelRes()), subtitle = stringResource(level.noteRes()))
            },
            selected = discovery,
            onSelect = onDiscoveryChange,
            onDismiss = { discoverySheetOpen = false },
        )
    }

    if (queueSizeSheetOpen) {
        SettingsChoiceSheet(
            title = stringResource(R.string.settings_smart_radio_queue_size_title),
            choices = RadioQueueSizeMode.entries.map { size ->
                SettingsChoice(value = size, title = stringResource(size.labelRes()), subtitle = stringResource(size.noteRes()))
            },
            selected = queueSize,
            onSelect = onQueueSizeChange,
            onDismiss = { queueSizeSheetOpen = false },
        )
    }

    if (summaryOpen) {
        SummaryDialog(summary = summary, onDismiss = { summaryOpen = false })
    }

    if (sourcesOpen) {
        SourcesDialog(
            rows = sourceRows,
            onToggle = viewModel::setSourceEnabled,
            onDismiss = { sourcesOpen = false },
        )
    }

    if (privacyOpen) {
        PrivacyDialog(
            onRebuild = viewModel::rebuildProfiles,
            onClearShared = viewModel::clearSharedProfile,
            onClearGlobal = viewModel::clearGlobalProfile,
            onResetSources = viewModel::resetSources,
            onRequestDeleteAll = { confirmDeleteAllOpen = true },
            onExport = { exportLauncher.launch(EXPORT_FILE_NAME) },
            onDismiss = { privacyOpen = false },
        )
    }

    if (confirmDeleteAllOpen) {
        AlertDialog(
            onDismissRequest = { confirmDeleteAllOpen = false },
            title = { Text(stringResource(R.string.settings_smart_radio_privacy_delete_all_confirm_title)) },
            text = { Text(stringResource(R.string.settings_smart_radio_privacy_delete_all_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteAllOpen = false
                    viewModel.clearEverything()
                }) {
                    Text(stringResource(R.string.settings_smart_radio_privacy_delete_all), fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteAllOpen = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

/** What the radio has learned, as the summary sheet shows it: the counts, the affinities, the log. */
@Composable
private fun SummaryDialog(summary: SmartRadioSummary?, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_smart_radio_summary_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (summary == null || summary.isEmpty) {
                    Text(stringResource(R.string.settings_smart_radio_summary_empty))
                } else {
                    SummaryRow(stringResource(R.string.settings_smart_radio_summary_events), summary.events.toString())
                    SummaryRow(stringResource(R.string.settings_smart_radio_summary_artists), summary.artists.toString())
                    SummaryRow(stringResource(R.string.settings_smart_radio_summary_songs), summary.songs.toString())
                    SummaryRow(stringResource(R.string.settings_smart_radio_summary_feedback), summary.feedback.toString())
                    SummaryRow(stringResource(R.string.settings_smart_radio_summary_ratings), summary.ratings.toString())
                    SummaryRow(
                        stringResource(R.string.settings_smart_radio_summary_shared),
                        stringResource(R.string.settings_smart_radio_summary_profile_counts, summary.sharedArtists, summary.sharedSongs),
                    )
                    SummaryRow(
                        stringResource(R.string.settings_smart_radio_summary_global),
                        stringResource(R.string.settings_smart_radio_summary_profile_counts, summary.globalArtists, summary.globalSongs),
                    )
                    if (summary.topArtists.isNotEmpty()) {
                        SectionInDialog(stringResource(R.string.settings_smart_radio_summary_top_artists))
                        summary.topArtists.forEach { affinity -> AffinityRow(affinity) }
                    }
                    if (summary.favoriteSongs.isNotEmpty()) {
                        SectionInDialog(stringResource(R.string.settings_smart_radio_summary_favorite_songs))
                        summary.favoriteSongs.forEach { affinity -> AffinityRow(affinity) }
                    }
                    if (summary.changes.isNotEmpty()) {
                        SectionInDialog(stringResource(R.string.settings_smart_radio_summary_changes))
                        summary.changes.forEach { change ->
                            Text(
                                text = "${change.at} — ${change.detail}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 2.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
        },
    )
}

@Composable
private fun SummaryRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Spacer(modifier = Modifier.width(12.dp))
        Text(text = value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun SectionInDialog(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        modifier = Modifier.padding(top = 14.dp, bottom = 4.dp),
    )
}

@Composable
private fun AffinityRow(affinity: com.stash.feature.settings.SmartRadioAffinity) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = affinity.title, style = MaterialTheme.typography.bodyMedium)
            if (affinity.subtitle.isNotBlank()) {
                Text(
                    text = affinity.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            text = "%.1f".format(affinity.score),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

/** The learning sources: what each one is, the state it is in, and its own switch. */
@Composable
private fun SourcesDialog(
    rows: List<RadioLearningSource>,
    onToggle: (RadioLearningSourceId, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_smart_radio_sources_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = stringResource(R.string.settings_smart_radio_sources_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                if (rows.isEmpty()) {
                    Text(stringResource(R.string.settings_smart_radio_sources_empty))
                } else {
                    rows.forEach { source ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggle(source.id, !source.enabled) }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = source.label, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = stringResource(source.status.labelRes()),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            StashSwitch(
                                checked = source.enabled,
                                onCheckedChange = { onToggle(source.id, it) },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
        },
    )
}

/** Review, correct and delete what the Smart Radio stored: rebuild, scoped deletes, export. */
@Composable
private fun PrivacyDialog(
    onRebuild: () -> Unit,
    onClearShared: () -> Unit,
    onClearGlobal: () -> Unit,
    onResetSources: () -> Unit,
    onRequestDeleteAll: () -> Unit,
    onExport: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_smart_radio_privacy_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = stringResource(R.string.settings_smart_radio_privacy_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                DialogActionRow(
                    title = stringResource(R.string.settings_smart_radio_privacy_rebuild),
                    onClick = onRebuild,
                )
                DialogActionRow(
                    title = stringResource(R.string.settings_smart_radio_privacy_delete_shared),
                    onClick = onClearShared,
                )
                DialogActionRow(
                    title = stringResource(R.string.settings_smart_radio_privacy_delete_global),
                    onClick = onClearGlobal,
                )
                DialogActionRow(
                    title = stringResource(R.string.settings_smart_radio_privacy_delete_sources),
                    onClick = onResetSources,
                )
                DialogActionRow(
                    title = stringResource(R.string.settings_smart_radio_privacy_delete_all),
                    onClick = onRequestDeleteAll,
                )
                DialogActionRow(
                    title = stringResource(R.string.settings_smart_radio_privacy_export),
                    onClick = onExport,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
        },
    )
}

@Composable
private fun DialogActionRow(title: String, onClick: () -> Unit) {
    Text(
        text = title,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
    )
}

@StringRes
private fun RadioLearningMode.labelRes(): Int = when (this) {
    RadioLearningMode.OFF -> R.string.settings_smart_radio_learning_off
    RadioLearningMode.INDEPENDENT -> R.string.settings_smart_radio_learning_independent
    RadioLearningMode.GLOBAL -> R.string.settings_smart_radio_learning_global
}

@StringRes
private fun RadioLearningMode.noteRes(): Int = when (this) {
    RadioLearningMode.OFF -> R.string.settings_smart_radio_learning_off_note
    RadioLearningMode.INDEPENDENT -> R.string.settings_smart_radio_learning_independent_note
    RadioLearningMode.GLOBAL -> R.string.settings_smart_radio_learning_global_note
}

@StringRes
private fun RadioQueueSizeMode.labelRes(): Int = when (this) {
    RadioQueueSizeMode.FIFTY -> R.string.settings_smart_radio_queue_size_50
    RadioQueueSizeMode.SEVENTY_FIVE -> R.string.settings_smart_radio_queue_size_75
    RadioQueueSizeMode.HUNDRED -> R.string.settings_smart_radio_queue_size_100
    RadioQueueSizeMode.UNLIMITED -> R.string.settings_smart_radio_queue_size_unlimited
}

@StringRes
private fun RadioQueueSizeMode.noteRes(): Int = R.string.settings_smart_radio_queue_size_note

@StringRes
private fun RadioDiscoveryLevel.labelRes(): Int = when (this) {
    RadioDiscoveryLevel.ONLY_KNOWN -> R.string.settings_smart_radio_discovery_known
    RadioDiscoveryLevel.MOSTLY_KNOWN -> R.string.settings_smart_radio_discovery_mostly_known
    RadioDiscoveryLevel.BALANCED -> R.string.settings_smart_radio_discovery_balanced
    RadioDiscoveryLevel.MOSTLY_DISCOVERY -> R.string.settings_smart_radio_discovery_mostly_discovery
    RadioDiscoveryLevel.FULL_DISCOVERY -> R.string.settings_smart_radio_discovery_full
}

@StringRes
private fun RadioDiscoveryLevel.noteRes(): Int = R.string.settings_smart_radio_discovery_note

@StringRes
private fun RadioSourceStatus.labelRes(): Int = when (this) {
    RadioSourceStatus.CONNECTED -> R.string.settings_smart_radio_source_status_connected
    RadioSourceStatus.DISCONNECTED -> R.string.settings_smart_radio_source_status_disconnected
    RadioSourceStatus.NO_PERMISSIONS -> R.string.settings_smart_radio_source_status_no_permissions
    RadioSourceStatus.NO_DATA -> R.string.settings_smart_radio_source_status_no_data
    RadioSourceStatus.SYNC_ERROR -> R.string.settings_smart_radio_source_status_sync_error
    RadioSourceStatus.UNSUPPORTED -> R.string.settings_smart_radio_source_status_unsupported
}

private const val EXPORT_FILE_NAME = "stash-smart-radio.json"
