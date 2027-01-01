package ai.opencode.feature.session

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.files.AttachmentFileType
import ai.opencode.core.files.ComposerFileStaging
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.cancellable
import ai.opencode.feature.media.AgentFileLoader
import ai.opencode.feature.media.AgentFileShareClient
import ai.opencode.feature.media.ServerWorkspaceResourceSource
import ai.opencode.feature.media.WorkspaceResourceSource
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.CancelID
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

internal fun isHtmlFilePath(path: String): Boolean =
    AttachmentFileType.fileExtension(path).lowercase() in setOf("html", "htm")

internal fun serverWorkspaceSource(server: OpenCodeServer, directory: String): WorkspaceResourceSource =
    ServerWorkspaceResourceSource(server, directory, dependency(OpenCodeClient))

internal fun SessionFeature.cancelFileOperations(): Effect<Action> = Effect.cancel(
    listOf(CancelID.WorkspaceFile, CancelID.PhoneFolder, CancelID.PhoneFile),
)

internal fun State.isCurrentFileOperation(identity: State.TaskIdentity, operation: Long): Boolean =
    taskIdentity == identity && filesGeneration == operation

internal fun SessionFeature.reducePhoneFolderPicked(state: State, action: Action.PhoneFolderPicked): Reduced<State, Action> {
    if (!state.isCurrentFileOperation(action.identity, action.operation) || state.activePicker != State.ActivePicker.files) {
        return Reduced(state)
    }
    val client = dependency(PhoneFileClient)
    return Reduced(
        state,
        Effect.run<Action>(
            onError = { _, send -> send(Action.FilesError(action.identity, action.operation)) },
        ) { send ->
            val grant = client.createGrant(action.resultCode, action.data)
            if (grant != null) {
                send(Action.PhoneFolderGrantReady(grant, action.identity, action.operation))
            } else if (currentCoroutineContext().isActive) {
                send(Action.FilesError(action.identity, action.operation))
            }
        }.cancellable(CancelID.PhoneFolder, cancelInFlight = true),
    )
}

internal fun SessionFeature.reducePhoneFileTapped(state: State, action: Action.PhoneFileTapped): Reduced<State, Action> {
    val browser = state.phoneFolderBrowser
    if (!state.isCurrentFileOperation(action.identity, action.operation) ||
        state.activePicker != State.ActivePicker.files || state.filesSource != State.FilesSource.Phone ||
        browser == null || !browser.allowsOpen(action.grant, action.entry)
    ) {
        return Reduced(state)
    }
    val operation = state.filesGeneration + 1
    val client = dependency(PhoneFileClient)
    return Reduced(
        state.copy(filesGeneration = operation),
        Effect.merge(
            cancelFileOperations(),
            Effect.run<Action>(
                onError = { _, send -> send(Action.FilesError(action.identity, operation)) },
            ) { send ->
                val result = client.stage(action.grant, action.entry, AgentFileLoader.confirmationBytes)
                when (result) {
                    is ComposerFileStaging.BoundedStageResult.Staged ->
                        send(Action.PhoneFileStaged(result.file, action.identity, operation))
                    else -> if (currentCoroutineContext().isActive) {
                        send(Action.FilesError(action.identity, operation))
                    }
                }
            }.cancellable(CancelID.PhoneFile, cancelInFlight = true),
        ),
    )
}

internal fun SessionFeature.reducePhoneFileStaged(state: State, action: Action.PhoneFileStaged): Reduced<State, Action> {
    if (!state.isCurrentFileOperation(action.identity, action.operation) ||
        state.activePicker != State.ActivePicker.files || state.filesSource != State.FilesSource.Phone
    ) {
        return Reduced(state)
    }
    return Reduced(
        state,
        Effect.run<Action>(
            onError = { _, send -> send(Action.FilesError(action.identity, action.operation)) },
        ) { send ->
            val opened = dependency(AgentFileShareClient).view(action.file.url, action.file.mime)
            if (!opened) send(Action.FilesError(action.identity, action.operation))
        },
    )
}
