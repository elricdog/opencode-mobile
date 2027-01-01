package ai.opencode.server.live

import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.StressTestConfig
import ai.opencode.server.model.StressTestRun
import ai.opencode.server.retry.RequestIdempotency
import ai.opencode.server.retry.RetryPolicy
import kotlin.time.Duration.Companion.seconds

internal suspend fun requestStressTestRun(server: OpenCodeServer, config: StressTestConfig): StressTestRun =
    request<DataPayload<StressTestRun>>(
        "/api/experimental/stress-test/run",
        method = "POST",
        body = encodedBody(config),
        timeout = 20.seconds,
        // Starting a run can start many model requests; an ambiguous retry must not duplicate them.
        retry = RetryPolicy.once,
        server = server,
    ).data

internal suspend fun requestStressTestGet(server: OpenCodeServer, id: String): StressTestRun =
    request<DataPayload<StressTestRun>>(
        "/api/experimental/stress-test/run/${pathComponent(id)}",
        timeout = 20.seconds,
        server = server,
        pathIsEncoded = true,
    ).data

internal suspend fun requestStressTestCancel(server: OpenCodeServer, id: String) {
    perform(
        "/api/experimental/stress-test/run/${pathComponent(id)}/cancel",
        method = "POST",
        timeout = 20.seconds,
        idempotency = RequestIdempotency.Idempotent,
        server = server,
        pathIsEncoded = true,
    )
}

internal suspend fun requestStressTestHistory(server: OpenCodeServer): List<StressTestRun> =
    request<DataPayload<List<StressTestRun>>>(
        "/api/experimental/stress-test/history",
        timeout = 20.seconds,
        server = server,
    ).data
