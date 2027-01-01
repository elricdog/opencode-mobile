package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.feature
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Tint
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.sessionInfo: WhatsNewEntry
    get() = feature(
        id = "session-info",
        day = "2026-12-14",
        title = localized(R.string.settings_whatsnew_entry_session_info_title),
        symbol = "info.circle",
        tint = Tint.blue,
        summary = localized(R.string.settings_whatsnew_entry_session_info_summary),
        details = listOf(
            localized(R.string.settings_whatsnew_entry_session_info_detail_1),
            localized(R.string.settings_whatsnew_entry_session_info_detail_2),
            localized(R.string.settings_whatsnew_entry_session_info_detail_3),
        ),
        example = localized(R.string.settings_whatsnew_entry_session_info_example),
    )