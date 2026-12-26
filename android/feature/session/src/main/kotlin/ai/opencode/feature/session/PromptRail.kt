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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private data class RailPrompt(val messageID: String, val kind: RailPromptKind, val text: String? = null)

private enum class RailPromptKind { Text, Images, Files }

/** One dot per sent prompt in the drawn window. A tap previews that prompt's first line; a second tap reveals it. */
@Composable
fun SessionPromptRail(
    entries: List<TranscriptEntry>,
    onReveal: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(R.string.session_promptRail_label)
    val imagesLabel = stringResource(R.string.session_promptRail_images)
    val filesLabel = stringResource(R.string.session_promptRail_files)

    val prompts = remember(entries) { railPrompts(entries) }

    if (prompts.size < 2) return

    var selectedID by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(prompts, selectedID) {
        val selected = selectedID ?: return@LaunchedEffect
        if (prompts.none { it.messageID == selected }) selectedID = null
    }

    val preview = prompts.firstOrNull { it.messageID == selectedID }?.let { prompt ->
        when (prompt.kind) {
            RailPromptKind.Text -> prompt.text.orEmpty()
            RailPromptKind.Images -> imagesLabel
            RailPromptKind.Files -> filesLabel
        }
    }

    Box(modifier.semantics { contentDescription = label }) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
        ) {
            for (prompt in prompts) {
                val selected = prompt.messageID == selectedID
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(OpenCodeShape.control)
                        .clickable {
                            if (selected) {
                                onReveal(prompt.messageID)
                                selectedID = null
                            } else {
                                selectedID = prompt.messageID
                            }
                        },
                ) {
                    Box(
                        Modifier
                            .size(if (selected) 9.dp else 7.dp)
                            .clip(CircleShape)
                            .background(if (selected) OpenCodeTheme.colors.signal else OpenCodeTheme.colors.tertiaryText),
                    )
                }
            }
        }

        if (preview != null) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 56.dp)
                    .widthIn(max = 280.dp)
                    .background(OpenCodeSurfaces.color, OpenCodeShape.card)
                    .openCodeHairline(OpenCodeShape.card)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    preview,
                    style = OpenCodeTextStyles.body,
                    color = OpenCodeTheme.colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun railPrompts(entries: List<TranscriptEntry>): List<RailPrompt> {
    val seen = HashSet<String>()
    val prompts = ArrayList<RailPrompt>()

    for (entry in entries) {
        val items = when (entry) {
            is TranscriptEntry.UserGroup -> entry.items
            is TranscriptEntry.Single -> listOf(entry.item)
            else -> continue
        }
        val promptID = items.firstNotNullOfOrNull(TranscriptEntry::promptID) ?: continue
        if (!seen.add(promptID)) continue

        val text = (items.firstOrNull { it is OpenCodeTranscriptItem.UserText } as? OpenCodeTranscriptItem.UserText)?.text
        val kind = when {
            !text.isNullOrBlank() -> RailPromptKind.Text
            items.any { it is OpenCodeTranscriptItem.UserImages } -> RailPromptKind.Images
            else -> RailPromptKind.Files
        }
        prompts += RailPrompt(promptID, kind, text?.trim()?.lineSequence()?.firstOrNull())
    }

    return prompts
}
