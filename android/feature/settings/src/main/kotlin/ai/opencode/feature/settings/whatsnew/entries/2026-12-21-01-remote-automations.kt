package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.feature
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Destination
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.SettingsDestination
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Tint
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.remoteAutomations: WhatsNewEntry
    get() = feature(
        id = "remote-automations",
        day = "2026-12-21",
        title = localized(R.string.settings_whatsnew_entry_remote_automations_title),
        symbol = "clock",
        tint = Tint.green,
        summary = localized(R.string.settings_whatsnew_entry_remote_automations_summary),
        details = listOf(
            localized(R.string.settings_whatsnew_entry_remote_automations_detail_1),
            localized(R.string.settings_whatsnew_entry_remote_automations_detail_2),
        ),
        example = localized(R.string.settings_whatsnew_entry_remote_automations_example),
        tryIt = Destination.Open(SettingsDestination.Experimental),
    )
