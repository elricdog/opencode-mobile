package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.feature
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Destination
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.SettingsDestination
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Tint
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.serveriaVoice: WhatsNewEntry
    get() = feature(
        id = "serveria-voice",
        day = "2026-12-14",
        title = localized(R.string.settings_whatsnew_entry_serveria_voice_title),
        symbol = "waveform",
        tint = Tint.green,
        summary = localized(R.string.settings_whatsnew_entry_serveria_voice_summary),
        details = listOf(
            localized(R.string.settings_whatsnew_entry_serveria_voice_detail_1),
            localized(R.string.settings_whatsnew_entry_serveria_voice_detail_2),
            localized(R.string.settings_whatsnew_entry_serveria_voice_detail_3),
        ),
        example = localized(R.string.settings_whatsnew_entry_serveria_voice_example),
        tryIt = Destination.Open(SettingsDestination.Voice),
    )