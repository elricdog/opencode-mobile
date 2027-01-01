package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.feature
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Tint
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.pauseAndReorderQueue: WhatsNewEntry
    get() = feature(
        id = "pause-and-reorder-queue",
        day = "2026-12-26",
        title = localized(R.string.settings_whatsnew_entry_pause_and_reorder_queue_title),
        symbol = "drag.handle",
        tint = Tint.indigo,
        summary = localized(R.string.settings_whatsnew_entry_pause_and_reorder_queue_summary),
        details = listOf(
            localized(R.string.settings_whatsnew_entry_pause_and_reorder_queue_detail_1),
            localized(R.string.settings_whatsnew_entry_pause_and_reorder_queue_detail_2),
        ),
        example = localized(R.string.settings_whatsnew_entry_pause_and_reorder_queue_example),
    )
