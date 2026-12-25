package com.example.presentation.memory

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.util.TimeFormatter
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryConfirmationStatus
import com.example.domain.model.MemoryPrivacyLevel
import com.example.domain.model.MemoryProvenance
import com.example.domain.model.MemoryRecord
import com.example.presentation.components.EmptyStatePanel
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.NovaTopBar
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.novaAmbientBackdrop

@Composable
fun MemoryScreen(
    viewModel: MemoryViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    MemoryScreenContent(
        state = state,
        onBack = onBack,
        onSelectCategory = viewModel::selectCategory,
        onSelectTab = viewModel::selectFilterTab,
        onSearchQueryChange = viewModel::updateSearchQuery,
        onSaveMemory = viewModel::saveMemory,
        onDeleteMemory = viewModel::deleteMemory,
        onConfirmMemory = viewModel::confirmMemory,
        onRejectMemory = viewModel::rejectMemory,
        onMarkHelpful = viewModel::markHelpful,
        onMarkNotHelpful = viewModel::markNotHelpful,
        onResolveConflictKeep = viewModel::resolveConflictKeep,
        onRunConsolidation = viewModel::runConsolidation,
        onClearCategory = viewModel::clearCategory,
        onClearAll = viewModel::clearAllMemories,
        onDismissStatus = viewModel::dismissStatusMessage,
        modifier = modifier
    )
}

@Composable
fun MemoryScreenContent(
    state: MemoryUiState,
    onBack: () -> Unit,
    onSelectCategory: (MemoryCategory?) -> Unit = {},
    onSelectTab: (MemoryFilterTab) -> Unit = {},
    onSearchQueryChange: (String) -> Unit = {},
    onSaveMemory: (String?, String, String, MemoryCategory, Boolean, MemoryPrivacyLevel, String?) -> Unit = { _, _, _, _, _, _, _ -> },
    onDeleteMemory: (String) -> Unit = {},
    onConfirmMemory: (String) -> Unit = {},
    onRejectMemory: (String) -> Unit = {},
    onMarkHelpful: (String) -> Unit = {},
    onMarkNotHelpful: (String) -> Unit = {},
    onResolveConflictKeep: (String, String) -> Unit = { _, _ -> },
    onRunConsolidation: () -> Unit = {},
    onClearCategory: (MemoryCategory) -> Unit = {},
    onClearAll: () -> Unit = {},
    onDismissStatus: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var editingRecord by remember { mutableStateOf<MemoryRecord?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var showClearAllConfirm by remember { mutableStateOf(false) }
    var categoryToClear by remember { mutableStateOf<MemoryCategory?>(null) }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        containerColor = Color.Transparent,
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    editingRecord = null
                    showEditor = true
                },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.testTag("memory_add_fab")
            ) {
                Icon(
                    imageVector = Icons.Outlined.Add,
                    contentDescription = stringResource(R.string.cd_add_memory)
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            NovaTopBar(
                title = "Memory",
                subtitle = "${state.allMemories.size} local records stored in Room",
                onBack = onBack,
                modifier = Modifier.widthIn(max = 760.dp)
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 760.dp)
                    .testTag("memory_list"),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 88.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    NovaSurfaceCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Long-Term Memory & Privacy",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "Stored locally in Room. Secrets and keys are never saved; Local Only items never leave this device.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            StatusPill(
                                label = "${state.allMemories.count { it.isPinned }} pinned",
                                tone = StatusTone.ACCENT
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onRunConsolidation,
                                enabled = !state.isConsolidating,
                                modifier = Modifier.testTag("memory_consolidate_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.AutoAwesome,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (state.isConsolidating) "Consolidating…" else "Consolidate")
                            }
                            if (state.selectedCategory != null) {
                                OutlinedButton(
                                    onClick = { categoryToClear = state.selectedCategory },
                                    modifier = Modifier.testTag("memory_clear_category_button")
                                ) {
                                    Text("Clear ${state.selectedCategory.label}")
                                }
                            } else if (state.allMemories.isNotEmpty()) {
                                OutlinedButton(
                                    onClick = { showClearAllConfirm = true },
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error
                                    ),
                                    modifier = Modifier.testTag("memory_clear_all_button")
                                ) {
                                    Text("Clear All")
                                }
                            }
                        }
                        if (!state.statusMessage.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = state.statusMessage,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("memory_status_banner")
                                )
                                IconButton(onClick = onDismissStatus) {
                                    Icon(
                                        imageVector = Icons.Outlined.Close,
                                        contentDescription = stringResource(R.string.cd_dismiss_memory_notice),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                item {
                    OutlinedTextField(
                        value = state.searchQuery,
                        onValueChange = onSearchQueryChange,
                        placeholder = { Text("Search preferences, projects, or lessons…") },
                        leadingIcon = {
                            Icon(imageVector = Icons.Outlined.Search, contentDescription = null)
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("memory_search_input")
                    )
                }

                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(MemoryFilterTab.entries) { tab ->
                            val badge = when (tab) {
                                MemoryFilterTab.ALL -> "${state.allMemories.size}"
                                MemoryFilterTab.CONFIRMED -> "${state.allMemories.count { it.confirmationStatus == MemoryConfirmationStatus.CONFIRMED }}"
                                MemoryFilterTab.SUGGESTED -> "${state.pendingSuggestionsCount}"
                                MemoryFilterTab.CONFLICTS -> "${state.conflictCount}"
                            }
                            FilterChip(
                                selected = state.selectedTab == tab,
                                onClick = { onSelectTab(tab) },
                                label = { Text("${tab.label} ($badge)") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.primary
                                ),
                                modifier = Modifier.testTag("memory_tab_${tab.name.lowercase()}")
                            )
                        }
                    }
                }

                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            FilterChip(
                                selected = state.selectedCategory == null,
                                onClick = { onSelectCategory(null) },
                                label = { Text("All Categories") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.primary
                                ),
                                modifier = Modifier.testTag("memory_cat_all")
                            )
                        }
                        items(MemoryCategory.entries) { category ->
                            val count = state.allMemories.count { it.category == category }
                            FilterChip(
                                selected = state.selectedCategory == category,
                                onClick = { onSelectCategory(category) },
                                label = { Text("${category.label} ($count)") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.primary
                                ),
                                modifier = Modifier.testTag("memory_cat_${category.name.lowercase()}")
                            )
                        }
                    }
                }

                if (state.filteredMemories.isEmpty()) {
                    item {
                        EmptyStatePanel(
                            icon = Icons.Outlined.Memory,
                            title = if (state.searchQuery.isNotBlank()) "No matching memories" else "No memory records yet",
                            message = if (state.searchQuery.isNotBlank()) {
                                "Try clearing your search or switching filter tabs."
                            } else {
                                "Save user preferences, project decisions, or verified task lessons locally for adaptive NOVA intelligence."
                            },
                            action = {
                                Button(onClick = {
                                    editingRecord = null
                                    showEditor = true
                                }) {
                                    Text("Add Memory")
                                }
                            }
                        )
                    }
                } else {
                    items(state.filteredMemories, key = { it.id }) { record ->
                        MemoryRecordCard(
                            record = record,
                            allMemories = state.allMemories,
                            onEdit = {
                                editingRecord = record
                                showEditor = true
                            },
                            onDelete = { onDeleteMemory(record.id) },
                            onConfirm = { onConfirmMemory(record.id) },
                            onReject = { onRejectMemory(record.id) },
                            onHelpful = { onMarkHelpful(record.id) },
                            onNotHelpful = { onMarkNotHelpful(record.id) },
                            onResolveKeep = { keepId, discardId -> onResolveConflictKeep(keepId, discardId) }
                        )
                    }
                }
            }
        }
    }

    if (showEditor) {
        MemoryEditorDialog(
            initial = editingRecord,
            onDismiss = { showEditor = false },
            onSave = { title, content, category, isPinned, privacyLevel, projectId ->
                onSaveMemory(
                    editingRecord?.id,
                    title,
                    content,
                    category,
                    isPinned,
                    privacyLevel,
                    projectId
                )
                showEditor = false
            }
        )
    }

    if (showClearAllConfirm) {
        AlertDialog(
            onDismissRequest = { showClearAllConfirm = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Clear all long-term memories?") },
            text = { Text("This deletes all stored user preferences, project context, episodic lessons, and knowledge records from Room.") },
            confirmButton = {
                Button(
                    onClick = {
                        onClearAll()
                        showClearAllConfirm = false
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("memory_clear_all_confirm")
                ) {
                    Text("Clear All")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllConfirm = false }) { Text("Cancel") }
            }
        )
    }

    categoryToClear?.let { cat ->
        AlertDialog(
            onDismissRequest = { categoryToClear = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Clear ${cat.label} memories?") },
            text = { Text("Removes every memory record under the ${cat.label} category.") },
            confirmButton = {
                Button(
                    onClick = {
                        onClearCategory(cat)
                        categoryToClear = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("memory_clear_category_confirm")
                ) {
                    Text("Clear ${cat.label}")
                }
            },
            dismissButton = {
                TextButton(onClick = { categoryToClear = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun MemoryRecordCard(
    record: MemoryRecord,
    allMemories: List<MemoryRecord>,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onConfirm: () -> Unit,
    onReject: () -> Unit,
    onHelpful: () -> Unit,
    onNotHelpful: () -> Unit,
    onResolveKeep: (String, String) -> Unit
) {
    val hasConflict = !record.conflictGroupId.isNullOrBlank() || record.conflictingMemoryIds.isNotEmpty()
    val conflictTarget = record.conflictingMemoryIds.firstOrNull()?.let { cid -> allMemories.find { it.id == cid } }
        ?: record.conflictGroupId?.let { gid -> allMemories.find { it.conflictGroupId == gid && it.id != record.id } }

    NovaSurfaceCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("memory_card_${record.id}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            LazyRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                item {
                    StatusPill(
                        label = record.category.label,
                        tone = if (record.isPinned) StatusTone.ACCENT else StatusTone.NEUTRAL
                    )
                }
                item {
                    val provTone = when (record.provenance) {
                        MemoryProvenance.AI_SUGGESTED_UNCONFIRMED -> StatusTone.WARNING
                        MemoryProvenance.VERIFIED_TASK_EXPERIENCE -> StatusTone.SUCCESS
                        else -> StatusTone.NEUTRAL
                    }
                    StatusPill(label = record.provenance.label, tone = provTone, showDot = false)
                }
                if (hasConflict) {
                    item {
                        StatusPill(label = "Conflict", tone = StatusTone.ERROR)
                    }
                }
                if (record.privacyLevel == MemoryPrivacyLevel.RESTRICTED_LOCAL_ONLY) {
                    item {
                        StatusPill(label = "Local Only", tone = StatusTone.WARNING, showDot = false)
                    }
                }
                if (record.isDemoData) {
                    item {
                        StatusPill(label = "Demo", tone = StatusTone.WARNING, showDot = false)
                    }
                }
            }
            Row {
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier.testTag("memory_edit_${record.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Edit,
                        contentDescription = stringResource(R.string.cd_edit_memory),
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("memory_delete_${record.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = stringResource(R.string.cd_delete_memory),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = record.title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = record.content,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (!record.projectId.isNullOrBlank() || record.tags.isNotEmpty()) {
            Spacer(modifier = Modifier.height(6.dp))
            val tagSummary = buildList {
                record.projectId?.let { add("project: $it") }
                addAll(record.tags.take(4).map { "#$it" })
            }.joinToString(" • ")
            Text(
                text = tagSummary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (hasConflict && conflictTarget != null) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Conflicts with \"${conflictTarget.title}\": ${conflictTarget.content.take(90)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedButton(
                onClick = { onResolveKeep(record.id, conflictTarget.id) },
                modifier = Modifier.testTag("memory_resolve_keep_${record.id}")
            ) {
                Text("Keep This & Resolve Conflict")
            }
        }

        if (record.confirmationStatus == MemoryConfirmationStatus.SUGGESTED) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onConfirm,
                    modifier = Modifier.testTag("memory_confirm_${record.id}")
                ) {
                    Icon(imageVector = Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Confirm")
                }
                OutlinedButton(
                    onClick = onReject,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("memory_reject_${record.id}")
                ) {
                    Icon(imageVector = Icons.Outlined.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Reject")
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Confidence ${(record.confidence * 100).toInt()}% • Used ${record.accessCount}x • ${TimeFormatter.formatShortDateTime(record.updatedAt)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(1f)
            )
            Row {
                IconButton(
                    onClick = onHelpful,
                    modifier = Modifier.testTag("memory_helpful_${record.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ThumbUp,
                        contentDescription = stringResource(R.string.cd_memory_helpful),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                IconButton(
                    onClick = onNotHelpful,
                    modifier = Modifier.testTag("memory_not_helpful_${record.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ThumbDown,
                        contentDescription = stringResource(R.string.cd_memory_not_helpful),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun MemoryEditorDialog(
    initial: MemoryRecord?,
    onDismiss: () -> Unit,
    onSave: (String, String, MemoryCategory, Boolean, MemoryPrivacyLevel, String?) -> Unit
) {
    var title by remember(initial) { mutableStateOf(initial?.title.orEmpty()) }
    var content by remember(initial) { mutableStateOf(initial?.content.orEmpty()) }
    var category by remember(initial) { mutableStateOf(initial?.category ?: MemoryCategory.PREFERENCE) }
    var privacyLevel by remember(initial) { mutableStateOf(initial?.privacyLevel ?: MemoryPrivacyLevel.STANDARD) }
    var projectId by remember(initial) { mutableStateOf(initial?.projectId.orEmpty()) }
    var isPinned by remember(initial) { mutableStateOf(initial?.isPinned ?: false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(if (initial == null) "New Memory Record" else "Edit Memory Record")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("memory_title_input")
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("Details") },
                    minLines = 3,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("memory_content_input")
                )
                OutlinedTextField(
                    value = projectId,
                    onValueChange = { projectId = it },
                    label = { Text("Project Tag (optional)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("memory_project_input")
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(MemoryCategory.entries) { item ->
                        FilterChip(
                            selected = category == item,
                            onClick = { category = item },
                            label = { Text(item.label) }
                        )
                    }
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(MemoryPrivacyLevel.entries) { level ->
                        FilterChip(
                            selected = privacyLevel == level,
                            onClick = { privacyLevel = level },
                            label = { Text(level.label) }
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Pin memory", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = isPinned, onCheckedChange = { isPinned = it })
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(title, content, category, isPinned, privacyLevel, projectId.ifBlank { null }) },
                enabled = title.isNotBlank() && content.isNotBlank(),
                modifier = Modifier.testTag("memory_save_button")
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
