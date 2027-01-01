package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.feature
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Tint
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.sessionFiles: WhatsNewEntry
    get() = feature(
        id = "session-files",
        day = "2026-12-30",
        title = localized(R.string.settings_whatsnew_entry_session_files_title),
        symbol = "doc.text",
        tint = Tint.teal,
        summary = localized(R.string.settings_whatsnew_entry_session_files_summary),
        details = listOf(
            localized(R.string.settings_whatsnew_entry_session_files_detail_1),
            localized(R.string.settings_whatsnew_entry_session_files_detail_2),
        ),
        example = localized(R.string.settings_whatsnew_entry_session_files_example),
    )
