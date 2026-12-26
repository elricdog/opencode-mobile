package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.feature
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Tint
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.notepad: WhatsNewEntry
    get() = feature(
        id = "notepad",
        day = "2026-12-14",
        title = localized(R.string.settings_whatsnew_entry_notepad_title),
        symbol = "doc.text",
        tint = Tint.orange,
        summary = localized(R.string.settings_whatsnew_entry_notepad_summary),
        details = listOf(
            localized(R.string.settings_whatsnew_entry_notepad_detail_1),
            localized(R.string.settings_whatsnew_entry_notepad_detail_2),
        ),
        example = localized(R.string.settings_whatsnew_entry_notepad_example),
    )