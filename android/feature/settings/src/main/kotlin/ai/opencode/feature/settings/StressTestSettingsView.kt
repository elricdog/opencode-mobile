package ai.opencode.feature.settings

import ai.opencode.core.R as CoreR
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.collectState
import ai.opencode.core.store.observe
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.server.model.ModelVariant
import ai.opencode.server.model.OpenCodeModelRef
import ai.opencode.server.model.StressTestRequestResult
import ai.opencode.server.model.StressTestRequestStatus
import ai.opencode.server.model.StressTestRun
import ai.opencode.server.model.StressTestStatus
import ai.opencode.server.model.StressTestSummary
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

typealias StressTestStore = StoreOf<StressTestFeature.State?, StressTestFeature.Action>

/** Settings › Experimental › Stress Test. */
@Composable
fun StressTestSettingsView(store: SettingsStore, stressTest: StressTestStore) {
    val stateOrNull by stressTest.collectState()
    val hasServer by store.observe { it.server != null }
    val send = stressTest::send

    SettingsPageScaffold(title = stringResource(R.string.settings_stress_test_title), store = store) {
        val state = stateOrNull
        when {
            state == null && !hasServer -> item(key = "no-server") {
                Text(
                    stringResource(R.string.settings_stress_test_no_server),
                    style = SettingsText.summary,
                    color = OpenCodeTheme.colors.secondaryText,
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                )
            }
            state == null -> item(key = "loading") { StressTestLoading() }
            else -> {
                item(key = "configuration") { StressTestConfiguration(state, send) }
                state.error?.let { error ->
                    item(key = "error") { StressTestError(error) }
                }
                state.selectedRun?.let { run ->
                    item(key = "selected-run") { StressTestRunDetails(run) }
                    stressTestResults(run)
                }
                item(key = "history") { StressTestHistory(state, send) }
            }
        }
    }
}

@Composable
private fun StressTestLoading() {
    Box(Modifier.fillMaxWidth().heightIn(min = 240.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
private fun StressTestSection(
    header: String? = null,
    description: String? = null,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    rows: @Composable ColumnScope.() -> Unit,
) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        SettingsSection(
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
            header = header,
            description = description,
            footer = footer,
            rows = rows,
        )
    }
}

@Composable
private fun StressTestConfiguration(state: StressTestFeature.State, send: (StressTestFeature.Action) -> Unit) {
    val editing = !state.hasRunningRun && !state.isStarting && !state.isCancelling && !state.pollFailed
    StressTestSection(
        header = stringResource(R.string.settings_stress_test_configuration),
        description = stringResource(R.string.settings_stress_test_description),
    ) {
        val selected = state.selectedModel
        val selectedCatalogModel = selected?.let { ref -> state.models.firstOrNull { it.matches(ref) } }
        val modelValue = selectedCatalogModel?.name ?: selected?.let(::modelLabel)
            ?: stringResource(R.string.settings_stress_test_select_model)
        if (state.isLoadingModels && state.models.isEmpty()) {
            SettingsValueRow(stringResource(R.string.settings_stress_test_model), stringResource(R.string.settings_stress_test_loading_models))
        } else if (editing && state.models.isNotEmpty()) {
            val options = state.models.map { model ->
                SettingsMenuOption<OpenCodeModelRef?>(model.ref, model.name, model.providerID)
            }
            SettingsMenuRow(
                title = stringResource(R.string.settings_stress_test_model),
                value = modelValue,
                selection = selected?.copy(variant = null),
                sections = listOf(null to options),
                onSelect = { model -> if (model != null) send(StressTestFeature.Action.ModelSelected(model)) },
            )
        } else {
            SettingsValueRow(stringResource(R.string.settings_stress_test_model), modelValue)
        }
        if (state.modelsLoadAttempted && !state.isLoadingModels && (!state.modelsReady || state.models.isEmpty())) {
            SettingsButtonRow(
                title = stringResource(CoreR.string.common_try_again),
                onClick = { send(StressTestFeature.Action.Task) },
                symbol = SFSymbol.ArrowClockwise,
            )
        }

        if (selected != null && selectedCatalogModel != null && selectedCatalogModel.variants.isNotEmpty()) {
            val variant = selected.variant
            val variantValue = variant?.let(ModelVariant::label)
                ?: stringResource(R.string.settings_stress_test_model_default)
            if (editing) {
                val options = mutableListOf(
                    SettingsMenuOption<String?>(null, stringResource(R.string.settings_stress_test_model_default)),
                )
                selectedCatalogModel.variants.forEach { item ->
                    options += SettingsMenuOption(item, ModelVariant.label(item))
                }
                if (variant != null && variant !in selectedCatalogModel.variants) {
                    options += SettingsMenuOption(variant, ModelVariant.label(variant))
                }
                SettingsMenuRow(
                    title = stringResource(R.string.settings_stress_test_variant),
                    value = variantValue,
                    selection = variant,
                    sections = listOf(null to options),
                    onSelect = { value -> send(StressTestFeature.Action.ModelSelected(selected.copy(variant = value))) },
                )
            } else {
                SettingsValueRow(stringResource(R.string.settings_stress_test_variant), variantValue)
            }
        }

        val reasoningValue = state.reasoning?.trim()?.takeIf { it.isNotEmpty() }?.let(ModelVariant::label)
            ?: stringResource(R.string.settings_stress_test_reasoning_default)
        if (editing) {
            OpenCodeTextField(
                value = state.reasoning.orEmpty(),
                onValueChange = { send(StressTestFeature.Action.ReasoningSelected(it)) },
                label = stringResource(R.string.settings_stress_test_reasoning),
                placeholder = stringResource(R.string.settings_stress_test_reasoning_default),
                enabled = editing,
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
        } else {
            SettingsValueRow(stringResource(R.string.settings_stress_test_reasoning), reasoningValue)
        }

        StressTestNumberField(
            value = state.slots,
            label = stringResource(R.string.settings_stress_test_slots),
            enabled = editing,
            invalid = invalidInt(state.slots, 1..32),
            onChange = { send(StressTestFeature.Action.ConfigChanged(StressTestFeature.Field.Slots, it)) },
        )
        StressTestNumberField(
            value = state.contextTokens,
            label = stringResource(R.string.settings_stress_test_context_tokens),
            enabled = editing,
            invalid = invalidInt(state.contextTokens, 1..131072),
            onChange = { send(StressTestFeature.Action.ConfigChanged(StressTestFeature.Field.ContextTokens, it)) },
        )
        StressTestNumberField(
            value = state.cycles,
            label = stringResource(R.string.settings_stress_test_cycles),
            enabled = editing,
            invalid = invalidInt(state.cycles, 1..100),
            onChange = { send(StressTestFeature.Action.ConfigChanged(StressTestFeature.Field.Cycles, it)) },
        )
        StressTestNumberField(
            value = state.maxOutputTokens,
            label = stringResource(R.string.settings_stress_test_max_output_tokens),
            placeholder = stringResource(R.string.settings_stress_test_model_default),
            enabled = editing,
            invalid = state.maxOutputTokens.isNotBlank() && invalidInt(state.maxOutputTokens, 1..32768),
            onChange = { send(StressTestFeature.Action.ConfigChanged(StressTestFeature.Field.MaxOutputTokens, it)) },
        )
        OpenCodeTextField(
            value = state.temperature,
            onValueChange = { send(StressTestFeature.Action.ConfigChanged(StressTestFeature.Field.Temperature, it)) },
            label = stringResource(R.string.settings_stress_test_temperature),
            placeholder = stringResource(R.string.settings_stress_test_model_default),
            enabled = editing,
            isError = state.temperature.isNotBlank() && invalidDouble(state.temperature, 0.0..2.0),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        )

        if (state.pollFailed) {
            SettingsButtonRow(
                title = stringResource(CoreR.string.common_retry),
                onClick = { send(StressTestFeature.Action.RetryPoll) },
                enabled = !state.isCancelling,
            )
            SettingsButtonRow(
                title = stringResource(CoreR.string.common_dismiss),
                onClick = { send(StressTestFeature.Action.DismissRun) },
                enabled = !state.isCancelling,
            )
        }
        if (state.hasRunningRun || state.isCancelling) {
            OpenCodeSecondaryButton(
                text = stringResource(
                    if (state.isCancelling) R.string.settings_stress_test_cancelling else R.string.settings_stress_test_cancel,
                ),
                onClick = { send(StressTestFeature.Action.CancelTapped) },
                enabled = !state.isCancelling,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
        } else {
            OpenCodePrimaryButton(
                text = stringResource(
                    if (state.isStarting) R.string.settings_stress_test_starting else R.string.settings_stress_test_start,
                ),
                onClick = { send(StressTestFeature.Action.StartTapped) },
                enabled = state.config != null && !state.isStarting && !state.isCancelling && !state.pollFailed,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun StressTestNumberField(
    value: String,
    label: String,
    enabled: Boolean,
    invalid: Boolean,
    onChange: (String) -> Unit,
    placeholder: String? = null,
) {
    OpenCodeTextField(
        value = value,
        onValueChange = onChange,
        label = label,
        placeholder = placeholder,
        enabled = enabled,
        isError = invalid,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun StressTestError(message: String) {
    SelectionContainer(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) {
        Text(message, style = SettingsText.summary, color = OpenCodeTheme.colors.danger)
    }
}

@Composable
private fun StressTestRunDetails(run: StressTestRun) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StressTestSection(header = stringResource(R.string.settings_stress_test_run_details)) {
            SettingsValueRow(stringResource(R.string.settings_stress_test_status), statusLabel(run.status))
            SettingsValueRow(stringResource(R.string.settings_stress_test_model), modelLabel(run.config.model))
            SettingsValueRow(stringResource(R.string.settings_stress_test_created), formatTimestamp(run.createdAt))
            run.finishedAt?.let { finished ->
                SettingsValueRow(stringResource(R.string.settings_stress_test_finished), formatTimestamp(finished))
            }
            SettingsValueRow(
                stringResource(R.string.settings_stress_test_slots),
                run.config.slots.toString(),
            )
            SettingsValueRow(
                stringResource(R.string.settings_stress_test_context_tokens),
                run.config.contextTokens.toString(),
            )
            SettingsValueRow(stringResource(R.string.settings_stress_test_cycles), run.config.cycles.toString())
            run.config.reasoning?.let { reasoning ->
                SettingsValueRow(stringResource(R.string.settings_stress_test_reasoning), ModelVariant.label(reasoning))
            }
            run.config.maxOutputTokens?.let { maximum ->
                SettingsValueRow(stringResource(R.string.settings_stress_test_max_output_tokens), maximum.toString())
            }
            run.config.temperature?.let { temperature ->
                SettingsValueRow(stringResource(R.string.settings_stress_test_temperature), temperature.toString())
            }
            run.error?.let { error ->
                SelectionContainer(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(error, style = SettingsText.summary, color = OpenCodeTheme.colors.danger)
                }
            }
            run.summary?.let { summary -> StressTestSummaryRows(summary) }
        }
    }
}

private fun LazyListScope.stressTestResults(run: StressTestRun) {
    run.results.chunked(50).forEachIndexed { chunkIndex, results ->
        item(key = "results-${run.id}-$chunkIndex") {
            StressTestSection(
                header = if (chunkIndex == 0) stringResource(R.string.settings_stress_test_results) else null,
            ) {
                results.forEachIndexed { index, result ->
                    if (index > 0) SettingsDivider()
                    StressTestResultRow(result)
                }
            }
        }
    }
}

@Composable
private fun StressTestSummaryRows(summary: StressTestSummary) {
    Text(
        stringResource(R.string.settings_stress_test_summary),
        style = SettingsText.title,
        color = OpenCodeTheme.colors.text,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    SettingsValueRow(stringResource(R.string.settings_stress_test_requests), summary.requests.toString())
    SettingsValueRow(stringResource(R.string.settings_stress_test_succeeded), summary.succeeded.toString())
    SettingsValueRow(stringResource(R.string.settings_stress_test_failed_requests), summary.failed.toString())
    SettingsValueRow(stringResource(R.string.settings_stress_test_total_time), duration(summary.totalMs))
    summary.averageTotalMs?.let { value ->
        SettingsValueRow(stringResource(R.string.settings_stress_test_average_total), duration(value))
    }
    summary.averageTtftMs?.let { value ->
        SettingsValueRow(stringResource(R.string.settings_stress_test_ttft), duration(value))
    }
    summary.averagePrefillTokensPerSecond?.let { value ->
        SettingsValueRow(stringResource(R.string.settings_stress_test_prefill), rate(value))
    }
    summary.averageDecodeTokensPerSecond?.let { value ->
        SettingsValueRow(stringResource(R.string.settings_stress_test_decode), rate(value))
    }
    SettingsValueRow(stringResource(R.string.settings_stress_test_input_tokens), summary.inputTokens.toString())
    SettingsValueRow(stringResource(R.string.settings_stress_test_output_tokens), summary.outputTokens.toString())
    SettingsValueRow(stringResource(R.string.settings_stress_test_reasoning_tokens), summary.reasoningTokens.toString())
}

@Composable
private fun StressTestResultMetric(value: String, modifier: Modifier = Modifier) {
    Text(value, style = SettingsText.summary, color = OpenCodeTheme.colors.secondaryText, modifier = modifier)
}

@Composable
private fun StressTestResultRow(result: StressTestRequestResult) {
    SettingsRowFrame {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                stringResource(R.string.settings_stress_test_request, result.cycle, result.slot),
                style = SettingsText.title,
                color = OpenCodeTheme.colors.text,
            )
            StressTestResultMetric(
                stringResource(R.string.settings_stress_test_total_value, duration(result.totalMs)),
            )
            result.ttftMs?.let { value ->
                StressTestResultMetric(stringResource(R.string.settings_stress_test_ttft_value, duration(value)))
            }
            result.prefillTokensPerSecond?.let { value ->
                StressTestResultMetric(stringResource(R.string.settings_stress_test_prefill_value, rate(value)))
            }
            result.decodeTokensPerSecond?.let { value ->
                StressTestResultMetric(stringResource(R.string.settings_stress_test_decode_value, rate(value)))
            }
            result.inputTokens?.let { value ->
                StressTestResultMetric(stringResource(R.string.settings_stress_test_input_tokens_value, value))
            }
            result.outputTokens?.let { value ->
                StressTestResultMetric(stringResource(R.string.settings_stress_test_output_tokens_value, value))
            }
            result.reasoningTokens?.let { value ->
                StressTestResultMetric(stringResource(R.string.settings_stress_test_reasoning_tokens_value, value))
            }
            result.error?.let { error ->
                Text(
                    error,
                    style = SettingsText.summary,
                    color = OpenCodeTheme.colors.danger,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        SettingsBadge(
            if (result.status == StressTestRequestStatus.Completed) {
                stringResource(R.string.settings_stress_test_request_completed)
            } else {
                stringResource(R.string.settings_stress_test_request_error)
            },
        )
    }
}

@Composable
private fun StressTestHistory(state: StressTestFeature.State, send: (StressTestFeature.Action) -> Unit) {
    StressTestSection(
        header = stringResource(R.string.settings_stress_test_history),
        description = stringResource(R.string.settings_stress_test_history_description),
    ) {
        if (state.isRefreshing) {
            CircularProgressIndicator(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).size(20.dp), strokeWidth = 2.dp)
        }
        state.historyError?.let { error ->
            Text(
                error,
                style = SettingsText.summary,
                color = OpenCodeTheme.colors.danger,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        if (state.history.isEmpty() && !state.isRefreshing) {
            Text(
                stringResource(R.string.settings_stress_test_no_history),
                style = SettingsText.summary,
                color = OpenCodeTheme.colors.secondaryText,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        state.history.forEachIndexed { index, run ->
            if (index > 0) SettingsDivider()
            SettingsRowFrame(onClick = { send(StressTestFeature.Action.RunSelected(run.id)) }) {
                SettingsRowText(
                    title = modelLabel(run.config.model),
                    summary = stringResource(
                        R.string.settings_stress_test_history_summary,
                        statusLabel(run.status),
                        formatTimestamp(run.createdAt),
                    ),
                    modifier = Modifier.weight(1f),
                )
                SettingsBadge(statusLabel(run.status))
            }
        }
        SettingsButtonRow(
            title = stringResource(R.string.settings_stress_test_refresh),
            onClick = { send(StressTestFeature.Action.RefreshTapped) },
            symbol = SFSymbol.ArrowClockwise,
            enabled = !state.isRefreshing,
        )
    }
}

@Composable
private fun statusLabel(status: StressTestStatus): String = when (status) {
    StressTestStatus.Running -> stringResource(R.string.settings_stress_test_status_running)
    StressTestStatus.Completed -> stringResource(R.string.settings_stress_test_status_completed)
    StressTestStatus.Cancelled -> stringResource(R.string.settings_stress_test_status_cancelled)
    StressTestStatus.Error -> stringResource(R.string.settings_stress_test_status_error)
}

private fun modelLabel(model: OpenCodeModelRef): String = buildString {
    append(model.providerID)
    append('/')
    append(model.id)
    model.variant?.let {
        append(" #")
        append(it)
    }
}

@Composable
private fun duration(milliseconds: Double): String =
    stringResource(R.string.settings_stress_test_milliseconds, milliseconds.toLong())

@Composable
private fun rate(value: Double): String = stringResource(
    R.string.settings_stress_test_tokens_per_second,
    String.format(LocalLocale.current.platformLocale, "%.1f", value),
)

private fun formatTimestamp(milliseconds: Double): String = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    .withZone(ZoneId.systemDefault())
    .format(Instant.ofEpochMilli(milliseconds.toLong()))

private fun invalidInt(value: String, range: IntRange): Boolean =
    value.toIntOrNull()?.let { it !in range } != false

private fun invalidDouble(value: String, range: ClosedFloatingPointRange<Double>): Boolean =
    value.toDoubleOrNull()?.let { !it.isFinite() || it !in range } != false
