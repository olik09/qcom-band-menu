package dev.qcom.bandmenu.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.qcom.bandmenu.CellPlan
import dev.qcom.bandmenu.Combo
import dev.qcom.bandmenu.ComboFinder
import dev.qcom.bandmenu.ComboFinder.Stage
import dev.qcom.bandmenu.ComboResult
import dev.qcom.bandmenu.LteCell
import dev.qcom.bandmenu.R
import dev.qcom.bandmenu.SpeedFinder.Failure
import dev.qcom.bandmenu.allCombos
import dev.qcom.bandmenu.bestCombo
import dev.qcom.bandmenu.ranked
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TabRowWithContour
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/** "B1 + B3 + n40, main B3". */
@Composable
internal fun comboName(c: Combo): String {
    val base = when {
        c.sa -> stringResource(R.string.combo_sa, c.label)
        c.nr.isEmpty() -> stringResource(R.string.combo_4g_only, c.label)
        else -> c.label
    }
    return c.main?.let { stringResource(R.string.combo_main_name, base, mainName(it)) } ?: base
}

private fun mainName(c: LteCell) = "B${c.band} \u00B7 ${c.pci}"

/** Scan for the bands on air, choose among them, then apply a combination or measure them all. */
@Composable
internal fun ComboDialog(
    show: Boolean,
    sim: Int,
    finder: ComboFinder,
    onDismiss: () -> Unit,
    onScan: () -> Unit,
    /** The combinations, MB for each, and whether they add to the results there are. */
    onTest: (List<Combo>, Int, Boolean) -> Unit,
    /** With the cells to lock, if any. */
    onUse: (Combo, CellPlan?) -> Unit
) {
    val state by finder.state.collectAsState()
    if (show && state.running) {
        val view = LocalView.current
        DisposableEffect(view) {
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = false }
        }
    }
    WindowDialog(
        show = show,
        title = stringResource(R.string.combo_title),
        onDismissRequest = { if (!state.running) onDismiss() }
    ) {
        when {
            state.sim != sim || state.stage == Stage.IDLE -> {
                Page {
                    Secondary(stringResource(R.string.combo_intro))
                    Spacer(Modifier.height(8.dp))
                    Secondary(stringResource(R.string.combo_scan_cost, ComboFinder.SCAN_TOTAL_MB.toString()))
                    if (state.sim == sim && state.partial && state.error == null) {
                        Spacer(Modifier.height(8.dp))
                        Secondary(stringResource(R.string.combo_stopped_empty))
                    }
                    if (state.sim == sim) RunErrorText(state.error, state.detail)
                }
                Buttons(stringResource(R.string.common_cancel), onDismiss, stringResource(R.string.combo_scan), onScan)
            }
            state.stage == Stage.SCANNING || (state.stage == Stage.RESTORING && state.total == 0) -> {
                Page {
                    Secondary(stringResource(if (state.stage == Stage.RESTORING) R.string.finder_restoring else R.string.combo_scanning))
                    val found = state.cells.map { "B${it.band}" } + (state.nrNsa + state.nrSa).sorted().map { "n$it" }
                    if (found.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.combo_found, found.joinToString(", ")), style = MiuixTheme.textStyles.body1)
                    }
                }
                StopButton(state.stage != Stage.RESTORING, choose = state.cells.isNotEmpty()) { finder.stop() }
            }
            state.stage == Stage.READY -> Ready(state, finder, onDismiss, onScan, { list, mb -> onTest(list, mb, false) }) { onUse(it, null) }
            else -> Results(state, finder, onDismiss, { onTest(state.left, state.megabytes, true) }, onUse)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Ready(
    state: ComboFinder.State, finder: ComboFinder, onDismiss: () -> Unit, onScan: () -> Unit,
    onTest: (List<Combo>, Int) -> Unit, onUse: (Combo) -> Unit
) {
    var lte by remember(state.cells) { mutableStateOf(state.cells.map { it.band }.toSet()) }
    var nr by remember(state.nrNsa, state.nrSa) { mutableStateOf(state.nrNsa + state.nrSa) }
    var main by remember(state.cells) { mutableStateOf<LteCell?>(null) }
    var choice by remember { mutableIntStateOf(1) }
    val cells = state.cells.filter { it.band in lte }
    val nsa = nr intersect state.nrNsa
    val combos = remember(cells, nr, state) { allCombos(cells, nsa, nr intersect state.nrSa, state.mains.filter { it.band in lte }) }
    val runs = combos.size + minOf(ComboFinder.REPEATS, combos.size)
    Page {
        if (state.partial) {
            Secondary(stringResource(R.string.combo_stopped))
            Spacer(Modifier.height(12.dp))
        }
        Secondary(stringResource(R.string.combo_4g))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
            state.cells.forEach { c ->
                Chip("B${c.band}" + (c.rsrp?.let { "  ${it.toInt()} dBm" } ?: ""), c.band in lte) {
                    lte = if (c.band in lte) lte - c.band else lte + c.band
                    if (main?.band !in lte) main = null
                }
            }
        }
        Secondary(stringResource(if (state.nrNsa.isNotEmpty() || state.nrSa.isNotEmpty()) R.string.combo_5g else if (state.partial) R.string.combo_no_5g_yet else R.string.combo_no_5g))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
            (state.nrNsa + state.nrSa).sorted().forEach { b -> Chip("n$b", b in nr) { nr = if (b in nr) nr - b else nr + b } }
        }
        Secondary(stringResource(R.string.combo_main))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
            Chip(stringResource(R.string.combo_main_auto), main == null, radio = true) { main = null }
            state.mains.filter { it.band in lte }.forEach { c -> Chip(mainName(c), main == c, radio = true) { main = c } }
        }
        Secondary(stringResource(if (main != null) R.string.combo_main_warn else R.string.combo_main_help))
        Spacer(Modifier.height(8.dp))
        val picked = Combo(lte, nsa, main = main)
        TextButton(
            text = if (lte.isEmpty()) stringResource(R.string.combo_pick_4g) else stringResource(R.string.combo_apply, if (nsa.isEmpty()) stringResource(R.string.combo_4g_only, picked.label) else picked.label),
            onClick = { onUse(picked) }, enabled = lte.isNotEmpty(), modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(4.dp))
        Secondary(stringResource(R.string.combo_network_decides))
        Spacer(Modifier.height(16.dp))
        Secondary(stringResource(R.string.combo_data))
        Spacer(Modifier.height(6.dp))
        TabRowWithContour(
            tabs = ComboFinder.DATA_CHOICES_MB.map { "$it MB" }, selectedTabIndex = choice,
            onTabSelected = { choice = it }, modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(6.dp))
        if (combos.size > ComboFinder.MAX_COMBOS) ErrorText(stringResource(R.string.combo_too_many, combos.size.toString()))
        else Secondary(stringResource(R.string.combo_plan, combos.size.toString(),
            ((runs * ComboFinder.SECONDS_EACH + 59) / 60).toString(), (runs * ComboFinder.DATA_CHOICES_MB[choice]).toString()))
        RunErrorText(state.error, state.detail)
    }
    TextButton(
        text = stringResource(R.string.combo_test_all),
        onClick = { onTest(combos, ComboFinder.DATA_CHOICES_MB[choice]) },
        enabled = combos.isNotEmpty() && combos.size <= ComboFinder.MAX_COMBOS,
        modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary()
    )
    Spacer(Modifier.height(12.dp))
    if (state.results.isNotEmpty()) {
        TextButton(text = stringResource(R.string.combo_last_results), onClick = { finder.toResults() }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(12.dp))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(text = stringResource(R.string.combo_rescan), onClick = onScan, modifier = Modifier.weight(1f))
        TextButton(text = stringResource(R.string.finder_close), onClick = onDismiss, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun Results(state: ComboFinder.State, finder: ComboFinder, onDismiss: () -> Unit, onRest: () -> Unit, onUse: (Combo, CellPlan?) -> Unit) {
    val rows = remember(state.results) { ranked(state.results) }
    val best = remember(state.results, state.running) { if (state.running) null else bestCombo(state.results) }
    var picked by remember(best) { mutableStateOf(best?.combo) }
    Page {
        if (state.stage == Stage.TESTING) {
            Text(
                if (state.repeating) stringResource(R.string.combo_repeating)
                else stringResource(R.string.combo_progress, minOf(state.done + 1, state.total).toString(), state.total.toString()),
                style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold
            )
            state.current?.let { Secondary(comboName(it) + (if (state.liveMbps > 0) "  \u00B7  ${state.liveMbps.toInt()} Mbps" else "")) }
            Spacer(Modifier.height(8.dp))
        } else if (state.stage == Stage.RESTORING) Secondary(stringResource(R.string.finder_restoring))
        else if (rows.any { it.combo.wantsAll(state) && it.failure == null } && rows.none { it.combo.wantsAll(state) && it.full }) {
            // The question most people come with: can everything run at once?
            Secondary(stringResource(R.string.combo_never_full))
            Spacer(Modifier.height(8.dp))
        }
        if (state.mainIgnored) {
            ErrorText(stringResource(R.string.combo_main_ignored))
            Spacer(Modifier.height(8.dp))
        }
        rows.forEach { r ->
            ComboRow(r, selected = r.combo == picked, best = r === best,
                onPick = if (state.running || r.failure == Failure.REJECTED) null else ({ picked = r.combo }))
        }
        if (picked?.main != null) Secondary(stringResource(R.string.combo_main_warn))
        RunErrorText(state.error, state.detail)
    }
    if (state.running) StopButton(state.stage != Stage.RESTORING, choose = state.results.isNotEmpty()) { finder.stop() } else {
        picked?.let { p ->
            val cells = state.results.firstOrNull { it.combo == p }?.takeIf { it.failure == null && it.mainHeld }?.cells?.takeIf { !it.isEmpty }
            var lock by remember { mutableStateOf(true) }
            if (cells != null) LockCells(cells, lock) { lock = it }
            TextButton(text = stringResource(R.string.finder_use), onClick = { onUse(p, cells?.takeIf { lock }) }, modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary())
            Spacer(Modifier.height(12.dp))
        }
        if (state.left.isNotEmpty()) {
            TextButton(text = stringResource(R.string.combo_test_rest, state.left.size.toString()), onClick = onRest, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(12.dp))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(text = stringResource(R.string.combo_back), onClick = { finder.toBands() }, modifier = Modifier.weight(1f))
            TextButton(text = stringResource(R.string.finder_close), onClick = onDismiss, modifier = Modifier.weight(1f))
        }
    }
}

/** Every 4G band tested, with 5G. */
private fun Combo.wantsAll(s: ComboFinder.State) = !sa && nr.isNotEmpty() && lte.size > 1 && lte.size == s.results.maxOf { it.combo.lte.size }

@Composable
private fun ComboRow(r: ComboResult, selected: Boolean, best: Boolean, onPick: (() -> Unit)?) {
    val color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onBackground
    val weight = if (selected) FontWeight.SemiBold else FontWeight.Normal
    Row(
        Modifier.fillMaxWidth()
            .then(if (onPick != null) Modifier.selectable(selected, role = Role.RadioButton, onClick = onPick) else Modifier)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onPick != null) {
            RadioDot(selected)
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth()) {
                Text(comboName(r.combo), style = MiuixTheme.textStyles.body1, color = color, fontWeight = weight, modifier = Modifier.weight(1f))
                Text(r.mbps?.let { "${it.toInt()} Mbps" } ?: "–", style = MiuixTheme.textStyles.body1, color = color, fontWeight = weight,
                    maxLines = 1, modifier = Modifier.padding(start = 12.dp))
            }
            val tags = listOfNotNull(
                if (best) stringResource(R.string.finder_recommended) else null,
                if (r.full && r.combo.size > 1) stringResource(R.string.combo_all_active) else null,
                if (r.runs.size > 1) stringResource(R.string.combo_runs, r.runs.joinToString(", ") { it.toInt().toString() }) else null
            ).joinToString("  \u00B7  ")
            if (tags.isNotEmpty()) Text(tags, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.primary)
            val detail = when (r.failure) {
                Failure.REJECTED -> stringResource(R.string.finder_rejected)
                Failure.NO_SERVICE -> stringResource(R.string.finder_no_service)
                Failure.DOWNLOAD -> stringResource(R.string.finder_download_failed, r.detail.orEmpty())
                null -> r.aggregate?.let {
                    stringResource(R.string.combo_used, "${it.bands} (${aggregateText(it)})") +
                        if (it.ready.isEmpty()) "" else "\n" + stringResource(R.string.combo_ready, it.ready)
                }.orEmpty()
            }
            if (detail.isNotEmpty()) Secondary(detail)
            r.on?.let {
                if (r.mainHeld) Secondary(stringResource(R.string.combo_ran_on, mainName(it)))
                else ErrorText(stringResource(R.string.combo_ran_elsewhere, mainName(it)))
            }
        }
    }
}

@Composable
private fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()), content = content)
    Spacer(Modifier.height(16.dp))
}

@Composable
private fun StopButton(enabled: Boolean, /** There is something to choose from already. */ choose: Boolean, onClick: () -> Unit) =
    TextButton(text = stringResource(if (choose) R.string.combo_stop_choose else R.string.finder_stop), onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth())

@Composable
internal fun Chip(text: String, on: Boolean, radio: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    val color = if (on) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary
    Box(
        Modifier.clip(shape)
            .then(if (radio) Modifier.selectable(on, role = Role.RadioButton, onClick = onClick)
                else Modifier.toggleable(on, role = Role.Checkbox, onValueChange = { onClick() }))
            .then(if (on) Modifier.background(color.copy(alpha = 0.15f)) else Modifier)
            .border(1.5.dp, if (on) color else color.copy(alpha = 0.4f), shape)
            .heightIn(min = 44.dp).padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, style = MiuixTheme.textStyles.body2, color = color, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
    }
}

/** A radio button that is visible when it isn't selected (the library's is blank). */
@Composable
internal fun RadioDot(selected: Boolean) {
    val color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary
    Box(Modifier.size(22.dp).border(2.dp, color, CircleShape), contentAlignment = Alignment.Center) {
        if (selected) Box(Modifier.size(12.dp).background(color, CircleShape))
    }
}
