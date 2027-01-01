package ai.opencode.server.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant

/** One server-side automation. Optional and unknown values are kept instead of rejecting the whole list. */
@Serializable
data class OpenCodeAutomation(
    val id: String,
    val name: String,
    val projectID: String,
    val sessionID: String? = null,
    val directory: String,
    val trigger: OpenCodeAutomationTrigger,
    val tz: String,
    val action: OpenCodeAutomationAction,
    val expires: Double? = null,
    val status: String,
    val nextDueAt: Double? = null,
    val runCount: Int = 0,
    val lastRunAt: Double? = null,
    val lastOutcome: String? = null,
    val lastOutput: String? = null,
    val timeout: String? = null,
    val running: Boolean = false,
    val state: OpenCodeJSONValue? = null,
    val time: OpenCodeAutomationTime,
) {
    val expiresAt: Instant? get() = expires?.let(::instantFromMillis)
    val nextDue: Instant? get() = nextDueAt?.let(::instantFromMillis)
    val lastRun: Instant? get() = lastRunAt?.let(::instantFromMillis)
    val createdAt: Instant get() = time.createdAt
    val updatedAt: Instant get() = time.updatedAt

    val isPrompt: Boolean
        get() = action.type == "prompt" && !action.prompt.isNullOrBlank() &&
            action.code == null && action.command == null && action.args == null
    val isTimer: Boolean get() = trigger.isTimer
    val targetSessionID: String? get() = action.to?.session
    val hasSessionTarget: Boolean
        get() = action.to?.let { it.session != null && it.subagent == null && it.model == null } == true
    val hasKnownStatus: Boolean get() = status in knownStatuses

    /** Phase 1 only offers mutation controls for timer prompt automations with a session target. */
    val canManage: Boolean get() = isPrompt && isTimer && hasSessionTarget && hasKnownStatus
    val canEdit: Boolean get() = canManage
    val canRun: Boolean get() = canManage && status == "active" && !running
    val canPause: Boolean get() = canManage && status == "active"
    val canResume: Boolean get() = canManage && status == "paused"
    val canDelete: Boolean get() = canManage

    companion object {
        private val knownStatuses = setOf("active", "paused", "done")
    }
}

/** A trigger as returned by the server. Unknown trigger types remain displayable but are not manageable here. */
@Serializable
data class OpenCodeAutomationTrigger(
    val type: String,
    val at: String? = null,
    val every: String? = null,
    val cron: String? = null,
    val server: String? = null,
    val event: String? = null,
    val args: Map<String, OpenCodeJSONValue>? = null,
    val tz: String? = null,
) {
    val isTimer: Boolean
        get() = server == null && event == null && args == null && when (type) {
            "at" -> !at.isNullOrBlank() && every == null && cron == null
            "every" -> !every.isNullOrBlank() && at == null && cron == null
            "cron" -> !cron.isNullOrBlank() && at == null && every == null
            else -> false
        }

    val value: String? get() = when (type) {
        "at" -> at
        "every" -> every
        "cron" -> cron
        else -> null
    }
}

/** An action as returned by the server, including code and shell for read-only display. */
@Serializable
data class OpenCodeAutomationAction(
    val type: String,
    val prompt: String? = null,
    val to: OpenCodeAutomationTarget? = null,
    val code: String? = null,
    val command: String? = null,
    val args: OpenCodeJSONValue? = null,
)

@Serializable
data class OpenCodeAutomationTarget(
    val session: String? = null,
    val subagent: String? = null,
    val model: String? = null,
) {
    companion object {
        fun session(id: String) = OpenCodeAutomationTarget(session = id)
    }
}

/** The input target is closed to the two variants accepted by the server contract. */
@Serializable
data class OpenCodeAutomationTargetInput(
    val session: String? = null,
    val subagent: String? = null,
    val model: String? = null,
) {
    init {
        require((session != null) xor (subagent != null)) { "Exactly one target variant is required." }
        require(model == null || subagent != null) { "A model requires a subagent target." }
        require(session == null || session.startsWith("ses")) { "Invalid session ID." }
        require(subagent == null || subagent.isNotBlank()) { "Subagent ID must not be blank." }
        require(model == null || modelPattern.matches(model)) { "Invalid model reference." }
    }

    companion object {
        private val modelPattern = Regex("^[^/#]+/[^#]+(?:#[^#]+)?$")

        fun session(id: String) = OpenCodeAutomationTargetInput(session = id)
        fun subagent(id: String, model: String? = null) = OpenCodeAutomationTargetInput(subagent = id, model = model)
    }
}

@Serializable
data class OpenCodeAutomationTime(
    val created: Double,
    val updated: Double,
) {
    val createdAt: Instant get() = instantFromMillis(created)
    val updatedAt: Instant get() = instantFromMillis(updated)
}

/** The timer fields accepted by create/update. Event triggers are deliberately not part of this input. */
@Serializable
data class OpenCodeAutomationTriggerInput(
    val type: String,
    val at: String? = null,
    val every: String? = null,
    val cron: String? = null,
    val tz: String? = null,
) {
    init {
        val valid = when (type) {
            "at" -> !at.isNullOrBlank() && every == null && cron == null
            "every" -> !every.isNullOrBlank() && at == null && cron == null
            "cron" -> !cron.isNullOrBlank() && at == null && every == null
            else -> false
        }
        require(valid) { "Invalid timer trigger." }
        require(tz == null || tz.isNotBlank()) { "Time zone must not be blank." }
    }

    companion object {
        fun once(value: String, tz: String? = null) = OpenCodeAutomationTriggerInput(type = "at", at = value, tz = tz)
        fun every(value: String, tz: String? = null) = OpenCodeAutomationTriggerInput(type = "every", every = value, tz = tz)
        fun cron(value: String, tz: String? = null) = OpenCodeAutomationTriggerInput(type = "cron", cron = value, tz = tz)
    }
}

/** A prompt action input; code and shell inputs are intentionally not exposed to this client surface. */
@Serializable
data class OpenCodeAutomationPromptActionInput(
    val prompt: String,
    val to: OpenCodeAutomationTargetInput? = null,
    val type: String = "prompt",
) {
    init {
        require(type == "prompt") { "Invalid prompt action type." }
        require(prompt.isNotEmpty()) { "Prompt must not be empty." }
    }
}

@Serializable
data class OpenCodeAutomationCreateInput(
    val name: String,
    val trigger: OpenCodeAutomationTriggerInput,
    val action: OpenCodeAutomationPromptActionInput,
    val directory: String? = null,
    val sessionID: String? = null,
    val expires: String? = null,
) {
    init {
        require(name.isNotEmpty()) { "Name must not be empty." }
    }
}

@Serializable(with = OpenCodeAutomationExpiryInputSerializer::class)
sealed interface OpenCodeAutomationExpiryInput {
    data class Value(val value: String) : OpenCodeAutomationExpiryInput
    data object Clear : OpenCodeAutomationExpiryInput
}

object OpenCodeAutomationExpiryInputSerializer : KSerializer<OpenCodeAutomationExpiryInput> {
    override val descriptor: SerialDescriptor = OpenCodeJSONValueSerializer.descriptor

    override fun deserialize(decoder: Decoder): OpenCodeAutomationExpiryInput = when (
        val value = OpenCodeJSONValueSerializer.deserialize(decoder)
    ) {
        is OpenCodeJSONValue.Str -> OpenCodeAutomationExpiryInput.Value(value.value)
        OpenCodeJSONValue.Bool(false) -> OpenCodeAutomationExpiryInput.Clear
        else -> throw SerializationException("Automation expiry must be a string or false.")
    }

    override fun serialize(encoder: Encoder, value: OpenCodeAutomationExpiryInput) {
        val element: JsonElement = when (value) {
            is OpenCodeAutomationExpiryInput.Value -> JsonPrimitive(value.value)
            OpenCodeAutomationExpiryInput.Clear -> JsonPrimitive(false)
        }
        (encoder as JsonEncoder).encodeJsonElement(element)
    }
}

/** Omitted fields stay unchanged. [OpenCodeAutomationExpiryInput.Clear] removes an existing expiry. */
@Serializable
data class OpenCodeAutomationUpdateInput(
    val name: String? = null,
    val trigger: OpenCodeAutomationTriggerInput? = null,
    val action: OpenCodeAutomationPromptActionInput? = null,
    val expires: OpenCodeAutomationExpiryInput? = null,
) {
    init {
        require(name == null || name.isNotEmpty()) { "Name must not be empty." }
    }
}
