package ai.opencode.feature.drawer

import ai.opencode.core.store.Effect
import ai.opencode.core.store.PresentationAction
import ai.opencode.feature.settings.AutomationsFeature
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.feature.settings.SettingsFeature.SettingsDelegate
import ai.opencode.feature.settings.SettingsPage
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeHomeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeFeatureSettingsAutomationTests {
    private val server = OpenCodeServer(url = "http://primary.test", username = "opencode", password = "a")
    private val other = OpenCodeServer(url = "http://other.test", username = "opencode", password = "b")

    private val snapshot = OpenCodeHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet())

    private fun pendingHome(server: OpenCodeServer): HomeFeature.State {
        val settings = SettingsFeature.State(
            server = server,
            automations = AutomationsFeature.State(
                server = server,
                uncertainOperation = AutomationsFeature.UncertainOperation(token = 1),
            ),
        )
        return HomeFeature.State(server, snapshot).copy(settings = settings)
    }

    private fun stateWithPendingAutomation(): HomeFeature.State = pendingHome(server)

    @Test fun pendingAutomationBlocksSwitchingServersFromSettings() {
        val state = stateWithPendingAutomation()
        val reduced = HomeFeature().reduceSettingsScreen(
            state,
            PresentationAction.Presented(
                SettingsFeature.Action.Delegate(SettingsDelegate.SwitchServer(other)),
            ),
        )
        assertEquals(state, reduced.state)
        assertTrue(reduced.effect is Effect.None)
    }

    @Test fun pendingAutomationBlocksClosingSettingsFromADelegate() {
        val state = stateWithPendingAutomation()
        val reduced = HomeFeature().reduceSettingsScreen(
            state,
            PresentationAction.Presented(SettingsFeature.Action.Delegate(SettingsDelegate.Close)),
        )
        assertEquals(state, reduced.state)
        assertTrue(reduced.effect is Effect.None)
    }

    @Test fun pendingAutomationBlocksServerManagementDelegates() {
        val state = stateWithPendingAutomation()
        val delegates = listOf<SettingsDelegate>(
            SettingsDelegate.EditServer(other),
            SettingsDelegate.RenameServer(other, "New name"),
            SettingsDelegate.RemoveServer(other),
            SettingsDelegate.PairServer,
            SettingsDelegate.AddServer,
        )
        for (delegate in delegates) {
            val reduced = HomeFeature().reduceSettingsScreen(
                state,
                PresentationAction.Presented(SettingsFeature.Action.Delegate(delegate)),
            )
            assertEquals(state, reduced.state)
            assertTrue(reduced.effect is Effect.None)
        }
    }

    @Test fun pendingAutomationBlocksDirectWhatsNewExit() {
        val state = stateWithPendingAutomation()
        val reduced = HomeFeature().tryWhatsNew(WhatsNewEntry.Destination.NewSession, "entry", state)
        assertEquals(state, reduced.state)
        assertTrue(reduced.effect is Effect.None)
    }

    @Test fun pendingAutomationBlocksQueuedSessionNavigation() {
        val state = stateWithPendingAutomation()
        val actions = listOf(
            HomeFeature.Action.SessionTapped("ses_1"),
            HomeFeature.Action.NewSessionTapped,
            HomeFeature.Action.NewSessionInProjectTapped("directory"),
            HomeFeature.Action.SessionNavigationReady("ses_1"),
        )
        for (action in actions) {
            val reduced = HomeFeature().reduce(state, action)
            assertEquals(state, reduced.state)
            assertTrue(reduced.effect is Effect.None)
        }
    }

    @Test fun pendingAutomationIgnoresSamePersistenceIdAddressFailover() {
        val original = server.copy(alternateURLs = listOf("http://alternate.test"))
        val alternate = original.at("http://alternate.test")
        assertEquals(original.persistenceID, alternate.persistenceID)
        val state = pendingHome(original)
        val reduced = HomeFeature().reduce(state, HomeFeature.Action.ServerConnected(alternate))
        assertEquals(state, reduced.state)
    }

    @Test fun retainingSettingsRebasesAutomationsToTheNewServer() {
        val settings = SettingsFeature.State(
            server = server,
            path = listOf(SettingsPage.Automations),
            automations = AutomationsFeature.State(server = server),
        )
        val previous = HomeFeature.State(server, snapshot).copy(settings = settings)
        val kept = HomeFeature.State(other, snapshot).keepingSettings(previous)
        assertEquals(other, kept.settings?.server)
        assertEquals(other, kept.settings?.automations?.server)
        assertTrue(kept.settings?.automations?.navigationRevision != settings.automations?.navigationRevision)
    }

    @Test fun anOrdinaryServerSwitchIsStillForwarded() {
        val state = stateWithPendingAutomation().copy(settings = null)
        val reduced = HomeFeature().reduceSettingsScreen(
            state,
            PresentationAction.Presented(
                SettingsFeature.Action.Delegate(SettingsDelegate.SwitchServer(other)),
            ),
        )
        assertTrue(reduced.effect is Effect.SendAction)
    }
}
