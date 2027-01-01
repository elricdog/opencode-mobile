package ai.opencode.core.sharing

import kotlinx.serialization.Serializable

/** One user-made group the drawer can group sessions by, as the desktop's navigation groups are. */
@Serializable
data class NavigationGroup(val id: String, val name: String)

/**
 * The drawer's navigation groups and which session each holds. Stored client-side (per device), as
 * the desktop's are: membership is a session key → group id, and a session in no group is absent.
 */
@Serializable
data class NavigationGroups(
    val groups: List<NavigationGroup> = emptyList(),
    val membership: Map<String, String> = emptyMap(),
) {
    companion object {
        val empty = NavigationGroups()
    }

    /** The group [sessionKey] belongs to, or null when it is in none. */
    fun groupId(sessionKey: String): String? = membership[sessionKey]

    fun withGroup(sessionKey: String, groupId: String?): NavigationGroups {
        val membership = membership.toMutableMap()
        if (groupId == null) membership.remove(sessionKey) else membership[sessionKey] = groupId
        return NavigationGroups(groups, membership)
    }

    fun renamed(groupId: String, name: String): NavigationGroups =
        NavigationGroups(groups.map { if (it.id == groupId) it.copy(name = name) else it }, membership)

    fun added(group: NavigationGroup): NavigationGroups = NavigationGroups(groups + group, membership)

    /** Removes the group; its sessions stay, ungrouped. */
    fun removed(groupId: String): NavigationGroups = NavigationGroups(
        groups.filterNot { it.id == groupId },
        membership.filterValues { it != groupId },
    )
}