package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.smaller
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.catalanAndSpanish: WhatsNewEntry
    get() = smaller(
        id = "catalan-and-spanish",
        day = "2026-12-17",
        title = localized(R.string.settings_whatsnew_entry_catalan_and_spanish_title),
        symbol = "globe",
        summary = localized(R.string.settings_whatsnew_entry_catalan_and_spanish_summary),
    )
