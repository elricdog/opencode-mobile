package ai.opencode.feature.settings

import ai.opencode.core.dependencies.withDependencies
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.store.Effect
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.settings.ModelVisibilityFeature.Action
import ai.opencode.feature.settings.ModelVisibilityFeature.State
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.ModelVisibility
import ai.opencode.server.model.OpenCodeAutomation
import ai.opencode.server.model.OpenCodeAutomationAction
import ai.opencode.server.model.OpenCodeAutomationCreateInput
import ai.opencode.server.model.OpenCodeAutomationTarget
import ai.opencode.server.model.OpenCodeAutomationTime
import ai.opencode.server.model.OpenCodeAutomationUpdateInput
import ai.opencode.server.model.OpenCodeAutomationTrigger
import ai.opencode.server.model.OpenCodeModel
import ai.opencode.server.model.OpenCodeModelCatalog
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeSessionPage
import ai.opencode.server.model.OpenCodeSessionPageRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant

/**
 * The "Settings › Models" section (`ModelVisibilitySettingsFeature` → Android's
 * [ModelVisibilityFeature]).
 *
 * Android's state reads it live from the shared key, so each step checks the key after the send.
 */
class ModelVisibilityTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://localhost:9", username = "", password = "")

    private val cirrus = OpenCodeModel(modelID = "cirrus-4", providerID = "opencode", name = "Cirrus 4")
    private val mini = OpenCodeModel(modelID = "cirrus-4-mini", providerID = "opencode", name = "Cirrus 4 Mini")
    private val router = OpenCodeModel(modelID = "vendor/cirrus-4", providerID = "openrouter", name = "Cirrus 4")
    private val basalt = OpenCodeModel(modelID = "basalt-pro", providerID = "halcyon", name = "Basalt Pro")
    private val catalog get() = listOf(cirrus, mini, router, basalt)

    private val key = ModelVisibility.modelVisibilityByServer

    @Test fun settingsTogglesWriteThisServersChoice() = runTest {
        val shared = SettingsTestShared()
        val models = catalog
        val store = TestStore(State(server), ModelVisibilityFeature(), this) {
            this[SharedStore] = shared.store
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                modelCatalog = { _, directory ->
                    assertNull(directory)
                    OpenCodeModelCatalog(models = models, defaultModel = null)
                },
            )
            this[HapticsClient] = HapticsRecorder().client
        }
        val id = server.persistenceID

        store.send(Action.Task) { it.copy(isLoading = true) }
        store.receive(Action.ModelsLoaded(Result.success(OpenCodeModelCatalog(models, null)))) { it.copy(isLoading = false, models = catalog) }
        assertEquals(listOf("opencode", "openrouter", "halcyon"), store.state.providers.map { it.id })

        store.send(Action.ModelToggled(mini, on = false))
        assertEquals(mapOf(id to ModelVisibility(hiddenModelIDs = setOf(mini.id))), shared.get(key))
        store.withDependencies { assertEquals("1 of 2", store.state.summary(store.state.providers[0])) }

        store.send(Action.ProviderToggled("halcyon", shown = false))
        assertEquals(mapOf(id to ModelVisibility(hiddenProviderIDs = setOf("halcyon"), hiddenModelIDs = setOf(mini.id))), shared.get(key))
        store.withDependencies { assertEquals("Hidden", store.state.summary(store.state.providers[2])) }

        store.send(Action.ModeChanged(ModelVisibility.Mode.onlyShow))
        val onlyShow = ModelVisibility(mode = ModelVisibility.Mode.onlyShow, hiddenProviderIDs = setOf("halcyon"), hiddenModelIDs = setOf(mini.id))
        assertEquals(mapOf(id to onlyShow), shared.get(key))
        store.send(Action.ModelToggled(mini, on = false))
        assertEquals(mapOf(id to onlyShow), shared.get(key))

        store.send(Action.ResetTapped)
        assertEquals(emptyMap<String, ModelVisibility>(), shared.get(key))
        store.send(Action.ResetTapped)
        store.finish()
    }

    @Test fun settingsForgetsUnavailableModelsOnceTheCatalogLoads() = runTest {
        val shared = SettingsTestShared()
        val models = catalog
        val id = server.persistenceID
        val saved = ModelVisibility(
            mode = ModelVisibility.Mode.onlyShow,
            hiddenProviderIDs = setOf("gone-provider"),
            shownModelIDs = setOf("opencode/retired-model", basalt.id),
        )
        shared.set(key, mapOf(id to saved))
        val log = HapticsRecorder()
        val store = TestStore(State(server), ModelVisibilityFeature(), this) {
            this[SharedStore] = shared.store
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(modelCatalog = { _, _ -> OpenCodeModelCatalog(models = models, defaultModel = null) })
            this[HapticsClient] = log.client
        }

        store.withDependencies { assertTrue("Nothing is stale before a catalog loads", store.state.staleEntries().isEmpty) }
        store.send(Action.ForgetUnavailableTapped)
        store.send(Action.Task) { it.copy(isLoading = true) }
        store.receive(Action.ModelsLoaded(Result.success(OpenCodeModelCatalog(models, null)))) { it.copy(isLoading = false, models = models) }
        store.withDependencies { assertEquals(listOf("gone-provider", "opencode/retired-model"), store.state.staleEntries().all) }
        store.send(Action.ForgetUnavailableTapped)
        assertEquals(mapOf(id to ModelVisibility(mode = ModelVisibility.Mode.onlyShow, shownModelIDs = setOf(basalt.id))), shared.get(key))
        store.withDependencies { assertTrue(store.state.staleEntries().isEmpty) }
        store.finish()
        assertEquals(listOf("tap"), log.value)
    }

    @Test fun aFailedCatalogReadMarksNothingStale() = runTest {
        val shared = SettingsTestShared()
        val failure = OpenCodeClientError(message = "The server returned HTTP 502.", statusCode = 502)
        shared.set(key, mapOf(server.persistenceID to ModelVisibility(hiddenModelIDs = setOf(mini.id))))
        val store = TestStore(State(server), ModelVisibilityFeature(), this) {
            this[SharedStore] = shared.store
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(modelCatalog = { _, _ -> throw failure })
        }
        store.send(Action.Task) { it.copy(isLoading = true) }
        store.receive(Action.ModelsLoaded(Result.failure(failure))) { it.copy(isLoading = false, loadError = failure.message) }
        store.withDependencies { assertTrue(store.state.staleEntries().isEmpty) }
        store.finish()
    }

    @Test fun undoingEveryChangeForgetsTheServer() = runTest {
        val shared = SettingsTestShared()
        val store = TestStore(State(server), ModelVisibilityFeature(), this) { this[SharedStore] = shared.store }
        store.send(Action.ModelToggled(mini, on = false))
        assertEquals(mapOf(server.persistenceID to ModelVisibility(hiddenModelIDs = setOf(mini.id))), shared.get(key))
        store.send(Action.ModelToggled(mini, on = true))
        assertEquals(emptyMap<String, ModelVisibility>(), shared.get(key))
        store.finish()
    }
}

/** Automation reducer checks live beside the existing Settings reducer suites. */
class AutomationsFeatureTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://localhost:9", username = "", password = "")
    private val session = OpenCodeSession(
        id = "ses_1",
        serverTitle = "Build",
        projectID = "project",
        directory = "/work/repo",
        updatedAt = Instant.EPOCH,
    )
    private val info = OpenCodeAutomation(
        id = "aut_1",
        name = "Build watch",
        projectID = "project",
        directory = "/work/repo",
        trigger = OpenCodeAutomationTrigger(type = "every", every = "1 hour", tz = "UTC"),
        tz = "UTC",
        action = OpenCodeAutomationAction(
            type = "prompt",
            prompt = "Check build",
            to = OpenCodeAutomationTarget.session("ses_1"),
        ),
        status = "active",
        time = OpenCodeAutomationTime(created = 1.0, updated = 1.0),
    )
    private val initial = AutomationsFeature.State(
        server = server,
        automations = listOf(info),
        sessions = listOf(session),
        sessionsLoaded = true,
    )
    private val reducer = AutomationsFeature()

    @Test fun editingAPromptBuildsAndValidatesTheDraft() {
        val edited = reducer.reduce(initial, AutomationsFeature.Action.EditTapped(info.id)).state
        assertEquals("1 hour", edited.editor?.triggerValue)
        assertEquals("ses_1", edited.editor?.targetSessionID)

        val invalid = reducer.reduce(
            edited,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Name, ""),
        ).state
        val saved = reducer.reduce(invalid, AutomationsFeature.Action.SaveTapped).state
        assertTrue(saved.editor?.error != null)
        assertTrue(saved.editor?.isSaving != true)
    }

    @Test fun pausingIsSerializedAndReloadsTheServerRows() {
        val client = OpenCodeClient.testValue.copy(
            pauseAutomation = { _, id ->
                assertEquals(info.id, id)
                info.copy(status = "paused")
            },
            automations = { _, _, _ -> listOf(info.copy(status = "paused")) },
        )
        val started = withDependencies({ this[OpenCodeClient] = client }) {
            reducer.reduce(initial, AutomationsFeature.Action.Mutate(info.id, AutomationsFeature.Mutation.Pause))
        }
        assertEquals(info.id, started.state.busyID)

        val finished = withDependencies({ this[OpenCodeClient] = client }) {
            reducer.reduce(
                started.state,
                AutomationsFeature.Action.MutationFinished(
                    info.id,
                    AutomationsFeature.Mutation.Pause,
                    Result.success(info.copy(status = "paused")),
                    attempt = 1,
                ),
            )
        }
        assertNull(finished.state.busyID)
        assertEquals("paused", finished.state.automations?.single()?.status)
    }

    @Test fun nameOnlyEditOmitsTriggerAndAction() = runTest {
        val edited = reducer.reduce(initial, AutomationsFeature.Action.EditTapped(info.id)).state
        val renamed = reducer.reduce(
            edited,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Name, "Renamed"),
        ).state
        val input = requireNotNull(captureUpdate(renamed, this) { info.copy(name = it.name.orEmpty()) })
        assertEquals("Renamed", input.name)
        assertNull(input.trigger)
        assertNull(input.action)
        assertNull(input.expires)
    }

    @Test fun promptOnlyEditKeepsTheOriginalSchedule() = runTest {
        val withoutZone = info.copy(trigger = info.trigger.copy(tz = null), tz = "Europe/Madrid")
        val state = initial.copy(automations = listOf(withoutZone))
        val edited = reducer.reduce(state, AutomationsFeature.Action.EditTapped(info.id)).state
        val prompted = reducer.reduce(
            edited,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Prompt, "Check again"),
        ).state
        val input = requireNotNull(captureUpdate(prompted, this) { withoutZone })
        assertNull(input.name)
        assertNull(input.trigger)
        assertEquals("Check again", input.action?.prompt)
        assertEquals("ses_1", input.action?.to?.session)
    }

    @Test fun changedTriggerWithoutAZoneOmitsTheZone() = runTest {
        val withoutZone = info.copy(trigger = info.trigger.copy(tz = null), tz = "Europe/Madrid")
        val state = initial.copy(automations = listOf(withoutZone))
        val edited = reducer.reduce(state, AutomationsFeature.Action.EditTapped(info.id)).state
        val changed = reducer.reduce(
            edited,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.TriggerValue, "2 hours"),
        ).state
        val input = requireNotNull(captureUpdate(changed, this) { withoutZone })
        assertEquals("2 hours", input.trigger?.every)
        assertNull(input.trigger?.tz)
        assertNull(input.action)
    }

    @Test fun newDraftUsesTheServerTimezoneByDefault() = runTest {
        val draft = reducer.reduce(initial, AutomationsFeature.Action.NewTapped).state
        assertEquals("", draft.editor?.timezone)
        val named = reducer.reduce(
            draft,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Name, "New watch"),
        ).state
        val prompted = reducer.reduce(
            named,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Prompt, "Check"),
        ).state
        var created: OpenCodeAutomationCreateInput? = null
        val client = OpenCodeClient.testValue.copy(
            createAutomation = { _, input ->
                created = input
                info
            },
        )
        val store = TestStore(prompted, reducer, this) { this[OpenCodeClient] = client }
        store.exhaustive = false
        store.send(AutomationsFeature.Action.SaveTapped)
        store.skipReceivedActions()
        store.skipInFlightEffects()
        assertNull(requireNotNull(created).trigger.tz)
    }

    @Test fun triggerChangesResetIncompatibleValuesAndRejectBadExpiry() {
        val edited = reducer.reduce(initial, AutomationsFeature.Action.EditTapped(info.id)).state
        val once = reducer.reduce(edited, AutomationsFeature.Action.TriggerTypeChanged(AutomationsFeature.TriggerType.At)).state
        assertEquals("in 10 minutes", once.editor?.triggerValue)
        val cron = reducer.reduce(once, AutomationsFeature.Action.TriggerTypeChanged(AutomationsFeature.TriggerType.Cron)).state
        assertEquals("0 9 * * *", cron.editor?.triggerValue)
        val invalid = reducer.reduce(
            cron,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Expires, "soon"),
        ).state
        val saved = reducer.reduce(invalid, AutomationsFeature.Action.SaveTapped).state
        assertTrue(saved.editor?.error != null)
        assertNull(saved.activeSaveAttempt)
    }

    @Test fun saveWaitsForTheSessionPickerToLoad() {
        val state = initial.copy(sessionsLoaded = false)
        val edited = reducer.reduce(state, AutomationsFeature.Action.EditTapped(info.id)).state
        val saved = reducer.reduce(edited, AutomationsFeature.Action.SaveTapped).state
        assertNull(saved.activeSaveAttempt)
        assertTrue(saved.editor?.isSaving != true)
    }

    @Test fun unchangedEditClosesWithoutSendingAnEmptyPatch() {
        val edited = reducer.reduce(initial, AutomationsFeature.Action.EditTapped(info.id)).state
        val saved = reducer.reduce(edited, AutomationsFeature.Action.SaveTapped).state
        assertNull(saved.editor)
        assertEquals(info.id, saved.selectedID)
        assertNull(saved.activeSaveAttempt)
    }

    @Test fun restoringTheOriginalExpiryOmitsThePatch() {
        val expiring = info.copy(expires = 1_000.0)
        val state = initial.copy(automations = listOf(expiring))
        val edited = reducer.reduce(state, AutomationsFeature.Action.EditTapped(info.id)).state
        val changed = reducer.reduce(
            edited,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Expires, "2030-01-01T00:00:00Z"),
        ).state
        val restored = reducer.reduce(
            changed,
            AutomationsFeature.Action.EditorFieldChanged(
                AutomationsFeature.EditorField.Expires,
                expiring.expiresAt.toString(),
            ),
        ).state
        val saved = reducer.reduce(restored, AutomationsFeature.Action.SaveTapped).state
        assertNull(saved.editor)
        assertEquals(info.id, saved.selectedID)
    }

    @Test fun failedSessionReloadKeepsTheLoadedRows() {
        val failed = reducer.reduce(
            initial,
            AutomationsFeature.Action.SessionsLoaded(
                Result.failure(OpenCodeClientError("offline")),
                query = "",
            ),
        ).state
        assertEquals(initial.sessions, failed.sessions)
        assertTrue(failed.sessionsLoaded)
        assertTrue(failed.sessionsError != null)
    }

    @Test fun failedSessionReloadBlocksSavingUntilItSucceeds() {
        val failed = reducer.reduce(
            initial,
            AutomationsFeature.Action.SessionsLoaded(
                Result.failure(OpenCodeClientError("offline")),
                query = "",
            ),
        ).state
        val edited = reducer.reduce(failed, AutomationsFeature.Action.EditTapped(info.id)).state
        val saved = reducer.reduce(edited, AutomationsFeature.Action.SaveTapped).state
        assertNull(saved.activeSaveAttempt)
        assertTrue(saved.editor?.isSaving != true)
    }

    @Test fun confirmedSaveKeepsTheSavedRowWhenTheReloadFails() {
        val edited = reducer.reduce(initial, AutomationsFeature.Action.EditTapped(info.id)).state
        val renamed = reducer.reduce(
            edited,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Name, "Renamed"),
        ).state
        val saved = info.copy(name = "Renamed")
        val client = OpenCodeClient.testValue.copy(
            updateAutomation = { _, _, _ -> saved },
            automations = { _, _, _ -> throw OpenCodeClientError("offline") },
        )
        val started = withDependencies({ this[OpenCodeClient] = client }) {
            reducer.reduce(renamed, AutomationsFeature.Action.SaveTapped).state
        }
        val finished = withDependencies({ this[OpenCodeClient] = client }) {
            reducer.reduce(
                started,
                AutomationsFeature.Action.SaveFinished(Result.success(saved), attempt = 1),
            ).state
        }
        val afterFailedReload = reducer.reduce(
            finished,
            AutomationsFeature.Action.AutomationsLoaded(Result.failure(OpenCodeClientError("offline"))),
        ).state
        assertEquals(listOf(saved), afterFailedReload.automations)
        assertEquals(saved.id, afterFailedReload.selectedID)
    }

    @Test fun sessionPagesAreFollowedForThePicker() = runTest {
        val second = session.copy(id = "ses_2", serverTitle = "Second")
        val client = OpenCodeClient.testValue.copy(
            sessionPage = { _, request, _ ->
                when (request) {
                    is OpenCodeSessionPageRequest.Search -> OpenCodeSessionPage(listOf(session), "next")
                    is OpenCodeSessionPageRequest.After -> {
                        assertEquals("next", request.cursor)
                        OpenCodeSessionPage(listOf(second), null)
                    }
                }
            },
        )
        val store = TestStore(initial.copy(sessions = emptyList(), sessionsLoaded = false), reducer, this) {
            this[OpenCodeClient] = client
        }
        store.exhaustive = false
        store.send(AutomationsFeature.Action.Task)
        store.skipReceivedActions()
        store.skipInFlightEffects()
        assertEquals(listOf("ses_1", "ses_2"), store.state.sessions.map { it.id })
    }

    @Test fun ambiguousMutationRequiresReadBackBeforeAnotherAttempt() {
        val failure = OpenCodeClientError("gateway", statusCode = 502)
        val started = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            reducer.reduce(initial, AutomationsFeature.Action.Mutate(info.id, AutomationsFeature.Mutation.Pause))
        }
        val uncertain = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            reducer.reduce(
                started.state,
                AutomationsFeature.Action.MutationFinished(
                    info.id,
                    AutomationsFeature.Mutation.Pause,
                    Result.failure(failure),
                    attempt = 1,
                ),
            )
        }.state
        assertEquals(1L, uncertain.uncertainOperation?.token)
        assertNull(uncertain.busyID)
        val blocked = reducer.reduce(uncertain, AutomationsFeature.Action.Mutate(info.id, AutomationsFeature.Mutation.Pause)).state
        assertNull(blocked.activeMutationAttempt)
        val reconciled = reducer.reduce(
            uncertain,
            AutomationsFeature.Action.AutomationsLoaded(Result.success(listOf(info)), reconciliationToken = 1),
        ).state
        assertTrue(reconciled.uncertainOperation?.reconciled == true)
        val acknowledged = reducer.reduce(reconciled, AutomationsFeature.Action.AcknowledgeUncertainty).state
        assertNull(acknowledged.uncertainOperation)
    }

    @Test fun ambiguousSaveRequiresReadBackAndSavingCannotBeDismissed() {
        val edited = reducer.reduce(initial, AutomationsFeature.Action.EditTapped(info.id)).state
        val renamed = reducer.reduce(
            edited,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Name, "Renamed"),
        ).state
        val started = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            reducer.reduce(renamed, AutomationsFeature.Action.SaveTapped)
        }
        assertEquals(1L, started.state.activeSaveAttempt)
        val dismissed = reducer.reduce(started.state, AutomationsFeature.Action.EditorDismissed).state
        assertTrue(dismissed.editor?.isSaving == true)
        val failed = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            reducer.reduce(
                started.state,
                AutomationsFeature.Action.SaveFinished(
                    Result.failure(OpenCodeClientError("conflict", statusCode = 409)),
                    attempt = 1,
                ),
            )
        }.state
        assertEquals(1L, failed.uncertainOperation?.token)
        assertNull(failed.activeSaveAttempt)
        assertTrue(failed.editor?.isSaving == false)
        val blocked = reducer.reduce(failed, AutomationsFeature.Action.SaveTapped).state
        assertNull(blocked.activeSaveAttempt)
        val reconciled = reducer.reduce(
            failed,
            AutomationsFeature.Action.AutomationsLoaded(Result.success(listOf(info)), reconciliationToken = 1),
        ).state
        assertTrue(reconciled.uncertainOperation?.reconciled == true)
        val acknowledged = reducer.reduce(reconciled, AutomationsFeature.Action.AcknowledgeUncertainty).state
        assertNull(acknowledged.uncertainOperation)
        assertNull(acknowledged.editor)
        assertNull(acknowledged.selectedID)
    }

    @Test fun staleMutationResultDoesNotClearTheActiveAttempt() {
        val started = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            reducer.reduce(initial, AutomationsFeature.Action.Mutate(info.id, AutomationsFeature.Mutation.Pause))
        }
        val stale = reducer.reduce(
            started.state,
            AutomationsFeature.Action.MutationFinished(
                info.id,
                AutomationsFeature.Mutation.Pause,
                Result.success(info.copy(status = "paused")),
                attempt = 99,
            ),
        ).state
        assertEquals(info.id, stale.busyID)
        assertEquals(1L, stale.activeMutationAttempt)
    }

    @Test fun automationsRequireTheExperimentalOptIn() = runTest {
        val shared = SettingsTestShared()
        val store = TestStore(SettingsFeature.State(), SettingsFeature(), this) { this[SharedStore] = shared.store }
        store.exhaustive = false
        assertTrue(!shared.get(AutomationsExperimentalKey))
        store.send(SettingsFeature.Action.PagePushed(SettingsPage.Automations))
        assertTrue(store.state.path.isEmpty())
        store.send(SettingsFeature.Action.AutomationsExperimentalChanged(true))
        assertTrue(shared.get(AutomationsExperimentalKey))
        store.send(SettingsFeature.Action.PagePushed(SettingsPage.Automations))
        assertEquals(listOf(SettingsPage.Automations), store.state.path)
        store.finish()
    }

    @Test fun settingsBackWaitsForAnAutomationOperation() {
        val pending = AutomationsFeature.State(
            server = server,
            automations = listOf(info),
            busyID = info.id,
            activeMutationAttempt = 1,
        )
        val settings = SettingsFeature.State(
            server = server,
            path = listOf(SettingsPage.Automations),
            automations = pending,
        )
        val blocked = SettingsFeature().reduce(settings, SettingsFeature.Action.BackTapped).state
        assertEquals(listOf(SettingsPage.Automations), blocked.path)
        val allowed = SettingsFeature().reduce(
            settings.copy(automations = pending.copy(busyID = null, activeMutationAttempt = null)),
            SettingsFeature.Action.BackTapped,
        ).state
        assertTrue(allowed.path.isEmpty())
    }

    @Test fun settingsBackPreservesUncertainAutomationForReview() = runTest {
        val shared = SettingsTestShared()
        val uncertain = AutomationsFeature.UncertainOperation(token = 1, reconciling = true, reconciled = false)
        val pending = AutomationsFeature.State(
            server = server,
            automations = listOf(info),
            uncertainOperation = uncertain,
        )
        val settings = SettingsFeature.State(
            server = server,
            path = listOf(SettingsPage.Automations),
            automations = pending,
        )
        val store = TestStore(settings, SettingsFeature(), this) { this[SharedStore] = shared.store }
        store.exhaustive = false
        store.send(SettingsFeature.Action.AutomationsExperimentalChanged(true))
        store.send(SettingsFeature.Action.BackTapped)
        assertTrue(store.state.path.isEmpty())
        assertEquals(uncertain.copy(reconciling = false), store.state.automations?.uncertainOperation)
        store.send(SettingsFeature.Action.PagePushed(SettingsPage.Automations))
        assertEquals(listOf(SettingsPage.Automations), store.state.path)
        assertEquals(uncertain.copy(reconciling = false), store.state.automations?.uncertainOperation)
        store.finish()
    }

    @Test fun leavingAutomationsCancelsReconciliationAndIgnoresStaleReads() = runTest {
        val shared = SettingsTestShared()
        shared.set(AutomationsExperimentalKey, true)
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        var readCancelled = false
        val client = OpenCodeClient.testValue.copy(
            automations = { _, _, _ ->
                calls += 1
                try {
                    gate.await()
                    listOf(info.copy(name = "stale"))
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    readCancelled = true
                    throw cancelled
                }
            },
        )
        val uncertain = AutomationsFeature.UncertainOperation(token = 1, reconciling = false, reconciled = false)
        val automations = AutomationsFeature.State(
            server = server,
            automations = listOf(info),
            uncertainOperation = uncertain,
        )
        val settings = SettingsFeature.State(
            server = server,
            path = listOf(SettingsPage.Automations),
            automations = automations,
        )
        val store = TestStore(settings, SettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[OpenCodeClient] = client
        }
        store.exhaustive = false
        store.send(SettingsFeature.Action.Automations(AutomationsFeature.Action.ReconcileRequested))
        runCurrent()
        assertEquals(1, calls)
        store.send(SettingsFeature.Action.BackTapped)
        runCurrent()
        val cancelledOnExit = readCancelled
        assertTrue(store.state.path.isEmpty())
        assertTrue(store.state.automations?.navigationRevision != automations.navigationRevision)
        assertEquals(false, store.state.automations?.uncertainOperation?.reconciling)
        gate.complete(Unit)
        runCurrent()
        store.skipReceivedActions()
        assertTrue("Leaving the page cancels the old read", cancelledOnExit)
        assertEquals(listOf(info), store.state.automations?.automations)
        assertEquals(false, store.state.automations?.uncertainOperation?.reconciled)
        store.send(SettingsFeature.Action.PagePushed(SettingsPage.Automations))
        store.send(SettingsFeature.Action.Automations(AutomationsFeature.Action.Poll))
        assertEquals("An uncertain operation only reconciles explicitly", 1, calls)
        store.skipInFlightEffects()
        store.finish()
    }

    @Test fun settingsDoesNotSwitchServerDuringUncertainAutomation() {
        val other = OpenCodeServer(url = "http://localhost:10", username = "", password = "")
        val uncertain = AutomationsFeature.UncertainOperation(token = 1, reconciling = false, reconciled = false)
        val settings = SettingsFeature.State(
            server = server,
            path = listOf(SettingsPage.Automations),
            automations = AutomationsFeature.State(server = server, uncertainOperation = uncertain),
        )
        val changed = SettingsFeature().reduce(
            settings,
            SettingsFeature.Action.HomeChanged(
                server = other,
                connectionStatus = ConnectionStatus.connected,
                switchingTo = null,
                connectionErrorMessage = null,
                credentialsRejected = false,
            ),
        ).state
        assertEquals(server.persistenceID, changed.server?.persistenceID)
        assertEquals(uncertain, changed.automations?.uncertainOperation)
    }

    @Test fun settingsInitializesAutomationsWhenTheServerArrives() {
        val settings = SettingsFeature.State(server = null, path = listOf(SettingsPage.Automations))
        val changed = SettingsFeature().reduce(
            settings,
            SettingsFeature.Action.HomeChanged(
                server = server,
                connectionStatus = ConnectionStatus.connected,
                switchingTo = null,
                connectionErrorMessage = null,
                credentialsRejected = false,
            ),
        ).state
        assertEquals(server.persistenceID, changed.automations?.server?.persistenceID)
    }

    @Test fun recreatedVisitsRejectQueuedAutomationAndSessionReads() {
        val first = AutomationsFeature.State.create(server)
        val second = AutomationsFeature.State.create(server)
        val staleAutomations = AutomationsFeature.Action.AutomationsLoaded(
            Result.success(listOf(info)),
            navigationRevision = first.navigationRevision,
            operationSequence = first.operationSequence,
            server = server,
        )
        assertEquals(second, reducer.reduce(second, staleAutomations).state)
        val staleSessions = AutomationsFeature.Action.SessionsLoaded(
            Result.success(listOf(session)),
            query = "",
            navigationRevision = first.navigationRevision,
            server = server,
        )
        assertEquals(second, reducer.reduce(second, staleSessions).state)
    }

    @Test fun newerReadInvalidatesQueuedResultFromTheSameVisit() {
        val first = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            reducer.reduce(initial, AutomationsFeature.Action.Poll)
        }.state
        val second = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            reducer.reduce(first, AutomationsFeature.Action.Poll)
        }.state
        assertEquals(first.readSequence + 1, second.readSequence)
        val stale = AutomationsFeature.Action.AutomationsLoaded(
            Result.success(listOf(info.copy(name = "stale"))),
            navigationRevision = first.navigationRevision,
            operationSequence = first.operationSequence,
            server = server,
            readSequence = first.readSequence,
        )
        assertEquals(second, reducer.reduce(second, stale).state)
    }

    @Test fun newerSessionReadInvalidatesQueuedResultFromTheSameVisit() {
        val first = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            reducer.reduce(initial, AutomationsFeature.Action.SessionQueryChanged("same"))
        }.state
        val second = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            reducer.reduce(first, AutomationsFeature.Action.SessionQueryChanged("same"))
        }.state
        assertEquals(first.sessionReadSequence + 1, second.sessionReadSequence)
        val stale = AutomationsFeature.Action.SessionsLoaded(
            Result.success(listOf(session.copy(serverTitle = "stale"))),
            query = "same",
            navigationRevision = first.navigationRevision,
            server = server,
            readSequence = first.sessionReadSequence,
        )
        assertEquals(second, reducer.reduce(second, stale).state)
    }

    @Test fun automationAndSessionReadsHaveIndependentSequences() {
        val loaded = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            reducer.reduce(initial, AutomationsFeature.Action.Task)
        }.state
        assertEquals(initial.readSequence + 1, loaded.readSequence)
        assertEquals(initial.sessionReadSequence + 1, loaded.sessionReadSequence)
    }

    @Test fun editedTextIsSentVerbatim() = runTest {
        val edited = reducer.reduce(initial, AutomationsFeature.Action.EditTapped(info.id)).state
        val renamed = reducer.reduce(
            edited,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Name, " Build watch "),
        ).state
        val prompted = reducer.reduce(
            renamed,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Prompt, "Check build "),
        ).state
        val input = requireNotNull(captureUpdate(prompted, this) { info })
        assertEquals(" Build watch ", input.name)
        assertEquals("Check build ", input.action?.prompt)
    }

    @Test fun unchangedSpacedNameIsOmittedFromPromptPatch() = runTest {
        val spaced = info.copy(name = " Build watch ")
        val state = initial.copy(automations = listOf(spaced))
        val edited = reducer.reduce(state, AutomationsFeature.Action.EditTapped(info.id)).state
        val prompted = reducer.reduce(
            edited,
            AutomationsFeature.Action.EditorFieldChanged(AutomationsFeature.EditorField.Prompt, "Check again"),
        ).state
        val input = requireNotNull(captureUpdate(prompted, this) { spaced })
        assertNull(input.name)
        assertEquals("Check again", input.action?.prompt)
    }

    @Test fun newDraftRejectsTargetMissingFromLoadedSessions() {
        val draft = reducer.reduce(initial, AutomationsFeature.Action.NewTapped).state
        val invalid = draft.copy(editor = draft.editor?.copy(targetSessionID = "ses_missing"))
        val saved = reducer.reduce(invalid, AutomationsFeature.Action.SaveTapped).state
        assertNull(saved.activeSaveAttempt)
        assertTrue(saved.editor?.error != null)
    }

    @Test fun retargetedHiddenSessionIsRejectedButOriginalCanRemain() {
        val edited = reducer.reduce(initial, AutomationsFeature.Action.EditTapped(info.id)).state
        val originalEditor = requireNotNull(edited.editor)
        assertTrue(automationTargetIsValid(initial.copy(sessions = emptyList()), originalEditor))
        val retargeted = originalEditor.copy(targetSessionID = "ses_2")
        val state = edited.copy(sessions = emptyList(), editor = retargeted)
        assertTrue(!automationTargetIsValid(state, retargeted))
        val saved = reducer.reduce(state, AutomationsFeature.Action.SaveTapped).state
        assertNull(saved.activeSaveAttempt)
        assertTrue(saved.editor?.error != null)
    }

    @Test fun slowAutomationReadIsNotCancelledByTheNextPoll() = runTest {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val client = OpenCodeClient.testValue.copy(
            automations = { _, _, _ ->
                calls += 1
                gate.await()
                listOf(info.copy(running = true))
            },
        )
        val store = TestStore(initial.copy(automations = listOf(info.copy(running = true))), reducer, this) {
            this[OpenCodeClient] = client
        }
        store.exhaustive = false
        store.send(AutomationsFeature.Action.Poll)
        testScheduler.advanceTimeBy(6_000)
        gate.complete(Unit)
        store.receive({ it is AutomationsFeature.Action.AutomationsLoaded && it.result.isSuccess })
        assertEquals(1, calls)
        store.skipInFlightEffects()
    }

    @Test fun missingOrReadOnlyOriginalCannotBeSaved() {
        val edited = reducer.reduce(initial, AutomationsFeature.Action.EditTapped(info.id)).state
        val missing = reducer.reduce(
            edited.copy(automations = emptyList()),
            AutomationsFeature.Action.SaveTapped,
        ).state
        assertNull(missing.activeSaveAttempt)
        assertTrue(missing.editor?.error != null)
        assertTrue(!automationTargetIsValid(missing, requireNotNull(missing.editor)))

        val readOnly = info.copy(status = "unknown")
        val readOnlyState = edited.copy(automations = listOf(readOnly))
        val rejected = reducer.reduce(readOnlyState, AutomationsFeature.Action.SaveTapped).state
        assertNull(rejected.activeSaveAttempt)
        assertTrue(rejected.editor?.error != null)
        assertTrue(!automationTargetIsValid(rejected, requireNotNull(rejected.editor)))
    }

    @Test fun nonAmbiguousFailuresScheduleAnotherAutomationRead() {
        val mutationStarted = initial.copy(busyID = info.id, activeMutationAttempt = 1)
        val mutationFailed = reducer.reduce(
            mutationStarted,
            AutomationsFeature.Action.MutationFinished(
                info.id,
                AutomationsFeature.Mutation.Pause,
                Result.failure(OpenCodeClientError("bad request", statusCode = 400)),
                attempt = 1,
            ),
        )
        assertTrue(mutationFailed.effect is Effect.Cancellable<*>)

        val edited = reducer.reduce(initial, AutomationsFeature.Action.EditTapped(info.id)).state
        val saveStarted = edited.copy(
            activeSaveAttempt = 1,
            editor = edited.editor?.copy(isSaving = true),
        )
        val saveFailed = reducer.reduce(
            saveStarted,
            AutomationsFeature.Action.SaveFinished(
                Result.failure(OpenCodeClientError("bad request", statusCode = 400)),
                attempt = 1,
            ),
        )
        assertTrue(saveFailed.effect is Effect.Cancellable<*>)
    }

    @Test fun automationReadsDoNotCancelEachOther() {
        val reduced = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            reducer.reduce(initial, AutomationsFeature.Action.Poll)
        }
        val read = reduced.effect as Effect.Cancellable<*>
        assertTrue(!read.cancelInFlight)
    }

    @Test fun disablingExperimentalAutomationsKeepsPendingReview() = runTest {
        val shared = SettingsTestShared()
        shared.set(AutomationsExperimentalKey, true)
        val pending = AutomationsFeature.State(
            server = server,
            automations = listOf(info),
            uncertainOperation = AutomationsFeature.UncertainOperation(token = 1, reconciling = false, reconciled = true),
        )
        val store = TestStore(
            SettingsFeature.State(
                server = server,
                path = listOf(SettingsPage.Automations),
                automations = pending,
            ),
            SettingsFeature(),
            this,
        ) { this[SharedStore] = shared.store }
        store.send(SettingsFeature.Action.AutomationsExperimentalChanged(false))
        assertTrue(shared.get(AutomationsExperimentalKey))
        assertEquals(pending, store.state.automations)
        assertEquals(listOf(SettingsPage.Automations), store.state.path)
        store.finish()
    }

    private suspend fun captureUpdate(
        state: AutomationsFeature.State,
        scope: CoroutineScope,
        update: (OpenCodeAutomationUpdateInput) -> OpenCodeAutomation,
    ): OpenCodeAutomationUpdateInput? {
        var captured: OpenCodeAutomationUpdateInput? = null
        val client = OpenCodeClient.testValue.copy(
            updateAutomation = { _, _, input ->
                captured = input
                update(input)
            },
            automations = { _, _, _ -> emptyList() },
        )
        val store = TestStore(state, reducer, scope) { this[OpenCodeClient] = client }
        store.exhaustive = false
        store.send(AutomationsFeature.Action.SaveTapped)
        store.skipReceivedActions()
        store.skipInFlightEffects()
        return captured
    }
}
