package dev.qcom.bandmenu.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.qcom.bandmenu.Aggregate
import dev.qcom.bandmenu.AggregationLimit
import dev.qcom.bandmenu.AggregationPreset
import dev.qcom.bandmenu.CellLockState
import dev.qcom.bandmenu.HardwareBands
import dev.qcom.bandmenu.R
import dev.qcom.bandmenu.SimBandFilter
import dev.qcom.bandmenu.SimState
import dev.qcom.bandmenu.SpeedFinder
import dev.qcom.bandmenu.SpeedFinder.Failure
import dev.qcom.bandmenu.SpeedFinder.Stage
import dev.qcom.bandmenu.aggregationLimits
import dev.qcom.bandmenu.availablePresets
import dev.qcom.bandmenu.bestResult
import dev.qcom.bandmenu.presetState
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.TabRowWithContour
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/** "3 carriers, 135 MHz". */
@Composable
internal fun aggregateText(a: Aggregate): String {
    val mhz = if (a.mhz % 1.0 == 0.0) a.mhz.toLong().toString() else String.format(java.util.Locale.US, "%.1f", a.mhz)
    return stringResource(if (a.complete) R.string.agg_total else R.string.agg_total_partial, a.carriers.toString(), mhz)
}

@Composable
private fun presetName(preset: AggregationPreset?): String = stringResource(
    when (preset) {
        null -> R.string.agg_current
        AggregationPreset.AUTO -> R.string.agg_auto
        AggregationPreset.LTE_NR -> R.string.agg_lte_nr
        AggregationPreset.NR -> R.string.agg_nr
        AggregationPreset.LTE -> R.string.agg_lte
    }
)

@Composable
private fun limitText(limit: AggregationLimit): String = stringResource(
    when (limit) {
        AggregationLimit.NO_LTE -> R.string.agg_limit_no_lte
        AggregationLimit.NO_NR -> R.string.agg_limit_no_nr
        AggregationLimit.SA_ONLY -> R.string.agg_limit_sa_only
        AggregationLimit.NO_NSA_BANDS -> R.string.agg_limit_no_nsa_bands
        AggregationLimit.ONE_LTE_BAND -> R.string.agg_limit_one_lte
        AggregationLimit.ONE_NR_BAND -> R.string.agg_limit_one_nr
        AggregationLimit.LTE_CELL_LOCK -> R.string.agg_limit_lte_lock
        AggregationLimit.NR_CELL_LOCK -> R.string.agg_limit_nr_lock
    }
)

/**
 * The Bands page's aggregation card: what the applied settings rule out, the
 * presets (applied at once, unlike the band ticks), and the speed finder.
 */
@Composable
internal fun AggregationCard(
    sim: Int,
    simState: SimState,
    locks: CellLockState,
    earfcnOnlyLock: Boolean,
    hardware: HardwareBands,
    bands: SimBandFilter,
    independentNr: Boolean,
    nrModeSettable: Boolean,
    finder: SpeedFinder,
    measurable: Boolean,
    onApply: (SimState) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val interrupted by finder.interrupted.collectAsState()
    // Saveable: a theme change recreates the activity, and a run must stay in view.
    var showFinder by rememberSaveable { mutableStateOf(false) }
    val limits = remember(simState, locks, hardware, earfcnOnlyLock) { aggregationLimits(simState, locks, hardware, earfcnOnlyLock) }
    val limitLines = limits.map { limitText(it) }
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        WindowDropdownPreference(
            entries = listOf(DropdownEntry(items = availablePresets(hardware).map { preset ->
                val target = presetState(preset, simState, bands, independentNr)
                DropdownItem(
                    text = presetName(preset),
                    selected = target == simState,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        onApply(target)
                    }
                )
            })),
            title = stringResource(R.string.agg_title),
            summary = if (limitLines.isEmpty()) stringResource(R.string.agg_no_limits) else limitLines.joinToString("\n"),
            showValue = false
        )
        if (sim in interrupted) {
            ArrowPreference(
                title = stringResource(R.string.finder_title),
                summary = stringResource(R.string.finder_interrupted),
                onClick = { finder.restoreInterrupted(sim, hardware, independentNr, nrModeSettable) }
            )
        } else {
            ArrowPreference(
                title = stringResource(R.string.finder_title),
                summary = stringResource(if (measurable) R.string.finder_summary else R.string.finder_wrong_sim),
                enabled = measurable,
                onClick = { finder.clear(); showFinder = true }
            )
        }
    }
    SpeedFinderDialog(
        show = showFinder,
        sim = sim,
        finder = finder,
        settings = availablePresets(hardware).size + 1,
        onDismiss = { showFinder = false },
        onStart = { url, mb ->
            finder.start(SpeedFinder.Request(sim, hardware, bands, independentNr, nrModeSettable, url, mb))
        },
        onUse = { preset ->
            showFinder = false
            onApply(presetState(preset, simState, bands, independentNr))
        }
    )
}

@Composable
private fun SpeedFinderDialog(
    show: Boolean,
    sim: Int,
    finder: SpeedFinder,
    /** How many settings a run tests. */
    settings: Int,
    onDismiss: () -> Unit,
    onStart: (String, Int) -> Unit,
    onUse: (AggregationPreset) -> Unit
) {
    val state by finder.state.collectAsState()
    var url by remember(show) { mutableStateOf(finder.url) }
    var choice by remember { mutableIntStateOf(1) }
    var badUrl by remember(show) { mutableStateOf(false) }

    // A run takes a couple of minutes, and the system may freeze the app with the screen off.
    if (show && state.running) {
        val view = LocalView.current
        DisposableEffect(view) {
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = false }
        }
    }

    WindowDialog(
        show = show,
        title = stringResource(R.string.finder_title),
        // A run is ended with Stop, so a stray tap outside can't leave it going unseen.
        onDismissRequest = { if (!state.running) onDismiss() }
    ) {
        if (state.stage == Stage.IDLE || state.sim != sim) {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                Secondary(stringResource(R.string.finder_intro))
                Spacer(Modifier.height(16.dp))
                Secondary(stringResource(R.string.finder_url))
                Spacer(Modifier.height(6.dp))
                TextField(
                    value = url, onValueChange = { url = it; badUrl = false }, label = "https://…",
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done)
                )
                if (badUrl) {
                    Spacer(Modifier.height(4.dp))
                    ErrorText(stringResource(R.string.finder_bad_url))
                }
                Spacer(Modifier.height(12.dp))
                Secondary(stringResource(R.string.finder_data))
                Spacer(Modifier.height(6.dp))
                TabRowWithContour(
                    tabs = SpeedFinder.DATA_CHOICES_MB.map { "$it MB" },
                    selectedTabIndex = choice,
                    onTabSelected = { choice = it },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                Secondary(stringResource(R.string.finder_data_total, (SpeedFinder.DATA_CHOICES_MB[choice] * settings).toString()))
            }
            Spacer(Modifier.height(16.dp))
            Buttons(
                stringResource(R.string.common_cancel), onDismiss,
                stringResource(R.string.finder_start), {
                    val address = url.trim()
                    if (address.startsWith("https://") || address.startsWith("http://")) {
                        finder.url = address
                        onStart(address, SpeedFinder.DATA_CHOICES_MB[choice])
                    } else badUrl = true
                }
            )
        } else {
            val best = if (state.running) null else bestResult(state.results)
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                state.plan.forEachIndexed { i, preset ->
                    val result = state.results.getOrNull(i)
                    ResultRow(
                        name = presetName(preset),
                        result = result,
                        highlight = result != null && result === best,
                        progress = when {
                            result != null -> null
                            !state.running -> "–"
                            i > state.results.size || state.stage == Stage.RESTORING -> stringResource(R.string.finder_pending)
                            state.stage == Stage.APPLYING -> stringResource(R.string.finder_applying)
                            state.stage == Stage.WAITING -> stringResource(R.string.finder_waiting)
                            else -> "${state.liveMbps.toInt()} Mbps"
                        }
                    )
                }
                if (state.stage == Stage.RESTORING) Secondary(stringResource(R.string.finder_restoring))
                if (best != null && best.preset == null) Secondary(stringResource(R.string.finder_best_current))
                state.error?.let {
                    ErrorText(stringResource(
                        when (it) {
                            SpeedFinder.RunError.DATA_OFF -> R.string.finder_data_off
                            SpeedFinder.RunError.READ_FAILED -> R.string.finder_read_failed
                            SpeedFinder.RunError.RESTORE_FAILED -> R.string.finder_restore_failed
                        }
                    ))
                }
            }
            Spacer(Modifier.height(16.dp))
            val usable = best?.preset
            when {
                state.running -> TextButton(
                    text = stringResource(R.string.finder_stop),
                    onClick = { finder.stop() },
                    enabled = state.stage != Stage.RESTORING,
                    modifier = Modifier.fillMaxWidth()
                )
                usable != null && state.error == null -> Buttons(
                    stringResource(R.string.finder_close), onDismiss,
                    stringResource(R.string.finder_use), { onUse(usable) }
                )
                else -> TextButton(text = stringResource(R.string.finder_close), onClick = onDismiss, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ResultRow(name: String, result: SpeedFinder.Result?, highlight: Boolean, progress: String?) {
    val color = if (highlight) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onBackground
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(name, style = MiuixTheme.textStyles.body1, color = color, modifier = Modifier.weight(1f),
                fontWeight = if (highlight) FontWeight.SemiBold else FontWeight.Normal)
            val value = progress ?: result?.mbps?.let { "${it.toInt()} Mbps" } ?: "–"
            Text(value, style = MiuixTheme.textStyles.body1, color = color,
                fontWeight = if (highlight) FontWeight.SemiBold else FontWeight.Normal)
        }
        if (result != null) {
            val detail = when (result.failure) {
                Failure.REJECTED -> stringResource(R.string.finder_rejected)
                Failure.NO_SERVICE -> stringResource(R.string.finder_no_service)
                Failure.DOWNLOAD -> stringResource(R.string.finder_download_failed, result.detail.orEmpty())
                null -> listOfNotNull(
                    if (!result.reached) stringResource(R.string.finder_not_offered, result.mode?.label ?: "–") else null,
                    result.aggregate?.let { "${it.bands} (${aggregateText(it)})" }
                ).joinToString("\n")
            }
            if (detail.isNotEmpty()) Secondary(detail)
        }
    }
}

@Composable
private fun Buttons(left: String, onLeft: () -> Unit, right: String, onRight: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(text = left, onClick = onLeft, modifier = Modifier.weight(1f))
        TextButton(text = right, onClick = onRight, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
    }
}

@Composable
private fun Secondary(text: String) =
    Text(text, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)

@Composable
private fun ErrorText(text: String) =
    Text(text, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.error)
