package dev.qcom.bandmenu.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.qcom.bandmenu.Aggregate
import dev.qcom.bandmenu.AggregationLimit
import dev.qcom.bandmenu.AggregationPreset
import dev.qcom.bandmenu.CellLockState
import dev.qcom.bandmenu.ComboFinder
import dev.qcom.bandmenu.GuardSettings
import dev.qcom.bandmenu.HardwareBands
import dev.qcom.bandmenu.ModemTraits
import dev.qcom.bandmenu.R
import dev.qcom.bandmenu.SignalGuard
import dev.qcom.bandmenu.SimBandFilter
import dev.qcom.bandmenu.SimState
import dev.qcom.bandmenu.SpeedEngine
import dev.qcom.bandmenu.SpeedFinder
import dev.qcom.bandmenu.SpeedFinder.Failure
import dev.qcom.bandmenu.SpeedFinder.Stage
import dev.qcom.bandmenu.aggregationLimits
import dev.qcom.bandmenu.availablePresets
import dev.qcom.bandmenu.bestResult
import dev.qcom.bandmenu.presetState
import dev.qcom.bandmenu.CellPlan
import dev.qcom.bandmenu.comboState
import androidx.compose.foundation.selection.toggleable
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.TabRowWithContour
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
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
        AggregationPreset.LTE_NR_MID -> R.string.agg_lte_nr_mid
        AggregationPreset.LTE_MID -> R.string.agg_lte_mid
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
    combos: ComboFinder,
    engine: SpeedEngine,
    measurable: Boolean,
    onApply: (SimState) -> Unit,
    /** Every SIM and every lock, not only this page's. */
    onRestoreStock: () -> Unit,
    restoringStock: Boolean
) {
    val haptic = LocalHapticFeedback.current
    val interrupted by engine.interrupted.collectAsState()
    // Saveable: a theme change recreates the activity, and a run must stay in view.
    var showFinder by rememberSaveable { mutableStateOf(false) }
    val opening by combos.opening.collectAsState()
    var showCombos by rememberSaveable { mutableStateOf(false) }
    val modem = remember(hardware, independentNr, nrModeSettable) { ModemTraits(hardware, independentNr, nrModeSettable) }
    var confirmStock by remember { mutableStateOf(false) }
    var editMinutes by rememberSaveable { mutableStateOf(false) }
    val finderState by finder.state.collectAsState()
    val limits = remember(simState, locks, hardware, earfcnOnlyLock) { aggregationLimits(simState, locks, hardware, earfcnOnlyLock) }
    val limitLines = limits.map { limit ->
        val what = when (limit) {
            AggregationLimit.NR_CELL_LOCK -> locks.nr.describe()
            AggregationLimit.LTE_CELL_LOCK -> locks.lte.describe()
            else -> null
        }
        limitText(limit) + (what?.let { " ($it)" } ?: "")
    }
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        WindowDropdownPreference(
            entries = listOf(DropdownEntry(items = availablePresets(hardware, bands).map { preset ->
                val target = presetState(preset, simState, bands, independentNr)
                DropdownItem(
                    text = presetName(preset),
                    selected = target == simState,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                        // "All bands" has to mean it: locks off and a new search, too.
                        if (preset == AggregationPreset.AUTO) combos.openAll(sim, modem, bands) else onApply(target)
                    }
                )
            })),
            title = stringResource(R.string.agg_title),
            summary = if (opening) stringResource(R.string.agg_opening) else if (limitLines.isEmpty()) stringResource(R.string.agg_no_limits) else limitLines.joinToString("\n"),
            showValue = false
        )
        if (sim in interrupted) {
            ArrowPreference(
                title = stringResource(R.string.finder_title),
                summary = stringResource(R.string.finder_interrupted),
                onClick = { finder.restoreInterrupted(sim, modem) }
            )
        } else {
            ArrowPreference(
                title = stringResource(R.string.finder_title),
                summary = stringResource(if (measurable) R.string.finder_summary else R.string.finder_wrong_sim),
                enabled = measurable && !opening,
                // The last results stay, so another one can be tried without testing again.
                onClick = {
                    if (finderState.sim != sim || finderState.results.isEmpty()) finder.clear()
                    showFinder = true
                }
            )
            ArrowPreference(
                title = stringResource(R.string.combo_title),
                summary = stringResource(if (measurable) R.string.combo_summary else R.string.finder_wrong_sim),
                enabled = measurable && !opening,
                onClick = {
                    if (combos.state.value.sim != sim) combos.clear()
                    showCombos = true
                }
            )
        }
        val context = LocalContext.current
        val guard by GuardSettings.enabled.collectAsState()
        val guardMinutes by GuardSettings.minutes.collectAsState()
        SwitchPreference(
            checked = guard,
            onCheckedChange = { GuardSettings.setEnabled(context, it) },
            title = stringResource(R.string.guard_title),
            summary = stringResource(R.string.guard_summary, guardMinutes.toString())
        )
        if (guard) ArrowPreference(
            title = stringResource(R.string.guard_time),
            summary = stringResource(R.string.guard_time_summary, guardMinutes.toString()),
            onClick = { editMinutes = true }
        )
        ArrowPreference(
            title = stringResource(R.string.stock_title),
            summary = stringResource(if (restoringStock) R.string.stock_running else R.string.stock_summary),
            enabled = !restoringStock,
            onClick = { confirmStock = true }
        )
    }
    WindowDialog(
        show = confirmStock,
        title = stringResource(R.string.stock_title),
        summary = stringResource(R.string.stock_confirm),
        onDismissRequest = { confirmStock = false }
    ) {
        Buttons(
            stringResource(R.string.common_cancel), { confirmStock = false },
            stringResource(R.string.stock_button), {
                confirmStock = false
                haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                onRestoreStock()
            }
        )
    }
    GuardTimeDialog(editMinutes) { editMinutes = false }
    // What choosing a result applies: exactly what was tested.
    fun tested(preset: AggregationPreset?): SimState? = finderState.original?.let {
        if (preset == null) it else presetState(preset, it, bands, independentNr)
    }
    ComboDialog(
        show = showCombos,
        sim = sim,
        finder = combos,
        onDismiss = { showCombos = false },
        onScan = { combos.scan(sim, modem, bands) },
        onTest = { list, mb, more -> combos.test(sim, modem, list, mb, more) },
        onUse = { combo, cells ->
            showCombos = false
            if (cells == null) combos.use(sim, modem, combo)
            else combos.lockTo(sim, modem, { comboState(combo, it, independentNr) }, cells)
        }
    )
    SpeedFinderDialog(
        show = showFinder,
        sim = sim,
        engine = engine,
        finder = finder,
        settings = availablePresets(hardware, bands).size + 1,
        onDismiss = { showFinder = false },
        onStart = { url, mb ->
            finder.start(SpeedFinder.Request(sim, modem, bands, url, mb))
        },
        inUse = { tested(it) == simState },
        onUse = { preset, cells ->
            showFinder = false
            tested(preset)?.let { target -> if (cells == null) onApply(target) else combos.lockTo(sim, modem, { target }, cells) }
        }
    )
}

/** How many minutes without signal before the locks go. */
@Composable
internal fun GuardTimeDialog(show: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var text by rememberSaveable(show) { mutableStateOf(GuardSettings.minutes.value.toString()) }
    var bad by remember(show) { mutableStateOf(false) }
    val range = SignalGuard.MINUTES
    WindowDialog(show = show, title = stringResource(R.string.guard_time), summary = stringResource(R.string.guard_time_help), onDismissRequest = onDismiss) {
        Column {
            TextField(
                value = text, onValueChange = { text = it.take(4); bad = false }, label = stringResource(R.string.guard_time_label),
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done)
            )
            if (bad) {
                Spacer(Modifier.height(6.dp))
                ErrorText(stringResource(R.string.guard_time_bad, range.first.toString(), range.last.toString()))
            }
            Spacer(Modifier.height(16.dp))
            Buttons(
                stringResource(R.string.common_cancel), onDismiss,
                stringResource(R.string.guard_time_save), {
                    val minutes = SignalGuard.parseMinutes(text)
                    if (minutes == null) bad = true else { GuardSettings.setMinutes(context, minutes); onDismiss() }
                }
            )
        }
    }
}

@Composable
private fun SpeedFinderDialog(
    show: Boolean,
    sim: Int,
    engine: SpeedEngine,
    finder: SpeedFinder,
    /** How many settings a run tests. */
    settings: Int,
    onDismiss: () -> Unit,
    onStart: (String, Int) -> Unit,
    /** Whether a result's settings are the ones applied now. */
    inUse: (AggregationPreset?) -> Boolean,
    /** With the cells to lock, if any. */
    onUse: (AggregationPreset?, CellPlan?) -> Unit
) {
    val state by finder.state.collectAsState()
    var url by remember(show) { mutableStateOf(engine.url) }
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
                    value = url, onValueChange = { url = it; badUrl = false }, label = stringResource(R.string.finder_url_auto),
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
                Secondary(stringResource(R.string.finder_data_total, (SpeedFinder.DATA_CHOICES_MB[choice] * settings + SpeedEngine.PROBE_TOTAL_MB).toString()))
            }
            Spacer(Modifier.height(16.dp))
            Buttons(
                stringResource(R.string.common_cancel), onDismiss,
                stringResource(R.string.finder_start), {
                    val address = url.trim()
                    if (address.isEmpty() || address.startsWith("https://") || address.startsWith("http://")) {
                        engine.url = address
                        onStart(address, SpeedFinder.DATA_CHOICES_MB[choice])
                    } else badUrl = true
                }
            )
        } else {
            val best = if (state.running) null else bestResult(state.results)
            // Any result can be chosen; the recommended one is only the starting choice.
            var picked by remember(state.results.size, state.running) { mutableStateOf(best) }
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                if (state.servers.isNotEmpty()) Secondary(
                    state.servers.singleOrNull()?.let { stringResource(R.string.finder_server, it) }
                        ?: stringResource(R.string.finder_servers, state.servers.size.toString())
                )
                state.plan.forEachIndexed { i, preset ->
                    val result = state.results.getOrNull(i)
                    ResultRow(
                        name = presetName(preset),
                        result = result,
                        selected = result != null && result === picked,
                        best = result != null && result === best,
                        inUse = result != null && !state.running && inUse(preset),
                        // A setting the modem refused can't be applied.
                        onPick = if (result == null || state.running || result.failure == Failure.REJECTED) null
                            else ({ picked = result }),
                        progress = when {
                            result != null -> null
                            !state.running -> "–"
                            i > state.results.size || state.stage == Stage.RESTORING -> stringResource(R.string.finder_pending)
                            state.stage == Stage.CHOOSING -> stringResource(R.string.finder_choosing)
                            state.stage == Stage.APPLYING -> stringResource(R.string.finder_applying)
                            state.stage == Stage.WAITING -> stringResource(R.string.finder_waiting)
                            else -> "${state.liveMbps.toInt()} Mbps"
                        }
                    )
                }
                if (state.retesting) Secondary(stringResource(R.string.finder_retesting))
                if (state.stage == Stage.RESTORING) Secondary(stringResource(R.string.finder_restoring))
                picked?.let { p ->
                    if (p.failure == Failure.NO_SERVICE) ErrorText(stringResource(R.string.finder_warn_no_service))
                    else if (!p.reached) Secondary(stringResource(R.string.finder_warn_not_offered))
                    if (p.preset?.skipsLowBands == true) Secondary(stringResource(R.string.finder_warn_no_low))
                }
                RunErrorText(state.error, state.detail)
            }
            Spacer(Modifier.height(16.dp))
            if (state.running) {
                TextButton(
                    text = stringResource(R.string.finder_stop),
                    onClick = { finder.stop() },
                    enabled = state.stage != Stage.RESTORING,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                picked?.let { p ->
                    val cells = p.cells.takeIf { p.failure == null && !it.isEmpty }
                    var lock by remember { mutableStateOf(true) }
                    if (cells != null) LockCells(cells, lock) { lock = it }
                    TextButton(
                        text = stringResource(R.string.finder_use),
                        onClick = { onUse(p.preset, cells?.takeIf { lock }) },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.textButtonColorsPrimary()
                    )
                    Spacer(Modifier.height(12.dp))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(text = stringResource(R.string.finder_again), onClick = { finder.clear() }, modifier = Modifier.weight(1f))
                    TextButton(text = stringResource(R.string.finder_close), onClick = onDismiss, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun ResultRow(
    name: String, result: SpeedFinder.Result?, progress: String?,
    selected: Boolean, best: Boolean, inUse: Boolean,
    /** Null = can't be chosen (still testing, or refused by the modem). */
    onPick: (() -> Unit)?
) {
    val color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onBackground
    val weight = if (selected) FontWeight.SemiBold else FontWeight.Normal
    Row(
        Modifier.fillMaxWidth()
            .then(if (onPick != null) Modifier.selectable(selected, role = Role.RadioButton, onClick = onPick) else Modifier)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onPick != null) {
            // The whole row is the target.
            RadioDot(selected)
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(name, style = MiuixTheme.textStyles.body1, color = color, fontWeight = weight, modifier = Modifier.weight(1f))
                Text(progress ?: result?.mbps?.let { "${it.toInt()} Mbps" } ?: "–",
                    style = MiuixTheme.textStyles.body1, color = color, fontWeight = weight)
            }
            val tags = listOfNotNull(
                if (best) stringResource(R.string.finder_recommended) else null,
                if (inUse) stringResource(R.string.finder_in_use) else null
            ).joinToString("  \u00B7  ")
            if (tags.isNotEmpty()) Text(tags, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.primary)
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
}

@Composable
internal fun RunErrorText(error: SpeedFinder.RunError?, detail: String?) {
    if (error == null) return
    ErrorText(stringResource(
        when (error) {
            SpeedFinder.RunError.IN_CALL -> R.string.finder_in_call
            SpeedFinder.RunError.DATA_OFF -> R.string.finder_data_off
            SpeedFinder.RunError.NO_SERVER -> R.string.finder_no_server
            SpeedFinder.RunError.NO_NETWORK -> R.string.finder_no_network
            SpeedFinder.RunError.DATA_BLOCKED -> R.string.finder_data_blocked
            SpeedFinder.RunError.DATA_SIGN_IN -> R.string.finder_data_sign_in
            SpeedFinder.RunError.DATA_SILENT -> R.string.finder_data_silent
            SpeedFinder.RunError.READ_FAILED -> R.string.finder_read_failed
            SpeedFinder.RunError.RESTORE_FAILED -> R.string.finder_restore_failed
            SpeedFinder.RunError.UNEXPECTED -> R.string.finder_unexpected
        }
    ))
    if (detail != null && (error == SpeedFinder.RunError.NO_SERVER || error == SpeedFinder.RunError.UNEXPECTED)) Secondary(detail)
}

@Composable
internal fun Buttons(left: String, onLeft: () -> Unit, right: String, onRight: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(text = left, onClick = onLeft, modifier = Modifier.weight(1f))
        TextButton(text = right, onClick = onRight, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
    }
}

/** Whether choosing a result also locks the cells it was measured on. */
@Composable
internal fun LockCells(cells: CellPlan, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.finder_lock, cells.mainsLabel), style = MiuixTheme.textStyles.body1)
            Secondary(stringResource(R.string.finder_lock_help) + if (cells.backups.isEmpty()) "" else " " + stringResource(R.string.finder_lock_backups))
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = on, onCheckedChange = null)
    }
    Spacer(Modifier.height(12.dp))
}

@Composable
internal fun Secondary(text: String) =
    Text(text, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)

@Composable
internal fun ErrorText(text: String) =
    Text(text, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.error)
