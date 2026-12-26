package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.smaller
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.smiMarkIcons: WhatsNewEntry
    get() = smaller(
        id = "smi-mark-icons",
        day = "2026-12-25",
        title = localized(R.string.settings_whatsnew_entry_smi_mark_icons_title),
        symbol = "app.badge",
        summary = localized(R.string.settings_whatsnew_entry_smi_mark_icons_summary),
    )
