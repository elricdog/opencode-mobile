package ai.opencode.server.live

import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeAutomation
import ai.opencode.server.model.OpenCodeAutomationCreateInput
import ai.opencode.server.model.OpenCodeAutomationUpdateInput
import ai.opencode.server.retry.RetryPolicy
import kotlin.time.Duration.Companion.seconds

/** Server-side automations are global per server; `directory` and `sessionID` are filters, not location scopes. */
internal suspend fun requestAutomations(
    server: OpenCodeServer,
    directory: String?,
    sessionID: String?,
): List<OpenCodeAutomation> {
    val query = buildList {
        if (directory != null) add("directory" to directory)
        if (sessionID != null) add("sessionID" to sessionID)
    }
    return request<DataPayload<List<OpenCodeAutomation>>>(
        "/api/experimental/automation",
        query = query,
        timeout = 20.seconds,
        server = server,
    ).data
}

internal suspend fun requestAutomation(server: OpenCodeServer, automationID: String): OpenCodeAutomation =
    request<DataPayload<OpenCodeAutomation>>(
        "/api/experimental/automation/${pathComponent(automationID)}",
        timeout = 20.seconds,
        server = server,
    ).data

internal suspend fun requestCreateAutomation(
    server: OpenCodeServer,
    input: OpenCodeAutomationCreateInput,
): OpenCodeAutomation = request<DataPayload<OpenCodeAutomation>>(
    "/api/experimental/automation",
    method = "POST",
    body = encodedBody(input),
    timeout = 20.seconds,
    // Creating without a client-made automation ID can duplicate work after an ambiguous failure.
    retry = RetryPolicy.once,
    server = server,
).data

internal suspend fun requestUpdateAutomation(
    server: OpenCodeServer,
    automationID: String,
    input: OpenCodeAutomationUpdateInput,
): OpenCodeAutomation = request<DataPayload<OpenCodeAutomation>>(
    "/api/experimental/automation/${pathComponent(automationID)}",
    method = "PATCH",
    body = encodedBody(input),
    timeout = 20.seconds,
    retry = RetryPolicy.once,
    server = server,
).data

internal suspend fun requestPauseAutomation(server: OpenCodeServer, automationID: String): OpenCodeAutomation =
    mutation(server, automationID, "pause")

internal suspend fun requestResumeAutomation(server: OpenCodeServer, automationID: String): OpenCodeAutomation =
    mutation(server, automationID, "resume")

internal suspend fun requestRunAutomation(server: OpenCodeServer, automationID: String): OpenCodeAutomation =
    mutation(server, automationID, "run")

/** Run now can start another model call or command, so it is sent once rather than retried blindly. */
private suspend fun mutation(server: OpenCodeServer, automationID: String, operation: String): OpenCodeAutomation =
    request<DataPayload<OpenCodeAutomation>>(
        "/api/experimental/automation/${pathComponent(automationID)}/$operation",
        method = "POST",
        timeout = 20.seconds,
        retry = RetryPolicy.once,
        server = server,
    ).data

internal suspend fun requestDeleteAutomation(server: OpenCodeServer, automationID: String) {
    perform(
        "/api/experimental/automation/${pathComponent(automationID)}",
        method = "DELETE",
        timeout = 20.seconds,
        retry = RetryPolicy.once,
        server = server,
    )
}
