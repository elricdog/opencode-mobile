package ai.opencode.feature.session

import ai.opencode.core.R as CoreR
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.collectState
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodeIconSize
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.core.ui.openCodeTapTarget
import ai.opencode.feature.composer.OpenCodeBottomSheet
import ai.opencode.feature.session.NotepadFeature.Action
import ai.opencode.server.model.firstLine
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The notepad sheet: category tabs and markdown notes, opened from the session's … menu. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotepadSheetView(
    notepad: StoreOf<NotepadFeature.State, Action>,
    onDismissRequest: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    OpenCodeBottomSheet(onDismissRequest = onDismissRequest, sheetState = sheetState) {
        NotepadSheetContent(notepad)
    }
}

@Composable
private fun NotepadSheetContent(notepad: StoreOf<NotepadFeature.State, Action>) {
    val state by notepad.collectState()
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp)
            .padding(top = 4.dp, bottom = 24.dp)
            .navigationBarsPadding()
            .testTag("session-notepad"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        NotepadHeader(state)
        NotepadTabRow(state, notepad)
        when {
            state.isAddingTab -> NotepadTabNameField(state, notepad)
            state.activeNote != null -> NotepadEditor(state, notepad)
            else -> NotepadNoteList(state, notepad)
        }
    }
}

@Composable
private fun NotepadHeader(state: NotepadFeature.State) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            stringResource(R.string.session_notepad),
            style = OpenCodeTextStyles.title3.copy(fontWeight = FontWeight.Bold),
            color = OpenCodeTheme.colors.text,
            modifier = Modifier.weight(1f, fill = false),
        )
        val saveLabel = when (state.saveState) {
            NotepadFeature.State.SaveState.Saving -> stringResource(R.string.session_notepad_saving)
            NotepadFeature.State.SaveState.Saved -> stringResource(R.string.session_notepad_saved)
            NotepadFeature.State.SaveState.Failed -> stringResource(R.string.session_notepad_save_failed)
            NotepadFeature.State.SaveState.Idle -> null
        }
        if (saveLabel != null) {
            Text(
                saveLabel,
                style = OpenCodeTextStyles.footnote,
                color = if (state.saveState == NotepadFeature.State.SaveState.Failed) OpenCodeTheme.colors.destructive else OpenCodeTheme.colors.tertiaryText,
            )
        }
    }
}

@Composable
private fun NotepadTabRow(state: NotepadFeature.State, notepad: StoreOf<NotepadFeature.State, Action>) {
    val accent = OpenCodeTheme.colors.accent
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TabChip(
            label = stringResource(R.string.session_notepad_uncategorized),
            selected = state.activeTabId == null && !state.isAddingTab,
            accent = accent,
            onClick = { notepad.send(Action.TabSelected(null)) },
        )
        for (tab in state.data.tabs) {
            TabChip(
                label = tab.name,
                selected = state.activeTabId == tab.id && !state.isAddingTab,
                accent = accent,
                onClick = { notepad.send(Action.TabSelected(tab.id)) },
                onLongClick = { notepad.send(Action.TabRemoved(tab.id)) },
            )
        }
        TabChip(
            label = stringResource(R.string.session_notepad_new_tab),
            selected = state.isAddingTab,
            accent = accent,
            onClick = { notepad.send(Action.AddTabTapped) },
        )
    }
}

@Composable
private fun TabChip(label: String, selected: Boolean, accent: Color, onClick: () -> Unit, onLongClick: (() -> Unit)? = null) {
    val shape = RoundedCornerShape(OpenCodeRadius.control)
    val background = if (selected) accent.copy(alpha = 0.16f) else Color.Transparent
    val contentColor = if (selected) accent else OpenCodeTheme.colors.secondaryText
    val modifier = Modifier
        .clip(shape)
        .background(background)
        .openCodeHairline(if (selected) shape else RoundedCornerShape(OpenCodeRadius.control))
        .then(if (onLongClick != null) Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick) else Modifier.clickable(onClick = onClick))
        .openCodeTapTarget()
        .padding(horizontal = 12.dp, vertical = 7.dp)
    Text(label, style = OpenCodeTextStyles.subheadline.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal), color = contentColor, modifier = modifier, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun NotepadTabNameField(state: NotepadFeature.State, notepad: StoreOf<NotepadFeature.State, Action>) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OpenCodeTextField(
            value = state.newTabName,
            onValueChange = { notepad.send(Action.TabNameChanged(it)) },
            placeholder = stringResource(R.string.session_notepad_tab_name),
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = { notepad.send(Action.TabAddSubmitted) },
            enabled = state.newTabName.isNotBlank(),
        ) { Text(stringResource(CoreR.string.common_rename)) }
    }
}

@Composable
private fun NotepadNoteList(state: NotepadFeature.State, notepad: StoreOf<NotepadFeature.State, Action>) {
    val notes = state.notesInActiveTab
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (notes.isEmpty()) {
            Text(
                stringResource(R.string.session_notepad_no_notes),
                style = OpenCodeTextStyles.callout,
                color = OpenCodeTheme.colors.tertiaryText,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        }
        for (note in notes) {
            NoteRow(note, onClick = { notepad.send(Action.NoteTapped(note.id)) }, onLongClick = { notepad.send(Action.NoteRemoved(note.id)) })
        }
        TextButton(onClick = { notepad.send(Action.NoteAdded) }) {
            OpenCodeIcon(SFSymbol.Plus, contentDescription = null, size = OpenCodeIconSize.small)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.session_notepad_new_note))
        }
    }
}

@Composable
private fun NoteRow(note: NotepadNote, onClick: () -> Unit, onLongClick: () -> Unit) {
    val title = note.title.ifBlank { note.markdown.firstLine.ifBlank { stringResource(R.string.session_notepad_new_note) } }
    val snippet = note.markdown.firstLine
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(OpenCodeRadius.control))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .openCodeTapTarget()
            .padding(vertical = 10.dp, horizontal = 4.dp),
    ) {
        Text(title, style = OpenCodeTextStyles.callout.copy(fontWeight = FontWeight.Medium), color = OpenCodeTheme.colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (snippet.isNotBlank() && snippet != title) {
            Text(snippet, style = OpenCodeTextStyles.footnote, color = OpenCodeTheme.colors.tertiaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    HorizontalDivider(Modifier.padding(start = 4.dp), color = OpenCodeTheme.colors.border)
}

@Composable
private fun NotepadEditor(state: NotepadFeature.State, notepad: StoreOf<NotepadFeature.State, Action>) {
    val note = state.activeNote ?: return
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            OpenCodeIconButton(
                symbol = SFSymbol.ChevronLeft,
                contentDescription = stringResource(R.string.session_notepad),
                onClick = { notepad.send(Action.BackToList) },
                style = OpenCodeIconButtonStyle.Standard,
            )
            Spacer(Modifier.weight(1f))
            OpenCodeIconButton(
                symbol = SFSymbol.Trash,
                contentDescription = stringResource(R.string.session_notepad_new_note),
                onClick = { notepad.send(Action.NoteRemoved(note.id)) },
                style = OpenCodeIconButtonStyle.Standard,
            )
        }
        OpenCodeTextField(
            value = note.title,
            onValueChange = { notepad.send(Action.NoteTitleChanged(it)) },
            placeholder = stringResource(R.string.session_notepad_note_title),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OpenCodeTextField(
            value = note.markdown,
            onValueChange = { notepad.send(Action.NoteMarkdownChanged(it)) },
            placeholder = stringResource(R.string.session_notepad_note_body),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}