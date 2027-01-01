package ai.opencode.feature.settings

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.Dependency
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.sharing.FileDirectory
import ai.opencode.core.sharing.SharedKey
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.core.strings.localized
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeModel
import ai.opencode.server.model.OpenCodeModelCatalog
import ai.opencode.server.model.OpenCodeModelRef
import ai.opencode.server.model.StressTestConfig
import ai.opencode.server.model.StressTestRun
import ai.opencode.server.model.model
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val MAX_POLL_FAILURES = 3

internal val stressTestHistoryKey = SharedKey.fileStorage(
    FileDirectory.ApplicationSupport,
    "stress-test-history.json",
    emptyMap<String, List<StressTestRun>>(),
)

internal val stressTestActiveRunsKey = SharedKey.inMemory(
    "stress-test-active-runs",
    emptyMap<String, StressTestRun>(),
)

/** The newest terminal runs; later groups win ties for the same run. */
internal fun mergeStressTestHistory(vararg groups: List<StressTestRun>): List<StressTestRun> {
    val byID = LinkedHashMap<String, StressTestRun>()
    for (group in groups) {
        for (run in group) {
            if (!run.isTerminal) continue
            val previous = byID[run.id]
            if (previous == null || (run.finishedAt ?: run.createdAt) >= (previous.finishedAt ?: previous.createdAt)) {
                byID[run.id] = run
            }
        }
    }
    return byID.values.sortedByDescending { it.finishedAt ?: it.createdAt }.take(100)
}

private fun OpenCodeServer.hasSameConnectionTarget(other: OpenCodeServer): Boolean =
    persistenceID == other.persistenceID &&
        url == other.url &&
        alternateURLs == other.alternateURLs &&
        preferredURLs == other.preferredURLs &&
        username == other.username &&
        password == other.password &&
        headers == other.headers

private fun isValidModelRef(ref: OpenCodeModelRef?, models: List<OpenCodeModel>): Boolean {
    val modelRef = ref ?: return false
    val model = models.model(modelRef) ?: return false
    return modelRef.variant == null || modelRef.variant in model.variants
}

/** Settings › Experimental › Stress Test. The server executes each run; this reducer only drives it. */
class StressTestFeature : Reducer<StressTestFeature.State, StressTestFeature.Action> {
    enum class Field { Slots, ContextTokens, Cycles, MaxOutputTokens, Temperature }

    data class State(
        val server: OpenCodeServer,
        val models: List<OpenCodeModel> = emptyList(),
        val selectedModel: OpenCodeModelRef? = null,
        val slots: String = "4",
        val contextTokens: String = "4096",
        val cycles: String = "3",
        val reasoning: String? = null,
        val maxOutputTokens: String = "",
        val temperature: String = "",
        val history: List<StressTestRun> = emptyList(),
        val activeRun: StressTestRun? = null,
        val selectedRunID: String? = null,
        val isVisible: Boolean = false,
        val isLoadingModels: Boolean = false,
        val modelsReady: Boolean = false,
        val modelsLoadAttempted: Boolean = false,
        val isStarting: Boolean = false,
        val isCancelling: Boolean = false,
        val cancellingRunID: String? = null,
        val isRefreshing: Boolean = false,
        val error: String? = null,
        val historyError: String? = null,
        val startOperation: Long = 0,
        val cancelOperation: Long = 0,
        val modelOperation: Long = 0,
        val historyOperation: Long = 0,
        val pollFailures: Int = 0,
        val pollFailed: Boolean = false,
        val pollOperation: Long = 0,
    ) {
        val selectedRun: StressTestRun?
            get() = activeRun?.takeIf { it.id == selectedRunID }
                ?: history.firstOrNull { it.id == selectedRunID }

        val hasRunningRun: Boolean get() = activeRun?.isRunning == true

        val config: StressTestConfig?
            get() {
                if (!modelsReady || isLoadingModels || validationError() != null) return null
                return StressTestConfig(
                    model = requireNotNull(selectedModel),
                    slots = requireNotNull(slots.toIntOrNull()),
                    contextTokens = requireNotNull(contextTokens.toIntOrNull()),
                    cycles = requireNotNull(cycles.toIntOrNull()),
                    reasoning = reasoning?.trim()?.takeIf { it.isNotEmpty() },
                    maxOutputTokens = maxOutputTokens.trim().toIntOrNull(),
                    temperature = temperature.trim().toDoubleOrNull(),
                )
            }

        fun validationError(): String? {
            val slotsValue = slots.toIntOrNull()
            val contextValue = contextTokens.toIntOrNull()
            val cyclesValue = cycles.toIntOrNull()
            val maxValue = maxOutputTokens.trim().toIntOrNull()
            val temperatureValue = temperature.trim().toDoubleOrNull()
            return when {
                !modelsReady || isLoadingModels || !isValidModelRef(selectedModel, models) ->
                    localized(R.string.settings_stress_test_error_model)
                slotsValue == null || slotsValue !in 1..32 -> localized(R.string.settings_stress_test_error_slots)
                contextValue == null || contextValue !in 1..131072 -> localized(R.string.settings_stress_test_error_context_tokens)
                cyclesValue == null || cyclesValue !in 1..100 -> localized(R.string.settings_stress_test_error_cycles)
                maxOutputTokens.isNotBlank() && (maxValue == null || maxValue !in 1..32768) ->
                    localized(R.string.settings_stress_test_error_max_output_tokens)
                temperature.isNotBlank() &&
                    (temperatureValue == null || !temperatureValue.isFinite() || temperatureValue !in 0.0..2.0) ->
                    localized(R.string.settings_stress_test_error_temperature)
                else -> null
            }
        }

        /** Rebases this controller without discarding a same-server run or its configuration. */
        fun rebased(server: OpenCodeServer): State {
            if (server == this.server) return this
            if (server.persistenceID != this.server.persistenceID) {
                return StressTestFeature.create(server).copy(isVisible = isVisible)
            }
            if (server.hasSameConnectionTarget(this.server)) return copy(server = server)
            return copy(
                server = server,
                isLoadingModels = false,
                modelsReady = false,
                modelOperation = modelOperation + 1,
                isRefreshing = false,
                historyOperation = historyOperation + 1,
                pollOperation = pollOperation + 1,
                cancelOperation = cancelOperation + 1,
                isCancelling = false,
                cancellingRunID = null,
                pollFailures = 0,
                pollFailed = false,
                error = null,
                historyError = null,
            )
        }
    }

    companion object {
        /** Creates a controller and restores its server's running run, if one is still active. */
        fun create(server: OpenCodeServer): State {
            val activeRun = shared(stressTestActiveRunsKey).value[server.persistenceID]?.takeIf { it.isRunning }
            return State(
                server = server,
                activeRun = activeRun,
                selectedRunID = activeRun?.id,
            )
        }
    }

    sealed interface Action {
        data object Task : Action
        data object ModelsChanged : Action
        data class ServerChanged(val server: OpenCodeServer) : Action
        data object Disappeared : Action
        data object Poll : Action
        data object HistoryPoll : Action
        data object RefreshTapped : Action
        data class ModelsLoaded(
            val result: Result<OpenCodeModelCatalog>,
            val server: OpenCodeServer,
            val operation: Long,
        ) : Action
        data class HistoryLoaded(
            val result: Result<List<StressTestRun>>,
            val server: OpenCodeServer,
            val operation: Long,
        ) : Action
        data class ConfigChanged(val field: Field, val value: String) : Action
        data class ModelSelected(val model: OpenCodeModelRef) : Action
        data class ReasoningSelected(val reasoning: String?) : Action
        data object StartTapped : Action
        data class RunStarted(
            val result: Result<StressTestRun>,
            val operation: Long,
            val server: OpenCodeServer,
        ) : Action
        data class RunUpdated(
            val result: Result<StressTestRun>,
            val id: String,
            val server: OpenCodeServer,
            val operation: Long,
        ) : Action
        data object CancelTapped : Action
        data class CancelFinished(
            val result: Result<Unit>,
            val id: String,
            val server: OpenCodeServer,
            val operation: Long,
        ) : Action
        data class RunSelected(val id: String) : Action
        data object RetryPoll : Action
        data object DismissRun : Action
        data object DismissError : Action
    }

    private val openCodeClient by Dependency(OpenCodeClient)

    private enum class CancelID { Models, History, HistoryPoll, Poll, Start, Cancel }

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task -> task(state)
        Action.ModelsChanged -> if (state.isVisible) loadModels(state, force = true) else Reduced(state)
        is Action.ServerChanged -> serverChanged(state, action)
        Action.Disappeared -> Reduced(
            state.copy(
                isVisible = false,
                isLoadingModels = false,
                modelsReady = false,
                modelsLoadAttempted = false,
                modelOperation = state.modelOperation + 1,
                historyOperation = state.historyOperation + 1,
                pollOperation = state.pollOperation + 1,
                isRefreshing = false,
            ),
            Effect.cancel(listOf(CancelID.Models, CancelID.History, CancelID.HistoryPoll, CancelID.Poll)),
        )
        Action.Poll -> if (state.isVisible) pollNow(state) else Reduced(state)
        Action.HistoryPoll -> if (state.isVisible && !state.isRefreshing) refreshHistory(state) else Reduced(state)
        Action.RefreshTapped -> refreshHistory(state)
        is Action.ModelsLoaded -> modelsLoaded(state, action)
        is Action.HistoryLoaded -> historyLoaded(state, action)
        is Action.ConfigChanged -> {
            val next = when (action.field) {
                Field.Slots -> state.copy(slots = action.value)
                Field.ContextTokens -> state.copy(contextTokens = action.value)
                Field.Cycles -> state.copy(cycles = action.value)
                Field.MaxOutputTokens -> state.copy(maxOutputTokens = action.value)
                Field.Temperature -> state.copy(temperature = action.value)
            }
            Reduced(next.copy(error = null))
        }
        is Action.ModelSelected -> Reduced(state.copy(selectedModel = action.model, error = null))
        is Action.ReasoningSelected -> Reduced(state.copy(reasoning = action.reasoning, error = null))
        Action.StartTapped -> start(state)
        is Action.RunStarted -> runStarted(state, action)
        is Action.RunUpdated -> runUpdated(state, action)
        Action.CancelTapped -> cancel(state)
        is Action.CancelFinished -> cancelFinished(state, action)
        is Action.RunSelected -> Reduced(state.copy(selectedRunID = action.id))
        Action.RetryPoll -> retryPoll(state)
        Action.DismissRun -> dismissRun(state)
        Action.DismissError -> Reduced(state.copy(error = null, historyError = null))
    }

    private fun restoreActiveRun(state: State): State {
        val persisted = shared(stressTestActiveRunsKey).value[state.server.persistenceID]
        if (persisted?.isRunning == true && state.activeRun?.isRunning != true) {
            return state.copy(activeRun = persisted, selectedRunID = persisted.id)
        }
        return state
    }

    private fun task(state: State): Reduced<State, Action> {
        val current = restoreActiveRun(state)
        val serverID = current.server.persistenceID
        val local = shared(stressTestHistoryKey).value[serverID].orEmpty()
        val localHistory = mergeStressTestHistory(local)
        val next = current.copy(
            isVisible = true,
            pollOperation = current.pollOperation + 1,
            history = localHistory,
            selectedRunID = current.selectedRunID?.takeIf { id ->
                id == current.activeRun?.id || localHistory.any { it.id == id }
            } ?: localHistory.firstOrNull()?.id,
        )
        val models = loadModels(next)
        val historyUpdate = refreshHistory(models.state)
        val polling = if (historyUpdate.state.activeRun?.isRunning == true &&
            !historyUpdate.state.isCancelling && !historyUpdate.state.pollFailed
        ) {
            pollNow(historyUpdate.state)
        } else {
            Reduced(historyUpdate.state)
        }
        return Reduced(
            polling.state,
            Effect.merge(models.effect, historyUpdate.effect, polling.effect),
        )
    }

    private fun serverChanged(state: State, action: Action.ServerChanged): Reduced<State, Action> {
        val connectionChanged = !state.server.hasSameConnectionTarget(action.server)
        val serverSwitched = state.server.persistenceID != action.server.persistenceID
        val next = state.rebased(action.server)
        if (!connectionChanged && !serverSwitched) return Reduced(next)
        val cancelEffects = if (serverSwitched) {
            CancelID.values().toList()
        } else {
            listOf(CancelID.Models, CancelID.History, CancelID.HistoryPoll, CancelID.Poll, CancelID.Cancel)
        }
        val cancellations = Effect.cancel(cancelEffects)
        if (!next.isVisible) return Reduced(next, cancellations)
        val task = task(next)
        return Reduced(task.state, Effect.merge(cancellations, task.effect))
    }

    private fun loadModels(state: State, force: Boolean = false): Reduced<State, Action> {
        if (state.isLoadingModels && !force) return Reduced(state)
        val server = state.server
        val client = openCodeClient
        val operation = state.modelOperation + 1
        val next = state.copy(
            isLoadingModels = true,
            modelsReady = false,
            modelsLoadAttempted = true,
            modelOperation = operation,
            error = null,
        )
        val effect = Effect.run<Action> { send ->
            send(Action.ModelsLoaded(attempt { client.modelCatalog(server, null) }, server, operation))
        }.cancellable(CancelID.Models, cancelInFlight = true)
        return Reduced(next, effect)
    }

    private fun modelsLoaded(state: State, action: Action.ModelsLoaded): Reduced<State, Action> {
        if (action.server.persistenceID != state.server.persistenceID || action.operation != state.modelOperation) return Reduced(state)
        val catalog = action.result.getOrNull()
        if (catalog == null) {
            return Reduced(
                state.copy(
                    isLoadingModels = false,
                    modelsReady = false,
                    modelsLoadAttempted = true,
                    error = message(action.result.exceptionOrNull()),
                ),
            )
        }
        val models = catalog.models
        val default = catalog.defaultModel?.let { model -> models.model(model.ref)?.ref(null) }
        val selected = state.selectedModel?.let { ref ->
            val model = models.model(ref) ?: return@let null
            if (isValidModelRef(ref, models)) ref else model.ref(null)
        } ?: default ?: models.firstOrNull()?.ref
        return Reduced(
            state.copy(
                models = models,
                selectedModel = selected,
                isLoadingModels = false,
                modelsReady = true,
                modelsLoadAttempted = true,
                error = null,
            ),
        )
    }

    private fun refreshHistory(state: State): Reduced<State, Action> {
        val server = state.server
        val client = openCodeClient
        val operation = state.historyOperation + 1
        val next = state.copy(historyOperation = operation, isRefreshing = true, historyError = null)
        val effect = Effect.run<Action> { send ->
            send(Action.HistoryLoaded(attempt { client.stressTestHistory(server) }, server, operation))
        }.cancellable(CancelID.History, cancelInFlight = true)
        return Reduced(next, Effect.merge(Effect.cancel(CancelID.HistoryPoll), effect))
    }

    private fun historyLoaded(state: State, action: Action.HistoryLoaded): Reduced<State, Action> {
        if (action.server.persistenceID != state.server.persistenceID || action.operation != state.historyOperation) {
            return Reduced(state)
        }
        val remote = action.result.getOrNull()
        if (remote == null) {
            val next = state.copy(isRefreshing = false, historyError = message(action.result.exceptionOrNull()))
            return Reduced(next, scheduleHistoryPoll(next))
        }
        val serverID = state.server.persistenceID
        val local = shared(stressTestHistoryKey).value[serverID].orEmpty()
        val merged = mergeStressTestHistory(local, remote)
        shared(stressTestHistoryKey).update { current ->
            current + (serverID to mergeStressTestHistory(current[serverID].orEmpty(), remote))
        }
        val activeRun = state.activeRun
        val terminal = activeRun?.let { current ->
            remote.firstOrNull { it.id == current.id && it.isTerminal }
        }
        val nextActiveRun = terminal ?: activeRun
        val next = state.copy(
            activeRun = nextActiveRun,
            history = merged,
            isRefreshing = false,
            historyError = null,
            pollFailed = if (terminal != null) false else state.pollFailed,
            pollFailures = if (terminal != null) 0 else state.pollFailures,
            pollOperation = if (terminal != null) state.pollOperation + 1 else state.pollOperation,
            isStarting = if (terminal != null) false else state.isStarting,
            startOperation = if (terminal != null) state.startOperation + 1 else state.startOperation,
            isCancelling = if (terminal != null) false else state.isCancelling,
            cancellingRunID = if (terminal != null) null else state.cancellingRunID,
            error = if (terminal != null) null else state.error,
            selectedRunID = state.selectedRunID?.takeIf { id ->
                id == nextActiveRun?.id || merged.any { it.id == id }
            } ?: merged.firstOrNull()?.id,
        )
        val retained = if (terminal != null) retainRun(next, terminal) else next
        val effect = if (terminal != null) {
            Effect.merge(
                Effect.cancel(CancelID.Poll),
                Effect.cancel(CancelID.Start),
                Effect.cancel(CancelID.Cancel),
                scheduleHistoryPoll(retained),
            )
        } else {
            scheduleHistoryPoll(retained)
        }
        return Reduced(retained, effect)
    }

    private fun scheduleHistoryPoll(state: State): Effect<Action> {
        if (!state.isVisible) return Effect.none()
        return Effect.run<Action> { send ->
            dependency(Clock).sleep(30.seconds)
            send(Action.HistoryPoll)
        }.cancellable(CancelID.HistoryPoll, cancelInFlight = true)
    }

    private fun start(state: State): Reduced<State, Action> {
        if (state.isStarting || state.hasRunningRun || state.isCancelling || state.pollFailed ||
            state.isLoadingModels || !state.modelsReady
        ) {
            return Reduced(state)
        }
        val current = restoreActiveRun(state)
        if (current !== state) {
            val polling = if (current.isVisible) pollNow(current) else Reduced(current)
            return Reduced(polling.state, polling.effect)
        }
        val validation = current.validationError()
        if (validation != null) return Reduced(current.copy(error = validation))
        val config = requireNotNull(current.config)
        val server = current.server
        val client = openCodeClient
        val operation = current.startOperation + 1
        val next = current.copy(isStarting = true, startOperation = operation, error = null)
        val effect = Effect.run<Action> { send ->
            send(Action.RunStarted(attempt { client.stressTestRun(server, config) }, operation, server))
        }.cancellable(CancelID.Start, cancelInFlight = true)
        return Reduced(next, effect)
    }

    private fun runStarted(state: State, action: Action.RunStarted): Reduced<State, Action> {
        if (action.operation != state.startOperation || action.server.persistenceID != state.server.persistenceID) {
            return Reduced(state)
        }
        val run = action.result.getOrNull()
        if (run == null) {
            val error = action.result.exceptionOrNull()
            val next = state.copy(isStarting = false, error = message(error))
            val recovery = if ((error as? OpenCodeClientError)?.mayHaveReachedServer == true && next.isVisible) {
                refreshHistory(next)
            } else {
                Reduced(next)
            }
            return recovery
        }
        val next = retainRun(
            state.copy(
                isStarting = false,
                activeRun = run,
                selectedRunID = run.id,
                error = null,
                pollFailures = 0,
                pollFailed = false,
                pollOperation = state.pollOperation + 1,
            ),
            run,
        )
        val polling = if (run.isRunning && next.isVisible) pollNow(next) else Reduced(next)
        return Reduced(polling.state, polling.effect)
    }

    private fun pollNow(state: State, includeHidden: Boolean = false): Reduced<State, Action> {
        if ((!state.isVisible && !includeHidden) || state.isCancelling || state.pollFailed) return Reduced(state)
        val current = restoreActiveRun(state)
        val run = current.activeRun
        if (run == null || !run.isRunning) return Reduced(current)
        val server = current.server
        val client = openCodeClient
        val operation = current.pollOperation + 1
        val effect = Effect.run<Action> { send ->
            send(Action.RunUpdated(attempt { client.stressTestGet(server, run.id) }, run.id, server, operation))
        }.cancellable(CancelID.Poll, cancelInFlight = true)
        return Reduced(current.copy(error = null, pollOperation = operation), effect)
    }

    private fun schedulePoll(state: State, delay: Duration = 1.seconds): Effect<Action> {
        if (!state.isVisible || state.pollFailed) return Effect.none()
        return Effect.run<Action> { send ->
            dependency(Clock).sleep(delay)
            send(Action.Poll)
        }.cancellable(CancelID.Poll, cancelInFlight = true)
    }

    private fun runUpdated(state: State, action: Action.RunUpdated): Reduced<State, Action> {
        if (action.server.persistenceID != state.server.persistenceID || state.isCancelling || state.pollFailed ||
            state.activeRun?.id != action.id || action.operation != state.pollOperation
        ) {
            return Reduced(state)
        }
        val run = action.result.getOrNull()
        if (run == null) return pollFailure(state, action.result.exceptionOrNull())
        if (run.id != action.id) return pollFailure(state, null)
        val next = retainRun(
            state.copy(activeRun = run, error = null, pollFailures = 0, pollFailed = false),
            run,
        )
        return Reduced(next, if (run.isRunning) schedulePoll(next) else Effect.none())
    }

    private fun cancel(state: State): Reduced<State, Action> {
        if (state.isCancelling) return Reduced(state)
        val current = restoreActiveRun(state)
        val run = current.activeRun
        if (run == null || !run.isRunning) return Reduced(current)
        val server = current.server
        val client = openCodeClient
        val operation = current.cancelOperation + 1
        val next = current.copy(
            isCancelling = true,
            cancellingRunID = run.id,
            cancelOperation = operation,
            error = null,
            pollFailures = 0,
            pollFailed = false,
            pollOperation = current.pollOperation + 1,
        )
        val effect = Effect.run<Action> { send ->
            send(Action.CancelFinished(attempt { client.stressTestCancel(server, run.id) }, run.id, server, operation))
        }.cancellable(CancelID.Cancel, cancelInFlight = true)
        return Reduced(next, Effect.merge(Effect.cancel(CancelID.Poll), effect))
    }

    private fun cancelFinished(state: State, action: Action.CancelFinished): Reduced<State, Action> {
        if (action.server.persistenceID != state.server.persistenceID || action.operation != state.cancelOperation ||
            state.cancellingRunID != action.id
        ) {
            return Reduced(state)
        }
        if (action.result.isFailure) {
            val next = state.copy(isCancelling = false, cancellingRunID = null)
            return pollFailure(next, action.result.exceptionOrNull())
        }
        val next = state.copy(
            isCancelling = false,
            cancellingRunID = null,
            error = null,
            pollFailures = 0,
            pollFailed = false,
        )
        val polling = pollNow(next, includeHidden = true)
        return Reduced(polling.state, polling.effect)
    }

    private fun pollFailure(state: State, error: Throwable?): Reduced<State, Action> {
        val failures = state.pollFailures + 1
        val retry = (error as? OpenCodeClientError)?.isRetryableWaitError == true &&
            failures < MAX_POLL_FAILURES
        val next = state.copy(error = message(error), pollFailures = failures, pollFailed = !retry)
        return Reduced(next, if (retry) schedulePoll(next, retryDelay(failures)) else Effect.cancel(CancelID.Poll))
    }

    private fun retryPoll(state: State): Reduced<State, Action> {
        if (!state.pollFailed || state.isCancelling || state.activeRun?.isRunning != true) return Reduced(state)
        return pollNow(state.copy(pollFailed = false, pollFailures = 0, error = null))
    }

    private fun dismissRun(state: State): Reduced<State, Action> {
        if (!state.pollFailed) return Reduced(state)
        val serverID = state.server.persistenceID
        val activeID = state.activeRun?.id
        shared(stressTestActiveRunsKey).update { map ->
            if (activeID != null && map[serverID]?.id == activeID) map - serverID else map
        }
        val next = state.copy(
            activeRun = null,
            selectedRunID = state.selectedRunID?.takeIf { id ->
                id != activeID && state.history.any { it.id == id }
            } ?: state.history.firstOrNull()?.id,
            isStarting = false,
            startOperation = state.startOperation + 1,
            isCancelling = false,
            cancellingRunID = null,
            cancelOperation = state.cancelOperation + 1,
            pollFailed = false,
            pollFailures = 0,
            pollOperation = state.pollOperation + 1,
            error = null,
        )
        val cancellations = Effect.merge(
            Effect.cancel(CancelID.Poll),
            Effect.cancel(CancelID.Start),
            Effect.cancel(CancelID.Cancel),
        )
        val historyUpdate = if (next.isVisible) refreshHistory(next) else Reduced(next)
        return Reduced(historyUpdate.state, Effect.merge(cancellations, historyUpdate.effect))
    }

    private fun retainRun(state: State, run: StressTestRun): State {
        val serverID = state.server.persistenceID
        if (run.isRunning) {
            shared(stressTestActiveRunsKey).update { map -> map + (serverID to run) }
            return state
        }
        shared(stressTestActiveRunsKey).update { map ->
            if (map[serverID]?.id == run.id) map - serverID else map
        }
        val current = shared(stressTestHistoryKey).value[serverID].orEmpty()
        val merged = mergeStressTestHistory(current, state.history, listOf(run))
        shared(stressTestHistoryKey).update { map ->
            map + (serverID to merged)
        }
        return state.copy(history = merged)
    }

    private fun retryDelay(failures: Int): Duration = when (failures) {
        1 -> 3.seconds
        2 -> 6.seconds
        3 -> 12.seconds
        else -> 30.seconds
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
            ?: localized(R.string.settings_stress_test_error_generic)
}
