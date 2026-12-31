package dev.qcom.bandmenu.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.qcom.bandmenu.CellPlan
import dev.qcom.bandmenu.CellProfile
import dev.qcom.bandmenu.CellProfiles
import dev.qcom.bandmenu.R
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.More
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/** Every cell with its role: "P B3 · 159, S1 B28 · 394 / P n78 · 855". */
internal fun planSummary(plan: CellPlan) = listOf(plan.lte, plan.nr).filter { it.isNotEmpty() }
    .joinToString("\n") { side -> side.joinToString(", ") { "${plan.role(it)} ${it.label}" } }

/** A name to start from: the bands. */
internal fun suggestedName(plan: CellPlan) = plan.cells.map { it.label.substringBefore(" ") }.distinct().joinToString(" + ")

/** The saved profiles; a tap applies one. */
@Composable
internal fun CellProfilesCard(profiles: List<CellProfile>, current: CellPlan, enabled: Boolean, onUse: (CellPlan) -> Unit) {
    if (profiles.isEmpty()) return
    val context = LocalContext.current
    var editing by remember { mutableStateOf<CellProfile?>(null) }
    Card(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Column(Modifier.padding(vertical = 12.dp)) {
            Column(Modifier.padding(horizontal = 16.dp)) { Secondary(stringResource(R.string.profile_title)) }
            Spacer(Modifier.height(4.dp))
            profiles.forEach { p ->
                val on = p.plan.sameCells(current)
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = enabled) { onUse(p.plan) }.padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            p.name, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold,
                            color = if (on) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onBackground
                        )
                        Secondary(planSummary(p.plan))
                    }
                    IconButton(onClick = { editing = p }) {
                        Icon(MiuixIcons.More, contentDescription = stringResource(R.string.profile_edit, p.name), tint = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                }
            }
        }
    }
    editing?.let { p ->
        NameDialog(
            title = stringResource(R.string.profile_edit_title), start = p.name, onDismiss = { editing = null },
            // Its own name is no clash.
            note = { name -> R.string.profile_taken.takeIf { CellProfiles.find(name).let { it != null && it != p } } }, blocks = true,
            onDelete = { CellProfiles.remove(context, p); editing = null }
        ) { CellProfiles.rename(context, p, it); editing = null }
    }
}

/** Asks for a name and saves [plan] under it. */
@Composable
internal fun SaveProfileDialog(plan: CellPlan, onDismiss: () -> Unit) {
    val context = LocalContext.current
    NameDialog(
        title = stringResource(R.string.profile_save), start = remember { suggestedName(plan) }, onDismiss = onDismiss,
        note = { name -> R.string.profile_replaces.takeIf { CellProfiles.find(name) != null } }, blocks = false
    ) { CellProfiles.save(context, it, plan); onDismiss() }
}

@Composable
private fun NameDialog(
    title: String, start: String, onDismiss: () -> Unit,
    /** What to say about a typed name, and whether that stops it from being used. */
    note: (String) -> Int?, blocks: Boolean,
    onDelete: (() -> Unit)? = null, onSave: (String) -> Unit
) {
    var text by rememberSaveable { mutableStateOf(start) }
    var empty by remember { mutableStateOf(false) }
    WindowDialog(show = true, title = title, onDismissRequest = onDismiss) {
        Column {
            TextField(
                value = text, onValueChange = { text = it.take(CellProfiles.MAX_NAME); empty = false },
                label = stringResource(R.string.profile_name), singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            val said = if (empty) R.string.profile_empty else note(text)
            if (said != null) {
                Spacer(Modifier.height(6.dp))
                if (empty || blocks) ErrorText(stringResource(said)) else Secondary(stringResource(said))
            }
            Spacer(Modifier.height(16.dp))
            if (onDelete != null) {
                TextButton(stringResource(R.string.profile_delete), onDelete, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(12.dp))
            }
            Buttons(stringResource(R.string.common_cancel), onDismiss, stringResource(R.string.guard_time_save), {
                if (CellProfiles.clean(text).isEmpty()) empty = true
                else if (!blocks || note(text) == null) onSave(text)
            })
        }
    }
}
