package app.airlock.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.airlock.android.LocalAirlock
import app.airlock.android.R

/**
 * The header of a collapsible section (web `<details><summary>`): one button for the whole row, announced by TalkBack
 * with "Expanded" / "Collapsed". The caller shows or hides the content.
 */
@Composable
fun DisclosureRow(open: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    val c = LocalAirlock.current
    val state = stringResource(if (open) R.string.disclosure_open else R.string.disclosure_closed)
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClick = onToggle)
            .semantics(mergeDescendants = true) { stateDescription = state }
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        content()
        Text(if (open) "▴" else "▾", Modifier.clearAndSetSemantics { }, style = Type.small, color = c.text2)
    }
}

/** A labelled checkbox in a tinted box: the rules-only confirmation on Review (web `.action-bar .ack`). */
@Composable
fun AckCheck(checked: Boolean, onChange: (Boolean) -> Unit, text: String, modifier: Modifier = Modifier) {
    val c = LocalAirlock.current
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(c.riskTint)
            .border(1.dp, c.risk, shape)
            .toggleable(checked, role = Role.Checkbox, onValueChange = onChange)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val box = RoundedCornerShape(6.dp)
        Box(
            Modifier.padding(top = 1.dp).size(22.dp).clip(box).background(if (checked) c.seal else c.raised).border(1.8.dp, if (checked) c.seal else c.text2, box),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) Icon(AirlockIcons.Check, null, Modifier.size(14.dp), tint = c.onSeal)
        }
        Text(text, Modifier.weight(1f), style = Type.small.copy(color = c.text), color = c.text)
    }
}
