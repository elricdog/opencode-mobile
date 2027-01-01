package ai.opencode.feature.settings

import ai.opencode.core.dependencies.Dependency
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.core.strings.localized
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeAutomation
import ai.opencode.server.model.OpenCodeAutomationCreateInput
import ai.opencode.server.model.OpenCodeAutomationExpiryInput
import ai.opencode.server.model.OpenCodeAutomationPromptActionInput
import ai.opencode.server.model.OpenCodeAutomationTargetInput
import ai.opencode.server.model.OpenCodeAutomationTriggerInput
import ai.opencode.server.model.OpenCodeAutomationUpdateInput
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeSessionPageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

private val automationNavigationSequence = AtomicLong(1)

/** Every visit gets a fresh generation, including visits that recreate an empty state. */
internal fun nextAutomationNavigationRevision(): Long = automationNavigationSequence.getAndIncrement()

/** Settings › Automations: server-owned timer prompt automations, managed through the experimental API. */
class AutomationsFeature : Reducer<AutomationsFeature.State, AutomationsFeature.Action> {
    enum class TriggerType(val rawValue: String) { At("at"), Every("every"), Cron("cron") }

    enum class EditorField { Name, TriggerValue, Timezone, Prompt, TargetSession, Expires }

    enum class Mutation { Pause, Resume, Run, Delete }

    data class Editor(
        val automationID: String? = null,
        val directory: String = "",
        val name: String = "",
        val triggerType: TriggerType = TriggerType.Every,
        val triggerValue: String = "1 hour",
        /** Empty means that the server chooses its configured zone. */
        val timezone: String = "",
        val prompt: String = "",
        val targetSessionID: String? = null,
        val expires: String = "",
        val expiresChanged: Boolean = false,
        val isSaving: Boolean = false,
        val error: String? = null,
    )

    data class UncertainOperation(
        val token: Long,
        val automationID: String? = null,
        val reconciling: Boolean = true,
        val reconciled: Boolean = false,
    )

    data class State(
        val server: OpenCodeServer,
        /** Null means not loaded yet; an empty list is a loaded, valid result. */
        val automations: List<OpenCodeAutomation>? = null,
        val sessions: List<OpenCodeSession> = emptyList(),
        val sessionsLoaded: Boolean = false,
        val isSessionsLoading: Boolean = false,
        val sessionQuery: String = "",
        val isLoading: Boolean = false,
        val loadError: String? = null,
        val sessionsError: String? = null,
        val query: String = "",
        val selectedID: String? = null,
        val editor: Editor? = null,
        val busyID: String? = null,
        val mutationError: String? = null,
        val confirmRunID: String? = null,
        val confirmDeleteID: String? = null,
        val operationSequence: Long = 0,
        val activeSaveAttempt: Long? = null,
        val activeMutationAttempt: Long? = null,
        val uncertainOperation: UncertainOperation? = null,
        /** Changes when the page is hidden so its navigation-scoped reads are cancelled. */
        val navigationRevision: Long = 0,
        /** Incremented for every automation read so queued results cannot overtake a newer read. */
        val readSequence: Long = 0,
        /** Independent from automation reads, which can start in the same Task. */
        val sessionReadSequence: Long = 0,
    ) {
        companion object {
            fun create(server: OpenCodeServer): State =
                State(server = server, navigationRevision = nextAutomationNavigationRevision())
        }

        fun automation(id: String): OpenCodeAutomation? = automations?.firstOrNull { it.id == id }
        val selected: OpenCodeAutomation? get() = selectedID?.let(::automation)
        val isOperationInFlight: Boolean
            get() = busyID != null || editor?.isSaving == true || activeSaveAttempt != null || activeMutationAttempt != null
    }

    sealed interface Action {
        data object Task : Action
        data object Poll : Action
        data class AutomationsLoaded(
            val result: Result<List<OpenCodeAutomation>>,
            val reconciliationToken: Long? = null,
            val navigationRevision: Long? = null,
            val operationSequence: Long? = null,
            val server: OpenCodeServer? = null,
            val readSequence: Long? = null,
        ) : Action
        data class SessionsLoaded(
            val result: Result<List<OpenCodeSession>>,
            val query: String,
            val navigationRevision: Long? = null,
            val server: OpenCodeServer? = null,
            val readSequence: Long? = null,
        ) : Action
        data class QueryChanged(val value: String) : Action
        data class SessionQueryChanged(val value: String) : Action
        data class RowTapped(val id: String) : Action
        data object DetailDismissed : Action
        data object NewTapped : Action
        data class EditTapped(val id: String) : Action
        data object EditorDismissed : Action
        data class TriggerTypeChanged(val type: TriggerType) : Action
        data class EditorFieldChanged(val field: EditorField, val value: String) : Action
        data object SaveTapped : Action
        data class SaveFinished(val result: Result<OpenCodeAutomation>, val attempt: Long) : Action
        data class RunRequested(val id: String) : Action
        data class DeleteRequested(val id: String) : Action
        data class ConfirmRun(val id: String) : Action
        data class ConfirmDelete(val id: String) : Action
        data object CancelConfirmation : Action
        data class Mutate(val id: String, val operation: Mutation) : Action
        data class MutationFinished(
            val id: String,
            val operation: Mutation,
            val result: Result<OpenCodeAutomation?>,
            val attempt: Long,
        ) : Action
        data object ReconcileRequested : Action
        data object AcknowledgeUncertainty : Action
    }

    private val openCodeClient by Dependency(OpenCodeClient)

    private object LoadID
    private object PollID
    private object SessionsID
    private object SaveID
    private object MutationID
    private object ReconcileID

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task -> load(state, includeSessions = true)
        Action.Poll -> loadAutomations(state)
        is Action.AutomationsLoaded -> automationsLoaded(state, action)
        is Action.SessionsLoaded -> sessionsLoaded(state, action)
        is Action.QueryChanged -> Reduced(state.copy(query = action.value))
        is Action.SessionQueryChanged -> loadSessions(state.copy(sessionQuery = action.value))
        is Action.RowTapped -> Reduced(state.copy(selectedID = action.id, confirmRunID = null, confirmDeleteID = null))
        Action.DetailDismissed -> Reduced(state.copy(selectedID = null, confirmRunID = null, confirmDeleteID = null))
        Action.NewTapped -> {
            if (state.isOperationInFlight || state.uncertainOperation != null) return Reduced(state)
            val first = state.sessions.firstOrNull()
            Reduced(
                state.copy(
                    editor = Editor(
                        directory = first?.directory.orEmpty(),
                        targetSessionID = first?.id,
                    ),
                    selectedID = null,
                    mutationError = null,
                ),
            )
        }
        is Action.EditTapped -> {
            if (state.isOperationInFlight || state.uncertainOperation != null) return Reduced(state)
            val info = state.automation(action.id)
            val editor = info?.let(::editorFrom)
            if (editor == null) Reduced(state) else Reduced(state.copy(editor = editor, selectedID = null))
        }
        Action.EditorDismissed -> {
            if (state.editor?.isSaving == true) Reduced(state) else Reduced(state.copy(editor = null))
        }
        is Action.TriggerTypeChanged -> {
            val editor = state.editor ?: return Reduced(state)
            if (editor.isSaving) return Reduced(state)
            Reduced(
                state.copy(
                    editor = editor.copy(
                        triggerType = action.type,
                        triggerValue = compatibleTriggerValue(action.type, editor.triggerValue),
                        error = null,
                    ),
                ),
            )
        }
        is Action.EditorFieldChanged -> editorFieldChanged(state, action.field, action.value)
        Action.SaveTapped -> save(state)
        is Action.SaveFinished -> saveFinished(state, action)
        is Action.RunRequested -> {
            val info = state.automation(action.id)
            val allowed = !state.isOperationInFlight && state.uncertainOperation == null && info?.canRun == true
            Reduced(
                state.copy(
                    confirmRunID = if (allowed) action.id else null,
                    confirmDeleteID = null,
                ),
            )
        }
        is Action.DeleteRequested -> {
            val info = state.automation(action.id)
            val allowed = !state.isOperationInFlight && state.uncertainOperation == null && info?.canDelete == true
            Reduced(
                state.copy(
                    confirmDeleteID = if (allowed) action.id else null,
                    confirmRunID = null,
                ),
            )
        }
        is Action.ConfirmRun -> startMutation(state, action.id, Mutation.Run)
        is Action.ConfirmDelete -> startMutation(state, action.id, Mutation.Delete)
        Action.CancelConfirmation -> Reduced(state.copy(confirmRunID = null, confirmDeleteID = null))
        is Action.Mutate -> startMutation(state, action.id, action.operation)
        is Action.MutationFinished -> mutationFinished(state, action)
        Action.ReconcileRequested -> {
            val uncertain = state.uncertainOperation ?: return Reduced(state)
            if (uncertain.reconciling) Reduced(state) else reconcile(state, uncertain.token)
        }
        Action.AcknowledgeUncertainty -> {
            val uncertain = state.uncertainOperation
            if (uncertain?.reconciled != true) return Reduced(state)
            val next = state.copy(
                uncertainOperation = null,
                mutationError = null,
                editor = null,
                selectedID = null,
                confirmRunID = null,
                confirmDeleteID = null,
            )
            Reduced(next, schedulePoll(next))
        }
    }

    private fun load(state: State, includeSessions: Boolean): Reduced<State, Action> {
        val automations = loadAutomations(state)
        if (!includeSessions) return automations
        val sessions = loadSessions(automations.state)
        return Reduced(sessions.state, Effect.merge(automations.effect, sessions.effect))
    }

    private fun loadAutomations(state: State): Reduced<State, Action> {
        if (state.isOperationInFlight || state.uncertainOperation != null) return Reduced(state)
        val client = openCodeClient
        val server = state.server
        val navigationRevision = state.navigationRevision
        val operationSequence = state.operationSequence
        val readSequence = state.readSequence + 1
        val next = state.copy(
            isLoading = state.automations == null || state.isLoading,
            loadError = null,
            readSequence = readSequence,
        )
        val read = Effect.run<Action> { send ->
            send(
                Action.AutomationsLoaded(
                    attempt { client.automations(server, null, null) },
                    navigationRevision = navigationRevision,
                    operationSequence = operationSequence,
                    server = server,
                    readSequence = readSequence,
                ),
            )
        }.cancellable(LoadID, cancelInFlight = false)
        return Reduced(next, read)
    }

    private fun loadSessions(state: State): Reduced<State, Action> {
        val client = openCodeClient
        val server = state.server
        val query = state.sessionQuery.trim()
        val readSequence = state.sessionReadSequence + 1
        val next = state.copy(isSessionsLoading = true, sessionsError = null, sessionReadSequence = readSequence)
        val navigationRevision = state.navigationRevision
        val read = Effect.run<Action> { send ->
            send(
                Action.SessionsLoaded(
                    attempt { readAllSessions(client, server, query) },
                    query,
                    navigationRevision = navigationRevision,
                    server = server,
                    readSequence = readSequence,
                ),
            )
        }.cancellable(SessionsID, cancelInFlight = true)
        return Reduced(next, read)
    }

    private suspend fun readAllSessions(
        client: OpenCodeClient,
        server: OpenCodeServer,
        query: String,
    ): List<OpenCodeSession> {
        val sessions = mutableListOf<OpenCodeSession>()
        val cursors = mutableSetOf<String>()
        var request: OpenCodeSessionPageRequest = OpenCodeSessionPageRequest.Search(query)
        while (true) {
            val page = client.sessionPage(server, request, 50)
            sessions += page.sessions
            val cursor = page.next ?: break
            if (!cursors.add(cursor)) {
                throw OpenCodeClientError(localized(R.string.settings_automations_error_generic))
            }
            request = OpenCodeSessionPageRequest.After(cursor)
        }
        return sessions.distinctBy { it.id }
    }

    private fun schedulePoll(state: State): Effect<Action> {
        val interval = if (state.automations?.any { it.running } == true) 5_000L else 30_000L
        return Effect.run<Action> { send ->
            delay(interval)
            send(Action.Poll)
        }.cancellable(PollID, cancelInFlight = true)
    }

    private fun cancelReads(): Effect<Action> = Effect.cancel(listOf(LoadID, PollID))

    private fun automationsLoaded(state: State, action: Action.AutomationsLoaded): Reduced<State, Action> {
        if (action.server != null && action.server != state.server) return Reduced(state)
        if (action.navigationRevision != null && action.navigationRevision != state.navigationRevision) return Reduced(state)
        if (action.operationSequence != null && action.operationSequence != state.operationSequence) return Reduced(state)
        if (action.readSequence != null && action.readSequence != state.readSequence) return Reduced(state)
        val loaded = action.result.getOrNull()
        val uncertain = state.uncertainOperation
        val reconcilingThis = uncertain != null && action.reconciliationToken == uncertain.token
        val nextUncertain = if (reconcilingThis) {
            uncertain.copy(reconciling = false, reconciled = action.result.isSuccess)
        } else {
            uncertain
        }
        val next = state.copy(
            automations = loaded ?: state.automations,
            isLoading = false,
            loadError = action.result.exceptionOrNull()?.let(::message),
            uncertainOperation = nextUncertain,
        )
        return Reduced(next, schedulePoll(next))
    }

    private fun sessionsLoaded(state: State, action: Action.SessionsLoaded): Reduced<State, Action> {
        if (action.server != null && action.server != state.server) return Reduced(state)
        if (action.navigationRevision != null && action.navigationRevision != state.navigationRevision) return Reduced(state)
        if (action.readSequence != null && action.readSequence != state.sessionReadSequence) return Reduced(state)
        if (action.query != state.sessionQuery.trim()) return Reduced(state)
        val loaded = action.result.getOrNull()
        return Reduced(
            state.copy(
                sessions = loaded ?: state.sessions,
                sessionsLoaded = loaded != null || state.sessionsLoaded,
                isSessionsLoading = false,
                sessionsError = action.result.exceptionOrNull()?.let(::message),
            ),
        )
    }

    private fun editorFrom(info: OpenCodeAutomation): Editor? {
        if (!info.canEdit) return null
        val type = when (info.trigger.type) {
            "at" -> TriggerType.At
            "every" -> TriggerType.Every
            "cron" -> TriggerType.Cron
            else -> return null
        }
        return Editor(
            automationID = info.id,
            directory = info.directory,
            name = info.name,
            triggerType = type,
            triggerValue = info.trigger.value.orEmpty(),
            timezone = info.trigger.tz.orEmpty(),
            prompt = info.action.prompt.orEmpty(),
            targetSessionID = info.targetSessionID,
            expires = info.expiresAt?.toString().orEmpty(),
        )
    }

    private fun editorFieldChanged(state: State, field: EditorField, value: String): Reduced<State, Action> {
        val editor = state.editor ?: return Reduced(state)
        if (editor.isSaving) return Reduced(state)
        val next = when (field) {
            EditorField.Name -> editor.copy(name = value, error = null)
            EditorField.TriggerValue -> editor.copy(triggerValue = value, error = null)
            EditorField.Timezone -> editor.copy(timezone = value, error = null)
            EditorField.Prompt -> editor.copy(prompt = value, error = null)
            EditorField.TargetSession -> {
                val session = state.sessions.firstOrNull { it.id == value }
                editor.copy(
                    targetSessionID = value.takeIf { it.isNotEmpty() },
                    directory = if (editor.automationID == null) session?.directory ?: editor.directory else editor.directory,
                    error = null,
                )
            }
            EditorField.Expires -> editor.copy(expires = value, expiresChanged = true, error = null)
        }
        return Reduced(state.copy(editor = next))
    }

    private fun save(state: State): Reduced<State, Action> {
        val editor = state.editor ?: return Reduced(state)
        if (state.isOperationInFlight || state.busyID != null || state.uncertainOperation != null) return Reduced(state)
        if (!state.sessionsLoaded || state.isSessionsLoading || state.sessionsError != null) return Reduced(state)
        val validation = validate(state, editor)
        if (validation != null) return Reduced(state.copy(editor = editor.copy(error = validation)))
        val target = state.sessions.firstOrNull { it.id == editor.targetSessionID }
        val original = editor.automationID?.let(state::automation)
        val directory = original?.directory ?: target?.directory.orEmpty()
        val targetID = editor.targetSessionID.orEmpty()
        val id = editor.automationID
        val create = id == null
        val trigger = if (create || triggerChanged(editor, original)) triggerInput(editor) else null
        val action = if (create || actionChanged(editor, original)) {
            OpenCodeAutomationPromptActionInput(
                prompt = editor.prompt,
                to = OpenCodeAutomationTargetInput.session(targetID),
            )
        } else {
            null
        }
        val expiresDirty = expiresChanged(editor, original)
        val updateExpires = if (!expiresDirty) {
            null
        } else if (editor.expires.isBlank()) {
            OpenCodeAutomationExpiryInput.Clear
        } else {
            OpenCodeAutomationExpiryInput.Value(editor.expires.trim())
        }
        val update = if (!create) {
            OpenCodeAutomationUpdateInput(
                name = editor.name.takeIf { original != null && it != original.name },
                trigger = trigger,
                action = action,
                expires = updateExpires,
            )
        } else {
            null
        }
        if (update != null && update.name == null && update.trigger == null && update.action == null && update.expires == null) {
            return Reduced(state.copy(editor = null, selectedID = id, mutationError = null))
        }
        val attempt = state.operationSequence + 1
        val client = openCodeClient
        val server = state.server
        val next = state.copy(
            operationSequence = attempt,
            activeSaveAttempt = attempt,
            editor = editor.copy(isSaving = true, error = null),
        )
        val effect = Effect.run<Action> { send ->
            val result = attempt {
                if (id == null) {
                    client.createAutomation(
                        server,
                        OpenCodeAutomationCreateInput(
                            name = editor.name,
                            trigger = triggerInput(editor),
                            action = OpenCodeAutomationPromptActionInput(
                                prompt = editor.prompt,
                                to = OpenCodeAutomationTargetInput.session(targetID),
                            ),
                            directory = directory,
                            expires = editor.expires.trim().takeIf { it.isNotEmpty() },
                        ),
                    )
                } else {
                    client.updateAutomation(server, id, update!!)
                }
            }
            send(Action.SaveFinished(result, attempt))
        }.cancellable(SaveID)
        return Reduced(next, Effect.merge(cancelReads(), effect))
    }

    private fun triggerInput(editor: Editor): OpenCodeAutomationTriggerInput {
        val zone = editor.timezone.trim().ifEmpty { null }
        return when (editor.triggerType) {
            TriggerType.At -> OpenCodeAutomationTriggerInput.once(editor.triggerValue.trim(), zone)
            TriggerType.Every -> OpenCodeAutomationTriggerInput.every(editor.triggerValue.trim(), zone)
            TriggerType.Cron -> OpenCodeAutomationTriggerInput.cron(editor.triggerValue.trim(), zone)
        }
    }

    private fun triggerChanged(editor: Editor, original: OpenCodeAutomation?): Boolean {
        if (original == null) return true
        return editor.triggerType.rawValue != original.trigger.type ||
            editor.triggerValue.trim() != original.trigger.value.orEmpty().trim() ||
            editor.timezone.trim() != original.trigger.tz.orEmpty().trim()
    }

    private fun actionChanged(editor: Editor, original: OpenCodeAutomation?): Boolean {
        if (original == null) return true
        return editor.prompt != original.action.prompt.orEmpty() ||
            editor.targetSessionID != original.targetSessionID
    }

    private fun expiresChanged(editor: Editor, original: OpenCodeAutomation?): Boolean =
        editor.expiresChanged && editor.expires.trim() != original?.expiresAt?.toString().orEmpty()

    private fun validate(state: State, editor: Editor): String? {
        val original = editor.automationID?.let(state::automation)
        if (editor.automationID != null && original == null) {
            return localized(R.string.settings_automations_load_failed)
        }
        if (original?.canEdit == false) {
            return localized(R.string.settings_automations_read_only)
        }
        if (editor.name.isBlank()) return localized(R.string.settings_automations_error_name)
        if (!validTriggerValue(editor.triggerType, editor.triggerValue.trim())) {
            return localized(R.string.settings_automations_error_trigger)
        }
        if (editor.prompt.isBlank()) return localized(R.string.settings_automations_error_prompt)
        if (editor.targetSessionID.isNullOrBlank()) return localized(R.string.settings_automations_error_session)
        if (!automationTargetIsValid(state, editor)) return localized(R.string.settings_automations_error_session)
        val target = state.sessions.firstOrNull { it.id == editor.targetSessionID }
        val directory = original?.directory ?: target?.directory
        if (directory.isNullOrBlank()) return localized(R.string.settings_automations_error_directory)
        if (editor.timezone.isNotBlank()) {
            try {
                ZoneId.of(editor.timezone.trim())
            } catch (_: DateTimeException) {
                return localized(R.string.settings_automations_error_timezone)
            } catch (_: IllegalArgumentException) {
                return localized(R.string.settings_automations_error_timezone)
            }
        }
        if (expiresChanged(editor, original) && editor.expires.isNotBlank() && !validTimeValue(editor.expires.trim())) {
            return localized(R.string.settings_automations_error_expires)
        }
        return null
    }

    private fun compatibleTriggerValue(type: TriggerType, current: String): String {
        val value = current.trim()
        val compatible = when (type) {
            TriggerType.At -> validAtValue(value)
            TriggerType.Every -> validDuration(value)
            TriggerType.Cron -> validCron(value)
        }
        if (compatible) return current
        return when (type) {
            TriggerType.At -> "in 10 minutes"
            TriggerType.Every -> "1 hour"
            TriggerType.Cron -> "0 9 * * *"
        }
    }

    private fun validTriggerValue(type: TriggerType, value: String): Boolean = when (type) {
        TriggerType.At -> validAtValue(value)
        TriggerType.Every -> validDuration(value)
        TriggerType.Cron -> validCron(value)
    }

    private fun validAtValue(value: String): Boolean {
        if (value.startsWith("in ", ignoreCase = true)) return validDuration(value.substring(3).trim())
        return value.contains("T") || value.contains(":") ||
            value.contains(Regex("\\d{4}-\\d{2}-\\d{2}")) || value.endsWith("Z", ignoreCase = true)
    }

    private fun validDuration(value: String): Boolean {
        val text = value.trim()
        val match = Regex(
            "^(\\d+(?:\\.\\d+)?)\\s*(milliseconds?|ms|seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h|days?|d|weeks?|w)$",
            RegexOption.IGNORE_CASE,
        ).matchEntire(text)
        if (match != null) return match.groupValues[1].toDoubleOrNull()?.let { it > 0.0 } == true
        return runCatching { Duration.parse(text) }.getOrNull()?.let { !it.isNegative && !it.isZero } == true
    }

    private fun validCron(value: String): Boolean = value.trim().split(Regex("\\s+")).size in 5..6

    private fun validTimeValue(value: String): Boolean =
        validAtValue(value) || runCatching { Instant.parse(value) }.isSuccess ||
            runCatching { OffsetDateTime.parse(value) }.isSuccess ||
            runCatching { LocalDateTime.parse(value) }.isSuccess

    private fun saveFinished(state: State, action: Action.SaveFinished): Reduced<State, Action> {
        if (state.activeSaveAttempt != action.attempt) return Reduced(state)
        val editor = state.editor
        if (action.result.isSuccess) {
            val saved = action.result.getOrThrow()
            val automations = state.automations?.let { rows ->
                if (rows.any { it.id == saved.id }) {
                    rows.map { if (it.id == saved.id) saved else it }
                } else {
                    rows + saved
                }
            }
            val next = state.copy(
                automations = automations,
                activeSaveAttempt = null,
                editor = null,
                selectedID = saved.id,
                mutationError = null,
            )
            return loadAutomations(next)
        }
        val error = action.result.exceptionOrNull()
        val next = state.copy(
            activeSaveAttempt = null,
            editor = editor?.copy(isSaving = false, error = message(error)),
            mutationError = if (editor == null) message(error) else state.mutationError,
        )
        if (shouldReconcile(error as? OpenCodeClientError)) {
            return reconcile(next.copy(uncertainOperation = UncertainOperation(action.attempt, editor?.automationID)), action.attempt)
        }
        return Reduced(next, schedulePoll(next))
    }

    private fun startMutation(state: State, id: String, operation: Mutation): Reduced<State, Action> {
        if (state.isOperationInFlight || state.uncertainOperation != null) return Reduced(state)
        val info = state.automation(id) ?: return Reduced(state)
        val allowed = when (operation) {
            Mutation.Pause -> info.canPause
            Mutation.Resume -> info.canResume
            Mutation.Run -> info.canRun
            Mutation.Delete -> info.canDelete
        }
        if (!allowed) return Reduced(state)
        val attempt = state.operationSequence + 1
        val client = openCodeClient
        val server = state.server
        val next = state.copy(
            operationSequence = attempt,
            activeMutationAttempt = attempt,
            busyID = id,
            mutationError = null,
            confirmRunID = null,
            confirmDeleteID = null,
        )
        val effect = Effect.run<Action> { send ->
            val result = attempt {
                when (operation) {
                    Mutation.Pause -> client.pauseAutomation(server, id)
                    Mutation.Resume -> client.resumeAutomation(server, id)
                    Mutation.Run -> client.runAutomation(server, id)
                    Mutation.Delete -> {
                        client.deleteAutomation(server, id)
                        null
                    }
                }
            }
            send(Action.MutationFinished(id, operation, result, attempt))
        }.cancellable(MutationID)
        return Reduced(next, Effect.merge(cancelReads(), effect))
    }

    private fun mutationFinished(state: State, action: Action.MutationFinished): Reduced<State, Action> {
        if (state.activeMutationAttempt != action.attempt || state.busyID != action.id) return Reduced(state)
        if (action.result.isSuccess) {
            val saved = action.result.getOrNull()
            val list = state.automations?.let { rows ->
                if (action.operation == Mutation.Delete) rows.filterNot { it.id == action.id }
                else rows.map { if (it.id == action.id) saved ?: it else it }
            }
            val next = state.copy(
                automations = list,
                activeMutationAttempt = null,
                busyID = null,
                mutationError = null,
                confirmRunID = null,
                confirmDeleteID = null,
            )
            return loadAutomations(next)
        }
        val error = action.result.exceptionOrNull()
        val next = state.copy(
            activeMutationAttempt = null,
            busyID = null,
            mutationError = message(error),
        )
        if (shouldReconcile(error as? OpenCodeClientError)) {
            return reconcile(next.copy(uncertainOperation = UncertainOperation(action.attempt, action.id)), action.attempt)
        }
        return Reduced(next, schedulePoll(next))
    }

    private fun shouldReconcile(error: OpenCodeClientError?): Boolean {
        if (error?.mayHaveReachedServer == true) return true
        val status = error?.statusCode ?: return false
        return status == 408 || status == 409 || status >= 500
    }

    private fun reconcile(state: State, token: Long): Reduced<State, Action> {
        val uncertain = state.uncertainOperation ?: return Reduced(state)
        if (uncertain.token != token) return Reduced(state)
        val client = openCodeClient
        val server = state.server
        val navigationRevision = state.navigationRevision
        val operationSequence = state.operationSequence
        val readSequence = state.readSequence + 1
        val next = state.copy(
            uncertainOperation = uncertain.copy(reconciling = true, reconciled = false),
            readSequence = readSequence,
        )
        val read = Effect.run<Action> { send ->
            send(
                Action.AutomationsLoaded(
                    attempt { client.automations(server, null, null) },
                    reconciliationToken = token,
                    navigationRevision = navigationRevision,
                    operationSequence = operationSequence,
                    server = server,
                    readSequence = readSequence,
                ),
            )
        }.cancellable(ReconcileID, cancelInFlight = true)
        return Reduced(next, Effect.merge(cancelReads(), read))
    }

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    private fun message(error: Throwable?): String =
        (error as? OpenCodeClientError)?.message ?: error?.message
            ?: localized(R.string.settings_automations_error_generic)
}

/** A loaded target, or the original target when a search has hidden it from the picker. */
internal fun automationTargetIsValid(state: AutomationsFeature.State, editor: AutomationsFeature.Editor): Boolean {
    val targetID = editor.targetSessionID ?: return false
    if (targetID.isBlank()) return false
    val original = editor.automationID?.let(state::automation)
    if (editor.automationID != null && (original == null || !original.canEdit)) return false
    val target = state.sessions.firstOrNull { it.id == targetID }
    if (target == null) return original?.targetSessionID == targetID
    return original == null || target.projectID == original.projectID
}
