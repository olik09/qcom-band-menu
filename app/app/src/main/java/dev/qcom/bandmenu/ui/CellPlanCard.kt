package dev.qcom.bandmenu.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.qcom.bandmenu.CellPlan
import dev.qcom.bandmenu.CellPlanner
import dev.qcom.bandmenu.CellPlanner.Stage
import dev.qcom.bandmenu.PlanCell
import dev.qcom.bandmenu.PlanStatus
import dev.qcom.bandmenu.R
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** The cells chosen so far with their roles, and what came of applying them. */
@Composable
internal fun CellPlanCard(
    state: CellPlanner.State,
    onPrimary: (PlanCell) -> Unit,
    onClear: () -> Unit,
    onApply: () -> Unit,
    onUndo: () -> Unit
) {
    val plan = state.plan
    Card(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Column(Modifier.padding(16.dp)) {
            if (plan.isEmpty) Secondary(stringResource(R.string.plan_help)) else {
                Side(stringResource(R.string.plan_4g), plan.lte, plan, onPrimary, stringResource(R.string.plan_no_4g))
                Spacer(Modifier.height(10.dp))
                Side(stringResource(R.string.plan_5g), plan.nr, plan, onPrimary, stringResource(R.string.plan_no_5g))
                Spacer(Modifier.height(10.dp))
                Secondary(stringResource(R.string.plan_limits))
            }
            state.check?.let { check ->
                Spacer(Modifier.height(12.dp))
                if (state.noData) ErrorText(stringResource(R.string.plan_no_data))
                else Text(
                    stringResource(if (check.together) R.string.plan_all else R.string.plan_not_all),
                    style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold,
                    color = if (check.together) LockGreen else MiuixTheme.colorScheme.onBackground
                )
                plan.cells.forEach { c ->
                    val status = check.status[c] ?: return@forEach
                    val good = status == PlanStatus.ACTIVE || status == PlanStatus.READY
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                        Text("${plan.role(c)}  ${c.label}", style = MiuixTheme.textStyles.body2, modifier = Modifier.weight(1f))
                        Text(
                            stringResource(when (status) {
                                PlanStatus.ACTIVE -> R.string.plan_active
                                PlanStatus.READY -> R.string.plan_ready
                                PlanStatus.OTHER_ROLE -> R.string.plan_other_role
                                PlanStatus.OTHER_CHANNEL -> R.string.plan_other_channel
                                PlanStatus.MISSING -> R.string.plan_missing
                            }),
                            style = MiuixTheme.textStyles.body2,
                            color = if (good) LockGreen else MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                    }
                }
                state.now?.let {
                    Spacer(Modifier.height(6.dp))
                    Secondary(stringResource(R.string.combo_used, "${it.bands} (${aggregateText(it)})"))
                }
            }
            if (state.stale) { Spacer(Modifier.height(8.dp)); Secondary(stringResource(R.string.plan_stale)) }
            state.error?.let { Spacer(Modifier.height(8.dp)); ErrorText(stringResource(R.string.combo_apply_failed, it)) }
            if (state.busy) {
                Spacer(Modifier.height(12.dp))
                Text(stringResource(when (state.stage) {
                    Stage.CHECKING -> R.string.plan_checking
                    Stage.UNDOING -> R.string.finder_restoring
                    else -> R.string.plan_applying
                }), style = MiuixTheme.textStyles.body1)
            }
            if (!plan.isEmpty || state.canUndo) {
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (state.canUndo) TextButton(stringResource(R.string.plan_undo), onUndo, enabled = !state.busy, modifier = Modifier.weight(1f))
                    if (!plan.isEmpty) {
                        TextButton(stringResource(R.string.plan_clear), onClear, enabled = !state.busy, modifier = Modifier.weight(1f))
                        TextButton(stringResource(R.string.plan_apply), onApply, enabled = !state.busy, modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.textButtonColorsPrimary())
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Side(title: String, cells: List<PlanCell>, plan: CellPlan, onPrimary: (PlanCell) -> Unit, none: String) {
    if (cells.isEmpty()) { Secondary("$title: $none"); return }
    Secondary(title)
    FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        cells.forEach { c ->
            val role = plan.role(c)
            Chip("$role  ${c.label}", on = role == "P", radio = true) { onPrimary(c) }
        }
    }
}
