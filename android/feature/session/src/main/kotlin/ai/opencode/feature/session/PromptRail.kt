package ai.opencode.feature.session

import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.feature.transcript.TranscriptEntry
import ai.opencode.server.model.OpenCodeTranscriptItem
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal enum class RailPromptKind { Text, Images, Files }

/** One prompt of the rail: its message ID and what its preview line reads. */
internal data class RailPrompt(val messageID: String, val kind: RailPromptKind, val text: String? = null)

/** One dot per sent prompt in every loaded row, oldest first. */
internal fun railPromptsFromItems(items: List<OpenCodeTranscriptItem>): List<RailPrompt> {
    val seen = HashSet<String>()
    val prompts = ArrayList<RailPrompt>()

    for (item in items) {
        val promptID = TranscriptEntry.promptID(item) ?: continue
        if (!seen.add(promptID)) continue

        val text = (item as? OpenCodeTranscriptItem.UserText)?.text
        val kind = when {
            !text.isNullOrBlank() -> RailPromptKind.Text
            item is OpenCodeTranscriptItem.UserImages -> RailPromptKind.Images
            else -> RailPromptKind.Files
        }
        prompts += RailPrompt(promptID, kind, text?.trim()?.lineSequence()?.firstOrNull())
    }

    return prompts
}

/**
 * One dot per sent prompt down the right edge. Tapping the rail opens a card listing every prompt's first
 * line; tapping one of its rows reveals that prompt in the transcript.
 */
@Composable
internal fun SessionPromptRail(
    prompts: List<RailPrompt>,
    onReveal: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(R.string.session_promptRail_label)

    if (prompts.size < 2) return

    var panelOpen by rememberSaveable { mutableStateOf(false) }

    BoxWithConstraints(modifier.semantics { contentDescription = label }) {
        // A long session's dots scroll inside the rail rather than running past the screen.
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 4.dp)
                .heightIn(max = with(LocalDensity.current) { constraints.maxHeight.toDp() })
                .verticalScroll(rememberScrollState()),
        ) {
            for (prompt in prompts) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(width = 40.dp, height = 28.dp)
                        .clip(OpenCodeShape.control)
                        .clickable { panelOpen = !panelOpen },
                ) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(OpenCodeTheme.colors.tertiaryText),
                    )
                }
            }
        }

        if (panelOpen) {
            Box(Modifier.matchParentSize().clickable { panelOpen = false })

            Column(
                Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 56.dp)
                    .widthIn(max = 300.dp)
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
                    .background(OpenCodeSurfaces.color, OpenCodeShape.card)
                    .openCodeHairline(OpenCodeShape.card)
                    .padding(vertical = 4.dp),
            ) {
                for (prompt in prompts) {
                    val preview = when (prompt.kind) {
                        RailPromptKind.Text -> prompt.text.orEmpty()
                        RailPromptKind.Images -> stringResource(R.string.session_promptRail_images)
                        RailPromptKind.Files -> stringResource(R.string.session_promptRail_files)
                    }

                    Text(
                        preview,
                        style = OpenCodeTextStyles.body,
                        color = OpenCodeTheme.colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onReveal(prompt.messageID)
                                panelOpen = false
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}
