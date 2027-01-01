package ai.opencode.feature.settings

import ai.opencode.core.R as CoreR
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.collectState
import ai.opencode.core.store.scope
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeButtonRole
import ai.opencode.core.ui.OpenCodeContentUnavailable
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeSearchField
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSheetHandle
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.server.model.OpenCodeAutomation
import ai.opencode.server.model.OpenCodeJSONValue
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private typealias AutomationsStore = StoreOf<AutomationsFeature.State?, AutomationsFeature.Action>

@Composable
private fun rememberAutomationsStore(store: SettingsStore): AutomationsStore = remember(store) {
    store.scope(
        state = { it.automations },
        action = { action: AutomationsFeature.Action -> SettingsFeature.Action.Automations(action) },
    )
}

/** Settings › Automations. The server owns the schedule; this page only reads and changes it. */
@Composable
fun AutomationsSettingsView(store: SettingsStore) {
    val automations = rememberAutomationsStore(store)
    val stateOrNull by automations.collectState()
    LaunchedEffect(automations, stateOrNull?.server, stateOrNull?.navigationRevision) {
        if (stateOrNull != null) automations.send(AutomationsFeature.Action.Task)
    }
    val send = automations::send

    SettingsPageScaffold(title = stringResource(R.string.settings_automations_title), store = store) {
        val state = stateOrNull ?: return@SettingsPageScaffold
        when {
            state.automations == null -> item(key = "loading") {
                if (state.loadError != null) {
                    AutomationsLoadError(state.loadError, send)
                } else {
                    AutomationsLoadingRow()
                }
            }
            else -> {
                item(key = "new") {
                    SettingsButtonRow(
                        stringResource(R.string.settings_automations_new),
                        onClick = { send(AutomationsFeature.Action.NewTapped) },
                        symbol = SFSymbol.Plus,
                        enabled = !state.isOperationInFlight && state.uncertainOperation == null,
                    )
                }
                state.loadError?.let { error ->
                    item(key = "load-error") { AutomationsErrorText(error) }
                }
                state.mutationError?.let { error ->
                    item(key = "mutation-error") { AutomationsErrorText(error) }
                }
                if (state.uncertainOperation != null) {
                    item(key = "uncertain") { AutomationsUncertainty(state, send) }
                }
                val allRows = state.automations.orEmpty()
                val query = state.query.trim()
                val rows = allRows.filter { info ->
                    query.isEmpty() || info.name.contains(query, ignoreCase = true) ||
                        info.id.contains(query, ignoreCase = true) || info.directory.contains(query, ignoreCase = true)
                }
                if (allRows.isEmpty()) {
                    item(key = "empty") {
                        OpenCodeContentUnavailable(
                            symbol = SFSymbol.Clock,
                            title = stringResource(R.string.settings_automations_empty_title),
                            description = stringResource(R.string.settings_automations_empty_description),
                            modifier = Modifier.fillMaxWidth().padding(top = 48.dp),
                        )
                    }
                } else {
                    item(key = "search") {
                        OpenCodeSearchField(
                            value = state.query,
                            onValueChange = { send(AutomationsFeature.Action.QueryChanged(it)) },
                            placeholder = stringResource(R.string.settings_automations_search_placeholder),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                    if (rows.isEmpty()) {
                        item(key = "no-results") {
                            OpenCodeContentUnavailable(
                                symbol = SFSymbol.Magnifyingglass,
                                title = stringResource(R.string.settings_automations_no_results),
                                modifier = Modifier.fillMaxWidth().padding(top = 48.dp),
                            )
                        }
                    } else {
                        settingsSection(key = "automations") {
                            rows.forEachIndexed { index, info ->
                                if (index > 0) SettingsDivider(inset = true)
                                AutomationRow(info) { send(AutomationsFeature.Action.RowTapped(info.id)) }
                            }
                        }
                    }
                }
            }
        }
    }

    stateOrNull?.let { state ->
        AutomationDetailSheet(state, send)
        AutomationEditorSheet(state, send)
        AutomationConfirmDialogs(state, send)
    }
}

@Composable
private fun AutomationsLoadingRow() {
    Box(Modifier.fillMaxWidth().heightIn(min = 240.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
private fun AutomationsLoadError(message: String, send: (AutomationsFeature.Action) -> Unit) {
    OpenCodeContentUnavailable(
        symbol = SFSymbol.ExclamationmarkTriangle,
        title = stringResource(R.string.settings_automations_load_failed),
        modifier = Modifier.fillMaxWidth().padding(top = 48.dp),
        description = message,
        action = stringResource(CoreR.string.common_try_again),
        onAction = { send(AutomationsFeature.Action.Task) },
    )
}

@Composable
private fun AutomationsErrorText(message: String, modifier: Modifier = Modifier) {
    Text(
        message,
        style = SettingsText.summary,
        color = OpenCodeTheme.colors.danger,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun AutomationsUncertainty(
    state: AutomationsFeature.State,
    send: (AutomationsFeature.Action) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uncertain = state.uncertainOperation ?: return
    Column(
        modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.settings_automations_uncertain_title),
            style = SettingsText.header,
            color = OpenCodeTheme.colors.danger,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Text(
            stringResource(R.string.settings_automations_uncertain_description),
            style = SettingsText.summary,
            color = OpenCodeTheme.colors.secondaryText,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        when {
            uncertain.reconciled -> SettingsButtonRow(
                stringResource(R.string.settings_automations_review_complete),
                onClick = { send(AutomationsFeature.Action.AcknowledgeUncertainty) },
                symbol = SFSymbol.CheckmarkCircle,
            )
            !uncertain.reconciling -> SettingsButtonRow(
                stringResource(CoreR.string.common_try_again),
                onClick = { send(AutomationsFeature.Action.ReconcileRequested) },
                symbol = SFSymbol.ArrowClockwise,
            )
            else -> CircularProgressIndicator(
                Modifier.padding(horizontal = 16.dp).size(20.dp),
                strokeWidth = 2.dp,
            )
        }
    }
}

@Composable
private fun AutomationRow(info: OpenCodeAutomation, onClick: () -> Unit) {
    SettingsRowFrame(onClick = onClick) {
        SettingsRowText(info.name, automationSummary(info), Modifier.weight(1f))
        SettingsBadge(statusLabel(info.status))
    }
}

@Composable
private fun statusLabel(status: String): String = when (status) {
    "active" -> stringResource(R.string.settings_automations_status_active)
    "paused" -> stringResource(R.string.settings_automations_status_paused)
    "done" -> stringResource(R.string.settings_automations_status_done)
    else -> status
}

@Composable
private fun triggerLabel(info: OpenCodeAutomation): String = when (info.trigger.type) {
    "at" -> stringResource(R.string.settings_automations_trigger_at, info.trigger.at.orEmpty())
    "every" -> stringResource(R.string.settings_automations_trigger_every, info.trigger.every.orEmpty())
    "cron" -> stringResource(R.string.settings_automations_trigger_cron, info.trigger.cron.orEmpty())
    "event" -> stringResource(
        R.string.settings_automations_trigger_event,
        info.trigger.server.orEmpty(),
        info.trigger.event.orEmpty(),
    )
    else -> info.trigger.type
}

@Composable
private fun automationSummary(info: OpenCodeAutomation): String {
    val next = info.nextDue?.let { instant ->
        stringResource(R.string.settings_automations_next_run, formatInstant(instant, info.tz))
    }
    return listOfNotNull(triggerLabel(info), next).joinToString(" · ")
}

private fun formatInstant(instant: Instant, zone: String): String = try {
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of(zone)).format(instant)
} catch (_: Exception) {
    DateTimeFormatter.ISO_INSTANT.format(instant)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AutomationDetailSheet(state: AutomationsFeature.State, send: (AutomationsFeature.Action) -> Unit) {
    val info = state.selected ?: return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val dismiss = { send(AutomationsFeature.Action.DetailDismissed) }
    val close: () -> Unit = {
        scope.launch { sheetState.hide() }.invokeOnCompletion { dismiss() }
    }
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = sheetState,
        containerColor = OpenCodeTheme.colors.groupedCanvas,
        dragHandle = { OpenCodeSheetHandle() },
        shape = OpenCodeShape.sheetTop,
    ) {
        BackHandler { close() }
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().align(Alignment.CenterHorizontally)
                .verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
        ) {
            SheetHeader(info.name, close, enabled = true)
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsValueRow(stringResource(R.string.settings_automations_status), statusLabel(info.status))
                SettingsValueRow(stringResource(R.string.settings_automations_trigger), triggerLabel(info))
                info.trigger.args?.let { args ->
                    AutomationTextBlock(
                        stringResource(R.string.settings_automations_event_arguments),
                        OpenCodeJSONValue.Object(args).compactText,
                    )
                }
                info.nextDue?.let { instant ->
                    SettingsValueRow(
                        stringResource(R.string.settings_automations_next_run_title),
                        formatInstant(instant, info.tz),
                    )
                }
                info.expiresAt?.let { instant ->
                    SettingsValueRow(
                        stringResource(R.string.settings_automations_expires),
                        formatInstant(instant, info.tz),
                    )
                }
                SettingsValueRow(stringResource(R.string.settings_automations_directory), info.directory)
                info.targetSessionID?.let { id ->
                    val session = state.sessions.firstOrNull { it.id == id }
                    SettingsValueRow(stringResource(R.string.settings_automations_target), session?.title ?: id)
                }
                info.action.to?.subagent?.let { agent ->
                    SettingsValueRow(stringResource(R.string.settings_automations_subagent), agent)
                }
                info.action.to?.model?.let { model ->
                    SettingsValueRow(stringResource(R.string.settings_automations_model), model)
                }
                when (info.action.type) {
                    "prompt" -> AutomationTextBlock(
                        stringResource(R.string.settings_automations_prompt),
                        info.action.prompt.orEmpty(),
                    )
                    "code" -> {
                        AutomationTextBlock(stringResource(R.string.settings_automations_code), info.action.code.orEmpty(), monospace = true)
                        info.action.args?.let { args ->
                            AutomationTextBlock(
                                stringResource(R.string.settings_automations_arguments),
                                args.compactText,
                                monospace = true,
                            )
                        }
                    }
                    "shell" -> AutomationTextBlock(
                        stringResource(R.string.settings_automations_command),
                        info.action.command.orEmpty(),
                        monospace = true,
                    )
                    else -> SettingsValueRow(stringResource(R.string.settings_automations_action), info.action.type)
                }
                SettingsValueRow(
                    stringResource(R.string.settings_automations_running),
                    if (info.running) stringResource(R.string.settings_automations_running_yes) else stringResource(R.string.settings_automations_running_no),
                )
                info.lastOutcome?.let { outcome ->
                    SettingsValueRow(stringResource(R.string.settings_automations_last_outcome), outcomeLabel(outcome))
                }
                info.lastOutput?.let { output ->
                    AutomationTextBlock(stringResource(R.string.settings_automations_last_output), output)
                }
                state.mutationError?.let { AutomationsErrorText(it) }
                if (state.uncertainOperation != null) AutomationsUncertainty(state, send)
                if (info.canManage) {
                    val enabled = !state.isOperationInFlight && state.uncertainOperation == null
                    if (info.canEdit) {
                        SettingsButtonRow(
                            stringResource(R.string.settings_automations_edit),
                            onClick = { send(AutomationsFeature.Action.EditTapped(info.id)) },
                            symbol = SFSymbol.Pencil,
                            enabled = enabled,
                        )
                    }
                    if (info.canPause) {
                        SettingsButtonRow(
                            stringResource(R.string.settings_automations_pause),
                            onClick = { send(AutomationsFeature.Action.Mutate(info.id, AutomationsFeature.Mutation.Pause)) },
                            symbol = SFSymbol.PauseFill,
                            enabled = enabled,
                        )
                    }
                    if (info.canResume) {
                        SettingsButtonRow(
                            stringResource(R.string.settings_automations_resume),
                            onClick = { send(AutomationsFeature.Action.Mutate(info.id, AutomationsFeature.Mutation.Resume)) },
                            symbol = SFSymbol.PlayFill,
                            enabled = enabled,
                        )
                    }
                    if (info.canRun) {
                        SettingsButtonRow(
                            stringResource(R.string.settings_automations_run_now),
                            onClick = { send(AutomationsFeature.Action.RunRequested(info.id)) },
                            symbol = SFSymbol.PlayFill,
                            enabled = enabled,
                        )
                    }
                    if (info.canDelete) {
                        SettingsButtonRow(
                            stringResource(CoreR.string.common_delete),
                            onClick = { send(AutomationsFeature.Action.DeleteRequested(info.id)) },
                            symbol = SFSymbol.Trash,
                            destructive = true,
                            enabled = enabled,
                        )
                    }
                } else {
                    Text(
                        stringResource(R.string.settings_automations_read_only),
                        style = SettingsText.summary,
                        color = OpenCodeTheme.colors.secondaryText,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AutomationTextBlock(
    title: String,
    value: String,
    modifier: Modifier = Modifier,
    monospace: Boolean = false,
) {
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(title, style = SettingsText.header, color = OpenCodeTheme.colors.secondaryText)
        SelectionContainer(Modifier.padding(top = 6.dp)) {
            Text(
                value,
                style = if (monospace) SettingsText.summary.copy(fontFamily = OpenCodeFonts.monospace) else SettingsText.title,
                color = OpenCodeTheme.colors.text,
            )
        }
    }
}

@Composable
private fun outcomeLabel(outcome: String): String = when (outcome) {
    "fired" -> stringResource(R.string.settings_automations_outcome_fired)
    "late" -> stringResource(R.string.settings_automations_outcome_late)
    "skipped" -> stringResource(R.string.settings_automations_outcome_skipped)
    "disabled" -> stringResource(R.string.settings_automations_outcome_disabled)
    "failed" -> stringResource(R.string.settings_automations_outcome_failed)
    "expired" -> stringResource(R.string.settings_automations_outcome_expired)
    else -> outcome
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AutomationEditorSheet(state: AutomationsFeature.State, send: (AutomationsFeature.Action) -> Unit) {
    val editor = state.editor ?: return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val dismiss: () -> Unit = {
        if (!editor.isSaving) send(AutomationsFeature.Action.EditorDismissed)
    }
    val close: () -> Unit = {
        if (!editor.isSaving) {
            scope.launch { sheetState.hide() }.invokeOnCompletion { dismiss() }
        }
    }
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = sheetState,
        containerColor = OpenCodeTheme.colors.groupedCanvas,
        dragHandle = { OpenCodeSheetHandle() },
        shape = OpenCodeShape.sheetTop,
    ) {
        BackHandler(enabled = !editor.isSaving) { close() }
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().align(Alignment.CenterHorizontally)
                .verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
        ) {
            SheetHeader(
                stringResource(if (editor.automationID == null) R.string.settings_automations_new else R.string.settings_automations_edit),
                close,
                enabled = !editor.isSaving,
            )
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val triggerTitles = mapOf(
                    AutomationsFeature.TriggerType.At to stringResource(R.string.settings_automations_trigger_type_at),
                    AutomationsFeature.TriggerType.Every to stringResource(R.string.settings_automations_trigger_type_every),
                    AutomationsFeature.TriggerType.Cron to stringResource(R.string.settings_automations_trigger_type_cron),
                )
                SettingsSegmentedControl(
                    options = listOf(
                        AutomationsFeature.TriggerType.At,
                        AutomationsFeature.TriggerType.Every,
                        AutomationsFeature.TriggerType.Cron,
                    ),
                    selected = editor.triggerType,
                    title = { type -> triggerTitles.getValue(type) },
                    onSelect = { send(AutomationsFeature.Action.TriggerTypeChanged(it)) },
                    modifier = Modifier.padding(horizontal = 16.dp),
                    enabled = !editor.isSaving,
                )
                OpenCodeTextField(
                    value = editor.name,
                    onValueChange = { send(AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Name, it)) },
                    label = stringResource(R.string.settings_automations_name),
                    singleLine = true,
                    enabled = !editor.isSaving,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                OpenCodeTextField(
                    value = editor.triggerValue,
                    onValueChange = { send(AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.TriggerValue, it)) },
                    label = stringResource(
                        when (editor.triggerType) {
                            AutomationsFeature.TriggerType.At -> R.string.settings_automations_trigger_at_value
                            AutomationsFeature.TriggerType.Every -> R.string.settings_automations_trigger_every_value
                            AutomationsFeature.TriggerType.Cron -> R.string.settings_automations_trigger_cron_value
                        },
                    ),
                    singleLine = true,
                    enabled = !editor.isSaving,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                OpenCodeTextField(
                    value = editor.timezone,
                    onValueChange = { send(AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Timezone, it)) },
                    label = stringResource(R.string.settings_automations_timezone),
                    placeholder = stringResource(R.string.settings_automations_timezone_placeholder),
                    supportingText = stringResource(R.string.settings_automations_timezone_footer),
                    singleLine = true,
                    enabled = !editor.isSaving,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                OpenCodeTextField(
                    value = editor.prompt,
                    onValueChange = { send(AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Prompt, it)) },
                    label = stringResource(R.string.settings_automations_prompt),
                    singleLine = false,
                    minLines = 3,
                    maxLines = 6,
                    enabled = !editor.isSaving,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                if (!editor.isSaving) {
                    OpenCodeSearchField(
                        value = state.sessionQuery,
                        onValueChange = { send(AutomationsFeature.Action.SessionQueryChanged(it)) },
                        placeholder = stringResource(R.string.settings_automations_session_search_placeholder),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                AutomationSessionPicker(state, editor, send)
                SettingsValueRow(
                    stringResource(R.string.settings_automations_directory),
                    editor.directory.ifEmpty { stringResource(R.string.settings_automations_directory_unknown) },
                )
                OpenCodeTextField(
                    value = editor.expires,
                    onValueChange = { send(AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Expires, it)) },
                    label = stringResource(R.string.settings_automations_expires),
                    placeholder = stringResource(R.string.settings_automations_expires_placeholder),
                    supportingText = stringResource(R.string.settings_automations_expires_footer),
                    singleLine = true,
                    enabled = !editor.isSaving,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                editor.error?.let { AutomationsErrorText(it) }
                state.sessionsError?.let { error ->
                    AutomationsErrorText(error)
                    SettingsButtonRow(
                        stringResource(CoreR.string.common_try_again),
                        onClick = { send(AutomationsFeature.Action.Task) },
                        symbol = SFSymbol.ArrowClockwise,
                        enabled = !editor.isSaving && !state.isSessionsLoading,
                    )
                }
                if (state.uncertainOperation != null) AutomationsUncertainty(state, send)
                if (state.isSessionsLoading || (!state.sessionsLoaded && state.sessionsError == null)) {
                    Text(
                        stringResource(R.string.settings_automations_sessions_loading),
                        style = SettingsText.summary,
                        color = OpenCodeTheme.colors.secondaryText,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                OpenCodePrimaryButton(
                    onClick = { send(AutomationsFeature.Action.SaveTapped) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    enabled = !editor.isSaving && state.sessionsLoaded && !state.isSessionsLoading && state.sessionsError == null &&
                        automationTargetIsValid(state, editor) && state.uncertainOperation == null,
                ) {
                    if (editor.isSaving) {
                        CircularProgressIndicator(Modifier.padding(end = 8.dp).size(16.dp), strokeWidth = 2.dp)
                    }
                    Text(
                        stringResource(if (editor.automationID == null) R.string.settings_automations_create else R.string.settings_automations_save),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OpenCodeSecondaryButton(
                    stringResource(CoreR.string.common_cancel),
                    onClick = close,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    enabled = !editor.isSaving,
                )
            }
        }
    }
}

@Composable
private fun AutomationSessionPicker(
    state: AutomationsFeature.State,
    editor: AutomationsFeature.Editor,
    send: (AutomationsFeature.Action) -> Unit,
) {
    val original = editor.automationID?.let(state::automation)
    val canEditOriginal = editor.automationID == null || original?.canEdit == true
    val available = when {
        !canEditOriginal -> emptyList()
        original == null -> state.sessions
        else -> state.sessions.filter { it.projectID == original.projectID }
    }
    val options = available.map { session ->
        SettingsMenuOption(session.id, session.title, session.directory)
    }.toMutableList()
    val originalTargetID = original?.targetSessionID
    if (originalTargetID != null && options.none { it.value == originalTargetID }) {
        options += SettingsMenuOption(originalTargetID, originalTargetID, editor.directory)
    }
    val selected = options.firstOrNull { it.value == editor.targetSessionID }
    val title = stringResource(R.string.settings_automations_target)
    val value = selected?.title ?: stringResource(R.string.settings_automations_select_session)
    if (editor.isSaving || state.isSessionsLoading) {
        SettingsValueRow(title, value)
    } else {
        SettingsMenuRow(
            title = title,
            value = value,
            selection = editor.targetSessionID.orEmpty(),
            options = options,
            onSelect = { send(AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.TargetSession, it)) },
        )
    }
    if (state.sessionsLoaded && !state.isSessionsLoading && options.isEmpty()) {
        Text(
            stringResource(R.string.settings_automations_no_sessions),
            style = SettingsText.summary,
            color = OpenCodeTheme.colors.secondaryText,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }
}

@Composable
private fun SheetHeader(title: String, onClose: () -> Unit, enabled: Boolean) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = OpenCodeTextStyles.title3,
            color = OpenCodeTheme.colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        OpenCodeIconButton(
            SFSymbol.Xmark,
            contentDescription = stringResource(CoreR.string.common_close),
            onClick = onClose,
            style = OpenCodeIconButtonStyle.Standard,
            iconSize = 22.dp,
            enabled = enabled,
        )
    }
}

@Composable
private fun AutomationConfirmDialogs(state: AutomationsFeature.State, send: (AutomationsFeature.Action) -> Unit) {
    val run = state.confirmRunID?.let(state::automation)
    val delete = state.confirmDeleteID?.let(state::automation)
    when {
        run != null -> OpenCodeAlertDialog(
            onDismissRequest = { send(AutomationsFeature.Action.CancelConfirmation) },
            title = { Text(stringResource(R.string.settings_automations_run_title, run.name)) },
            text = { Text(stringResource(R.string.settings_automations_run_description, run.name)) },
            confirmButton = {
                OpenCodePrimaryButton(
                    stringResource(R.string.settings_automations_run_now),
                    onClick = { send(AutomationsFeature.Action.ConfirmRun(run.id)) },
                )
            },
            dismissButton = {
                OpenCodeSecondaryButton(
                    stringResource(CoreR.string.common_cancel),
                    onClick = { send(AutomationsFeature.Action.CancelConfirmation) },
                )
            },
        )
        delete != null -> OpenCodeAlertDialog(
            onDismissRequest = { send(AutomationsFeature.Action.CancelConfirmation) },
            title = { Text(stringResource(R.string.settings_automations_delete_title, delete.name)) },
            text = { Text(stringResource(R.string.settings_automations_delete_description, delete.name)) },
            confirmButton = {
                OpenCodePrimaryButton(
                    stringResource(CoreR.string.common_delete),
                    onClick = { send(AutomationsFeature.Action.ConfirmDelete(delete.id)) },
                    role = OpenCodeButtonRole.Destructive,
                )
            },
            dismissButton = {
                OpenCodeSecondaryButton(
                    stringResource(CoreR.string.common_cancel),
                    onClick = { send(AutomationsFeature.Action.CancelConfirmation) },
                )
            },
        )
    }
}
