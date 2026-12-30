package ai.opencode.feature.session

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.strings.localized
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.feature.session.sheet.clientResult
import ai.opencode.feature.session.sheet.asClientError
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeDirectoryListing
import ai.opencode.server.model.AgentFileReference

/**
 * Browsing the connected server's folders for a new session, from the Project sheet, or the files
 * inside one session's directory. Each folder is read only when it's opened. Project browsing uses
 * the server's default location; Files browsing always supplies the session's location and rejects
 * paths outside it.
 */
class FolderBrowserFeature : Reducer<FolderBrowserFeature.State, FolderBrowserFeature.Action> {
    /** A folder pushed in the Project sheet; null is where browsing starts, the server's default folder. */
    data class Route(val path: String?)

    enum class Mode { Project, Files }

    sealed interface Listing {
        data object Loading : Listing
        data class Loaded(val listing: OpenCodeDirectoryListing) : Listing
        data class Failed(val message: String) : Listing
    }

    data class State(
        val server: OpenCodeServer,
        /** The Project sheet's navigation path. */
        val routes: List<Route> = emptyList(),
        val listings: Map<Route, Listing> = emptyMap(),
        val mode: Mode = Mode.Project,
        /** The session root confinement used by [Mode.Files]. */
        val rootDirectory: String? = null,
    ) {
        /** A route's absolute path, once known. */
        fun directory(route: Route): String? {
            route.path?.let { return it }
            if (mode == Mode.Files) return rootDirectory
            return (listings[route] as? Listing.Loaded)?.listing?.directory
        }

        /** The folder can be chosen once the server has listed it. */
        fun canSelect(route: Route): Boolean = mode == Mode.Project && listings[route] is Listing.Loaded

        fun allows(route: Route): Boolean = mode != Mode.Files || allows(directory(route) ?: return false)

        fun allows(path: String): Boolean = mode != Mode.Files || contains(rootDirectory, path)

        fun allowsDirectChild(path: String): Boolean {
            if (mode != Mode.Files || !allows(path)) return false
            val route = routes.lastOrNull() ?: return false
            val directory = directory(route) ?: return false
            if (sameServerPath(path, directory)) return false
            return sameServerPath(parentServerPath(path), directory)
        }

        fun relativeFilePath(path: String): String? {
            if (mode != Mode.Files) return null
            val root = rootDirectory ?: return null
            val target = AgentFileReference(path).target(root) ?: return null
            if (!contains(root, target.absolutePath)) return null
            return target.relativePath
        }
    }

    sealed interface Action {
        /** The Project sheet's navigation path, from its stack. */
        data class RoutesChanged(val routes: List<Route>) : Action
        data class FolderAppeared(val route: Route) : Action
        data class RetryTapped(val route: Route) : Action
        data class Listed(
            val route: Route,
            val result: Result<OpenCodeDirectoryListing>,
            val rootDirectory: String? = null,
        ) : Action
        /** A folder above the current one, from the title menu. */
        data class AncestorTapped(val path: String) : Action
        data class SelectTapped(val route: Route) : Action
        data class FileTapped(val path: String) : Action
        data class Delegate(val delegate: FolderBrowserFeature.Delegate) : Action
    }

    sealed interface Delegate {
        data class Selected(val directory: String) : Delegate
        data class OpenFile(val path: String) : Delegate
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        is Action.Delegate -> Reduced(state)
        is Action.RoutesChanged -> {
            val routes = if (state.mode == Mode.Files) action.routes.filter { state.allows(it) } else action.routes
            Reduced(state.copy(routes = routes))
        }
        // Coming back to a folder shows what it showed; a failure waits for Try Again.
        is Action.FolderAppeared -> if (state.listings[action.route] != null || !state.allows(action.route)) Reduced(state) else load(action.route, state)
        is Action.RetryTapped -> if (state.allows(action.route)) load(action.route, state) else Reduced(state)
        is Action.Listed -> {
            if (state.mode == Mode.Files && (
                    state.routes.lastOrNull() != action.route || !state.allows(action.route) ||
                        action.rootDirectory != state.rootDirectory
                    )
            ) return Reduced(state)
            action.result.fold(
                onSuccess = { listing ->
                    if (state.mode != Mode.Files) {
                        Reduced(state.copy(listings = state.listings + (action.route to Listing.Loaded(listing))))
                    } else if (!sameServerPath(listing.directory, state.directory(action.route))) {
                        Reduced(
                            state.copy(
                                listings = state.listings + (
                                    action.route to Listing.Failed(localized(R.string.session_folder_open_failed_title))
                                    ),
                            ),
                        )
                    } else {
                        val confined = listing.copy(
                            folders = listing.folders.filter(state::allowsDirectChild),
                            files = listing.files.filter(state::allowsDirectChild),
                        )
                        Reduced(state.copy(listings = state.listings + (action.route to Listing.Loaded(confined))))
                    }
                },
                onFailure = { Reduced(state.copy(listings = state.listings + (action.route to Listing.Failed(it.asClientError().message)))) },
            )
        }
        is Action.AncestorTapped -> {
            if (!state.allows(action.path)) return Reduced(state)
            val index = state.routes.indexOfLast { sameServerPath(state.directory(it), action.path) }
            if (index >= 0) {
                Reduced(state.copy(routes = state.routes.take(index + 1)))
            } else {
                // Above where browsing started: it replaces the stack, and loads.
                val route = Route(action.path)
                val next = state.copy(routes = listOf(route))
                if (next.listings[route] == null) load(route, next) else Reduced(next)
            }
        }
        is Action.SelectTapped -> {
            val directory = state.directory(action.route)
            if (!state.canSelect(action.route) || directory == null) {
                Reduced(state)
            } else {
                Reduced(state, Effect.send(Action.Delegate(Delegate.Selected(directory))))
            }
        }
        is Action.FileTapped -> {
            if (state.mode == Mode.Files && state.allowsDirectChild(action.path)) {
                Reduced(state, Effect.send(Action.Delegate(Delegate.OpenFile(action.path))))
            } else {
                Reduced(state)
            }
        }
    }

    private fun load(route: Route, state: State): Reduced<State, Action> {
        if (state.mode == Mode.Files && state.rootDirectory == null) return Reduced(state)
        val client = dependency(OpenCodeClient)
        val server = state.server
        return Reduced(
            state.copy(listings = state.listings + (route to Listing.Loading)),
            Effect.run<Action> { send ->
                val result = clientResult {
                    if (state.mode == Mode.Files) {
                        client.listDirectoryScoped(server, requireNotNull(state.rootDirectory), route.path)
                    } else {
                        client.listDirectory(server, route.path)
                    }
                }
                send(
                    Action.Listed(
                        route,
                        result,
                        rootDirectory = if (state.mode == Mode.Files) state.rootDirectory else null,
                    ),
                )
            }.cancellable(
                LoadID(
                    id = if (state.mode == Mode.Files) state.rootDirectory ?: server.persistenceID else null,
                    route = if (state.mode == Mode.Files) null else route,
                ),
                cancelInFlight = true,
            ),
        )
    }

    private data class LoadID(val id: String?, val route: Route?)

    companion object {
        private fun contains(root: String?, path: String): Boolean {
            if (root == null) return false
            val normalizedRoot = AgentFileReference.normalizedWindows(root) ?: AgentFileReference.normalized(root) ?: return false
            val normalizedPath = AgentFileReference.normalizedWindows(path) ?: AgentFileReference.normalized(path) ?: return false
            val windows = AgentFileReference.isWindowsAbsolute(root) || AgentFileReference.isWindowsAbsolute(path)
            val expectedRoot = if (windows) normalizedRoot.lowercase() else normalizedRoot
            val candidate = if (windows) normalizedPath.lowercase() else normalizedPath
            val prefix = if (expectedRoot.endsWith("/")) expectedRoot else "$expectedRoot/"
            return candidate == expectedRoot || candidate.startsWith(prefix)
        }

        /** The folders above [path], nearest last, for the title menu. */
        fun ancestors(path: String): List<String> {
            val result = mutableListOf<String>()
            var current = deletingLastPathComponent(path)
            while (current.isNotEmpty() && current != path && current !in result) {
                result.add(0, current)
                if (current == "/") break
                current = deletingLastPathComponent(current)
            }
            return result
        }

        fun name(path: String): String {
            val name = lastPathComponent(path)
            return name.ifEmpty { path }
        }

        /** `NSString.lastPathComponent`: trailing slashes ignored; roots stay roots. */
        private fun lastPathComponent(path: String): String {
            if (path.isEmpty()) return ""
            val normalized = AgentFileReference.normalizedWindows(path) ?: path
            if (normalized == "/" || isDriveRoot(normalized)) return normalized
            val trimmed = normalized.trimEnd('/')
            if (trimmed.isEmpty()) return "/"
            return trimmed.substringAfterLast('/')
        }

        /** `NSString.deletingLastPathComponent`, including Windows drive roots. */
        private fun deletingLastPathComponent(path: String): String {
            if (path.isEmpty()) return ""
            val normalized = AgentFileReference.normalizedWindows(path) ?: path
            if (normalized == "/" || isDriveRoot(normalized)) return normalized
            val trimmed = normalized.trimEnd('/')
            if (trimmed.isEmpty()) return "/"
            val slash = trimmed.lastIndexOf('/')
            return when {
                slash < 0 -> ""
                slash == 0 -> "/"
                slash == 2 && AgentFileReference.isWindowsAbsolute(normalized) -> normalized.substring(0, 3)
                else -> trimmed.substring(0, slash).trimEnd('/').ifEmpty { "/" }
            }
        }

        private fun isDriveRoot(path: String): Boolean =
            AgentFileReference.isWindowsAbsolute(path) && path.length == 3 && path.endsWith('/')
    }
}

private fun normalizedServerPath(path: String): String? =
    AgentFileReference.normalizedWindows(path) ?: AgentFileReference.normalized(path)

private fun sameServerPath(first: String?, second: String?): Boolean {
    if (first == null || second == null) return false
    val a = normalizedServerPath(first) ?: return false
    val b = normalizedServerPath(second) ?: return false
    val windows = AgentFileReference.isWindowsAbsolute(first) || AgentFileReference.isWindowsAbsolute(second)
    return if (windows) a.equals(b, ignoreCase = true) else a == b
}

private fun parentServerPath(path: String): String? {
    val normalized = normalizedServerPath(path) ?: return null
    val slash = normalized.lastIndexOf('/')
    if (slash < 0) return null
    return when {
        slash == 0 -> "/"
        slash == 2 && AgentFileReference.isWindowsAbsolute(normalized) -> normalized.substring(0, 3)
        else -> normalized.substring(0, slash)
    }
}
