// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harmony.qwen4.arabic.LocalTashkeelRenderState
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.data.UserNoteEntry
import com.harmony.qwen4.data.UserNotesClient

/**
 * Clean, user-editable bilingual (Arabic + English) Personal Notes modal sheet backed by local
 * `:engine` `/v1/harmony/notes` (`filesDir/harmony_notes.q4n` mode `0600`) with seamless local
 * zero-scrubbing fallback when `:engine` is stopped.
 *
 * Accessible from the chat drawer and Developer Options Memory section without cluttering the
 * 5-item consumer Settings screen (`#152`).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun UserNotesSheet(
    notes: List<UserNoteEntry>,
    searchQuery: String,
    fromEngine: Boolean,
    isLoading: Boolean,
    errorMessage: String = "",
    onDismissError: () -> Unit = {},
    onSearchQueryChange: (String) -> Unit,
    onRefresh: () -> Unit,
    onAddNote: (subject: String, body: String, tags: String) -> Unit,
    onEditNote: (id: Long, subject: String, body: String, tags: String) -> Unit,
    onScrubEraseNote: (id: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showAddDialog by remember { mutableStateOf(false) }
    var editingNote by remember { mutableStateOf<UserNoteEntry?>(null) }
    var erasingNote by remember { mutableStateOf<UserNoteEntry?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Header row: Title + Add button + Close button
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.userNotesTitle,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = if (fromEngine) strings.userNotesEngineConnectedStatus else strings.userNotesLocalFallbackStatus,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(
                    onClick = { showAddDialog = true },
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(strings.userNotesAddBtn, maxLines = 1, softWrap = false)
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(Icons.Filled.Close, contentDescription = strings.closeLabel)
                }
            }

            // Explicit on-device scrub-erase privacy badge
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = strings.userNotesPrivacyBadge,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }

            // Bilingual EN+AR Search input
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchQueryChange,
                placeholder = { Text(strings.userNotesSearchPlaceholder, fontSize = 13.sp) },
                textStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                leadingIcon = {
                    Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                },
                trailingIcon = if (searchQuery.isNotBlank()) {
                    {
                        IconButton(
                            onClick = { onSearchQueryChange("") },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = strings.closeLabel, modifier = Modifier.size(16.dp))
                        }
                    }
                } else {
                    null
                },
                singleLine = true,
                shape = RoundedCornerShape(50),
                modifier = Modifier.fillMaxWidth(),
            )

            if (isLoading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (errorMessage.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onRefresh) {
                            Text(strings.userNotesRetryBtn)
                        }
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = strings.closeLabel,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            if (notes.isEmpty() && !isLoading) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 22.dp),
                    ) {
                        Text(
                            text = if (searchQuery.isNotBlank()) strings.userNotesNoSearchHits else strings.userNotesEmptyTitle,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = strings.userNotesEmptySubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                val stackActions = LocalDensity.current.fontScale >= 1.35f
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 14.dp),
                ) {
                    items(notes, key = { it.id }) { note ->
                        UserNoteCardRow(
                            note = note,
                            stackActions = stackActions,
                            onEdit = { editingNote = note },
                            onErase = { erasingNote = note },
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        UserNoteEditorDialog(
            title = strings.userNotesAddDialogTitle,
            initialSubject = "",
            initialBody = "",
            initialTags = "",
            onConfirm = { subject, body, tags ->
                showAddDialog = false
                onAddNote(subject, body, tags)
            },
            onDismiss = { showAddDialog = false },
        )
    }

    editingNote?.let { target ->
        UserNoteEditorDialog(
            title = strings.userNotesEditDialogTitle,
            initialSubject = target.subject,
            initialBody = target.body,
            initialTags = target.tags,
            onConfirm = { subject, body, tags ->
                editingNote = null
                onEditNote(target.id, subject, body, tags)
            },
            onDismiss = { editingNote = null },
        )
    }

    erasingNote?.let { target ->
        AlertDialog(
            onDismissRequest = { erasingNote = null },
            title = { Text(strings.userNotesScrubConfirmTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(strings.userNotesScrubConfirmBody)
                    if (target.subject.isNotBlank() || target.body.isNotBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = target.subject.ifBlank { target.body.take(120) },
                                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(10.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val id = target.id
                        erasingNote = null
                        onScrubEraseNote(id)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(strings.userNotesScrubEraseBtn)
                }
            },
            dismissButton = {
                TextButton(onClick = { erasingNote = null }) {
                    Text(strings.cancelLabel)
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UserNoteCardRow(
    note: UserNoteEntry,
    stackActions: Boolean,
    onEdit: () -> Unit,
    onErase: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val tashkeelState = LocalTashkeelRenderState.current
    val baseSubjectStyle = MaterialTheme.typography.titleSmall.copy(textDirection = TextDirection.Content)
    val baseBodyStyle = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content)
    val subjectStyle = remember(baseSubjectStyle, note.subject, tashkeelState) {
        TashkeelKitabEngine.resolveTextStyle(baseSubjectStyle, note.subject, tashkeelState)
    }
    val bodyStyle = remember(baseBodyStyle, note.body, tashkeelState) {
        TashkeelKitabEngine.resolveTextStyle(baseBodyStyle, note.body, tashkeelState)
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        @Composable
        fun NoteContent(modifier: Modifier = Modifier) {
            Column(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = modifier,
            ) {
                if (note.subject.isNotBlank()) {
                    Text(
                        text = note.subject,
                        style = subjectStyle,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (note.body.isNotBlank()) {
                    Text(
                        text = note.body,
                        style = bodyStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val tagList = remember(note.tags) {
                    note.tags.split(',', '،').map { it.trim() }.filter { it.isNotEmpty() }
                }
                if (tagList.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        tagList.forEach { tag ->
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                shape = RoundedCornerShape(50),
                            ) {
                                Text(
                                    text = tag,
                                    style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Content),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        @Composable
        fun NoteActions() {
            IconButton(
                onClick = onEdit,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Edit,
                    contentDescription = strings.userNotesEditDesc,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            IconButton(
                onClick = onErase,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.DeleteForever,
                    contentDescription = strings.userNotesScrubEraseDesc,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        if (stackActions) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 4.dp),
            ) {
                NoteContent(modifier = Modifier.fillMaxWidth())
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    modifier = Modifier.padding(top = 6.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    NoteActions()
                }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            ) {
                NoteContent(modifier = Modifier.weight(1f))
                NoteActions()
            }
        }
    }
}

@Composable
private fun UserNoteEditorDialog(
    title: String,
    initialSubject: String,
    initialBody: String,
    initialTags: String,
    onConfirm: (subject: String, body: String, tags: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalAppStrings.current
    var subject by remember(initialSubject) { mutableStateOf(initialSubject) }
    var body by remember(initialBody) { mutableStateOf(initialBody) }
    var tags by remember(initialTags) { mutableStateOf(initialTags) }
    val canSave = subject.isNotBlank() || body.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = subject,
                    onValueChange = { subject = it.take(UserNotesClient.MAX_SUBJECT_CHARS) },
                    label = { Text(strings.userNotesSubjectLabel) },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it.take(UserNotesClient.MAX_BODY_CHARS) },
                    label = { Text(strings.userNotesBodyLabel) },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = tags,
                    onValueChange = { tags = it.take(UserNotesClient.MAX_TAGS_CHARS) },
                    label = { Text(strings.userNotesTagsLabel) },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(subject, body, tags) },
                enabled = canSave,
            ) {
                Text(strings.saveLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(strings.cancelLabel)
            }
        },
    )
}
