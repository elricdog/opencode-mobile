package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.smaller
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.queueByDefault: WhatsNewEntry
    get() = smaller(
        id = "queue-by-default",
        day = "2026-12-14",
        title = localized(R.string.settings_whatsnew_entry_queue_by_default_title),
        symbol = "tray.and.arrow.down",
        summary = localized(R.string.settings_whatsnew_entry_queue_by_default_summary),
    )