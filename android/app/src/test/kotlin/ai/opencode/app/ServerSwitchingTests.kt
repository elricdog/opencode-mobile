package ai.opencode.app

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.dependencies.withDependencies
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.Effect
import ai.opencode.core.store.PresentationAction
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.drawer.HomeFeature
import ai.opencode.feature.system.NotificationDestination
import ai.opencode.feature.system.SessionDirectory
import ai.opencode.feature.system.SystemAction
import ai.opencode.feature.settings.AutomationsFeature
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.server.LocalNetworkPermission
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerLinkClient
import ai.opencode.server.ServerSharedKeys
import ai.opencode.server.model.OpenCodeHomeSnapshot
import ai.opencode.server.model.OpenCodeSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant

/**
 * The `AppFeature` part. A `Shared` here is a reference, so shared values are checked after the
 * step.
 */
class ServerSwitchingTests {
    @get:Rule val isolation = TestIsolationRule()

    private val shared = AppTestShared()
    private lateinit var effects: CoroutineScope
    private val snapshot = emptySnapshot

    private fun TestScope.store(
        state: AppFeature.State,
        dependencies: DependencyValues.Builder.() -> Unit = {},
    ): TestStore<AppFeature.State, AppFeature.Action> {
        effects = detachedScope(coroutineContext)
        return shared.appStore(state, effects, dependencies)
    }

    private fun home(server: OpenCodeServer, snapshot: OpenCodeHomeSnapshot = this.snapshot): HomeFeature.State =
        shared.run { HomeFeature.State(server, snapshot) }

    private fun delegate(action: HomeFeature.DelegateAction) = AppFeature.Action.Home(HomeFeature.Action.Delegate(action))

    private val savedServer get() = shared.run { shared(ServerSharedKeys.savedServer).value }
    private val savedServers get() = shared.run { shared(ServerSharedKeys.savedServers).value }
    private fun save(server: OpenCodeServer?) = shared.run { shared(ServerSharedKeys.savedServer).set(server) }
    private fun saveAll(servers: List<OpenCodeServer>) = shared.run { shared(ServerSharedKeys.savedServers).set(servers) }

    private fun connected(server: OpenCodeServer) = shared.appState().copy(connection = AppFeature.State.Connection.Connected, home = home(server))

    private fun pendingHome(server: OpenCodeServer): HomeFeature.State {
        val settings = SettingsFeature.State(
            server = server,
            automations = AutomationsFeature.State(
                server = server,
                uncertainOperation = AutomationsFeature.UncertainOperation(token = 1),
            ),
        )
        return home(server).copy(settings = settings)
    }

    // MARK: Names

    @Test
    fun renamingInPlaceKeepsHomeAndPersistsTheName() = runTest {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b")
        val state = connected(laptop)
        save(laptop)
        saveAll(listOf(laptop, studio))
        val store = store(state)

        val renamed = laptop.copy(name = "Work Mac")
        store.send(delegate(HomeFeature.DelegateAction.ServerRenamed(laptop, "  Work Mac "))) {
            it.copy(home = it.home?.withServer(renamed))
        }
        assertEquals(renamed, savedServer)
        assertEquals(listOf(renamed, studio), savedServers)
        // Blank goes back to the default name.
        store.send(delegate(HomeFeature.DelegateAction.ServerRenamed(renamed, ""))) {
            it.copy(home = it.home?.withServer(laptop))
        }
        assertEquals(laptop, savedServer)
        assertEquals(listOf(laptop, studio), savedServers)
        // Another saved server renames without touching Home.
        val renamedStudio = studio.copy(name = "Studio")
        store.send(delegate(HomeFeature.DelegateAction.ServerRenamed(studio, "Studio")))
        assertEquals(listOf(laptop, renamedStudio), savedServers)
        store.finish()
    }

    @Test
    fun rePairingKeepsTheSavedNameAndHeaders() = runTest {
        val saved = OpenCodeServer(
            url = "http://10.0.10.26:4196", username = "opencode", password = "1780000000.old",
            name = "Studio", headers = listOf(OpenCodeServer.Header("X-Proxy", "1")),
        )
        val paired = OpenCodeServer(url = saved.url, username = "opencode", password = "1790000000.new")
        saveAll(listOf(saved))
        val state = shared.appState()
        val store = store(state) {
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(redeemPairing = { paired }, health = {}, homeSnapshot = { snapshot })
        }
        store.exhaustive = false
        store.send(AppFeature.Action.PairingCodeScanned("http://10.0.10.26:4196/auth/connect/abc"))
        store.receiveCase<AppFeature.Action.PairingRedeemed> { it.copy(serverName = "Studio", headers = saved.headers) }
        store.receiveCase<AppFeature.Action.HealthResponse>()
        store.receiveCase<AppFeature.Action.HomeResponse>()
        assertEquals(paired.password, savedServer?.password)
        assertEquals("Studio", savedServer?.name)
        assertEquals(listOf("Studio"), savedServers.map { it.name })
        assertEquals(saved.headers, savedServers.firstOrNull()?.headers)
        effects.skipInFlightEffects()
    }

    // MARK: Switching

    @Test
    fun pendingAutomationPinsTheServerDuringASwitch() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b")
        val state = connected(laptop).copy(home = pendingHome(laptop))
        val reduced = AppFeature().switchServer(studio, state)
        assertEquals(state, reduced.state)
        assertTrue(reduced.effect is Effect.None)
    }

    @Test
    fun pendingAutomationBlocksSamePersistenceIdCredentialEdit() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val edited = laptop.copy(password = "new-password")
        val state = connected(laptop).copy(home = pendingHome(laptop))
        val switched = AppFeature().switchServer(edited, state)
        assertEquals(state, switched.state)
        assertTrue(switched.effect is Effect.None)
        val editedState = state.load(laptop).copy(password = "new-password")
        val connected = AppFeature().connect(editedState)
        assertEquals(editedState, connected.state)
        assertTrue(connected.effect is Effect.None)
    }

    @Test
    fun pendingAutomationBlocksRemovalAndPairing() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val state = connected(laptop).copy(home = pendingHome(laptop))
        val removed = serverDeleted(state, laptop)
        assertEquals(state, removed.state)
        assertTrue(removed.effect is Effect.None)
        val paired = AppFeature().pair(state, "http://192.168.1.20:4096/auth/connect/abc", tap = false)
        assertEquals(state, paired.state)
        assertTrue(paired.effect is Effect.None)
    }

    @Test
    fun pendingAutomationSuppressesSystemNavigationEffect() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val session = OpenCodeSession(
            id = "ses_1",
            serverTitle = "Build",
            projectID = "project",
            directory = "/work/repo",
            updatedAt = Instant.EPOCH,
        )
        val state = connected(laptop).copy(home = pendingHome(laptop).copy(sessions = listOf(session)))
        val action = SystemAction(
            serverKey = SessionDirectory.serverKey(laptop.persistenceID),
            destination = SystemAction.Destination.Session(session.id),
        )
        val reduced = AppFeature().routeSystemAction(action, state)
        assertEquals(state, reduced.state)
        assertTrue(reduced.effect is Effect.None)
    }

    @Test
    fun healthResponseDoesNotRememberTargetWhenAutomationBecomesPending() = runTest {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b")
        save(laptop)
        saveAll(listOf(laptop, studio))
        val state = connected(laptop).copy(
            home = pendingHome(laptop).copy(switchingTo = studio),
            connection = AppFeature.State.Connection.Connecting,
            connectionAttempt = AppFeature.ConnectionAttempt(id = 1, server = studio, switchesBack = true),
        )
        val store = store(state)
        store.exhaustive = false
        store.send(AppFeature.Action.HealthResponse(1, Result.success(studio)))
        assertEquals(laptop, store.state.home?.server)
        assertEquals(laptop, savedServer)
        assertEquals(listOf(laptop, studio), savedServers)
        assertNull(store.state.connectionAttempt)
        store.finish()
    }

    @Test
    fun pendingAutomationDoesNotQueueRequestsForAnotherServer() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b")
        save(laptop)
        saveAll(listOf(laptop, studio))
        val state = connected(laptop).copy(home = pendingHome(laptop))
        val destination = NotificationDestination(serverKey = studio.persistenceID, sessionID = "ses_studio")
        val notification = AppFeature().reduce(state, AppFeature.Action.NotificationOpened(destination))
        assertEquals(state, notification.state)
        assertNull(notification.state.pendingNotification)

        val systemAction = SystemAction(
            serverKey = SessionDirectory.serverKey(studio.persistenceID),
            destination = SystemAction.Destination.Session("ses_studio"),
        )
        val system = AppFeature().reduce(state, AppFeature.Action.SystemActionReceived(systemAction))
        assertEquals(state, system.state)
        assertNull(system.state.pendingSystemAction)

        val tapped = AppFeature().reduce(
            state,
            delegate(HomeFeature.DelegateAction.SessionOnServerTapped(studio, "ses_studio")),
        )
        assertEquals(state, tapped.state)
        assertNull(tapped.state.pendingNotification)
    }

    @Test
    fun pendingAutomationRetainsAndDeliversQueuedRequests() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val session = OpenCodeSession(
            id = "ses_1",
            serverTitle = "Build",
            projectID = "project",
            directory = "/work/repo",
            updatedAt = Instant.EPOCH,
        )
        save(laptop)
        saveAll(listOf(laptop))
        val pending = pendingHome(laptop)
        val settings = requireNotNull(pending.settings)
        val automations = requireNotNull(settings.automations).copy(
            uncertainOperation = AutomationsFeature.UncertainOperation(token = 1, reconciling = false, reconciled = true),
        )
        val state = connected(laptop).copy(
            home = pending.copy(settings = settings.copy(automations = automations), sessions = listOf(session)),
        )
        val destination = NotificationDestination(serverKey = laptop.persistenceID, sessionID = session.id)
        val notification = AppFeature().reduce(state, AppFeature.Action.NotificationOpened(destination))
        assertEquals(destination, notification.state.pendingNotification)

        val systemAction = SystemAction(
            serverKey = SessionDirectory.serverKey(laptop.persistenceID),
            destination = SystemAction.Destination.Session(session.id),
        )
        val queued = AppFeature().reduce(notification.state, AppFeature.Action.SystemActionReceived(systemAction))
        assertEquals(systemAction, queued.state.pendingSystemAction)

        val reading = queued.state.copy(
            notificationReadAttempt = 1,
            notificationReadDestination = destination,
            systemReadAttempt = 1,
            systemReadSessionID = session.id,
            systemReadAction = systemAction,
        )
        val notificationLoaded = AppFeature().reduce(
            reading,
            AppFeature.Action.NotificationSessionLoaded(destination, Result.success(session), attempt = 1),
        )
        assertEquals(destination, notificationLoaded.state.pendingNotification)
        val systemLoaded = AppFeature().reduce(
            notificationLoaded.state,
            AppFeature.Action.SystemSessionLoaded(systemAction, session.id, Result.success(session), attempt = 1),
        )
        assertEquals(systemAction, systemLoaded.state.pendingSystemAction)

        val acknowledged = AppFeature().reduce(
            systemLoaded.state,
            AppFeature.Action.Home(
                HomeFeature.Action.SettingsScreen(
                    PresentationAction.Presented(
                        SettingsFeature.Action.Automations(AutomationsFeature.Action.AcknowledgeUncertainty),
                    ),
                ),
            ),
        )
        assertNull(acknowledged.state.pendingNotification)
        assertNull(acknowledged.state.pendingSystemAction)
        assertTrue(acknowledged.effect !is Effect.None)
    }

    @Test
    fun lateNotificationReadDoesNotRestoreConsumedOrReplacedRequest() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val session = OpenCodeSession(
            id = "ses_1",
            serverTitle = "Build",
            projectID = "project",
            directory = "/work/repo",
            updatedAt = Instant.EPOCH,
        )
        save(laptop)
        saveAll(listOf(laptop))
        val destination = NotificationDestination(serverKey = laptop.persistenceID, sessionID = session.id)
        val base = connected(laptop).copy(home = pendingHome(laptop))
        val consumed = base.copy(notificationReadAttempt = 1)
        val late = AppFeature().reduce(
            consumed,
            AppFeature.Action.NotificationSessionLoaded(destination, Result.success(session), attempt = 1),
        )
        assertEquals(consumed, late.state)
        assertNull(late.state.pendingNotification)

        val replaced = base.copy(pendingNotification = destination, notificationReadAttempt = 2)
        val stale = AppFeature().reduce(
            replaced,
            AppFeature.Action.NotificationSessionLoaded(destination, Result.success(session), attempt = 1),
        )
        assertEquals(replaced, stale.state)
        assertEquals(destination, stale.state.pendingNotification)

        val other = destination.copy(sessionID = "ses_2")
        val changed = base.copy(
            pendingNotification = other,
            notificationReadAttempt = 1,
            notificationReadDestination = destination,
        )
        val completed = AppFeature().reduce(
            changed,
            AppFeature.Action.NotificationSessionLoaded(destination, Result.success(session), attempt = 1),
        )
        assertEquals(other, completed.state.pendingNotification)
        assertNull(completed.state.notificationReadDestination)
    }

    @Test
    fun lateSystemReadDoesNotRestoreConsumedOrReplacedRequest() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val session = OpenCodeSession(
            id = "ses_1",
            serverTitle = "Build",
            projectID = "project",
            directory = "/work/repo",
            updatedAt = Instant.EPOCH,
        )
        save(laptop)
        saveAll(listOf(laptop))
        val action = SystemAction(
            serverKey = SessionDirectory.serverKey(laptop.persistenceID),
            destination = SystemAction.Destination.Session(session.id),
        )
        val base = connected(laptop).copy(home = pendingHome(laptop))
        val consumed = base.copy(systemReadAttempt = 1)
        val late = AppFeature().reduce(
            consumed,
            AppFeature.Action.SystemSessionLoaded(action, session.id, Result.success(session), attempt = 1),
        )
        assertEquals(consumed, late.state)
        assertNull(late.state.pendingSystemAction)

        val replaced = base.copy(pendingSystemAction = action, systemReadAttempt = 2)
        val stale = AppFeature().reduce(
            replaced,
            AppFeature.Action.SystemSessionLoaded(action, session.id, Result.success(session), attempt = 1),
        )
        assertEquals(replaced, stale.state)
        assertEquals(action, stale.state.pendingSystemAction)
    }

    @Test
    fun systemResponseWithoutHomeClearsItsReadMarker() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val session = OpenCodeSession(
            id = "ses_1",
            serverTitle = "Build",
            projectID = "project",
            directory = "/work/repo",
            updatedAt = Instant.EPOCH,
        )
        val action = SystemAction(
            serverKey = SessionDirectory.serverKey(laptop.persistenceID),
            destination = SystemAction.Destination.Session(session.id),
        )
        val state = connected(laptop).copy(
            home = null,
            pendingSystemAction = action,
            systemReadAttempt = 1,
            systemReadSessionID = session.id,
            systemReadAction = action,
        )
        val reduced = AppFeature().reduce(
            state,
            AppFeature.Action.SystemSessionLoaded(action, session.id, Result.success(session), attempt = 1),
        )
        assertEquals(state.copy(systemReadSessionID = null, systemReadAction = null), reduced.state)
    }

    @Test
    fun repeatedSystemRouteReusesActiveSessionRead() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val session = OpenCodeSession(
            id = "ses_1",
            serverTitle = "Build",
            projectID = "project",
            directory = "/work/repo",
            updatedAt = Instant.EPOCH,
        )
        save(laptop)
        saveAll(listOf(laptop))
        val action = SystemAction(
            serverKey = SessionDirectory.serverKey(laptop.persistenceID),
            destination = SystemAction.Destination.Session(session.id),
        )
        val state = connected(laptop).copy(pendingSystemAction = action)
        val first = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            AppFeature().routeSystemAction(action, state)
        }
        val repeated = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            AppFeature().routeSystemAction(action, first.state)
        }
        assertEquals(1, first.state.systemReadAttempt)
        assertEquals(session.id, first.state.systemReadSessionID)
        assertEquals(first.state, repeated.state)
        assertEquals(1, repeated.state.systemReadAttempt)
        assertTrue(repeated.effect is Effect.None)
    }

    @Test
    fun repeatedNotificationReadReusesActiveDestination() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val destination = NotificationDestination(serverKey = laptop.persistenceID, sessionID = "ses_1")
        save(laptop)
        saveAll(listOf(laptop))
        val state = connected(laptop)
        val first = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            AppFeature().reduce(state, AppFeature.Action.NotificationOpened(destination))
        }
        val repeated = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            AppFeature().reduce(first.state, AppFeature.Action.NotificationOpened(destination))
        }
        assertEquals(1, first.state.notificationReadAttempt)
        assertEquals(destination, first.state.notificationReadDestination)
        assertEquals(first.state, repeated.state)
        assertEquals(1, repeated.state.notificationReadAttempt)
        assertTrue(repeated.effect is Effect.None)
    }

    @Test
    fun changingSystemRequestDuringSwitchInvalidatesSameSessionReadOnOtherServer() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b")
        val sessionID = "ses_1"
        save(laptop)
        saveAll(listOf(laptop, studio))
        val actionA = SystemAction(
            serverKey = SessionDirectory.serverKey(laptop.persistenceID),
            destination = SystemAction.Destination.Session(sessionID),
        )
        val actionB = SystemAction(
            serverKey = SessionDirectory.serverKey(studio.persistenceID),
            destination = SystemAction.Destination.Session(sessionID),
        )
        val state = connected(laptop).copy(
            home = home(laptop).copy(switchingTo = studio),
            connection = AppFeature.State.Connection.Connecting,
            connectionAttempt = AppFeature.ConnectionAttempt(id = 1, server = studio, switchesBack = true),
            pendingSystemAction = actionA,
            systemReadAttempt = 1,
            systemReadSessionID = sessionID,
            systemReadAction = actionA,
        )
        val invalidated = AppFeature().reduce(state, AppFeature.Action.SystemActionReceived(actionB))
        assertEquals(actionB, invalidated.state.pendingSystemAction)
        assertNull(invalidated.state.systemReadSessionID)
        assertNull(invalidated.state.systemReadAction)

        val ready = invalidated.state.copy(
            home = home(studio),
            connection = AppFeature.State.Connection.Connected,
            connectionAttempt = null,
        )
        val routed = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            AppFeature().routeSystemAction(actionB, ready)
        }
        assertEquals(2, routed.state.systemReadAttempt)
        assertEquals(sessionID, routed.state.systemReadSessionID)
        assertEquals(actionB, routed.state.systemReadAction)
    }

    @Test
    fun connectingInvalidatesPreservedReads() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b")
        val session = OpenCodeSession(
            id = "ses_1",
            serverTitle = "Build",
            projectID = "project",
            directory = "/work/repo",
            updatedAt = Instant.EPOCH,
        )
        val destination = NotificationDestination(serverKey = laptop.persistenceID, sessionID = session.id)
        val action = SystemAction(
            serverKey = SessionDirectory.serverKey(studio.persistenceID),
            destination = SystemAction.Destination.Session(session.id),
        )
        save(laptop)
        saveAll(listOf(laptop, studio))
        val state = connected(laptop).copy(
            pendingNotification = destination,
            notificationReadAttempt = 1,
            notificationReadDestination = destination,
            pendingSystemAction = action,
            systemReadAttempt = 1,
            systemReadSessionID = session.id,
            systemReadAction = action,
        )
        val connected = withDependencies({
            this[ServerLinkClient] = ServerLinkClient.testValue
            this[LocalNetworkPermission] = LocalNetworkPermission(isGranted = { true }, openSettings = {})
        }) {
            AppFeature().connect(state.load(studio), preservingPending = true)
        }
        assertEquals(destination, connected.state.pendingNotification)
        assertEquals(action, connected.state.pendingSystemAction)
        assertNull(connected.state.notificationReadDestination)
        assertNull(connected.state.systemReadSessionID)
        assertNull(connected.state.systemReadAction)

        val lateNotification = AppFeature().reduce(
            connected.state,
            AppFeature.Action.NotificationSessionLoaded(destination, Result.success(session), attempt = 1),
        )
        assertEquals(connected.state, lateNotification.state)
        val lateSystem = AppFeature().reduce(
            connected.state,
            AppFeature.Action.SystemSessionLoaded(action, session.id, Result.success(session), attempt = 1),
        )
        assertEquals(connected.state, lateSystem.state)
    }

    @Test
    fun switchBackRestartsPreservedReads() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b")
        val session = OpenCodeSession(
            id = "ses_1",
            serverTitle = "Build",
            projectID = "project",
            directory = "/work/repo",
            updatedAt = Instant.EPOCH,
        )
        save(laptop)
        saveAll(listOf(laptop, studio))
        val destination = NotificationDestination(serverKey = laptop.persistenceID, sessionID = session.id)
        val action = SystemAction(
            serverKey = SessionDirectory.serverKey(laptop.persistenceID),
            destination = SystemAction.Destination.Session(session.id),
        )
        val state = connected(laptop).copy(
            home = home(laptop).copy(switchingTo = studio),
            connection = AppFeature.State.Connection.Connecting,
            connectionAttempt = AppFeature.ConnectionAttempt(id = 1, server = studio, switchesBack = true),
            pendingNotification = destination,
            notificationReadAttempt = 1,
            notificationReadDestination = destination,
            pendingSystemAction = action,
            systemReadAttempt = 1,
            systemReadSessionID = session.id,
            systemReadAction = action,
        )
        val reduced = withDependencies({ this[OpenCodeClient] = OpenCodeClient.testValue }) {
            AppFeature().reduce(state, AppFeature.Action.ServerSwitchTimedOut(1))
        }
        assertEquals(destination, reduced.state.pendingNotification)
        assertEquals(action, reduced.state.pendingSystemAction)
        assertEquals(2, reduced.state.notificationReadAttempt)
        assertEquals(destination, reduced.state.notificationReadDestination)
        assertEquals(2, reduced.state.systemReadAttempt)
        assertEquals(session.id, reduced.state.systemReadSessionID)
        assertTrue(reduced.effect !is Effect.None)
    }

    @Test
    fun switchBackDeliversPreservedRequestForOriginalServer() {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b")
        val session = OpenCodeSession(
            id = "ses_1",
            serverTitle = "Build",
            projectID = "project",
            directory = "/work/repo",
            updatedAt = Instant.EPOCH,
        )
        save(laptop)
        saveAll(listOf(laptop, studio))
        val action = SystemAction(
            serverKey = SessionDirectory.serverKey(laptop.persistenceID),
            destination = SystemAction.Destination.Session(session.id),
        )
        val state = connected(laptop).copy(
            home = home(laptop).copy(switchingTo = studio, sessions = listOf(session)),
            connection = AppFeature.State.Connection.Connecting,
            connectionAttempt = AppFeature.ConnectionAttempt(id = 1, server = studio, switchesBack = true),
            pendingSystemAction = action,
        )
        val reduced = AppFeature().reduce(state, AppFeature.Action.ServerSwitchTimedOut(1))
        assertNull(reduced.state.home?.switchingTo)
        assertNull(reduced.state.pendingSystemAction)
        assertTrue(reduced.effect !is Effect.None)
    }

    @Test
    fun homeResponseAbortsSwitchWhenAutomationBecomesPending() = runTest {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b")
        val state = connected(laptop).copy(
            home = pendingHome(laptop).copy(switchingTo = studio),
            connection = AppFeature.State.Connection.LoadingHome(studio),
            connectionAttempt = AppFeature.ConnectionAttempt(id = 1, server = studio, switchesBack = true),
        )
        val store = store(state)
        store.exhaustive = false
        store.send(AppFeature.Action.HomeResponse(1, Result.success(snapshot)))
        assertEquals(laptop, store.state.home?.server)
        assertNull(store.state.home?.switchingTo)
        assertNull(store.state.connectionAttempt)
        assertEquals(1L, store.state.home?.settings?.automations?.uncertainOperation?.token)
        assertEquals(AppFeature.State.Connection.Connected, store.state.connection)
        store.finish()
    }

    @Test
    fun aSwitchFromSettingsStaysInSettings() = runTest {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b", name = "Studio")
        val state = shared.appState().copy(
            connection = AppFeature.State.Connection.Connected,
            home = shared.run { home(laptop).showingSettings() },
        )
        saveAll(listOf(laptop, studio))
        val store = store(state) {
            this[Clock] = TestClock()
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(health = {}, homeSnapshot = { snapshot }, archivedSessions = { _, _, _ -> emptyList() })
        }
        store.exhaustive = false
        store.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(studio))) { it.copy(home = it.home?.copy(switchingTo = studio)) }
        assertEquals("Settings stays up while the switch connects", true, store.state.home?.isSettingsShown)
        store.receiveCase<AppFeature.Action.HealthResponse>()
        store.receiveCase<AppFeature.Action.HomeResponse>()
        assertEquals(studio.persistenceID, store.state.home?.server?.persistenceID)
        assertNull(store.state.home?.switchingTo)
        assertEquals("and on the new server's Home", true, store.state.home?.isSettingsShown)
        effects.skipInFlightEffects()
    }

    @Test
    fun editingFromTheDrawerOpensTheFormOverHome() = runTest {
        val studio = OpenCodeServer(
            url = "https://studio.example", username = "opencode", password = "b",
            name = "Studio", headers = listOf(OpenCodeServer.Header("CF-Access-Client-Id", "id")),
        )
        val state = connected(studio)
        saveAll(listOf(studio))
        val store = store(state)

        store.send(delegate(HomeFeature.DelegateAction.EditServerRequested(studio))) {
            it.copy(
                editingSavedServer = studio,
                isEditingServer = true,
                serverURL = studio.url,
                password = studio.password,
                serverName = "Studio",
                headers = studio.headers,
            )
        }
        assertEquals(studio, store.state.server)
        // Cancelling leaves Home and its connection as they were.
        store.send(AppFeature.Action.CancelEditingTapped) { it.copy(isEditingServer = false, editingSavedServer = null) }
        assertEquals(AppFeature.State.Connection.Connected, store.state.connection)
        store.finish()
    }

    @Test
    fun editingTheServerInUseToANewAddressReconnectsInsteadOfKeepingItsHome() = runTest {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        saveAll(listOf(laptop))
        // The server in use, open in its form with a new port: a new persistence ID, but still the server in use.
        val state = connected(laptop).copy(editingSavedServer = laptop, isEditingServer = true).load(laptop)
            .copy(serverURL = "http://192.168.1.20:4097")
        val store = store(state) { this[OpenCodeClient] = OpenCodeClient.testValue.copy(health = { throw OpenCodeClientError("Offline") }) }
        store.exhaustive = false
        store.send(AppFeature.Action.ConnectButtonTapped)
        assertNull("The stale Home ends; the edited address connects afresh", store.state.home)
        assertEquals(AppFeature.State.Connection.Connecting, store.state.connection)
        store.receiveCase<AppFeature.Action.HealthResponse>()
        effects.skipInFlightEffects()
    }

    @Test
    fun cancellingAFailedNewServerKeepsTheServerInUse() = runTest {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        save(laptop)
        saveAll(listOf(laptop))
        val state = connected(laptop).copy(isEditingServer = true, serverURL = "http://10.0.0.9:9", password = "")
        val store = store(state) { this[OpenCodeClient] = OpenCodeClient.testValue.copy(health = { throw OpenCodeClientError("Offline") }) }
        store.exhaustive = false
        store.send(AppFeature.Action.ConnectButtonTapped)
        store.receiveCase<AppFeature.Action.HealthResponse>()
        assertNotNull("The form shows the error", store.state.errorMessage)
        assertEquals("over the Home it kept", laptop, store.state.home?.server)
        assertNull(store.state.home?.switchingTo)
        store.send(AppFeature.Action.CancelEditingTapped)
        assertEquals(laptop, store.state.home?.server)
        assertEquals(AppFeature.State.Connection.Connected, store.state.connection)
        assertEquals(laptop, savedServer)
        // Cancelling before the attempt ends turns back to the server in use.
        store.send(delegate(HomeFeature.DelegateAction.AddServerRequested))
        store.send(AppFeature.Action.ServerURLChanged("http://10.0.0.9:9"))
        store.send(AppFeature.Action.ConnectButtonTapped)
        store.send(AppFeature.Action.CancelEditingTapped)
        assertEquals(laptop, store.state.home?.server)
        assertNull(store.state.home?.switchingTo)
        assertNull(store.state.connectionAttempt)
        assertEquals(AppFeature.State.Connection.Connected, store.state.connection)
        effects.skipInFlightEffects()
    }

    @Test
    fun aServerFormFromSettingsOpensOverIt() = runTest {
        // Settings is an overlay on Home, not a sheet: the form presents over it, and Cancel returns to the server page.
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val state = shared.appState().copy(
            connection = AppFeature.State.Connection.Connected,
            home = shared.run { home(laptop).showingSettings() },
        )
        saveAll(listOf(laptop))
        val store = store(state)
        store.exhaustive = false
        store.send(delegate(HomeFeature.DelegateAction.EditServerRequested(laptop)))
        assertTrue(store.state.isEditingServer)
        assertEquals("Settings stays beneath the form", true, store.state.home?.isSettingsShown)
        store.send(delegate(HomeFeature.DelegateAction.PairServerRequested))
        assertTrue(store.state.isScanningPairingCode)
        assertEquals(true, store.state.home?.isSettingsShown)
        effects.skipInFlightEffects()
    }

    @Test
    fun addingFromTheDrawerOpensTheFormOrScannerOverHome() = runTest {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        saveAll(listOf(laptop))
        val state = connected(laptop).load(laptop)
        val store = store(state)

        store.send(delegate(HomeFeature.DelegateAction.PairServerRequested)) { it.copy(isScanningPairingCode = true) }
        store.send(AppFeature.Action.ScannerDismissed) { it.copy(isScanningPairingCode = false) }
        store.send(delegate(HomeFeature.DelegateAction.AddServerRequested)) {
            it.copy(isEditingServer = true, serverURL = "", password = "")
        }
        assertEquals(AppFeature.State.Connection.Connected, store.state.connection)
        assertNotNull(store.state.home)
        store.finish()
    }

    @Test
    fun removingFromTheDrawerForgetsAnotherServerAndLeavesHomeForTheOneInUse() = runTest {
        val laptop = OpenCodeServer(url = "http://192.168.1.20:4096", username = "opencode", password = "a")
        val studio = OpenCodeServer(url = "http://10.0.0.4:4096", username = "opencode", password = "b")
        val state = connected(laptop)
        saveAll(listOf(laptop, studio))
        val store = store(state)
        store.exhaustive = false

        store.send(delegate(HomeFeature.DelegateAction.ServerRemovalConfirmed(studio)))
        assertEquals(listOf(laptop), savedServers)
        assertEquals(laptop, store.state.home?.server)

        store.send(delegate(HomeFeature.DelegateAction.ServerRemovalConfirmed(laptop)))
        assertTrue(savedServers.isEmpty())
        assertNull(savedServer)
        assertNull(store.state.home)
        assertEquals(AppFeature.State.Connection.Picking, store.state.connection)
        assertTrue(store.state.showsResonance)
        effects.skipInFlightEffects()
    }

    // MARK: Headers

    @Test
    fun theFormDropsBlankHeaderRowsAndNamesAnInvalidOne() {
        var state = shared.appState().copy(
            serverURL = "https://studio.example",
            headers = listOf(OpenCodeServer.Header(" X-Proxy ", " 1 "), OpenCodeServer.Header("", "")),
        )
        assertEquals(listOf(OpenCodeServer.Header("X-Proxy", "1")), state.server.headers)
        assertNull(state.headerProblem)

        state = state.copy(headers = state.headers + OpenCodeServer.Header("Bad Name", "x"))
        assertEquals("“Bad Name” isn’t a valid header name", state.headerProblem)

        state = state.copy(headers = listOf(OpenCodeServer.Header("X-Proxy", "a\nInjected: b")))
        assertEquals("The value of X-Proxy can’t contain a line break", state.headerProblem)
    }
}
