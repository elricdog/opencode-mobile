package ai.opencode.server.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class StressTestConfig(
    val model: OpenCodeModelRef,
    val slots: Int,
    val contextTokens: Int,
    val cycles: Int,
    val reasoning: String? = null,
    val maxOutputTokens: Int? = null,
    val temperature: Double? = null,
) {
    init {
        require(slots in 1..32)
        require(contextTokens in 1..131072)
        require(cycles in 1..100)
        require(maxOutputTokens == null || maxOutputTokens in 1..32768)
        require(temperature == null || temperature in 0.0..2.0)
    }
}

@Serializable
enum class StressTestStatus {
    @SerialName("running") Running,
    @SerialName("completed") Completed,
    @SerialName("cancelled") Cancelled,
    @SerialName("error") Error,
}

@Serializable
enum class StressTestRequestStatus {
    @SerialName("completed") Completed,
    @SerialName("error") Error,
}

@Serializable
data class StressTestRequestResult(
    val cycle: Int,
    val slot: Int,
    val status: StressTestRequestStatus,
    val totalMs: Double,
    val ttftMs: Double? = null,
    val prefillTokensPerSecond: Double? = null,
    val decodeTokensPerSecond: Double? = null,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val reasoningTokens: Int? = null,
    val error: String? = null,
)

@Serializable
data class StressTestSummary(
    val requests: Int,
    val succeeded: Int,
    val failed: Int,
    val totalMs: Double,
    val averageTotalMs: Double? = null,
    val averageTtftMs: Double? = null,
    val averagePrefillTokensPerSecond: Double? = null,
    val averageDecodeTokensPerSecond: Double? = null,
    val inputTokens: Int,
    val outputTokens: Int,
    val reasoningTokens: Int,
)

@Serializable
data class StressTestRun(
    val id: String,
    val status: StressTestStatus,
    val config: StressTestConfig,
    val createdAt: Double,
    val finishedAt: Double? = null,
    val error: String? = null,
    val results: List<StressTestRequestResult>,
    val summary: StressTestSummary? = null,
) {
    val isRunning: Boolean get() = status == StressTestStatus.Running
    val isTerminal: Boolean get() = status != StressTestStatus.Running
}
