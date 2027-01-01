package ai.opencode.feature.session

import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.asContextElement
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.Store
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.feature.session.SessionTestSupport.testServer
import ai.opencode.feature.session.SessionTestSupport.testSession
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.model.OpenCodeTranscriptPage
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** The prompt rail on the real session screen, over a session far longer than its first page. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class PromptRailTests {
    @get:Rule val isolation = TestIsolationRule()

    private val turns = 60
    private val history: List<OpenCodeTranscriptItem> = (0 until turns).flatMap { turn ->
        listOf(OpenCodeTranscriptItem.UserText(id = "msg_$turn", text = "Prompt number $turn")) +
            (0 until 4).map { OpenCodeTranscriptItem.AssistantMarkdown("reply_$turn-text-$it", "Answer $turn part $it.\n\nMore text.\n\nAnd more.") }
    }

    @Test fun everyPromptIsListedOnEntryWithoutScrolling() = onScreen { screen ->
        screen.openRail()
        assertEquals((0 until turns).map { "Prompt number $it" }, screen.previews())
    }

    @Test fun oneTapTravelsToALoadedPromptOutsideTheWindow() = onScreen { screen ->
        screen.openRail()
        screen.tapPreview("Prompt number 50")
        screen.assertAtTop("Prompt number 50")
    }

    @Test fun oneTapTravelsToTheFirstPrompt() = onScreen { screen ->
        screen.openRail()
        screen.tapPreview("Prompt number 0")
        screen.assertAtTop("Prompt number 0")
    }

    @Test fun aSecondPromptIsAlsoOneTapAway() = onScreen { screen ->
        screen.openRail()
        screen.tapPreview("Prompt number 20")
        screen.assertAtTop("Prompt number 20")
        screen.openRail()
        screen.tapPreview("Prompt number 57")
        screen.assertAtTop("Prompt number 57")
    }

    @Test fun aTapWhileAnOlderPageIsLoadingStillTravels() = onScreen { screen ->
        screen.openRail()
        screen.store.send(Action.ShowEarlierTapped)
        screen.store.send(Action.FillEarlierHistory)
        assertTrue("A page is on its way", screen.store.state.isLoadingEarlier)
        screen.tapPreview("Prompt number 3")
        screen.assertAtTop("Prompt number 3")
    }

    @Test fun theSamePromptCanBePickedAgain() = onScreen { screen ->
        repeat(2) {
            screen.openRail()
            screen.tapPreview("Prompt number 30")
            screen.assertAtTop("Prompt number 30")
            screen.openRail()
            screen.tapPreview("Prompt number 5")
            screen.assertAtTop("Prompt number 5")
        }
    }

    @Test fun aPageDroppedByARefreshDoesNotDropTheJump() = sessionTest { h ->
        val state = h.makeState(cachedItems = history.takeLast(30), hasRenderedFirstContentFrame = true)
            .copy(initialTranscriptIsFresh = true, earlierHistoryGeneration = 1, pendingPromptRevealID = "msg_0")
        val store = h.store(state) {
            this[OpenCodeClient] = this[OpenCodeClient].copy(historyPage = { _, _, _ -> awaitCancellation() })
        }
        store.exhaustive = false
        store.send(Action.EarlierHistoryResponse("ses_1", 0, null, Result.success(OpenCodeTranscriptPage(history.takeLast(80), next = "220"))))
        assertTrue(store.state.isLoadingEarlier)
        assertEquals("msg_0", store.state.pendingPromptRevealID)
        h.skipInFlightEffects()
    }

    @Test fun previewsReadThePromptsWordsAheadOfItsAttachments() {
        val items = listOf(
            OpenCodeTranscriptItem.UserImages("msg_a-images", emptyList()),
            OpenCodeTranscriptItem.UserText("msg_a", "\n  Look at this  \nmore"),
            OpenCodeTranscriptItem.UserImages("msg_b-images", emptyList()),
        )
        assertEquals(
            listOf(RailPrompt("msg_a", RailPrompt.Kind.Text, "Look at this"), RailPrompt("msg_b", RailPrompt.Kind.Images)),
            railPrompts(items),
        )
    }

    private fun onScreen(block: (Screen) -> Unit) {
        val dependencies = DependencyValues.testing().update {
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                promptPage = { _, _, cursor ->
                    val prompts = history.filterIsInstance<OpenCodeTranscriptItem.UserText>()
                    val end = cursor?.toInt() ?: prompts.size
                    val start = maxOf(0, end - 25)
                    OpenCodeTranscriptPage(prompts.subList(start, end), next = "$start")
                },
                historyPage = { _, _, cursor ->
                    delay(100)
                    val end = cursor?.toInt() ?: history.size
                    val start = maxOf(0, end - 80)
                    OpenCodeTranscriptPage(history.subList(start, end), next = if (start > 0) "$start" else null)
                },
            )
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + dependencies.asContextElement())
        val store = DependencyValues.withValues(dependencies) {
            val feature = SessionFeature()
            val initial = SessionFeature.State.session(testServer, testSession(), cachedItems = history.takeLast(30))
                .copy(readsOnView = false, isLoading = false, initialTranscriptIsFresh = true)
            // Only the transcript's own actions run: the screen's other work needs a whole server.
            Store(initial, Reducer<SessionFeature.State, Action> { state, action ->
                if (action.isTranscript) feature.reduce(state, action) else Reduced(state)
            }, dependencies, scope)
        }
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        try {
            view.setContent { OpenCodeAppTheme { SessionView(store = store) } }
            block(Screen(view, store))
        } finally {
            // Compose's frame dispatcher outlives the test: leave it no frame half scheduled.
            view.disposeComposition()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            activity.finish()
            store.close()
            scope.cancel()
        }
    }

    private val Action.isTranscript: Boolean
        get() = when (this) {
            Action.FirstContentFrameRendered, Action.RenderedWindowSettled, Action.ShowEarlierTapped, Action.FillEarlierHistory,
            Action.PromptRailAppeared, is Action.PromptIndexLoaded, is Action.PromptRevealConsumed,
            is Action.TranscriptBrowsingChanged, is Action.EarlierHistoryResponse, is Action.PromptRevealTapped,
            -> true
            else -> false
        }

    private class Screen(private val view: ComposeView, val store: Store<SessionFeature.State, Action>) {
        init {
            pump()
        }

        fun openRail() {
            val rail = nodes().firstOrNull { "Session prompts" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            assertNotNull("The rail is on screen", rail)
            click(tree(rail!!).first { SemanticsActions.OnClick in it.config })
        }

        fun previews(): List<String> = previewNodes().map { it.first }

        fun tapPreview(text: String) = click(previewNodes().first { it.first == text }.second)

        fun assertAtTop(text: String) {
            val list = nodes().first { it.config.getOrNull(SemanticsProperties.TestTag) == "transcript-list" }
            val row = tree(list).firstOrNull { node -> node.texts().any { it == text } }
            val shown = tree(list).flatMap { it.texts() }.filter { it.startsWith("Prompt") }
            assertNotNull("\"$text\" is drawn after one tap; the list shows $shown", row)
            val top = row!!.boundsInRoot.top
            assertTrue("\"$text\" is at the top of the list, not at $top of ${list.boundsInRoot.height}", top < list.boundsInRoot.height / 3)
        }

        /** The preview card's rows: clickable texts outside the transcript list. */
        private fun previewNodes(): List<Pair<String, SemanticsNode>> = nodes()
            .filter { SemanticsActions.OnClick in it.config }
            .mapNotNull { node -> tree(node).flatMap { it.texts() }.firstOrNull { it.startsWith("Prompt number") }?.let { it to node } }

        private fun click(node: SemanticsNode) {
            node.config[SemanticsActions.OnClick].action!!.invoke()
            pump()
        }

        private fun nodes(): List<SemanticsNode> = roots(view).flatMap { tree(it.semanticsOwner.unmergedRootSemanticsNode) }

        private fun tree(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::tree)

        private fun SemanticsNode.texts(): List<String> = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

        private fun roots(view: View): List<RootForTest> = when (view) {
            is RootForTest -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
            else -> emptyList()
        }

        private fun pump() = repeat(60) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
        }
    }
}
