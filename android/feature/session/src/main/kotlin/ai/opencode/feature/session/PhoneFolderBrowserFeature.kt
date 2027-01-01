package ai.opencode.feature.session

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.files.PhoneFolderGrant
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import kotlinx.coroutines.CancellationException

/** Lazy, tree-confined browsing of one user-granted phone folder. */
class PhoneFolderBrowserFeature : Reducer<PhoneFolderBrowserFeature.State, PhoneFolderBrowserFeature.Action> {
    data class Route(val path: String) {
        companion object {
            val Root = Route(PhoneFiles.ROOT_PATH)
        }
    }

    enum class Error { InvalidPath, NotFound, Unavailable, Failed }

    data class State(
        val grant: PhoneFolderGrant,
        val routes: List<Route> = listOf(Route.Root),
        val listings: Map<Route, PhoneDirectoryListing> = emptyMap(),
        val loading: Set<Route> = emptySet(),
        val errors: Map<Route, Error> = emptyMap(),
    ) {
        val currentRoute: Route? get() = routes.lastOrNull()
        val currentListing: PhoneDirectoryListing? get() = currentRoute?.let { listings[it] }
        val currentError: Error? get() = currentRoute?.let { errors[it] }
        val error: Error? get() = currentError
        val isLoading: Boolean get() = currentRoute?.let { it in loading } == true

        /** Whether [path] is canonical and root-relative; existence is checked by [PhoneFileClient]. */
        fun allows(path: String): Boolean = PhoneFiles.normalizeVirtualPath(path) == path

        /** Whether this exact listed document is still the one the delegate names. */
        fun allowsOpen(grant: PhoneFolderGrant, entry: PhoneFileEntry): Boolean {
            if (grant != this.grant) return false
            val route = currentRoute ?: return false
            if (PhoneFiles.parentVirtualPath(entry.path) != route.path) return false
            val listed = listings[route]?.entries?.singleOrNull { it.path == entry.path } ?: return false
            return listed.documentID == entry.documentID && listed.contentUri == entry.contentUri &&
                listed.displayName == entry.displayName && listed.isDirectory == entry.isDirectory
        }
    }

    sealed interface Action {
        data class GrantChanged(val grant: PhoneFolderGrant) : Action
        data class RoutesChanged(val routes: List<Route>) : Action
        data class FolderAppeared(val route: Route) : Action
        data class RetryTapped(val route: Route) : Action
        data class Listed(
            val grant: PhoneFolderGrant,
            val route: Route,
            val result: Result<PhoneDirectoryListing?>,
        ) : Action
        data class DirectoryTapped(val path: String) : Action
        data class AncestorTapped(val path: String) : Action
        data object Back : Action
        data class FileTapped(val path: String) : Action
        data class Delegate(val delegate: PhoneFolderBrowserFeature.Delegate) : Action
    }

    sealed interface Delegate {
        /** Ask the owner to open this exact document from this granted tree. */
        data class OpenFile(val grant: PhoneFolderGrant, val entry: PhoneFileEntry) : Delegate
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        is Action.GrantChanged -> {
            if (action.grant == state.grant) {
                Reduced(state)
            } else {
                Reduced(State(action.grant), cancelLoads(state))
            }
        }
        is Action.RoutesChanged -> if (validRoutes(action.routes)) navigate(state, action.routes) else Reduced(state)
        is Action.FolderAppeared -> {
            val route = action.route
            if (route !in state.routes || !validRoute(route) || route in state.listings ||
                route in state.loading || route in state.errors
            ) {
                Reduced(state)
            } else {
                load(route, state)
            }
        }
        is Action.RetryTapped -> {
            val route = action.route
            if (route !in state.routes || !validRoute(route) || route in state.loading) Reduced(state) else load(route, state)
        }
        is Action.Listed -> {
            val route = action.route
            if (action.grant != state.grant || route !in state.routes || route !in state.loading || !validRoute(route)) {
                Reduced(state)
            } else {
                val loading = state.loading - route
                val listing = action.result.getOrNull()
                when {
                    action.result.isFailure -> Reduced(
                        state.copy(loading = loading, errors = state.errors + (route to Error.Failed)),
                    )
                    listing == null -> Reduced(
                        state.copy(loading = loading, errors = state.errors + (route to Error.NotFound)),
                    )
                    !validListing(route, listing) -> Reduced(
                        state.copy(loading = loading, errors = state.errors + (route to Error.InvalidPath)),
                    )
                    else -> Reduced(
                        state.copy(
                            listings = state.listings + (route to listing),
                            loading = loading,
                            errors = state.errors - route,
                        ),
                    )
                }
            }
        }
        is Action.DirectoryTapped -> {
            val entry = state.entryAtCurrentListing(action.path)
            val route = entry?.let { Route(it.path) }
            if (entry == null || route == null || !entry.isDirectory || route in state.routes) {
                Reduced(state)
            } else {
                val next = state.copy(routes = state.routes + route)
                if (route in next.listings || route in next.loading || route in next.errors) {
                    Reduced(next)
                } else {
                    load(route, next)
                }
            }
        }
        is Action.AncestorTapped -> {
            val path = PhoneFiles.normalizeVirtualPath(action.path)
            val index = path?.let { normalized -> state.routes.indexOfLast { it.path == normalized } } ?: -1
            if (index < 0) Reduced(state) else navigate(state, state.routes.take(index + 1))
        }
        Action.Back -> if (state.routes.size > 1) navigate(state, state.routes.dropLast(1)) else Reduced(state)
        is Action.FileTapped -> {
            val entry = state.entryAtCurrentListing(action.path)
            if (entry == null || entry.isDirectory) {
                Reduced(state)
            } else {
                Reduced(state, Effect.send(Action.Delegate(Delegate.OpenFile(state.grant, entry))))
            }
        }
        is Action.Delegate -> Reduced(state)
    }

    private fun load(route: Route, state: State): Reduced<State, Action> {
        if (route !in state.routes || !validRoute(route) || route in state.loading) return Reduced(state)
        val grant = state.grant
        val client = dependency(PhoneFileClient)
        val next = state.copy(
            listings = state.listings - route,
            loading = state.loading + route,
            errors = state.errors - route,
        )
        return Reduced(
            next,
            Effect.run<Action> { send ->
                val result: Result<PhoneDirectoryListing?> = try {
                    Result.success(client.list(grant, route.path))
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    Result.failure(error)
                }
                send(Action.Listed(grant, route, result))
            }.cancellable(LoadID(grant, route), cancelInFlight = true),
        )
    }

    private fun navigate(state: State, routes: List<Route>): Reduced<State, Action> {
        if (routes == state.routes) return Reduced(state)
        val retained = routes.toSet()
        val cancelled = state.loading.filter { it !in retained }
        val next = state.copy(routes = routes, loading = state.loading - cancelled)
        val effect = if (cancelled.isEmpty()) {
            Effect.none()
        } else {
            Effect.cancel(cancelled.map { LoadID(state.grant, it) })
        }
        return Reduced(next, effect)
    }

    private fun cancelLoads(state: State): Effect<Action> {
        if (state.loading.isEmpty()) return Effect.none()
        return Effect.cancel(state.loading.map { LoadID(state.grant, it) })
    }

    private fun State.entryAtCurrentListing(path: String): PhoneFileEntry? {
        val route = currentRoute ?: return null
        if (PhoneFiles.normalizeVirtualPath(path) != path || PhoneFiles.parentVirtualPath(path) != route.path) return null
        val listing = listings[route] ?: return null
        val entry = listing.entries.singleOrNull { it.path == path } ?: return null
        if (PhoneFiles.childVirtualPath(route.path, entry.displayName) != path || entry.documentID.isEmpty()) return null
        return entry
    }

    private data class LoadID(val grant: PhoneFolderGrant, val route: Route)

    companion object {
        private fun validRoute(route: Route): Boolean = PhoneFiles.normalizeVirtualPath(route.path) == route.path

        private fun validRoutes(routes: List<Route>): Boolean {
            if (routes.isEmpty() || routes.first() != Route.Root) return false
            val seen = mutableSetOf<Route>()
            for (index in routes.indices) {
                val route = routes[index]
                if (route in seen || !validRoute(route)) return false
                if (index > 0 && PhoneFiles.parentVirtualPath(route.path) != routes[index - 1].path) return false
                seen += route
            }
            return true
        }

        private fun validListing(route: Route, listing: PhoneDirectoryListing): Boolean {
            if (!validRoute(route) || listing.directory.path != route.path || !listing.directory.isDirectory ||
                listing.directory.documentID.isEmpty()
            ) return false
            val paths = mutableSetOf<String>()
            for (entry in listing.entries) {
                val expected = PhoneFiles.childVirtualPath(route.path, entry.displayName) ?: return false
                if (entry.path != expected || entry.documentID.isEmpty() || !paths.add(entry.path)) return false
            }
            return true
        }
    }
}
