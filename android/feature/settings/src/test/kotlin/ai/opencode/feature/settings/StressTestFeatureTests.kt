package ai.opencode.feature.settings

import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeModel
import ai.opencode.server.model.OpenCodeModelCatalog
import ai.opencode.server.model.StressTestConfig
import ai.opencode.server.model.StressTestRun
import ai.opencode.server.model.StressTestStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class StressTestFeatureTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(
        url = "https://stress.example",
        username = "user",
        password = "old",
    )
    private val model = OpenCodeModel(
        modelID = "model",
        providerID = "provider",
        name = "Model",
        variants = listOf("low", "high"),
    )
    private val config = StressTestConfig(
        model = model.ref,
        slots = 1,
        contextTokens = 128,
        cycles = 1,
    )

    private fun run(id: String, status: StressTestStatus) = StressTestRun(
        id = id,
        status = status,
        config = config,
        createdAt = 1.0,
        results = emptyList(),
    )

    private fun readyState(activeRun: StressTestRun? = null) = StressTestFeature.State(
        server = server,
        models = listOf(model),
        selectedModel = model.ref,
        modelsReady = true,
        activeRun = activeRun,
        selectedRunID = activeRun?.id,
    )

    private fun <T> withDependencies(block: () -> T): T {
        val values = DependencyValues.testing().update {
            this[SharedStore] = SharedStore.inMemory()
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                modelCatalog = { _, _ -> OpenCodeModelCatalog(emptyList(), null) },
                stressTestHistory = { emptyList() },
            )
        }
        return DependencyValues.withValues(values, block)
    }

    @Test fun cancellationBlocksPollingAndStartsUntilItFinishes() {
        val reducer = StressTestFeature()
        val initial = readyState(run("A", StressTestStatus.Running)).copy(
            isVisible = true,
            isCancelling = true,
            cancelOperation = 1,
            pollOperation = 7,
        )

        assertEquals(initial, reducer.reduce(initial, StressTestFeature.Action.Poll).state)
        assertEquals(
            initial,
            reducer.reduce(
                initial,
                StressTestFeature.Action.RunUpdated(
                    Result.success(run("A", StressTestStatus.Completed)),
                    "A",
                    server,
                    7,
                ),
            ).state,
        )

        val terminal = initial.copy(
            activeRun = run("A", StressTestStatus.Completed),
            selectedRunID = "A",
        )
        assertEquals(terminal, reducer.reduce(terminal, StressTestFeature.Action.StartTapped).state)
    }

    @Test fun cancelCompletionClearsTheFlagEvenIfTheActiveRunChanged() {
        val reducer = StressTestFeature()
        val otherRun = run("B", StressTestStatus.Running)
        val state = readyState(otherRun).copy(
            isVisible = false,
            isCancelling = true,
            cancellingRunID = "A",
            cancelOperation = 3,
        )

        val finished = reducer.reduce(
            state,
            StressTestFeature.Action.CancelFinished(Result.success(Unit), "A", server, 3),
        )
        assertFalse(finished.state.isCancelling)
        assertEquals(otherRun, finished.state.activeRun)

        val stale = reducer.reduce(
            state,
            StressTestFeature.Action.CancelFinished(Result.success(Unit), "A", server, 2),
        )
        assertTrue(stale.state.isCancelling)

        val wrongTarget = reducer.reduce(
            state,
            StressTestFeature.Action.CancelFinished(Result.success(Unit), "B", server, 3),
        )
        assertTrue(wrongTarget.state.isCancelling)
    }

    @Test fun taskRefreshesAnExistingCatalogAndRejectsAnOlderResponse() {
        val reducer = StressTestFeature()
        val initial = readyState().copy(modelOperation = 4)
        val loading = withDependencies { reducer.reduce(initial, StressTestFeature.Action.Task) }.state

        assertTrue(loading.isLoadingModels)
        assertFalse(loading.modelsReady)
        assertEquals(5, loading.modelOperation)

        val newModel = model.copy(modelID = "new-model", name = "New model")
        val catalog = OpenCodeModelCatalog(listOf(newModel), null)
        val stale = reducer.reduce(
            loading,
            StressTestFeature.Action.ModelsLoaded(Result.success(catalog), server, 4),
        )
        assertEquals(loading, stale.state)

        val fresh = reducer.reduce(
            loading,
            StressTestFeature.Action.ModelsLoaded(Result.success(catalog), server, 5),
        )
        assertEquals(listOf(newModel), fresh.state.models)
        assertEquals(newModel.ref, fresh.state.selectedModel)
        assertTrue(fresh.state.modelsReady)
    }

    @Test fun refreshedCatalogClearsRemovedVariantsAndModels() {
        val reducer = StressTestFeature()
        val initial = readyState().copy(
            selectedModel = model.ref("high"),
            isLoadingModels = true,
            modelsReady = false,
            modelOperation = 1,
        )

        val withoutVariant = reducer.reduce(
            initial,
            StressTestFeature.Action.ModelsLoaded(
                Result.success(OpenCodeModelCatalog(listOf(model.copy(variants = listOf("low"))), null)),
                server,
                1,
            ),
        ).state
        assertEquals(model.ref(null), withoutVariant.selectedModel)
        assertNull(withoutVariant.validationError())

        val otherModel = model.copy(modelID = "other-model")
        val withoutModel = reducer.reduce(
            initial,
            StressTestFeature.Action.ModelsLoaded(
                Result.success(OpenCodeModelCatalog(listOf(otherModel), null)),
                server,
                1,
            ),
        ).state
        assertEquals(otherModel.ref, withoutModel.selectedModel)
        assertNull(withoutModel.validationError())
    }

    @Test fun reasoningAcceptsProviderSpecificValues() {
        val state = readyState().copy(reasoning = "provider-custom")
        assertEquals("provider-custom", state.config?.reasoning)
    }

    @Test fun sameServerCredentialUpdateRebasesWithoutDroppingItsRun() {
        val activeRun = run("A", StressTestStatus.Running)
        val updated = server.copy(
            password = "new",
            headers = listOf(OpenCodeServer.Header("X-Stress-Test", "new")),
        )
        assertEquals(server.persistenceID, updated.persistenceID)
        val initial = readyState(activeRun)

        val reduced = StressTestFeature().reduce(initial, StressTestFeature.Action.ServerChanged(updated))
        assertEquals(updated, reduced.state.server)
        assertEquals(activeRun, reduced.state.activeRun)
    }

    @Test fun addressAndRenameChangesPreserveTheActiveRun() {
        val activeRun = run("A", StressTestStatus.Running)
        val initialServer = server.copy(alternateURLs = listOf("https://tailnet.example"))
        val updated = initialServer.at("https://tailnet.example").copy(name = "Renamed")
        assertEquals(initialServer.persistenceID, updated.persistenceID)
        val initial = readyState(activeRun).copy(server = initialServer)

        val reduced = StressTestFeature().reduce(initial, StressTestFeature.Action.ServerChanged(updated))
        assertEquals(updated, reduced.state.server)
        assertEquals(activeRun, reduced.state.activeRun)
    }

    @Test fun serverRebaseInvalidatesReadsWithoutDroppingTheActiveRun() {
        val activeRun = run("A", StressTestStatus.Running)
        val initial = readyState(activeRun).copy(isVisible = false)
        val updated = server.copy(password = "new")

        val reduced = StressTestFeature().reduce(initial, StressTestFeature.Action.ServerChanged(updated))
        assertEquals(updated, reduced.state.server)
        assertEquals(activeRun, reduced.state.activeRun)
        assertFalse(reduced.state.modelsReady)
        assertEquals(initial.modelOperation + 1, reduced.state.modelOperation)
    }

    @Test fun renameRebaseKeepsAnInFlightStart() {
        val reducer = StressTestFeature()
        val initial = readyState().copy(isStarting = true, startOperation = 4)
        val renamed = server.copy(name = "Renamed")
        val rebased = reducer.reduce(initial, StressTestFeature.Action.ServerChanged(renamed)).state

        assertEquals(4, rebased.startOperation)
        assertTrue(rebased.isStarting)
        val completed = withDependencies {
            reducer.reduce(
                rebased,
                StressTestFeature.Action.RunStarted(Result.success(run("new", StressTestStatus.Completed)), 4, server),
            )
        }
        assertEquals("new", completed.state.activeRun?.id)
    }

    @Test fun trueServerSwitchKeepsThePageVisibleForANewCatalog() {
        val other = server.copy(url = "https://other.example")
        val initial = readyState().copy(isVisible = true)
        val reduced = withDependencies {
            StressTestFeature().reduce(initial, StressTestFeature.Action.ServerChanged(other))
        }

        assertEquals(other, reduced.state.server)
        assertTrue(reduced.state.isVisible)
        assertFalse(reduced.state.modelsReady)
    }

    @Test fun modelsChangedForcesAReloadEvenDuringAnEarlierLoad() {
        val reducer = StressTestFeature()
        val initial = readyState().copy(isVisible = true, modelOperation = 4)
        val reloaded = withDependencies { reducer.reduce(initial, StressTestFeature.Action.ModelsChanged) }.state
        assertTrue(reloaded.isLoadingModels)
        assertFalse(reloaded.modelsReady)
        assertEquals(5, reloaded.modelOperation)

        val forcedAgain = withDependencies { reducer.reduce(reloaded, StressTestFeature.Action.ModelsChanged) }.state
        assertEquals(6, forcedAgain.modelOperation)

        val hidden = initial.copy(isVisible = false)
        assertEquals(hidden, reducer.reduce(hidden, StressTestFeature.Action.ModelsChanged).state)
    }

    @Test fun historyRetentionKeepsOnlyTheNewest100TerminalRuns() {
        val terminal = (0..100).map { index ->
            run("R$index", StressTestStatus.Completed).copy(
                createdAt = index.toDouble(),
                finishedAt = index.toDouble(),
            )
        }
        val running = run("running", StressTestStatus.Running).copy(createdAt = 1000.0)

        val merged = mergeStressTestHistory(terminal, listOf(running))

        assertEquals(100, merged.size)
        assertEquals("R100", merged.first().id)
        assertEquals("R1", merged.last().id)
        assertTrue(merged.none { it.isRunning })
    }

    @Test fun historyReconcilesATerminalActiveRun() {
        val reducer = StressTestFeature()
        val active = run("A", StressTestStatus.Running)
        val terminal = active.copy(status = StressTestStatus.Completed, finishedAt = 2.0)
        val initial = readyState(active).copy(
            isVisible = true,
            historyOperation = 4,
            pollOperation = 7,
            pollFailed = true,
            pollFailures = 3,
        )

        val reduced = withDependencies {
            reducer.reduce(
                initial,
                StressTestFeature.Action.HistoryLoaded(Result.success(listOf(terminal)), server, 4),
            )
        }

        assertEquals(terminal, reduced.state.activeRun)
        assertFalse(reduced.state.hasRunningRun)
        assertFalse(reduced.state.pollFailed)
        assertEquals(0, reduced.state.pollFailures)
        assertEquals("A", reduced.state.selectedRunID)
        assertEquals(listOf(terminal), reduced.state.history)
    }

    @Test fun permanentPollFailureOffersRecovery() {
        val reducer = StressTestFeature()
        val active = run("A", StressTestStatus.Running)
        val initial = readyState(active).copy(isVisible = true, pollOperation = 2)

        val failed = withDependencies {
            reducer.reduce(
                initial,
                StressTestFeature.Action.RunUpdated(
                    Result.failure(OpenCodeClientError("Missing", statusCode = 404)),
                    "A",
                    server,
                    2,
                ),
            )
        }

        assertTrue(failed.state.pollFailed)
        assertEquals(1, failed.state.pollFailures)
        assertEquals(active, failed.state.activeRun)

        val retried = withDependencies { reducer.reduce(failed.state, StressTestFeature.Action.RetryPoll) }
        assertFalse(retried.state.pollFailed)
        assertNull(retried.state.error)
        assertEquals(3, retried.state.pollOperation)

        val dismissed = withDependencies { reducer.reduce(failed.state, StressTestFeature.Action.DismissRun) }
        assertNull(dismissed.state.activeRun)
        assertNull(dismissed.state.selectedRunID)
        assertFalse(dismissed.state.pollFailed)
        assertFalse(dismissed.state.hasRunningRun)
    }

    @Test fun transientPollFailuresStopAtTheLimit() {
        val reducer = StressTestFeature()
        val initial = readyState(run("A", StressTestStatus.Running)).copy(
            isVisible = true,
            pollOperation = 1,
            pollFailures = 2,
        )

        val failed = withDependencies {
            reducer.reduce(
                initial,
                StressTestFeature.Action.RunUpdated(
                    Result.failure(OpenCodeClientError("Unavailable", statusCode = 503)),
                    "A",
                    server,
                    1,
                ),
            )
        }

        assertTrue(failed.state.pollFailed)
        assertEquals(3, failed.state.pollFailures)
    }

    @Test fun pollRejectsAResponseForAnotherRun() {
        val reducer = StressTestFeature()
        val initial = readyState(run("A", StressTestStatus.Running)).copy(isVisible = true, pollOperation = 1)

        val reduced = withDependencies {
            reducer.reduce(
                initial,
                StressTestFeature.Action.RunUpdated(Result.success(run("B", StressTestStatus.Running)), "A", server, 1),
            )
        }

        assertEquals("A", reduced.state.activeRun?.id)
        assertTrue(reduced.state.pollFailed)
        assertEquals(1, reduced.state.pollFailures)
    }

    @Test fun sameServerRebaseKeepsAnInFlightStartForLateRecovery() {
        val reducer = StressTestFeature()
        val initial = readyState().copy(isVisible = true, isStarting = true, startOperation = 4)
        val updated = server.copy(password = "new")

        val rebased = withDependencies {
            reducer.reduce(initial, StressTestFeature.Action.ServerChanged(updated))
        }

        assertEquals(updated, rebased.state.server)
        assertTrue(rebased.state.isStarting)
        assertEquals(4, rebased.state.startOperation)

        val started = withDependencies {
            reducer.reduce(
                rebased.state,
                StressTestFeature.Action.RunStarted(Result.success(run("A", StressTestStatus.Running)), 4, server),
            )
        }

        assertEquals("A", started.state.activeRun?.id)
        assertFalse(started.state.isStarting)
        assertEquals(updated, started.state.server)
    }

    @Test fun cancelFailureUsesPollRecoveryInsteadOfEndlessPolling() {
        val reducer = StressTestFeature()
        val initial = readyState(run("A", StressTestStatus.Running)).copy(
            isVisible = true,
            isCancelling = true,
            cancellingRunID = "A",
            cancelOperation = 1,
            pollOperation = 4,
        )

        val failed = reducer.reduce(
            initial,
            StressTestFeature.Action.CancelFinished(
                Result.failure(OpenCodeClientError("Missing", statusCode = 404)),
                "A",
                server,
                1,
            ),
        )

        assertFalse(failed.state.isCancelling)
        assertTrue(failed.state.pollFailed)
        assertEquals("A", failed.state.activeRun?.id)
    }
}
