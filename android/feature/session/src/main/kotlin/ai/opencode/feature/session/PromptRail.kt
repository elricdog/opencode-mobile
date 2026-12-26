package ai.opencode.feature.session

import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.observe
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.transcript.TranscriptEntry
import ai.opencode.feature.transcript.list.TranscriptBorrowedDrag
import ai.opencode.feature.transcript.list.passesDragsToTranscript
import ai.opencode.server.model.OpenCodeTranscriptItem
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min

/** One prompt of the rail: its message ID and what its preview line reads. */
data class RailPrompt(val messageID: String, val kind: Kind, val text: String? = null) {
    enum class Kind { Text, Images, Files }
}

/** The prompts in [items], in order. A prompt's images and files are items of their own, ahead of its text. */
internal fun railPrompts(items: List<OpenCodeTranscriptItem>): List<RailPrompt> {
    val prompts = LinkedHashMap<String, RailPrompt>()
    for (item in items) {
        val id = TranscriptEntry.promptID(item) ?: continue
        val line = (item as? OpenCodeTranscriptItem.UserText)?.let { text ->
            (listOf(text.text) + text.quotes.map { it.text }).firstNotNullOfOrNull { source ->
                source.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty)
            }
        }
        val known = prompts[id]
        when {
            line != null -> prompts[id] = RailPrompt(id, RailPrompt.Kind.Text, line)
            known == null -> prompts[id] = RailPrompt(id, if (item is OpenCodeTranscriptItem.UserImages) RailPrompt.Kind.Images else RailPrompt.Kind.Files)
        }
    }
    return prompts.values.toList()
}

/** Every prompt of the session: the server's list, plus loaded ones it doesn't have (just sent, or older than its pages so far). */
internal val State.railPrompts: List<RailPrompt>
    get() {
        val loaded = railPrompts(hidingUndone(items))
        val undone = session?.revertMessageID
        val indexed = if (undone == null) indexedPrompts else indexedPrompts.takeWhile { it.messageID != undone }
        if (indexed.isEmpty()) return loaded
        val known = indexed.mapTo(HashSet()) { it.messageID }
        val firstKnown = loaded.indexOfFirst { it.messageID in known }.coerceAtLeast(0)
        return loaded.take(firstKnown) + indexed + loaded.drop(firstKnown).filter { it.messageID !in known }
    }

/**
 * One dot per prompt of the session in a pill at the right edge. The pill is one button: it opens a
 * card with every prompt's first line, and tapping a line takes the transcript to that prompt.
 */
@Composable
internal fun SessionPromptRail(store: StoreOf<State, Action>, transcript: TranscriptBorrowedDrag, modifier: Modifier = Modifier) {
    val sessionID by store.observe { it.session?.id }
    val isFresh by store.observe { it.initialTranscriptIsFresh }
    LaunchedEffect(sessionID, isFresh) { if (sessionID != null) store.send(Action.PromptRailAppeared) }

    val prompts by store.observe { it.railPrompts }
    if (prompts.size < 2) return

    var isOpen by remember(sessionID) { mutableStateOf(false) }
    BackHandler(isOpen) { isOpen = false }

    BoxWithConstraints(modifier) {
        val room = maxHeight * MAX_HEIGHT_SHARE
        if (isOpen) {
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { isOpen = false } })
        }
        RailPill(
            count = prompts.size,
            room = room,
            onClick = { isOpen = !isOpen },
            modifier = Modifier.align(Alignment.CenterEnd).passesDragsToTranscript(transcript),
        )
        if (isOpen) {
            PromptCard(
                prompts = prompts,
                onPick = {
                    isOpen = false
                    store.send(Action.PromptRevealTapped(it))
                },
                modifier = Modifier.align(Alignment.CenterEnd).padding(start = 16.dp, end = CARD_INSET).heightIn(max = room),
            )
        }
    }
}

@Composable
private fun RailPill(count: Int, room: Dp, onClick: () -> Unit, modifier: Modifier) {
    val label = stringResource(R.string.session_promptRail_label)
    // Past the point where dots would merge, fewer are drawn; the card still lists every prompt.
    val drawn = count.coerceAtMost(((room - PILL_PADDING * 2) / MIN_PITCH).toInt().coerceAtLeast(2))
    val pitch = min(PITCH, (room - PILL_PADDING * 2) / drawn)
    val dot = OpenCodeTheme.colors.secondaryText
    Box(
        contentAlignment = Alignment.CenterEnd,
        modifier = modifier
            .width(48.dp)
            .heightIn(min = 48.dp)
            .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .padding(end = 2.dp),
    ) {
        Canvas(
            Modifier
                .background(OpenCodeSurfaces.color.copy(alpha = 0.85f), CircleShape)
                .openCodeHairline(CircleShape)
                .size(width = PILL_WIDTH, height = pitch * drawn + PILL_PADDING * 2),
        ) {
            val radius = min(DOT, pitch * 0.6f).toPx() / 2
            repeat(drawn) { index ->
                drawCircle(dot, radius, Offset(size.width / 2, (PILL_PADDING + pitch * (index + 0.5f)).toPx()))
            }
        }
    }
}

@Composable
private fun PromptCard(prompts: List<RailPrompt>, onPick: (String) -> Unit, modifier: Modifier) {
    Column(
        modifier
            .widthIn(max = 320.dp)
            .background(OpenCodeSurfaces.color, OpenCodeShape.card)
            .openCodeHairline(OpenCodeShape.card)
            .clip(OpenCodeShape.card)
            .verticalScroll(rememberScrollState())
            .padding(vertical = 4.dp),
    ) {
        for (prompt in prompts) {
            Text(
                when (prompt.kind) {
                    RailPrompt.Kind.Text -> prompt.text.orEmpty()
                    RailPrompt.Kind.Images -> stringResource(R.string.session_promptRail_images)
                    RailPrompt.Kind.Files -> stringResource(R.string.session_promptRail_files)
                },
                style = OpenCodeTextStyles.body,
                color = OpenCodeTheme.colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onPick(prompt.messageID) }
                    .height(48.dp)
                    .wrapContentHeight()
                    .padding(horizontal = 12.dp),
            )
        }
    }
}

private const val MAX_HEIGHT_SHARE = 0.6f
private val PILL_WIDTH = 14.dp
private val PILL_PADDING = 5.dp
private val PITCH = 9.dp
private val MIN_PITCH = 3.dp
private val DOT = 5.dp
private val CARD_INSET = 24.dp
