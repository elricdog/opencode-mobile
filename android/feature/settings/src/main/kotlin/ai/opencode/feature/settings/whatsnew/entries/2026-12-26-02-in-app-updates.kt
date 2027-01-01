package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.feature
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Tint
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.inAppUpdates: WhatsNewEntry
    get() = feature(
        id = "in-app-updates",
        day = "2026-12-26",
        title = localized(R.string.settings_whatsnew_entry_in_app_updates_title),
        symbol = "arrow.down.circle",
        tint = Tint.blue,
        summary = localized(R.string.settings_whatsnew_entry_in_app_updates_summary),
        details = listOf(
            localized(R.string.settings_whatsnew_entry_in_app_updates_detail_1),
            localized(R.string.settings_whatsnew_entry_in_app_updates_detail_2),
        ),
        example = localized(R.string.settings_whatsnew_entry_in_app_updates_example),
    )
