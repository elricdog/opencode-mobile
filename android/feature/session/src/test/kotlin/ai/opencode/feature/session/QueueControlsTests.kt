package ai.opencode.feature.session

import ai.opencode.core.dependencies.UuidClient
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.session.SessionTestSupport.LockIsolated
import ai.opencode.feature.session.SessionTestSupport.append
import ai.opencode.feature.session.SessionTestSupport.receive
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.feature.session.SessionTestSupport.testSession
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodePendingInput
import ai.opencode.server.model.OpenCodeQuote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Queue pause and reorder (SMIOpenCode fork), as the desktop's queue panel drives them. */
class QueueControlsTests {
    private fun queued(id: String, text: String) = OpenCodePendingInput(id = id, text = text, delivery = OpenCodeDelivery.Queue)

    /** Pause per item: the row parks at once, the server is asked, a failure puts it back. */
    @Test fun pausingAQueuedMessageRevertsOnFailure() {
        for (fails in listOf(false, true)) pausingAQueuedMessageRevertsOnFailure(fails)
    }

    private fun pausingAQueuedMessageRevertsOnFailure(fails: Boolean) = sessionTest { h ->
        val session = testSession(id = "ses_pause", title = "Pause")
        val input = queued("msg_pause", "Hold that thought")
        val state = h.makeState(session = session, cachedItems = emptyList()).copy(
            isExternallyActive = true,
            queuedInputs = listOf(input),
        )
        val calls = LockIsolated(listOf<Pair<String, Boolean>>())
        val store = h.store(state) {
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                setPendingInputPaused = { _, sessionID, id, paused ->
                    assertEquals(session.id, sessionID)
                    calls.append(id to paused)
                    if (fails) throw OpenCodeClientError("The server returned HTTP 409.", statusCode = 409)
                },
                pendingInputs = { _, _ -> listOf(input) },
            )
        }
        store.exhaustive = false
        store.send(Action.PendingInputPausedTapped(input.id, true))
        assertEquals("Parked at once", true, store.state.queuedInputs.single().paused)
        assertEquals(listOf(input.id to true), calls.value)
        if (fails) {
            store.receive(Action.QueuePauseFailed::class)
            assertEquals("Back to running", false, store.state.queuedInputs.single().paused)
            assertTrue(store.state.pausedOverrides.isEmpty())
            assertTrue("Says why", store.state.items.any { it is ai.opencode.server.model.OpenCodeTranscriptItem.Info })
        }
        store.finish()
    }

    /** Pause-all: the session parks at once; the server's event is the word. */
    @Test fun pauseAllOptimisticallyParksTheSession() {
        for (fails in listOf(false, true)) pauseAllOptimisticallyParksTheSession(fails)
    }

    private fun pauseAllOptimisticallyParksTheSession(fails: Boolean) = sessionTest { h ->
        val session = testSession(id = "ses_pause_all", title = "Pause all")
        val state = h.makeState(session = session, cachedItems = emptyList()).copy(isExternallyActive = true)
        val calls = LockIsolated(listOf<Boolean>())
        val store = h.store(state) {
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                setQueuePaused = { _, sessionID, paused ->
                    assertEquals(session.id, sessionID)
                    calls.append(paused)
                    if (fails) throw OpenCodeClientError("The server returned HTTP 409.", statusCode = 409)
                },
                pendingInputs = { _, _ -> emptyList() },
            )
        }
        store.exhaustive = false
        store.send(Action.QueuePauseTapped(true))
        assertEquals("Parked at once", true, store.state.session?.queuePaused)
        assertEquals(listOf(true), calls.value)
        if (fails) {
            store.receive(Action.QueuePauseFailed::class)
            assertEquals("Still running", false, store.state.session?.queuePaused)
        } else {
            // The server's own event confirms it; a late "resumed" from another client wins.
            store.send(Action.InputPaused(session.id, null, false))
            assertEquals(false, store.state.session?.queuePaused)
        }
        store.finish()
    }

    /** Reorder: the changed suffix is re-admitted with fresh IDs, then the originals cancelled. */
    @Test fun movingAQueuedMessageRewritesTheChangedSuffix() = sessionTest { h ->
        val session = testSession(id = "ses_reorder", title = "Reorder")
        val a = queued("msg_a", "First")
        val b = queued("msg_b", "Second")
        val c = queued("msg_c", "Third")
        val state = h.makeState(session = session, cachedItems = emptyList()).copy(
            isExternallyActive = true,
            queuedInputs = listOf(a, b, c),
        )
        val sent = LockIsolated(listOf<Triple<String, String, OpenCodeDelivery>>())
        val cancelled = LockIsolated(listOf<String>())
        val store = h.store(state) {
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                pendingInputs = { _, _ -> listOf(a, b, c) },
                sendPrompt = { _, sessionID, text, _, files, messageID, delivery ->
                    assertEquals(session.id, sessionID)
                    assertTrue(files.isEmpty())
                    sent.append(Triple(messageID, text, delivery))
                },
                cancelPendingInput = { _, _, id -> cancelled.append(id) },
                message = { _, _, _ -> emptyList() },
            )
        }
        store.exhaustive = false
        store.send(Action.QueueRowMoved(c.id, 0))
        assertEquals("Moved at once", listOf("Third", "First", "Second"), store.state.queuedInputs.map { it.text })
        assertTrue(store.state.isReorderingQueue)
        store.receive(Action.QueueReorderFinished::class)
        store.receive(Action.PendingInputsRequested::class)
        // Only the suffix from the first difference is rewritten: all three, in their new order.
        assertEquals(listOf("Third", "First", "Second"), sent.value.map { it.second })
        assertEquals(List(3) { OpenCodeDelivery.Queue }, sent.value.map { it.third })
        // The originals go in the suffix's order: the moved row first.
        assertEquals(listOf(c.id, a.id, b.id), cancelled.value)
        val newIDs = store.state.queuedInputs.map { it.id }
        assertTrue(newIDs.none { it in listOf(a.id, b.id, c.id) })
        assertEquals(3, newIDs.toSet().size)
        store.finish()
    }

    /** An inbox that changed meanwhile refuses the rewrite; the queue stays as it was. */
    @Test fun aStaleInboxRefusesTheReorder() = sessionTest { h ->
        val session = testSession(id = "ses_stale", title = "Stale")
        val a = queued("msg_a", "First")
        val b = queued("msg_b", "Second")
        val state = h.makeState(session = session, cachedItems = emptyList()).copy(
            isExternallyActive = true,
            queuedInputs = listOf(a, b),
        )
        val sent = LockIsolated(listOf<String>())
        val store = h.store(state) {
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                // Another client delivered "a" and added one since the read.
                pendingInputs = { _, _ -> listOf(b, queued("msg_new", "Newest")) },
                sendPrompt = { _, _, _, _, _, messageID, _ -> sent.append(messageID) },
            )
        }
        store.exhaustive = false
        store.send(Action.QueueRowMoved(b.id, 0))
        store.receive(Action.QueueReorderFailed::class)
        assertTrue("Nothing was re-admitted", sent.value.isEmpty())
        assertEquals(listOf(a.id, b.id), store.state.queuedInputs.map { it.id })
        assertTrue(!store.state.isReorderingQueue)
        store.finish()
    }

    /** A row with quotes can't be re-admitted faithfully: the reorder is refused. */
    @Test fun aQuotedMessageIsNotReordered() = sessionTest { h ->
        val session = testSession(id = "ses_quoted", title = "Quoted")
        val a = queued("msg_a", "First")
        val b = queued("msg_b", "Second").copy(quotes = listOf(OpenCodeQuote(text = "a line", comment = null)))
        val state = h.makeState(session = session, cachedItems = emptyList()).copy(
            isExternallyActive = true,
            queuedInputs = listOf(a, b),
        )
        val sent = LockIsolated(listOf<String>())
        val store = h.store(state) {
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                pendingInputs = { _, _ -> listOf(a, b) },
                sendPrompt = { _, _, _, _, _, messageID, _ -> sent.append(messageID) },
            )
        }
        store.exhaustive = false
        store.send(Action.QueueRowMoved(b.id, 0))
        store.receive(Action.QueueReorderFailed::class)
        assertTrue(sent.value.isEmpty())
        assertEquals(listOf(a.id, b.id), store.state.queuedInputs.map { it.id })
        store.finish()
    }

    /** A message still in the outbox isn't the server's yet: no rewrite while it posts. */
    @Test fun aSendStillInFlightIsNotReordered() = sessionTest { h ->
        val session = testSession(id = "ses_inflight", title = "In flight")
        val a = queued("msg_a", "First")
        val b = queued("msg_b", "Second")
        val state = h.makeState(session = session, cachedItems = emptyList()).copy(
            isExternallyActive = true,
            queuedInputs = listOf(a, b),
            promptStates = mapOf(b.id to State.PromptState(requestEpoch = 0)),
        )
        val sent = LockIsolated(listOf<String>())
        val store = h.store(state) {
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                pendingInputs = { _, _ -> listOf(a, b) },
                sendPrompt = { _, _, _, _, _, messageID, _ -> sent.append(messageID) },
            )
        }
        store.exhaustive = false
        store.send(Action.QueueRowMoved(b.id, 0))
        store.receive(Action.QueueReorderFailed::class)
        assertTrue(sent.value.isEmpty())
        store.finish()
    }

    /** Moving the first row up (or past its own place) changes nothing. */
    @Test fun aNoOpMoveIsIgnored() = sessionTest { h ->
        val session = testSession(id = "ses_noop", title = "No-op")
        val a = queued("msg_a", "First")
        val b = queued("msg_b", "Second")
        val state = h.makeState(session = session, cachedItems = emptyList()).copy(
            isExternallyActive = true,
            queuedInputs = listOf(a, b),
        )
        val sent = LockIsolated(listOf<String>())
        val store = h.store(state) {
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                pendingInputs = { _, _ -> listOf(a, b) },
                sendPrompt = { _, _, _, _, _, messageID, _ -> sent.append(messageID) },
            )
        }
        store.exhaustive = false
        store.send(Action.QueueRowMoved(a.id, 0))
        store.send(Action.QueueRowMoved(b.id, 1))
        assertTrue(sent.value.isEmpty())
        assertEquals(listOf(a.id, b.id), store.state.queuedInputs.map { it.id })
        store.finish()
    }

    /** The optimistic row keeps its place's images and position entries under the fresh ID. */
    @Test fun aReorderKeepsTheRowImagesUnderTheirNewID() = sessionTest { h ->
        val session = testSession(id = "ses_images", title = "Images")
        val a = queued("msg_a", "First")
        val b = queued("msg_b", "Second")
        val state = h.makeState(session = session, cachedItems = emptyList()).copy(
            isExternallyActive = true,
            queuedInputs = listOf(a, b),
            pendingPromptPositions = mapOf(
                b.id to State.PendingPromptPosition(precedingPromptIDs = setOf("msg_a"), precedingMessageIDs = emptySet(), requestEpoch = 2),
            ),
            queuedInputImages = mapOf(b.id to emptyList()),
        )
        val store = h.store(state) {
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                pendingInputs = { _, _ -> listOf(a, b) },
                sendPrompt = { _, _, _, _, _, _, _ -> },
                cancelPendingInput = { _, _, _ -> },
                message = { _, _, _ -> emptyList() },
            )
        }
        store.exhaustive = false
        store.send(Action.QueueRowMoved(b.id, 0))
        val newBID = store.state.queuedInputs.first().id
        assertNotEquals(b.id, newBID)
        assertEquals(setOf("msg_a"), store.state.pendingPromptPositions[newBID]?.precedingPromptIDs)
        assertTrue(store.state.queuedInputImages.containsKey(newBID))
        store.finish()
    }
}
