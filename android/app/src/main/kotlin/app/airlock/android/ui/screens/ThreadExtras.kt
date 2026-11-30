// Cards that sit under a conversation (ports of GuessCard and PasteBack in web/src/ui/screens/Thread.tsx).
package app.airlock.android.ui.screens

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.airlock.android.LocalAirlock
import app.airlock.android.R
import app.airlock.android.session.AirlockSession
import app.airlock.android.session.GuessState
import app.airlock.android.session.Thread
import app.airlock.android.ui.AirButton
import app.airlock.android.ui.AirlockIcons
import app.airlock.android.ui.Banner
import app.airlock.android.ui.ButtonKind
import app.airlock.android.ui.Card
import app.airlock.android.ui.Field
import app.airlock.android.ui.FlowText
import app.airlock.android.ui.H2
import app.airlock.android.ui.Labels
import app.airlock.android.ui.PulseDot
import app.airlock.android.ui.Small
import app.airlock.android.ui.Tone
import app.airlock.android.ui.Type
import app.airlock.android.ui.enter
import app.airlock.android.ui.withChipsSegs
import app.airlock.core.Confidence
import app.airlock.core.Inference

/** A round tinted icon at the start of a card title (web `.guess-icon`). */
@Composable
fun CardIcon(icon: ImageVector, tint: Color, bg: Color) {
    Box(Modifier.size(34.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(18.dp), tint = tint) }
}

/** Card heading with its icon and a short explanation. */
@Composable
fun CardHeader(icon: ImageVector, tint: Color, bg: Color, title: String, body: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CardIcon(icon, tint, bg)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            H2(title)
            Small(body)
        }
    }
}

/**
 * F-25: what the cloud can still infer from the sealed text it already saw: the honest limit of sealing. The same sealed
 * text is sent again (nothing new leaves) and a receipt is written. Every failure state offers "Try again".
 */
@Composable
fun GuessCard(session: AirlockSession, thread: Thread, state: GuessState?, labels: Labels) {
    val c = LocalAirlock.current
    val ask = { session.run { inferGuesses(thread.id) }; Unit }
    Card(Modifier.enter(0)) {
        CardHeader(AirlockIcons.Eye, c.review, c.reviewTint, stringResource(R.string.guess_title), stringResource(R.string.guess_body))
        when (state) {
            null -> AirButton(stringResource(R.string.guess_ask), ask, icon = AirlockIcons.Sparkle)
            GuessState.Asking -> Row(
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PulseDot(c.cloud)
                Small(stringResource(R.string.guess_asking))
            }
            is GuessState.Failed -> Banner(Tone.RISK, errorText(state.error), action = { AirButton(stringResource(R.string.try_again), ask, compact = true) })
            is GuessState.Done -> Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.unreadable) Banner(Tone.WARN, stringResource(R.string.guess_unreadable), action = { AirButton(stringResource(R.string.try_again), ask, compact = true) })
                else if (state.items.isEmpty()) Banner(Tone.OK, stringResource(R.string.guess_nothing))
                state.items.forEachIndexed { i, g -> GuessRow(g, thread, labels, i) }
                if (state.items.isNotEmpty()) Small(stringResource(R.string.guess_footer, state.receiptId))
            }
        }
    }
}

@Composable
private fun GuessRow(g: Inference, thread: Thread, labels: Labels, index: Int) {
    val c = LocalAirlock.current
    val (fg, bg, label) = when (g.confidence) {
        Confidence.HIGH -> Triple(c.risk, c.riskTint, R.string.guess_conf_high)
        Confidence.MEDIUM -> Triple(c.review, c.reviewTint, R.string.guess_conf_medium)
        Confidence.LOW -> Triple(c.text2, c.bg, R.string.guess_conf_low)
    }
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.enter(index).fillMaxWidth().clip(shape).border(1.dp, c.stroke, shape).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(g.attribute, Modifier.weight(1f, fill = false), style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.text2)
            Text(stringResource(label), Modifier.clip(CircleShape).background(bg).padding(horizontal = 8.dp, vertical = 2.dp), style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = fg)
        }
        FlowText(withChipsSegs(g.value, thread.entities, labels))
        if (g.evidence.isNotEmpty()) FlowText(withChipsSegs(stringResource(R.string.guess_because, g.evidence), thread.entities, labels), style = Type.small, color = c.text2)
    }
}

/** F-27: the user copied the sealed text elsewhere; they paste the answer back to restore it on this phone. */
@Composable
fun PasteBack(session: AirlockSession, thread: Thread) {
    val c = LocalAirlock.current
    var text by rememberSaveable(thread.id) { mutableStateOf("") }
    Card(Modifier.enter(0)) {
        CardHeader(AirlockIcons.Phone, c.seal, c.sealTint, stringResource(R.string.paste_title), stringResource(R.string.paste_body))
        Field(text, { text = it }, stringResource(R.string.paste_hint), stringResource(R.string.paste_a11y), Modifier.fillMaxWidth(), minHeight = 110.dp, singleLine = false)
        AirButton(
            stringResource(R.string.paste_restore),
            {
                val t = text
                text = ""
                session.restorePasted(thread.id, t)
            },
            kind = ButtonKind.PRIMARY, enabled = text.isNotBlank(),
        )
    }
}

/** Badge on an answer the user pasted in (it never came from a model call Airlock made). */
@Composable
fun PastedBadge() {
    val c = LocalAirlock.current
    Row(
        Modifier.clip(CircleShape).background(c.sealTint).padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(AirlockIcons.Phone, null, Modifier.size(14.dp), tint = c.seal)
        Text(stringResource(R.string.badge_pasted), style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.seal)
    }
}

/**
 * Copies text to the clipboard. `sensitive` (restored answers: real names) asks Android not to preview it in the
 * clipboard overlay (API 33+); sealed text is not flagged, since it is exactly what the user means to paste elsewhere.
 */
fun copyToClipboard(ctx: Context, text: String, sensitive: Boolean) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText("Airlock", text)
    if (sensitive && Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    cm.setPrimaryClip(clip)
}
