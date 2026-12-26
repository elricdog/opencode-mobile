package ai.opencode.feature.settings

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.strings.localized
import ai.opencode.core.store.Effect
import ai.opencode.core.store.cancellable

/** SMIOpenCode fork: the in-app updater's row state under Settings' version footer. */
data class AppUpdateState(val update: AppUpdate, val phase: Phase) {
    sealed interface Phase {
        /** A newer release is published; tapping starts the download. */
        data object Available : Phase

        /** The APK is downloading; [fraction] of it has arrived. */
        data class Downloading(val fraction: Float) : Phase

        /** The check or download stopped; [message] is what the row shows, and a tap retries. */
        data class Failed(val message: String) : Phase
    }
}

/** Asks GitHub for the latest Android release once when Settings opens; a failure stays silent. */
internal fun SettingsFeature.checkForAppUpdate(): Effect<SettingsFeature.Action> {
    val client = dependency(AppUpdaterClient)
    return Effect.run { send ->
        try {
            send(SettingsFeature.Action.AppUpdateCheckFinished(client.check()))
        } catch (_: Exception) {
            // No release info (offline, rate limit): the row simply doesn't appear.
        }
    }.cancellable(AppUpdateCheckID)
}

/** Downloads the offered APK with progress, then hands it to Android's installer. */
internal fun SettingsFeature.downloadAppUpdate(update: AppUpdate): Effect<SettingsFeature.Action> {
    val client = dependency(AppUpdaterClient)
    return Effect.run { send ->
        try {
            if (!client.ensureInstallPermission()) {
                send(SettingsFeature.Action.AppUpdateFailed(localized(R.string.settings_update_permission_needed)))
                return@run
            }
            var lastSent = -1
            client.downloadAndInstall(update) { fraction ->
                val percent = (fraction * 100).toInt()
                if (percent != lastSent) {
                    lastSent = percent
                    send(SettingsFeature.Action.AppUpdateProgress(fraction))
                }
            }
        } catch (error: AppUpdateError.InstallPermissionNeeded) {
            send(SettingsFeature.Action.AppUpdateFailed(localized(R.string.settings_update_permission_needed)))
        } catch (error: Exception) {
            val detail = (error as? AppUpdateError.Failed)?.detail
            send(
                SettingsFeature.Action.AppUpdateFailed(
                    localized(R.string.settings_update_failed, detail ?: error.message ?: ""),
                ),
            )
        }
    }.cancellable(AppUpdateDownloadID)
}

internal object AppUpdateCheckID
internal object AppUpdateDownloadID
