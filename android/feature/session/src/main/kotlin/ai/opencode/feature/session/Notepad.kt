package ai.opencode.feature.session

import ai.opencode.server.model.OpenCodeJSONValue

/** One category tab of a session's notepad. */
data class NotepadTab(val id: String, val name: String)

/** One annotation. An absent [tabId] places it under Uncategorized. */
data class NotepadNote(
    val id: String,
    val tabId: String?,
    val title: String,
    val markdown: String,
    val created: Long,
    val updated: Long,
)

/**
 * A session's notepad, stored in the session metadata under [metadataKey] so it rides the session
 * across devices, as the desktop's does. Absent or malformed metadata reads as [empty].
 */
data class NotepadData(val tabs: List<NotepadTab>, val notes: List<NotepadNote>) {
    companion object {
        const val metadataKey = "notepad"

        val empty = NotepadData(emptyList(), emptyList())

        fun fromMetadata(metadata: Map<String, OpenCodeJSONValue>?): NotepadData {
            val raw = metadata?.get(metadataKey)?.obj ?: return empty
            val tabs = (raw["tabs"] as? OpenCodeJSONValue.Array)?.values?.mapNotNull { tab ->
                val values = tab.obj ?: return@mapNotNull null
                val id = values["id"]?.string ?: return@mapNotNull null
                val name = values["name"]?.string ?: return@mapNotNull null
                NotepadTab(id, name)
            }.orEmpty()
            val notes = (raw["notes"] as? OpenCodeJSONValue.Array)?.values?.mapNotNull { note ->
                val values = note.obj ?: return@mapNotNull null
                val id = values["id"]?.string ?: return@mapNotNull null
                val title = values["title"]?.string ?: ""
                val markdown = values["markdown"]?.string ?: ""
                val created = (values["created"] as? OpenCodeJSONValue.Number)?.value?.toLong() ?: 0L
                val updated = (values["updated"] as? OpenCodeJSONValue.Number)?.value?.toLong() ?: created
                NotepadNote(id, values["tabId"]?.string, title, markdown, created, updated)
            }.orEmpty()
            return NotepadData(tabs, notes)
        }

        /** The metadata to write back, keeping every other key the session carries. */
        fun toMetadata(metadata: Map<String, OpenCodeJSONValue>?, data: NotepadData): Map<String, OpenCodeJSONValue> {
            val notepad = OpenCodeJSONValue.Object(
                mapOf(
                    "tabs" to OpenCodeJSONValue.Array(data.tabs.map { tab ->
                        OpenCodeJSONValue.Object(mapOf("id" to OpenCodeJSONValue.Str(tab.id), "name" to OpenCodeJSONValue.Str(tab.name)))
                    }),
                    "notes" to OpenCodeJSONValue.Array(data.notes.map { note ->
                        OpenCodeJSONValue.Object(
                            buildMap {
                                put("id", OpenCodeJSONValue.Str(note.id))
                                note.tabId?.let { put("tabId", OpenCodeJSONValue.Str(it)) }
                                put("title", OpenCodeJSONValue.Str(note.title))
                                put("markdown", OpenCodeJSONValue.Str(note.markdown))
                                put("created", OpenCodeJSONValue.Number(note.created.toDouble()))
                                put("updated", OpenCodeJSONValue.Number(note.updated.toDouble()))
                            },
                        )
                    }),
                ),
            )
            return (metadata ?: emptyMap()) + (metadataKey to notepad)
        }

        fun addTab(data: NotepadData, name: String, id: String): NotepadData {
            val tab = NotepadTab(id, name)
            return data.copy(tabs = data.tabs + tab)
        }

        fun addNote(data: NotepadData, tabId: String?, title: String, now: Long, id: String): NotepadData {
            val note = NotepadNote(id, tabId, title, "", now, now)
            return data.copy(notes = data.notes + note)
        }

        fun updateNote(data: NotepadData, id: String, title: String?, markdown: String?, now: Long): NotepadData =
            data.copy(
                notes = data.notes.map { note ->
                    if (note.id != id) note
                    else note.copy(
                        title = title?.takeIf { it.isNotBlank() } ?: note.title,
                        markdown = markdown ?: note.markdown,
                        updated = now,
                    )
                },
            )

        fun removeNote(data: NotepadData, id: String): NotepadData =
            data.copy(notes = data.notes.filterNot { it.id == id })

        fun renameTab(data: NotepadData, id: String, name: String): NotepadData =
            data.copy(tabs = data.tabs.map { if (it.id == id) it.copy(name = name) else it })

        /** Removes the tab; its notes stay, uncategorized. */
        fun removeTab(data: NotepadData, id: String): NotepadData =
            data.copy(
                tabs = data.tabs.filterNot { it.id == id },
                notes = data.notes.map { if (it.tabId == id) it.copy(tabId = null) else it },
            )

        fun moveNote(data: NotepadData, id: String, tabId: String?): NotepadData =
            data.copy(notes = data.notes.map { if (it.id == id) it.copy(tabId = tabId) else it })
    }
}