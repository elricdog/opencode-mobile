package ai.opencode.feature.session

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.ImmediateClock
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.files.ComposerFileStaging
import ai.opencode.core.files.ComposerStagedFile
import ai.opencode.core.files.PhoneFolderGrant
import ai.opencode.core.store.PresentationAction
import ai.opencode.feature.composer.PromptOutbox
import ai.opencode.feature.composer.UndeliveredPrompts
import ai.opencode.feature.media.AgentFileShareClient
import ai.opencode.feature.media.WorkspaceHtmlDocument
import ai.opencode.feature.media.WorkspaceResourceSource
import ai.opencode.feature.session.FolderBrowserFeature.Listing
import ai.opencode.feature.session.FolderBrowserFeature.Route
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.session.SessionTestSupport.Harness
import ai.opencode.feature.session.SessionTestSupport.LockIsolated
import ai.opencode.feature.session.SessionTestSupport.append
import ai.opencode.feature.session.SessionTestSupport.increment
import ai.opencode.feature.session.SessionTestSupport.receive
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.feature.session.SessionTestSupport.testServer
import ai.opencode.feature.session.SessionTestSupport.testSession
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeDirectoryListing
import ai.opencode.server.model.OpenCodeOutgoingAttachment
import ai.opencode.server.model.OpenCodePendingRequests
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeProjectIcon
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeTranscriptItem
import android.app.Activity
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * A new session's project: the recent projects above the composer, the Project sheet, and folders
 * browsed on the server.
 */
class NewSessionDraftTests {
    private val server = OpenCodeServer(url = "http://localhost:9", username = "", password = "")
    private val projects = (1..7).map { OpenCodeProject(id = "p$it", name = "project-$it", directory = "/srv/code/project-$it") }
    private val start = Route(path = null)

    private fun Harness.draft(project: OpenCodeProject? = null, text: String = ""): SessionFeature.State = state {
        SessionFeature.State.draft(server = server, draftProject = project ?: projects[0], projects = projects).withDraft(text)
    }.also { it.agentSelection.isEnabled.set(false) }

    /** Failed at the end of the test. */
    private val issues = LockIsolated(listOf<String>())

    private fun draftTest(block: suspend kotlinx.coroutines.CoroutineScope.(Harness) -> Unit) = sessionTest { h ->
        block(h)
        assertEquals(emptyList<String>(), issues.value)
    }

    /** Nothing in these tests may create a session or send a prompt. */
    private fun DependencyValues.Builder.noSends() {
        this[OpenCodeClient] = this[OpenCodeClient].copy(
            createSession = { _, _, _ ->
                issues.append("Choosing a project must not create a session")
                throw OpenCodeClientError(message = "Unexpected")
            },
            sendPrompt = { _, _, _, _, _, _, _ -> issues.append("Choosing a project must not send") },
        )
    }

    private fun listing(directory: String, folders: List<String>) = OpenCodeDirectoryListing(directory = directory, folders = folders)

    private fun folderAction(action: FolderBrowserFeature.Action): Action = Action.FolderBrowser(PresentationAction.Presented(action))

    private fun SessionFeature.State.updateFolderBrowser(transform: (FolderBrowserFeature.State) -> FolderBrowserFeature.State) =
        copy(folderBrowser = folderBrowser?.let(transform))

    private val listed: (Action) -> Boolean = {
        it is Action.FolderBrowser && (it.action as? PresentationAction.Presented)?.action is FolderBrowserFeature.Action.Listed
    }

    // region Recent projects

    @Test fun visibleProjectSlotsSurviveRecencyRefreshesAndRepeatedPicks() = draftTest { h ->
        var order = DraftProjectOrder()
        val identity = h.draft().taskIdentity
        order = order.update(projects.take(5), chosen = projects[0], identity = identity)
        val original = order.projects.map { it.directory }
        order = order.update(projects.take(5).reversed(), chosen = projects[3], identity = identity)
        assertEquals(original, order.projects.map { it.directory })

        // A folder outside the five replaces only the last slot, rather than
        // pushing four visible rows down. Selecting a retained row keeps it there.
        order = order.update(listOf(projects[6]) + projects.take(4), chosen = projects[6], identity = identity)
        assertEquals(listOf("p1", "p2", "p3", "p4", "p7"), order.projects.map { it.id })
        order = order.update(projects.take(5), chosen = projects[1], identity = identity)
        assertEquals(listOf("p1", "p2", "p3", "p4", "p7"), order.projects.map { it.id })
        order = order.update(projects.take(5), chosen = projects[4], identity = identity)
        assertEquals(listOf("p1", "p2", "p3", "p4", "p5"), order.projects.map { it.id })
    }

    @Test fun visibleProjectSlotsUseDirectoryIdentityAndFillAnInitiallyEmptyDraft() = draftTest { h ->
        var order = DraftProjectOrder()
        val identity = h.draft().taskIdentity
        order = order.update(emptyList(), chosen = null, identity = identity)
        order = order.update(emptyList(), chosen = projects[0], identity = identity)
        order = order.update(projects.take(5), chosen = projects[0], identity = identity)
        val renamed = OpenCodeProject(id = "new-id", name = "Renamed", directory = projects[2].directory)
        order = order.update(listOf(renamed) + projects, chosen = renamed, identity = identity)
        assertEquals(5, order.projects.size)
        assertEquals(renamed, order.projects[2])
    }

    /**
     * The Project sheet lists a folder once even when the server has it
     * under two projects.
     */
    @Test fun projectSheetListsEachFolderOnce() = draftTest { h ->
        val root = OpenCodeProject(id = "global", name = "/", directory = "/")
        val rootAgain = OpenCodeProject(id = "root-git", name = "/", directory = "/")
        val copy = OpenCodeProject(id = "p1-again", name = "project-1", directory = projects[0].directory)
        var state = h.draft().copy(projects = listOf(root, projects[0], rootAgain, copy, projects[1]))
        assertEquals(listOf("global", "p1", "p2"), state.filteredProjects.map { it.id })
        state = state.copy(projectFilter = "project")
        assertEquals(listOf("p1", "p2"), state.filteredProjects.map { it.id })
    }

    @Test fun aServerChangeDropsEveryPreviousProjectSlot() = draftTest { h ->
        val first = h.draft()
        val otherServer = OpenCodeServer(url = "http://localhost:10", username = "", password = "")
        var next = h.state { SessionFeature.State.draft(server = otherServer, draftProject = null, projects = emptyList(), visit = first.visit) }
        assertEquals(first.taskIdentity.visit, next.taskIdentity.visit)
        assertNotEquals(first.taskIdentity, next.taskIdentity)
        var order = DraftProjectOrder()
        order = order.update(first.recentProjects, chosen = first.draftProject, identity = first.taskIdentity)

        // An empty snapshot must clear old folders immediately, even before loading.
        order = order.update(next.recentProjects, chosen = next.draftProject, identity = next.taskIdentity)
        assertTrue(order.projects.isEmpty())
        val folder = OpenCodeProject.folder("/other-server/work", emptyList())
        next = next.copy(projects = listOf(folder), draftProject = folder)
        order = order.update(next.recentProjects, chosen = next.draftProject, identity = next.taskIdentity)
        assertEquals(listOf(folder), order.projects)

        // Switching directly between populated drafts resets all five slots too.
        order = order.update(first.recentProjects, chosen = first.draftProject, identity = first.taskIdentity)
        assertEquals(first.recentProjects, order.projects)
        order = order.update(next.recentProjects, chosen = next.draftProject, identity = next.taskIdentity)
        assertEquals(listOf(folder), order.projects)
    }

    @Test fun phoneFolderGrantKeyRequiresASession() = draftTest { h ->
        val draft = h.draft()
        assertNull(draft.phoneFolderGrantKey)
        val session = OpenCodeSession(
            id = "ses_phone",
            serverTitle = "Phone files",
            projectID = "p1",
            directory = "/srv/code/project-1",
            updatedAt = SessionTestSupport.distantPast,
        )
        val state = draft.copy(session = session)
        assertEquals("${server.persistenceID}|ses_phone", state.phoneFolderGrantKey)
    }

    @Test fun phoneFolderBrowserBindsDelegatesToGrantAndDocument() {
        val grant = PhoneFolderGrant("content://documents/tree/root", "root", "Phone")
        val other = PhoneFolderGrant("content://documents/tree/other", "other", "Other")
        val entry = PhoneFileEntry(
            documentID = "doc-file",
            contentUri = "content://documents/tree/root/doc-file",
            displayName = "index.html",
            path = "index.html",
            isDirectory = false,
        )
        val listing = PhoneDirectoryListing(PhoneFiles.rootEntry(grant), listOf(entry))
        val state = PhoneFolderBrowserFeature.State(
            grant = grant,
            listings = mapOf(PhoneFolderBrowserFeature.Route.Root to listing),
        )
        assertTrue(state.allowsOpen(grant, entry))
        assertFalse(state.allowsOpen(other, entry))
        assertFalse(state.allowsOpen(grant, entry.copy(documentID = "other")))
        assertFalse(state.allowsOpen(grant, entry.copy(contentUri = "content://documents/tree/root/other")))
        assertFalse(state.allowsOpen(grant, entry.copy(path = "../secret.txt")))
    }

    @Test fun stalePhoneFileCompletionCannotOpenAnotherOperation() = sessionTest { h ->
        val session = testSession()
        val grant = PhoneFolderGrant("content://documents/tree/root", "root", "Phone")
        val entry = PhoneFileEntry(
            documentID = "doc-file",
            contentUri = "content://documents/tree/root/doc-file",
            displayName = "notes.txt",
            path = "notes.txt",
            isDirectory = false,
        )
        val browser = PhoneFolderBrowserFeature.State(
            grant = grant,
            listings = mapOf(
                PhoneFolderBrowserFeature.Route.Root to PhoneDirectoryListing(PhoneFiles.rootEntry(grant), listOf(entry)),
            ),
        )
        val state = h.state {
            SessionFeature.State.session(server = testServer, session = session, cachedItems = emptyList())
        }.copy(
            activePicker = State.ActivePicker.files,
            filesSource = State.FilesSource.Phone,
            phoneFolderBrowser = browser,
            filesGeneration = 7,
        )
        val identity = state.taskIdentity
        val staged = ComposerStagedFile(UUID(0, 1), "notes.txt", "text/plain", 1, File("notes.txt"))
        val views = LockIsolated(0)
        val store = h.store(state) {
            this[AgentFileShareClient] = AgentFileShareClient(
                share = { _, _ -> false },
                view = { _, _ -> views.increment(); true },
            )
        }
        store.send(Action.PhoneFileStaged(staged, identity, operation = 6))
        assertEquals(0, views.value)
        store.send(Action.PhoneFileStaged(staged, identity, operation = 7))
        assertEquals(1, views.value)
        store.finish()
    }

    @Test fun stalePhoneFolderResultsAreIgnored() = sessionTest { h ->
        val state = h.state {
            SessionFeature.State.session(server = testServer, session = testSession(), cachedItems = emptyList())
        }.copy(activePicker = State.ActivePicker.files, filesGeneration = 7)
        val identity = state.taskIdentity
        val grants = LockIsolated(0)
        val store = h.store(state) {
            this[PhoneFileClient] = PhoneFileClient(
                createGrantHandler = { _, _ ->
                    grants.increment()
                    PhoneFolderGrant("content://documents/tree/root", "root", "Phone")
                },
            )
        }
        store.send(Action.PhoneFolderPicked(Activity.RESULT_OK, null, identity, operation = 6))
        store.send(Action.PhoneFolderPicked(Activity.RESULT_OK, null, identity.copy(sessionID = "other"), operation = 7))
        assertEquals(0, grants.value)
        store.finish()
    }

    @Test fun aNewFileOperationRejectsAnOlderWorkspaceCompletion() = sessionTest { h ->
        val state = h.state {
            SessionFeature.State.session(server = testServer, session = testSession(), cachedItems = emptyList())
        }.copy(activePicker = State.ActivePicker.files, filesGeneration = 7)
        val identity = state.taskIdentity
        val source = object : WorkspaceResourceSource {
            override suspend fun read(relativePath: String): ByteArray? = null
            override fun mimeType(relativePath: String): String = "text/html"
        }
        val document = WorkspaceHtmlDocument("index.html", "index.html", "<p>old</p>", source)
        val store = h.store(state)
        store.send(Action.FilesOperationStarted) { it.copy(filesGeneration = it.filesGeneration + 1) }
        assertEquals(8L, store.state.filesGeneration)
        store.send(Action.WorkspaceFileReady(document, identity, operation = 7))
        assertNull(store.state.browser.workspace)
        assertEquals(State.ActivePicker.files, store.state.activePicker)
        store.finish()
    }

    @Test fun workspaceCompletionKeepsThePhoneFilesSource() = sessionTest { h ->
        val grant = PhoneFolderGrant("content://documents/tree/root", "root", "Phone")
        val state = h.state {
            SessionFeature.State.session(server = testServer, session = testSession(), cachedItems = emptyList())
        }.copy(
            activePicker = State.ActivePicker.files,
            filesSource = State.FilesSource.Phone,
            filesGeneration = 7,
        )
        val source = PhoneWorkspaceResourceSource(grant, client = PhoneFileClient())
        val document = WorkspaceHtmlDocument("index.html", "index.html", "<p>phone</p>", source)
        val reduced = SessionFeature().reduceBrowserAndBackgroundWork(
            state,
            Action.WorkspaceFileReady(document, state.taskIdentity, operation = 7),
        )
        assertEquals(State.FilesSource.Phone, reduced?.state?.filesSource)
        assertEquals(null, reduced?.state?.activePicker)
        assertEquals(8L, reduced?.state?.filesGeneration)
    }

    @Test fun phoneNativeOpenCancelsThePendingWorkspaceRead() = sessionTest { h ->
        val grant = PhoneFolderGrant("content://documents/tree/root", "root", "Phone")
        val notes = PhoneFileEntry(
            documentID = "doc-notes",
            contentUri = "content://documents/tree/root/doc-notes",
            displayName = "notes.txt",
            path = "notes.txt",
            isDirectory = false,
        )
        val browser = PhoneFolderBrowserFeature.State(
            grant = grant,
            listings = mapOf(
                PhoneFolderBrowserFeature.Route.Root to PhoneDirectoryListing(PhoneFiles.rootEntry(grant), listOf(notes)),
            ),
        )
        val state = h.state {
            SessionFeature.State.session(server = testServer, session = testSession(), cachedItems = emptyList())
        }.copy(
            activePicker = State.ActivePicker.files,
            filesSource = State.FilesSource.Phone,
            phoneFolderBrowser = browser,
            filesGeneration = 7,
        )
        val identity = state.taskIdentity
        val started = LockIsolated(0)
        val cancelled = LockIsolated(0)
        val source = object : WorkspaceResourceSource {
            override suspend fun read(relativePath: String): ByteArray? {
                started.increment()
                try {
                    awaitCancellation()
                } finally {
                    cancelled.increment()
                }
            }

            override fun mimeType(relativePath: String): String = "text/html"
        }
        val store = h.store(state) {
            this[PhoneFileClient] = PhoneFileClient(
                stageEntryHandler = { _, _, _, _ -> ComposerFileStaging.BoundedStageResult.Cancelled },
            )
        }
        store.exhaustive = false
        store.send(Action.OpenWorkspaceFile(source, "index.html", "index.html", identity, operation = 7))
        SessionTestSupport.settle()
        assertEquals(1, started.value)
        assertEquals(8L, store.state.filesGeneration)
        store.send(Action.PhoneFileTapped(grant, notes, identity, operation = 8))
        SessionTestSupport.settle()
        assertEquals(1, cancelled.value)
        assertEquals(9L, store.state.filesGeneration)
        store.finish()
    }

    @Test fun theListShowsTheFiveMostRecentProjects() = draftTest { h ->
        assertEquals(listOf("p1", "p2", "p3", "p4", "p5"), h.draft().recentProjects.map { it.id })
        assertEquals("A recent choice keeps its place", listOf("p1", "p2", "p3", "p4", "p5"), h.draft(projects[3]).recentProjects.map { it.id })
    }

    @Test fun aChosenProjectOutsideTheFiveLeadsTheList() = draftTest { h ->
        assertEquals(listOf("p7", "p1", "p2", "p3", "p4"), h.draft(projects[6]).recentProjects.map { it.id })
        val folder = OpenCodeProject.folder("/srv/scratch", projects)
        assertEquals(listOf("scratch", "project-1", "project-2", "project-3", "project-4"), h.draft(folder).recentProjects.map { it.name })
    }

    @Test fun aFolderAlreadyListedByDirectoryIsntListedTwice() = draftTest { h ->
        val twin = projects.toMutableList().apply { add(2, OpenCodeProject(id = "other-id", name = "project-2 copy", directory = projects[1].directory)) }
        var state = h.draft().copy(projects = twin)
        assertEquals("One row per directory", listOf("p1", "p2", "p3", "p4", "p5"), state.recentProjects.map { it.id })
        state = state.copy(draftProject = OpenCodeProject(id = "folder:/srv/code/project-2", name = "project-2", directory = projects[1].directory))
        assertEquals(
            "A folder that is a listed project's directory keeps its place",
            listOf("p1", "p2", "p3", "p4", "p5"),
            state.recentProjects.map { it.id },
        )
    }

    @Test fun onceTheFirstSendLeavesTheProjectStays() = draftTest { h ->
        val state = h.draft(projects[0]).copy(
            outboxDraftID = "msg_first",
            items = listOf(OpenCodeTranscriptItem.UserText(id = "msg_first", text = "Fix the build")),
            activePicker = SessionFeature.State.ActivePicker.project,
            folderBrowser = FolderBrowserFeature.State(server = server),
        )
        assertFalse(state.canChooseProject)
        val store = h.store(state) { noSends() }
        // A pick that lands mid-flight closes the sheet and changes nothing.
        store.send(Action.ProjectPicked(projects[3])) { it.copy(activePicker = null) }
        assertEquals(projects[0], store.state.draftProject)
        store.send(Action.ProjectButtonTapped)
        assertNull(store.state.activePicker)
        store.finish()
    }

    @Test fun theSessionArrivingClosesTheProjectSheet() = draftTest { h ->
        val state = h.draft(projects[0]).openProjectPicker()
        val initialIdentity = state.taskIdentity
        val created = OpenCodeSession(id = "ses_new", serverTitle = "New session", projectID = "p1", directory = projects[0].directory, updatedAt = SessionTestSupport.distantPast)
        val store = h.store(state) {
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                getSession = { _, _ -> created },
                familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(permissions = emptyList(), forms = emptyList()) },
                pendingInputs = { _, _ -> emptyList() },
            )
        }
        store.exhaustive = false
        store.send(Action.SessionCreated(created))
        assertEquals(
            "A draft becoming its created session keeps its taskIdentity so .task does not re-run",
            initialIdentity,
            store.state.taskIdentity,
        )
        assertNull(store.state.activePicker)
        store.send(Action.ProjectPickerDismissed)
        assertNull(store.state.folderBrowser)
        assertFalse(store.state.canChooseProject)
        h.skipInFlightEffects()
    }

    @Test fun pickingARecentProjectChangesOnlyTheDraftsProject() = draftTest { h ->
        val store = h.store(h.draft(text = "Keep this")) { noSends() }
        store.send(Action.DraftProjectTapped(projects[2])) { it.copy(draftProject = projects[2]) }
        store.receive(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse }, "agentsResponse")
        assertEquals("Keep this", store.state.draft)
        assertNull(store.state.session)
        assertTrue(store.state.items.isEmpty())
        store.finish()
    }

    // endregion

    // region The Project sheet

    @Test fun cancellingTheProjectSheetKeepsTheDraft() = draftTest { h ->
        val image = OpenCodeOutgoingAttachment(data = byteArrayOf(1), mime = "image/png")
        val state = h.draft(projects[1], text = "Half a thought").withPendingAttachments(listOf(image))
        val store = h.store(state) { noSends() }
        store.send(Action.ProjectButtonTapped) {
            it.copy(activePicker = SessionFeature.State.ActivePicker.project, folderBrowser = FolderBrowserFeature.State(server = server))
        }
        // A folder pushed, then the sheet swiped away.
        store.send(folderAction(FolderBrowserFeature.Action.RoutesChanged(listOf(start)))) {
            it.updateFolderBrowser { browser -> browser.copy(routes = listOf(start)) }
        }
        // The stack stays as it was while the sheet slides away, then goes.
        store.send(Action.Binding(BindingAction.ActivePicker(null))) { it.copy(activePicker = null) }
        store.send(Action.ProjectPickerDismissed) { it.copy(folderBrowser = null) }
        assertEquals("Half a thought", store.state.draft)
        assertEquals(listOf(image), store.state.pendingAttachments)
        assertEquals(projects[1], store.state.draftProject)
        store.finish()
    }

    @Test fun reopeningTheSheetStartsAtTheTop() = draftTest { h ->
        val state = h.draft().copy(
            projectFilter = "har",
            activePicker = SessionFeature.State.ActivePicker.project,
            folderBrowser = FolderBrowserFeature.State(server = server, routes = listOf(start, Route(path = "/srv"))),
        )
        val store = h.store(state)
        store.send(Action.Binding(BindingAction.ActivePicker(null))) { it.copy(activePicker = null) }
        store.send(Action.ProjectPickerDismissed) { it.copy(folderBrowser = null) }
        store.send(Action.ProjectButtonTapped) {
            it.copy(
                activePicker = SessionFeature.State.ActivePicker.project,
                projectFilter = "",
                folderBrowser = FolderBrowserFeature.State(server = server),
            )
        }
        store.finish()
    }

    // endregion

    // region New project

    @Test fun newProjectValidatesNameAndParentBeforeCallingTheServer() = draftTest { h ->
        val calls = LockIsolated(0)
        val store = h.store(h.draft().copy(activePicker = State.ActivePicker.newProject)) {
            noSends()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                createDirectory = { _, _, _, _ ->
                    calls.increment()
                    "/unused"
                },
            )
        }
        store.exhaustive = false
        store.send(Action.NewProjectRequested(" ", "/srv"))
        assertEquals("Enter a folder name.", store.state.newProjectError)
        store.send(Action.NewProjectRequested("a/b", "/srv"))
        assertEquals("Use one folder name without slashes.", store.state.newProjectError)
        store.send(Action.NewProjectRequested("valid", " "))
        assertEquals("Enter a parent folder path.", store.state.newProjectError)
        assertEquals(0, calls.value)
        assertEquals(projects[0], store.state.draftProject)
        store.finish()
    }

    @Test fun creatingAProjectSelectsItWithoutCreatingASession() = draftTest { h ->
        val created = OpenCodeProject(id = "folder:/srv/code/new", name = "new", directory = "/srv/code/new")
        val calls = LockIsolated(listOf<Pair<String, String>>())
        val store = h.store(h.draft().openProjectPicker()) {
            noSends()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                createDirectory = { _, _, parent, name ->
                    calls.append(parent to name)
                    created.directory
                },
                resolveLocation = { _, _ -> created },
            )
        }
        store.exhaustive = false
        store.send(Action.NewProjectTapped)
        store.send(Action.NewProjectRequested("new", "/srv/code"))
        store.receive(Action.NewProjectCreated::class)
        assertEquals(created, store.state.draftProject)
        assertEquals(created, store.state.projects.first())
        assertNull(store.state.session)
        assertNull(store.state.activePicker)
        assertFalse(store.state.newProjectInFlight)
        assertEquals(listOf("/srv/code" to "new"), calls.value)
        store.skipInFlightEffects()
    }

    @Test fun resolvedProjectMergesMetadataAndKeepsAlternateDirectoryIdentities() = draftTest { h ->
        val icon = OpenCodeProjectIcon(url = "https://example.test/icon.png")
        val existing = projects[0].copy(
            id = "server-root",
            name = "Custom project",
            repository = "custom/repository",
            icon = icon,
        )
        val resolved = OpenCodeProject(
            id = "folder:/srv/code/project-1",
            name = "project-1",
            directory = projects[0].directory,
        )
        val store = h.store(h.draft(existing).copy(
            projects = listOf(existing, projects[1]),
            activePicker = State.ActivePicker.newProject,
        )) {
            noSends()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                createDirectory = { _, _, _, _ -> resolved.directory },
                resolveLocation = { _, _ -> resolved },
            )
        }
        store.exhaustive = false
        store.send(Action.NewProjectRequested("project-1", "/srv/code"))
        store.receive(Action.NewProjectCreated::class)
        val selected = store.state.draftProject!!
        assertEquals(resolved.id, selected.id)
        assertEquals(existing.name, selected.name)
        assertEquals(existing.repository, selected.repository)
        assertEquals(existing.icon, selected.icon)
        assertEquals(
            setOf(resolved.id, existing.id),
            store.state.projects.filter { it.directory == resolved.directory }.map { it.id }.toSet(),
        )
        assertEquals(1, store.state.projects.count { it.id == resolved.id })
        store.skipInFlightEffects()
    }

    @Test fun resolvedProjectDoesNotReplaceAnotherCheckoutWithTheSameProjectID() = draftTest { h ->
        val canonical = OpenCodeProject(
            id = "shared-project",
            name = "Canonical",
            directory = "/work/main",
            repository = "canonical/repository",
        )
        val resolved = OpenCodeProject(id = "shared-project", name = "feature", directory = "/work/feature")
        val store = h.store(h.draft(canonical).copy(
            projects = listOf(canonical, projects[1]),
            activePicker = State.ActivePicker.newProject,
        )) {
            noSends()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                createDirectory = { _, _, _, _ -> resolved.directory },
                resolveLocation = { _, _ -> resolved },
            )
        }
        store.exhaustive = false
        store.send(Action.NewProjectRequested("feature", "/work"))
        store.receive(Action.NewProjectCreated::class)
        val selected = store.state.draftProject!!
        assertEquals("feature", selected.name)
        assertNull(selected.repository)
        assertEquals(
            setOf("/work/main", "/work/feature"),
            store.state.projects.filter { it.id == "shared-project" }.map { it.directory }.toSet(),
        )
        assertEquals(canonical, store.state.projects.first { it.directory == canonical.directory })
        store.skipInFlightEffects()
    }

    @Test fun aFailedCreationKeepsTheDialogAndTheDraft() = draftTest { h ->
        val store = h.store(h.draft().copy(activePicker = State.ActivePicker.newProject)) {
            noSends()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                createDirectory = { _, _, _, _ -> throw OpenCodeClientError("Could not create") },
            )
        }
        store.exhaustive = false
        store.send(Action.NewProjectRequested("new", "/srv/code"))
        store.receive(Action.NewProjectFailed::class)
        assertEquals("Could not create", store.state.newProjectError)
        assertEquals(State.ActivePicker.newProject, store.state.activePicker)
        assertEquals(projects[0], store.state.draftProject)
        assertFalse(store.state.newProjectInFlight)
        store.skipInFlightEffects()
    }

    @Test fun dismissingNewProjectCancelsItAndIgnoresStaleCompletion() = draftTest { h ->
        val calls = LockIsolated(0)
        val store = h.store(h.draft().copy(activePicker = State.ActivePicker.newProject)) {
            noSends()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                createDirectory = { _, _, _, _ ->
                    calls.increment()
                    awaitCancellation()
                },
            )
        }
        store.exhaustive = false
        store.send(Action.NewProjectRequested("new", "/srv/code"))
        val identity = store.state.taskIdentity
        val operation = store.state.newProjectGeneration
        store.send(Action.NewProjectRequested("new", "/srv/code"))
        assertEquals("A second submission cannot duplicate the request", 1, calls.value)
        store.send(Action.Binding(BindingAction.ActivePicker(null)))
        assertNull(store.state.activePicker)
        assertFalse(store.state.newProjectInFlight)
        val late = OpenCodeProject(id = "folder:/srv/code/new", name = "new", directory = "/srv/code/new")
        store.send(Action.NewProjectCreated(late, identity, operation))
        assertEquals(projects[0], store.state.draftProject)
        store.skipInFlightEffects()
    }

    @Test fun changingTaskIdentityCancelsNewProjectAndRejectsItsLateResult() = draftTest { h ->
        val store = h.store(h.draft().copy(activePicker = State.ActivePicker.newProject)) {
            noSends()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                createDirectory = { _, _, _, _ -> awaitCancellation() },
            )
        }
        store.exhaustive = false
        store.send(Action.NewProjectRequested("new", "/srv/code"))
        val identity = store.state.taskIdentity
        val operation = store.state.newProjectGeneration
        store.send(Action.PreviewStateReplaced(store.state.copy(visit = store.state.visit + 1)))
        assertNotEquals(identity, store.state.taskIdentity)
        assertNull(store.state.activePicker)
        assertFalse(store.state.newProjectInFlight)
        assertNotEquals(operation, store.state.newProjectGeneration)
        val late = OpenCodeProject(id = "folder:/srv/code/new", name = "new", directory = "/srv/code/new")
        store.send(Action.NewProjectCreated(late, identity, operation))
        assertEquals(projects[0], store.state.draftProject)
        assertNull(store.state.activePicker)
        assertFalse(store.state.newProjectInFlight)
        store.skipInFlightEffects()
    }

    @Test fun sessionPromotionClosesNewProjectAndRejectsItsLateResult() = draftTest { h ->
        val state = h.draft().copy(
            activePicker = State.ActivePicker.newProject,
            newProjectInFlight = true,
            newProjectGeneration = 4,
        )
        val created = OpenCodeSession(
            id = "ses_new",
            serverTitle = "New session",
            projectID = "p1",
            directory = projects[0].directory,
            updatedAt = SessionTestSupport.distantPast,
        )
        val store = h.store(state) {
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                getSession = { _, _ -> created },
                familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(permissions = emptyList(), forms = emptyList()) },
                pendingInputs = { _, _ -> emptyList() },
            )
        }
        store.exhaustive = false
        val identity = state.taskIdentity
        val operation = state.newProjectGeneration
        store.send(Action.SessionCreated(created))
        assertNull(store.state.activePicker)
        assertFalse(store.state.newProjectInFlight)
        assertFalse(store.state.canChooseProject)
        val late = OpenCodeProject(id = "folder:/srv/code/new", name = "new", directory = "/srv/code/new")
        store.send(Action.NewProjectCreated(late, identity, operation))
        assertEquals(projects[0], store.state.draftProject)
        store.skipInFlightEffects()
    }

    @Test fun startingACallClosesNewProjectAndRejectsLateCompletion() = draftTest { h ->
        val store = h.store(h.draft().copy(activePicker = State.ActivePicker.newProject)) {
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                createDirectory = { _, _, _, _ -> awaitCancellation() },
                createSession = { _, _, _ -> throw OpenCodeClientError("Offline") },
            )
        }
        store.exhaustive = false
        store.send(Action.NewProjectRequested("new", "/srv/code"))
        val identity = store.state.taskIdentity
        val operation = store.state.newProjectGeneration
        store.send(Action.VoiceTapped)
        assertNull(store.state.activePicker)
        assertFalse(store.state.newProjectInFlight)
        assertFalse(store.state.canChooseProject)
        assertNotEquals(operation, store.state.newProjectGeneration)
        store.receive(Action.CallSessionResponse::class)
        assertNull(store.state.callSessionID)
        assertTrue(store.state.canChooseProject)
        val late = OpenCodeProject(id = "folder:/srv/code/new", name = "new", directory = "/srv/code/new")
        store.send(Action.NewProjectCreated(late, identity, operation))
        assertEquals(projects[0], store.state.draftProject)
        assertNull(store.state.activePicker)
        assertFalse(store.state.newProjectInFlight)
        store.skipInFlightEffects()
    }

    // endregion

    // region Folders on the server

    @Test fun browsingReadsOnlyTheFoldersOpened() = draftTest { h ->
        val reads = LockIsolated(listOf<String?>())
        val state = h.draft().openProjectPicker()
        val store = h.store(state) {
            noSends()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                listDirectory = { _, path ->
                    reads.append(path)
                    if (path == null) {
                        OpenCodeDirectoryListing(directory = "/srv", folders = listOf("/srv/code", "/srv/notes"))
                    } else {
                        OpenCodeDirectoryListing(directory = path, folders = listOf("/srv/code/lantern"))
                    }
                },
            )
        }
        // Opening the sheet reads nothing.
        assertTrue(reads.value.isEmpty())
        store.send(folderAction(FolderBrowserFeature.Action.FolderAppeared(start))) {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Loading)) }
        }
        store.receive(listed, "listed") {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Loaded(listing("/srv", listOf("/srv/code", "/srv/notes"))))) }
        }
        val code = Route(path = "/srv/code")
        store.send(folderAction(FolderBrowserFeature.Action.FolderAppeared(code))) {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (code to Listing.Loading)) }
        }
        store.receive(listed, "listed") {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (code to Listing.Loaded(listing("/srv/code", listOf("/srv/code/lantern"))))) }
        }
        // Coming back up shows what it showed.
        store.send(folderAction(FolderBrowserFeature.Action.FolderAppeared(start)))
        assertEquals(listOf(null, "/srv/code"), reads.value)
        store.finish()
    }

    @Test fun aFolderThatFailsToListOffersTryAgain() = draftTest { h ->
        val attempts = LockIsolated(0)
        val state = h.draft().openProjectPicker()
        val store = h.store(state) {
            noSends()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                listDirectory = { _, _ ->
                    if (attempts.increment() == 1) throw OpenCodeClientError(message = "The server couldn’t list this folder", statusCode = 500)
                    OpenCodeDirectoryListing(directory = "/srv", folders = emptyList())
                },
            )
        }
        store.send(folderAction(FolderBrowserFeature.Action.FolderAppeared(start))) {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Loading)) }
        }
        store.receive(listed, "listed") {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Failed("The server couldn’t list this folder"))) }
        }
        // An unlisted folder can't be chosen, and appearing again doesn't retry on its own.
        store.send(folderAction(FolderBrowserFeature.Action.SelectTapped(start)))
        store.send(folderAction(FolderBrowserFeature.Action.FolderAppeared(start)))
        assertEquals(1, attempts.value)
        store.send(folderAction(FolderBrowserFeature.Action.RetryTapped(start))) {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Loading)) }
        }
        store.receive(listed, "listed") {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Loaded(listing("/srv", emptyList())))) }
        }
        assertEquals("A failure leaves the draft's project alone", projects[0], store.state.draftProject)
        store.finish()
    }

    @Test fun choosingAFolderMakesItTheDraftsProjectWithoutCreatingASession() = draftTest { h ->
        val lantern = Route(path = "/srv/code/lantern")
        val state = h.draft(text = "Fix the build").openProjectPicker().updateFolderBrowser {
            it.copy(routes = listOf(start, lantern), listings = it.listings + (lantern to Listing.Loaded(listing("/srv/code/lantern", emptyList()))))
        }
        val store = h.store(state) { noSends() }
        val folder = OpenCodeProject(id = "folder:/srv/code/lantern", name = "lantern", directory = "/srv/code/lantern")
        store.send(folderAction(FolderBrowserFeature.Action.SelectTapped(lantern)))
        store.receive(
            {
                it is Action.FolderBrowser &&
                    (it.action as? PresentationAction.Presented)?.action is FolderBrowserFeature.Action.Delegate
            },
            "folderBrowser.delegate.selected",
        )
        store.receive(Action.ProjectPicked::class) {
            it.copy(draftProject = folder, activePicker = null)
        }
        store.receive(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse }, "agentsResponse")
        store.send(Action.ProjectPickerDismissed) { it.copy(folderBrowser = null) }
        assertNull(store.state.session)
        assertEquals("Fix the build", store.state.draft)
        assertEquals(folder, store.state.recentProjects.first())
        store.finish()
    }

    @Test fun sessionFilesCannotEscapeTheirProjectDirectory() {
        val state = FolderBrowserFeature.State(
            server = server,
            mode = FolderBrowserFeature.Mode.Files,
            rootDirectory = "/work/project",
        )
        assertTrue(state.allows("/work/project"))
        assertTrue(state.allows("/work/project/src/main.kt"))
        assertEquals("src/main.kt", state.relativeFilePath("/work/project/src/main.kt"))
        assertNull(state.relativeFilePath("/work/project-other/secret.txt"))
        assertFalse(state.allows("/work/project-other/secret.txt"))
        assertFalse(state.allows("/work/project/../secret.txt"))
        assertFalse(state.allows("/etc/passwd"))

        val windows = state.copy(rootDirectory = "C:\\work\\project")
        assertTrue(windows.allows("C:/work/project/src/main.kt"))
        assertFalse(windows.allows("c:\\work\\project-other\\secret.txt"))
        assertFalse(windows.allows("C:\\work\\project\\..\\secret.txt"))
        val windowsWithRoute = windows.copy(
            routes = listOf(Route("C:\\work\\project"), Route("C:\\work\\project\\src")),
        )
        assertTrue(windowsWithRoute.allowsDirectChild("C:/work/project/src/main.kt"))
        assertFalse(windowsWithRoute.allowsDirectChild("C:/work/project/README.md"))
    }

    @Test fun scopedListingsKeepOnlyDirectChildren() {
        val root = Route("/work/project")
        val src = Route("/work/project/src")
        val state = FolderBrowserFeature.State(
            server = server,
            mode = FolderBrowserFeature.Mode.Files,
            rootDirectory = "/work/project",
            routes = listOf(root, src),
        )
        assertTrue(state.allowsDirectChild("/work/project/src/main.kt"))
        assertFalse(state.allowsDirectChild("/work/project/README.md"))
        assertFalse(state.allowsDirectChild("/work/project/src/nested/deep.txt"))
        assertFalse(state.allowsDirectChild("/work/project/src"))

        val reduced = FolderBrowserFeature().reduce(
            state,
            FolderBrowserFeature.Action.Listed(
                src,
                Result.success(
                    OpenCodeDirectoryListing(
                        directory = "/work/project/src",
                        folders = listOf("/work/project/src/nested", "/work/project", "/work/other"),
                        files = listOf("/work/project/src/README.md", "/work/project/secret.txt"),
                    ),
                ),
                rootDirectory = "/work/project",
            ),
        )
        val loaded = reduced.state.listings[src] as Listing.Loaded
        assertEquals(listOf("/work/project/src/nested"), loaded.listing.folders)
        assertEquals(listOf("/work/project/src/README.md"), loaded.listing.files)

        val outside = FolderBrowserFeature().reduce(
            state,
            FolderBrowserFeature.Action.Listed(
                src,
                Result.success(OpenCodeDirectoryListing(directory = "/work/other", folders = emptyList())),
                rootDirectory = "/work/project",
            ),
        )
        assertTrue(outside.state.listings[src] is Listing.Failed)
    }

    @Test fun theTitleMenuClimbsToAnyFolderAbove() = draftTest { h ->
        val code = Route(path = "/srv/code")
        val state = FolderBrowserFeature.State(server = server).copy(
            routes = listOf(start, code, Route(path = "/srv/code/lantern")),
            listings = mapOf(start to Listing.Loaded(listing("/srv", listOf("/srv/code")))),
        )
        val store = h.store(state, { FolderBrowserFeature() }) {
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                listDirectory = { _, path -> OpenCodeDirectoryListing(directory = path ?: "/", folders = listOf("/srv")) },
            )
        }
        // A folder already on the stack pops back to it.
        store.send(FolderBrowserFeature.Action.AncestorTapped("/srv/code")) { it.copy(routes = listOf(start, code)) }
        store.send(FolderBrowserFeature.Action.AncestorTapped("/srv")) { it.copy(routes = listOf(start)) }
        // One above where browsing began starts again from there, and loads it.
        val root = Route(path = "/")
        store.send(FolderBrowserFeature.Action.AncestorTapped("/")) {
            it.copy(routes = listOf(root), listings = it.listings + (root to Listing.Loading))
        }
        store.receive(FolderBrowserFeature.Action.Listed::class) {
            it.copy(listings = it.listings + (root to Listing.Loaded(listing("/", listOf("/srv")))))
        }
        assertEquals(listOf("/", "/Users", "/Users/sam"), FolderBrowserFeature.ancestors("/Users/sam/code"))
        assertTrue(FolderBrowserFeature.ancestors("/").isEmpty())
        assertEquals("project", FolderBrowserFeature.name("C:\\work\\project"))
        assertEquals("C:/", FolderBrowserFeature.name("C:\\"))
        assertEquals(
            listOf("C:/", "C:/work", "C:/work/project"),
            FolderBrowserFeature.ancestors("C:\\work\\project\\src"),
        )
        store.finish()
    }

    // endregion

    // region First send

    private fun DependencyValues.Builder.sendWorld(createSession: suspend (directory: String, id: String?) -> OpenCodeSession, getSession: suspend (String) -> OpenCodeSession) {
        this[UuidClient] = UuidClient.incrementing()
        this[Clock] = ImmediateClock()
        this[UndeliveredPrompts] = UndeliveredPrompts()
        this[PromptOutbox] = PromptOutbox()
        this[OpenCodeClient] = this[OpenCodeClient].copy(
            createSession = { _, directory, id -> createSession(directory, id) },
            getSession = { _, id -> getSession(id) },
            sendPrompt = { _, _, _, _, _, _, _ -> },
            message = { _, _, _ -> throw OpenCodeClientError(message = "Missing", statusCode = 404) },
            pendingInputs = { _, _ -> emptyList() },
            familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(permissions = emptyList(), forms = emptyList()) },
            waitForIdle = { _, _ -> awaitCancellation() },
        )
    }

    @Test fun theFirstSendCreatesTheSessionInTheChosenFolder() = draftTest { h ->
        val created = LockIsolated(listOf<String>())
        val state = h.draft(text = "Find the flaky test").copy(draftProject = OpenCodeProject.folder("/srv/code/lantern", projects))
        val store = h.store(state) {
            sendWorld(
                createSession = { directory, id ->
                    created.append(directory)
                    OpenCodeSession(id = id ?: "ses_new", serverTitle = "New session", projectID = "global", directory = directory, updatedAt = SessionTestSupport.distantPast)
                },
                getSession = { id ->
                    OpenCodeSession(id = id, serverTitle = "New session", projectID = "global", directory = "/srv/code/lantern", updatedAt = SessionTestSupport.distantPast)
                },
            )
        }
        store.exhaustive = false
        store.send(Action.SendTapped)
        assertFalse("The send has left: the list and chip go, and picks wait", store.state.canChooseProject)
        store.receive(Action.SessionCreated::class, timeout = 2.seconds)
        assertEquals("One session, in the folder", listOf("/srv/code/lantern"), created.value)
        assertEquals("/srv/code/lantern", store.state.session?.directory)
        h.skipInFlightEffects()
    }

    /**
     * A send made while a call's session is still being created (the call
     * ended quickly) creates that same session, never a second one.
     */
    @Test fun aSendWhileTheCallsSessionIsBeingMadeCreatesThatOne() = draftTest { h ->
        val ids = LockIsolated(listOf<String?>())
        val state = h.draft(text = "Find the flaky test").copy(callSessionID = "ses_fromthecall")
        val store = h.store(state) {
            sendWorld(
                createSession = { directory, id ->
                    ids.append(id)
                    OpenCodeSession(id = id ?: "ses_new", serverTitle = "New session", projectID = "p1", directory = directory, updatedAt = SessionTestSupport.distantPast)
                },
                getSession = { id ->
                    OpenCodeSession(id = id, serverTitle = "New session", projectID = "p1", directory = "/srv/code/project-1", updatedAt = SessionTestSupport.distantPast)
                },
            )
        }
        store.exhaustive = false
        store.send(Action.SendTapped)
        store.receive(Action.SessionCreated::class, timeout = 2.seconds)
        assertEquals(listOf<String?>("ses_fromthecall"), ids.value)
        assertEquals("ses_fromthecall", store.state.session?.id)
        h.skipInFlightEffects()
    }

    /**
     * Deleting a draft's only send, which failed, makes it unsent again: its
     * project can change.
     */
    @Test fun deletingTheOnlyFailedSendFreesTheProject() = draftTest { h ->
        val store = h.store(h.draft(text = "Find the flaky test")) {
            this[UuidClient] = UuidClient.incrementing()
            this[Clock] = ImmediateClock()
            this[UndeliveredPrompts] = UndeliveredPrompts()
            this[PromptOutbox] = PromptOutbox()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                createSession = { _, _, _ -> throw OpenCodeClientError(message = "No such folder", statusCode = 400) },
            )
        }
        store.exhaustive = false
        store.send(Action.SendTapped)
        store.receive(Action.PromptFailed::class, timeout = 2.seconds)
        assertFalse(store.state.canChooseProject)
        val id = store.state.failedSends.firstOrNull()?.id
        store.send(Action.FailedSendDeleteTapped(id ?: ""))
        assertTrue(store.state.canChooseProject)
        store.send(Action.ProjectPicked(projects[2]))
        assertEquals(projects[2], store.state.draftProject)
    }

    @Test fun aDraftWithoutAProjectOpensTheSheetInsteadOfSending() = draftTest { h ->
        val state = h.state { SessionFeature.State.draft(server = server, draftProject = null, projects = emptyList()).withDraft("Keep this") }
        val store = h.store(state) { noSends() }
        store.send(Action.SendTapped) {
            it.copy(activePicker = SessionFeature.State.ActivePicker.project, folderBrowser = FolderBrowserFeature.State(server = server))
        }
        assertEquals("Keep this", store.state.draft)
        assertTrue(store.state.recentProjects.isEmpty())
        store.finish()
    }

    // endregion
}
