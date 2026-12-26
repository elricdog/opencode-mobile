package ai.opencode.feature.session

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.feature.session.sheet.clientError
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeJSONValue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The per-session notepad: category tabs and markdown notes, autosaved (debounced) into the
 * session metadata under its `notepad` key, as the desktop's does. Opened from the session's … menu.
 */
class NotepadFeature : Reducer<NotepadFeature.State, NotepadFeature.Action> {
    data class State(
        val server: OpenCodeServer,
        val sessionID: String,
        /** The session's metadata as loaded, so a save keeps every key but `notepad`. */
        val metadata: Map<String, OpenCodeJSONValue>?,
        val data: NotepadData = NotepadData.empty,
        /** The selected category; null is Uncategorized. */
        val activeTabId: String? = null,
        /** The note being edited; null shows the tab's notes list. */
        val activeNoteId: String? = null,
        /** The name typed for a new tab while [isAddingTab]. */
        val newTabName: String = "",
        val isAddingTab: Boolean = false,
        val saveState: SaveState = SaveState.Idle,
        val failure: OpenCodeClientError? = null,
    ) {
        enum class SaveState { Idle, Saving, Saved, Failed }

        val activeNote: NotepadNote? get() = data.notes.firstOrNull { it.id == activeNoteId }
        val notesInActiveTab: List<NotepadNote> get() = data.notes.filter { it.tabId == activeTabId }
    }

    sealed interface Action {
        data class TabSelected(val tabId: String?) : Action
        data class NoteTapped(val noteId: String) : Action
        data object BackToList : Action
        data object NoteAdded : Action
        data class NoteTitleChanged(val title: String) : Action
        data class NoteMarkdownChanged(val markdown: String) : Action
        data class NoteRemoved(val noteId: String) : Action
        data object AddTabTapped : Action
        data class TabNameChanged(val name: String) : Action
        data object TabAddSubmitted : Action
        data class TabRemoved(val tabId: String) : Action
        data object AutosaveElapsed : Action
        data class SaveFinished(val error: OpenCodeClientError?) : Action
        data object FailureDismissed : Action
    }

    private enum class CancelID { Autosave }

    private companion object {
        val AutosaveDebounce = 600.milliseconds
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> {
        val haptics = dependency(HapticsClient)
        return when (action) {
            is Action.TabSelected -> Reduced(state.copy(activeTabId = action.tabId, activeNoteId = null, isAddingTab = false))

            is Action.NoteTapped -> Reduced(state.copy(activeNoteId = action.noteId, isAddingTab = false))

            Action.BackToList -> Reduced(state.copy(activeNoteId = null))

            Action.NoteAdded -> {
                val now = now()
                val id = dependency(UuidClient).next().toString()
                val data = NotepadData.addNote(state.data, state.activeTabId, "", now, id)
                autosave(state.copy(data = data, activeNoteId = id, isAddingTab = false))
            }

            is Action.NoteTitleChanged -> {
                val id = state.activeNoteId ?: return Reduced(state)
                autosave(state.copy(data = editNote(state.data, id) { it.copy(title = action.title, updated = now()) }))
            }

            is Action.NoteMarkdownChanged -> {
                val id = state.activeNoteId ?: return Reduced(state)
                autosave(state.copy(data = editNote(state.data, id) { it.copy(markdown = action.markdown, updated = now()) }))
            }

            is Action.NoteRemoved -> {
                val data = NotepadData.removeNote(state.data, action.noteId)
                autosave(state.copy(data = data, activeNoteId = if (state.activeNoteId == action.noteId) null else state.activeNoteId))
            }

            Action.AddTabTapped -> Reduced(state.copy(isAddingTab = true, newTabName = "", activeNoteId = null))

            is Action.TabNameChanged -> Reduced(state.copy(newTabName = action.name))

            Action.TabAddSubmitted -> {
                val name = state.newTabName.trim()
                if (name.isEmpty()) return Reduced(state.copy(isAddingTab = false))
                val id = dependency(UuidClient).next().toString()
                val data = NotepadData.addTab(state.data, name, id)
                autosave(state.copy(data = data, activeTabId = id, isAddingTab = false, newTabName = ""))
            }

            is Action.TabRemoved -> {
                val data = NotepadData.removeTab(state.data, action.tabId)
                autosave(
                    state.copy(
                        data = data,
                        activeTabId = if (state.activeTabId == action.tabId) null else state.activeTabId,
                        activeNoteId = null,
                    ),
                )
            }

            Action.AutosaveElapsed -> {
                val client = dependency(OpenCodeClient)
                val server = state.server
                val sessionID = state.sessionID
                val metadata = state.metadata
                val data = state.data
                Reduced(
                    state.copy(saveState = State.SaveState.Saving, failure = null),
                    Effect.run { send ->
                        val error = clientError { client.updateSessionMetadata(server, sessionID, NotepadData.toMetadata(metadata, data)) }
                        send(Action.SaveFinished(error))
                    },
                )
            }

            is Action.SaveFinished -> {
                if (action.error == null) Reduced(state.copy(saveState = State.SaveState.Saved, failure = null))
                else {
                    haptics.play(Haptic.error)
                    Reduced(state.copy(saveState = State.SaveState.Failed, failure = action.error))
                }
            }

            Action.FailureDismissed -> Reduced(state.copy(failure = null, saveState = State.SaveState.Idle))
        }
    }

    private fun now(): Long = dependency(DateClient).now().toEpochMilli()

    private fun editNote(data: NotepadData, id: String, transform: (NotepadNote) -> NotepadNote): NotepadData =
        data.copy(notes = data.notes.map { if (it.id == id) transform(it) else it })

    /** Records [state] and schedules a debounced save of its data, cancelling any pending one. */
    private fun autosave(state: State): Reduced<State, Action> {
        val clock = dependency(Clock)
        return Reduced(
            state.copy(saveState = State.SaveState.Idle),
            Effect.run { send ->
                clock.sleep(AutosaveDebounce)
                send(Action.AutosaveElapsed)
            }.cancellable(CancelID.Autosave, cancelInFlight = true),
        )
    }
}