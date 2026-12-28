package ai.opencode.feature.settings

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.strings.localized
import ai.opencode.core.ui.OpenCodeAlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** What the startup update prompt shows: nothing, an offer, download progress, or a failure to retry. */
sealed interface StartupUpdateState {
    data object Hidden : StartupUpdateState
    data class Offer(val update: AppUpdate) : StartupUpdateState
    data class Downloading(val update: AppUpdate, val fraction: Float) : StartupUpdateState
    data class Failed(val update: AppUpdate, val message: String) : StartupUpdateState
}

/**
 * SMIOpenCode fork: at startup, offers a newer published release — "Update" downloads it with
 * progress on the dialog and hands it to Android's installer; "Not now" dismisses until the next
 * app start. A failed check stays silent, as the Settings row's does.
 */
class StartupUpdateFlow(
    private val client: AppUpdaterClient,
    private val onState: (StartupUpdateState) -> Unit,
) {
    var state: StartupUpdateState = StartupUpdateState.Hidden
        private set

    private fun setState(next: StartupUpdateState) {
        state = next
        onState(next)
    }

    fun dismiss() = setState(StartupUpdateState.Hidden)

    /** Asks GitHub once; a newer release opens the prompt, anything else stays silent. */
    suspend fun checkAtStartup() {
        val update = try {
            client.check()
        } catch (_: Exception) {
            null
        } ?: return
        setState(StartupUpdateState.Offer(update))
    }

    /** Downloads the offered APK with progress and hands it to Android's installer. */
    suspend fun confirm() {
        val update = when (val current = state) {
            is StartupUpdateState.Offer -> current.update
            is StartupUpdateState.Downloading -> current.update
            is StartupUpdateState.Failed -> current.update
            StartupUpdateState.Hidden -> return
        }
        if (!client.ensureInstallPermission()) {
            setState(StartupUpdateState.Failed(update, localized(R.string.settings_update_permission_needed)))
            return
        }
        setState(StartupUpdateState.Downloading(update, 0f))
        try {
            client.downloadAndInstall(update) { fraction ->
                setState(StartupUpdateState.Downloading(update, fraction))
            }
            setState(StartupUpdateState.Hidden)
        } catch (error: Exception) {
            val detail = (error as? AppUpdateError.Failed)?.detail
            setState(
                StartupUpdateState.Failed(
                    update,
                    localized(R.string.settings_update_failed, detail ?: error.message ?: ""),
                ),
            )
        }
    }
}

/** Once per process: at startup, asks whether to update when a newer release is published. */
@Composable
fun StartupUpdatePrompt() {
    val client = dependency(AppUpdaterClient)
    var state by remember { mutableStateOf<StartupUpdateState>(StartupUpdateState.Hidden) }
    val flow = remember(client) { StartupUpdateFlow(client) { state = it } }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        if (promptShownThisProcess.compareAndSet(false, true)) flow.checkAtStartup()
    }
    when (val current = state) {
        StartupUpdateState.Hidden -> {}
        is StartupUpdateState.Offer -> StartupUpdateDialog(
            version = current.update.version,
            message = localized(R.string.settings_startup_update_message, current.update.version),
            confirmLabel = localized(R.string.settings_startup_update_now),
            dismissLabel = localized(R.string.settings_startup_update_later),
            onConfirm = { scope.launch { flow.confirm() } },
            onDismiss = flow::dismiss,
        )
        is StartupUpdateState.Downloading -> StartupUpdateDialog(
            version = current.update.version,
            message = localized(R.string.settings_update_downloading, (current.fraction * 100).toInt()),
            confirmLabel = null,
            dismissLabel = localized(R.string.settings_startup_update_later),
            onConfirm = null,
            onDismiss = flow::dismiss,
        )
        is StartupUpdateState.Failed -> StartupUpdateDialog(
            version = current.update.version,
            message = current.message,
            confirmLabel = localized(R.string.settings_startup_update_now),
            dismissLabel = localized(R.string.settings_startup_update_later),
            onConfirm = { scope.launch { flow.confirm() } },
            onDismiss = flow::dismiss,
        )
    }
}

@Composable
private fun StartupUpdateDialog(
    version: String,
    message: String,
    confirmLabel: String?,
    dismissLabel: String,
    onConfirm: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    OpenCodeAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localized(R.string.settings_startup_update_title)) },
        text = { Text(message) },
        confirmButton = {
            if (confirmLabel != null && onConfirm != null) {
                TextButton(onClick = onConfirm) { Text(confirmLabel) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel) } },
    )
}

/** One prompt per process: rotating the window must not ask again. */
private val promptShownThisProcess = AtomicBoolean(false)
