package ai.opencode.feature.session

import ai.opencode.core.haptics.Haptic
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.strings.localized
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodePendingInput

// Queue pause and reorder (SMIOpenCode fork): per-item and session-wide pauses, and moving queued
// messages by re-admitting the changed suffix the way desktop's queue driver does.

/** The inbox: queued and steering messages, their pauses and their order. Null: the action passes on. */
internal fun SessionFeature.reduceQueueControls(state: State, action: Action): Reduced<State, Action>? {
    when (action) {
        is Action.InputPaused -> {
            if (state.session?.id != action.sessionID) return Reduced(state)
            val inputID = action.inputID ?: return Reduced(
                state.copy(session = state.session?.copy(queuePaused = action.paused)),
            )
            val index = state.queuedInputs.indexOfFirst { it.id == inputID }
            if (index < 0) return Reduced(state)
            val rows = state.queuedInputs.toMutableList().also { it[index] = it[index].copy(paused = action.paused) }
            return Reduced(state.copy(queuedInputs = rows, pausedOverrides = state.pausedOverrides - inputID))
        }

        is Action.QueuePauseTapped -> {
            val session = state.session ?: return Reduced(state)
            if (session.queuePaused == action.paused) return Reduced(state)
            haptics.play(Haptic.tap)
            val next = state.copy(session = session.copy(queuePaused = action.paused))
            return Reduced(next, setQueuePausedOnServer(action.paused, session.id, next.server))
        }

        is Action.PendingInputPausedTapped -> {
            val session = state.session ?: return Reduced(state)
            val index = state.queuedInputs.indexOfFirst { it.id == action.id }
            if (index < 0 || state.queuedInputs[index].paused == action.paused) return Reduced(state)
            haptics.play(Haptic.tap)
            val rows = state.queuedInputs.toMutableList().also { it[index] = it[index].copy(paused = action.paused) }
            val next = state.copy(queuedInputs = rows, pausedOverrides = state.pausedOverrides + (action.id to action.paused))
            return Reduced(next, setPendingInputPausedOnServer(action.id, action.paused, session.id, next.server))
        }

        is Action.QueuePauseFailed -> {
            if (state.session?.id != action.sessionID) return Reduced(state)
            var next = state
            if (action.inputID == null) {
                next = next.copy(session = next.session?.copy(queuePaused = !action.paused))
            } else {
                val index = next.queuedInputs.indexOfFirst { it.id == action.inputID }
                if (index >= 0) {
                    val rows = next.queuedInputs.toMutableList().also { it[index] = it[index].copy(paused = !action.paused) }
                    next = next.copy(queuedInputs = rows)
                }
                next = next.copy(pausedOverrides = next.pausedOverrides - action.inputID)
            }
            haptics.play(Haptic.error)
            return Reduced(appendInfo(next, localized(R.string.session_queue_pause_failed_details, action.error.message)), fetchQueuedInputs(next.server, action.sessionID))
        }

        is Action.QueueRowMoved -> return moveQueueRow(state, action)

        Action.QueueReorderFinished -> return Reduced(state.copy(isReorderingQueue = false))

        is Action.QueueReorderFailed -> {
            if (state.session?.id != action.sessionID) return Reduced(state)
            haptics.play(Haptic.error)
            val next = state.copy(queuedInputs = action.restoring, isReorderingQueue = false)
            val message = when (action.reason) {
                Action.QueueReorderFailed.Reason.Changed -> localized(R.string.session_queue_reorder_changed)
                Action.QueueReorderFailed.Reason.Unsupported -> localized(R.string.session_queue_reorder_unsupported)
            }
            val details = action.error?.let { localized(R.string.session_queue_reorder_failed_details, it.message) }
            return Reduced(appendInfo(next, if (details == null) message else "$message $details"), fetchQueuedInputs(next.server, action.sessionID))
        }

        else -> return null
    }
}

private fun isPlainQueued(input: OpenCodePendingInput): Boolean =
    !input.isCompaction && input.notice == null && input.delivery == OpenCodeDelivery.Queue

/** Moves a pill row to [Action.QueueRowMoved.toIndex] among the pill's rows, rewriting the changed suffix on the server. */
private fun SessionFeature.moveQueueRow(state: State, action: Action.QueueRowMoved): Reduced<State, Action> {
    val session = state.session ?: return Reduced(state)
    if (state.isReorderingQueue) return Reduced(state)
    val rows = state.queuedInputs
    val from = rows.indexOfFirst { it.id == action.id }
    if (from < 0 || !isPlainQueued(rows[from])) return Reduced(state)
    val pillRows = rows.filter(::isPlainQueued)
    val fromPill = pillRows.indexOfFirst { it.id == action.id }
    if (action.toIndex !in pillRows.indices || action.toIndex == fromPill) return Reduced(state)
    // The full inbox order with the row moved among the plain queued ones; other rows keep their places.
    val withoutTarget = rows.toMutableList().also { it.removeAt(from) }
    val pillWithout = withoutTarget.filter(::isPlainQueued)
    val insertAt = if (action.toIndex < pillWithout.size) withoutTarget.indexOf(pillWithout[action.toIndex]) else withoutTarget.size
    val desired = withoutTarget.toMutableList().also { it.add(insertAt, rows[from]) }
    var firstDiff = 0
    while (firstDiff < rows.size && rows[firstDiff].id == desired[firstDiff].id) firstDiff++
    if (firstDiff >= rows.size) return Reduced(state)
    val suffix = desired.drop(firstDiff)
    // Desktop refuses queued control items; a row with quotes, source or inline files can't be
    // re-admitted faithfully, and one still in the outbox isn't the server's yet.
    for (row in suffix) {
        if (row.quotes.isNotEmpty() || row.source != null || row.inlineFiles.isNotEmpty()) {
            return Reduced(state, rejectReorder(session.id, Action.QueueReorderFailed.Reason.Unsupported, rows))
        }
        if (state.promptStates[row.id]?.admission == State.PromptState.Admission.sent) {
            return Reduced(state, rejectReorder(session.id, Action.QueueReorderFailed.Reason.Unsupported, rows))
        }
    }
    val newIDs = suffix.associate { it.id to serverID.messageID() }
    val optimistic = desired.map { row -> newIDs[row.id]?.let { row.copy(id = it) } ?: row }
    var next = state.copy(queuedInputs = optimistic, isReorderingQueue = true)
    for ((oldID, newID) in newIDs) {
        next.pendingPromptPositions[oldID]?.let { position ->
            next = next.copy(pendingPromptPositions = (next.pendingPromptPositions - oldID) + (newID to position))
        }
        next.queuedInputImages[oldID]?.let { images ->
            next = next.copy(queuedInputImages = (next.queuedInputImages - oldID) + (newID to images))
        }
    }
    haptics.play(Haptic.tap)
    return Reduced(next, reorderOnServer(session.id, suffix.map { it.id to newIDs.getValue(it.id) }, rows, next.server))
}

private fun SessionFeature.rejectReorder(
    sessionID: String,
    reason: Action.QueueReorderFailed.Reason,
    restoring: List<OpenCodePendingInput>,
): Effect<Action> {
    haptics.play(Haptic.error)
    return Effect.send(Action.QueueReorderFailed(sessionID, reason, restoring))
}

/** Re-admits the changed suffix with fresh IDs, then cancels the originals; a failure withdraws the copies. */
private fun SessionFeature.reorderOnServer(
    sessionID: String,
    changes: List<Pair<String, String>>,
    restoring: List<OpenCodePendingInput>,
    server: ai.opencode.server.OpenCodeServer,
): Effect<Action> {
    val client = openCodeClient
    return Effect.run { send ->
        val admitted = mutableListOf<String>()
        try {
            // Rows changed meanwhile make the rewrite stale; the queue as it stands wins.
            if (client.pendingInputs(server, sessionID).map { it.id } != restoring.map { it.id }) {
                send(Action.QueueReorderFailed(sessionID, Action.QueueReorderFailed.Reason.Changed, restoring))
                return@run
            }
            for ((oldID, newID) in changes) {
                val row = restoring.first { it.id == oldID }
                client.sendPrompt(server, sessionID, row.text, emptyList(), row.files, newID, OpenCodeDelivery.Queue)
                admitted += newID
            }
            for ((oldID, _) in changes) client.cancelPendingInput(server, sessionID, oldID)
        } catch (error: OpenCodeClientError) {
            for (newID in admitted) runCatching { client.cancelPendingInput(server, sessionID, newID) }
            send(Action.QueueReorderFailed(sessionID, Action.QueueReorderFailed.Reason.Unsupported, restoring, error))
            return@run
        }
        send(Action.QueueReorderFinished)
        send(Action.PendingInputsRequested(sessionID))
    }
}

private fun SessionFeature.setQueuePausedOnServer(paused: Boolean, sessionID: String, server: ai.opencode.server.OpenCodeServer): Effect<Action> {
    val client = openCodeClient
    return Effect.run { send ->
        try {
            client.setQueuePaused(server, sessionID, paused)
        } catch (error: OpenCodeClientError) {
            send(Action.QueuePauseFailed(sessionID, null, paused, error))
        }
    }
}

private fun SessionFeature.setPendingInputPausedOnServer(
    inputID: String,
    paused: Boolean,
    sessionID: String,
    server: ai.opencode.server.OpenCodeServer,
): Effect<Action> {
    val client = openCodeClient
    return Effect.run { send ->
        try {
            client.setPendingInputPaused(server, sessionID, inputID, paused)
        } catch (error: OpenCodeClientError) {
            send(Action.QueuePauseFailed(sessionID, inputID, paused, error))
        }
    }
}
