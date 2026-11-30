// Proof mode: "Is this a scam?" (port of web/src/ui/screens/Proof.tsx). Red flags are found on the phone; the sealed
// claims are shown first and only go to Gemini with Google Search when the user presses "Check on the web" (FX-06).
package app.airlock.android.ui.screens

import android.content.Intent
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.airlock.android.LocalAirlock
import app.airlock.android.R
import app.airlock.android.engines.ProofSamples
import app.airlock.android.session.AirlockSession
import app.airlock.android.session.AppMode
import app.airlock.android.session.ProofState
import app.airlock.android.session.State
import app.airlock.android.ui.AirButton
import app.airlock.android.ui.AirlockIcons
import app.airlock.android.ui.Banner
import app.airlock.android.ui.ButtonKind
import app.airlock.android.ui.Card
import app.airlock.android.ui.Field
import app.airlock.android.ui.FlowText
import app.airlock.android.ui.H1
import app.airlock.android.ui.H2
import app.airlock.android.ui.Labels
import app.airlock.android.ui.Pill
import app.airlock.android.ui.Seg
import app.airlock.android.ui.Small
import app.airlock.android.ui.Sub
import app.airlock.android.ui.Tone
import app.airlock.android.ui.Type
import app.airlock.android.ui.Wrap
import app.airlock.android.ui.elapsedSeconds
import app.airlock.android.ui.enter
import app.airlock.android.ui.rememberLabels
import app.airlock.android.ui.restoredSegs
import app.airlock.android.ui.revealIn
import app.airlock.android.ui.revealOut
import app.airlock.android.ui.sealedTextSegs
import app.airlock.core.CitedItem
import app.airlock.core.ClaimFinding
import app.airlock.core.ClaimOutcome
import app.airlock.core.ClaimVerdict
import app.airlock.core.EngineErrorCode
import app.airlock.core.EntityMap
import app.airlock.core.FlagDetail
import app.airlock.core.FlagSource
import app.airlock.core.NumberedSource
import app.airlock.core.ProofMode
import app.airlock.core.ProofResult
import app.airlock.core.ProofStage
import app.airlock.core.ProofVerdict
import app.airlock.core.TacticFlag
import app.airlock.core.TacticId
import java.util.Locale

private val SAMPLE_LABELS = listOf(R.string.proof_sample_bank, R.string.proof_sample_parcel, R.string.proof_sample_dentist)

private fun tacticLabel(t: TacticId): Int = when (t) {
    TacticId.URGENCY -> R.string.tactic_urgency
    TacticId.SECRECY -> R.string.tactic_secrecy
    TacticId.AUTHORITY -> R.string.tactic_authority
    TacticId.FEAR -> R.string.tactic_fear
    TacticId.UNUSUAL_PAYMENT -> R.string.tactic_unusual_payment
    TacticId.CREDENTIAL_REQUEST -> R.string.tactic_credential_request
    TacticId.LINK -> R.string.tactic_link
    TacticId.TOO_GOOD -> R.string.tactic_too_good
    TacticId.EMOTIONAL -> R.string.tactic_emotional
}

private fun tacticWhy(t: TacticId): Int = when (t) {
    TacticId.URGENCY -> R.string.tactic_why_urgency
    TacticId.SECRECY -> R.string.tactic_why_secrecy
    TacticId.AUTHORITY -> R.string.tactic_why_authority
    TacticId.FEAR -> R.string.tactic_why_fear
    TacticId.UNUSUAL_PAYMENT -> R.string.tactic_why_unusual_payment
    TacticId.CREDENTIAL_REQUEST -> R.string.tactic_why_credential_request
    TacticId.LINK -> R.string.tactic_why_link
    TacticId.TOO_GOOD -> R.string.tactic_why_too_good
    TacticId.EMOTIONAL -> R.string.tactic_why_emotional
}

private fun detailText(d: FlagDetail): Int = when (d) {
    FlagDetail.GIFT_CARDS -> R.string.flag_gift_cards
    FlagDetail.CRYPTO -> R.string.flag_crypto
    FlagDetail.HARD_TO_REVERSE -> R.string.flag_hard_to_reverse
    FlagDetail.CODE_REQUEST -> R.string.tactic_why_credential_request
    FlagDetail.REMOTE_ACCESS -> R.string.flag_remote_access
    FlagDetail.DEADLINE -> R.string.flag_deadline
    FlagDetail.THREATS -> R.string.flag_threats
    FlagDetail.KEEP_QUIET -> R.string.tactic_why_secrecy
    FlagDetail.PRIZE -> R.string.flag_prize
    FlagDetail.EMERGENCY -> R.string.flag_emergency
    FlagDetail.OFFICIAL -> R.string.flag_official
    FlagDetail.LINK_SHORTENED -> R.string.flag_link_shortened
    FlagDetail.LINK_ODD_ENDING -> R.string.flag_link_odd_ending
    FlagDetail.LINK_BARE_NUMBER -> R.string.flag_link_bare_number
    FlagDetail.LINK_LOGIN_COPY -> R.string.flag_link_login_copy
    FlagDetail.LINK_MISMATCH -> R.string.flag_link_mismatch
    FlagDetail.LINK_NOT_GOVERNMENT -> R.string.flag_link_not_government
}

private fun oneDecimal(x: Double): String = String.format(Locale.getDefault(), "%.1f", x)

/** Why a claim couldn't be checked, in plain words with one next step (never the raw error). */
private fun checkError(code: EngineErrorCode?): Int = when (code) {
    EngineErrorCode.OFFLINE -> R.string.proof_err_offline
    EngineErrorCode.QUOTA -> R.string.proof_err_quota
    EngineErrorCode.SERVICE_UNAVAILABLE -> R.string.proof_err_busy
    EngineErrorCode.ARMOR_BLOCKED -> R.string.proof_err_armor
    EngineErrorCode.CLOUD_BLOCKED -> R.string.proof_err_declined
    EngineErrorCode.APP_CHECK -> R.string.proof_err_appcheck
    else -> R.string.proof_err_other
}

@Composable
fun ProofScreen(session: AirlockSession, s: State) {
    val proof = s.proof
    when {
        proof == null -> ProofInput(session, s)
        proof.stage != ProofStage.DONE -> ProofChecking(proof)
        else -> ProofDone(session, proof)
    }
}

@Composable
private fun ProofInput(session: AirlockSession, s: State) {
    val c = LocalAirlock.current
    var text by rememberSaveable { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column {
            H1(stringResource(R.string.proof_title))
            Sub(stringResource(R.string.proof_sub))
        }
        OnDeviceStatus(session, s)
        Field(text, { text = it; session.warmUp() }, stringResource(R.string.proof_hint), stringResource(R.string.proof_a11y), Modifier.fillMaxWidth().enter(0), minHeight = 160.dp, singleLine = false)
        AirButton(stringResource(R.string.proof_check), { val t = text; session.run { startProof(t) } }, kind = ButtonKind.PRIMARY, icon = AirlockIcons.Proof, enabled = text.isNotBlank())
        Small(stringResource(R.string.proof_cant_be_sure))
        val samplesA11y = stringResource(R.string.proof_samples_a11y)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(AirlockIcons.Sparkle, null, Modifier.size(14.dp), tint = c.text2)
                Small(stringResource(R.string.proof_samples))
            }
            Wrap(Modifier.semantics { contentDescription = samplesA11y }) {
                ProofSamples.ALL.forEachIndexed { i, sample -> Pill(stringResource(SAMPLE_LABELS[i]), text == sample.message, { text = sample.message }) }
            }
        }
        Card(Modifier.enter(1)) {
            H2(stringResource(R.string.proof_how_title))
            HowStep(AirlockIcons.Phone, c.seal, c.sealTint, stringResource(R.string.proof_how_1))
            HowStep(AirlockIcons.Shield, c.seal, c.sealTint, stringResource(R.string.proof_how_2))
            HowStep(AirlockIcons.Search, c.cloud, c.cloudTint, stringResource(R.string.proof_how_3))
        }
    }
}

@Composable
private fun HowStep(icon: ImageVector, tint: Color, bg: Color, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(16.dp), tint = tint) }
        Text(text, Modifier.weight(1f).padding(top = 2.dp), style = Type.small.copy(fontSize = Type.body.fontSize * 0.94f, lineHeight = Type.body.lineHeight * 0.88f), color = LocalAirlock.current.text)
    }
}

private val STEPS = listOf(ProofStage.SCANNING to R.string.proof_step_scan, ProofStage.SEALING to R.string.proof_step_seal, ProofStage.CHECKING to R.string.proof_step_check)

@Composable
private fun ProofChecking(proof: ProofState) {
    val c = LocalAirlock.current
    val elapsed = elapsedSeconds(proof.startedAtNanos)
    val at = STEPS.indexOfFirst { it.first == proof.stage }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column {
            H1(stringResource(R.string.proof_checking_title))
            Sub(stringResource(R.string.proof_checking_sub))
        }
        Card(Modifier.enter(0)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(AirlockIcons.Phone, null, Modifier.size(16.dp), tint = c.seal)
                Small(stringResource(R.string.proof_local_label), color = c.seal)
            }
            Text(if (proof.raw.length > 700) proof.raw.take(700) + "…" else proof.raw, style = Type.body, color = c.text)
        }
        Card(Modifier.enter(1)) {
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // Before the user agrees, only the two on-device steps run; the web step appears once it is really happening.
                STEPS.forEachIndexed { i, (stage, label) ->
                    if (stage != ProofStage.CHECKING || proof.stage == ProofStage.CHECKING) StepRow(stringResource(label), done = i < at, active = i == at)
                }
            }
            Small(oneDecimal(elapsed) + " s", Modifier.clearAndSetSemantics { })
        }
    }
}

/** One plain sentence under the verdict, honest about what was (and wasn't) checked. */
@Composable
private fun summary(r: ProofResult, online: Boolean): String {
    val flags = if (r.flags.isEmpty()) stringResource(R.string.proof_no_flags) else pluralStringResource(R.plurals.proof_flags_found, r.flags.size, r.flags.size)
    return when (r.mode) {
        ProofMode.CHECKED -> stringResource(
            when (r.verdict) {
                ProofVerdict.LIKELY_SCAM -> R.string.proof_sum_scam
                ProofVerdict.LOOKS_LEGIT -> R.string.proof_sum_legit
                ProofVerdict.UNSURE -> R.string.proof_sum_unsure
            },
        )
        ProofMode.OFFLINE -> stringResource(R.string.proof_sum_offline, flags)
        ProofMode.ON_DEVICE_UNAVAILABLE -> stringResource(R.string.proof_sum_rules_only, flags)
        ProofMode.NO_CLAIMS -> stringResource(R.string.proof_sum_no_claims, flags)
        ProofMode.ALL_KEPT -> stringResource(R.string.proof_sum_all_kept, flags)
        ProofMode.CLOUD_FAILED -> flags + " " + stringResource(if (online) checkError(r.cloudError) else R.string.proof_err_offline)
        ProofMode.NO_CLOUD -> stringResource(R.string.proof_sum_no_cloud, flags)
        ProofMode.AWAITING_CONFIRM -> stringResource(R.string.proof_sum_awaiting, flags)
        ProofMode.KEPT_ON_DEVICE -> stringResource(R.string.proof_sum_kept, flags)
    }
}

@Composable
private fun ProofDone(session: AirlockSession, proof: ProofState) {
    val c = LocalAirlock.current
    val labels = rememberLabels()
    val r = proof.result
    if (r == null) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            H1(stringResource(R.string.proof_title))
            Banner(Tone.RISK, stringResource(R.string.proof_failed))
            AirButton(stringResource(R.string.proof_another), { session.resetProof() })
        }
        return
    }
    var sharing by rememberSaveable { mutableStateOf(false) }
    val share = session.proofShareText()
    data class Look(val title: Int, val fg: Color, val bg: Color, val icon: ImageVector)
    val look = when (r.verdict) {
        ProofVerdict.LIKELY_SCAM -> Look(R.string.verdict_scam, c.risk, c.riskTint, AirlockIcons.Stop)
        ProofVerdict.UNSURE -> Look(R.string.verdict_unsure, c.review, c.reviewTint, AirlockIcons.Alert)
        ProofVerdict.LOOKS_LEGIT -> Look(R.string.verdict_legit, c.seal, c.sealTint, AirlockIcons.Shield)
    }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        H1(stringResource(R.string.proof_title))
        AirButton(stringResource(R.string.proof_another), { session.resetProof() }, compact = true, icon = AirlockIcons.Plus)
        // The web check failed after the user agreed: the on-device result is still shown below.
        if (proof.failed) Banner(Tone.RISK, stringResource(R.string.proof_failed))
        Card(Modifier.enter(0)) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(look.bg).padding(14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(look.icon, null, Modifier.size(30.dp), tint = look.fg)
                Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(look.title), Modifier.semantics { heading() }, style = Type.h2.copy(fontWeight = FontWeight.Bold), color = c.text)
                    Text(summary(r, session.services.online()), style = Type.small.copy(fontSize = Type.body.fontSize * 0.92f), color = c.text)
                }
            }

            SectionLabel(AirlockIcons.Phone, c.seal, stringResource(R.string.proof_flags_title))
            if (r.flags.isEmpty()) Small(stringResource(R.string.proof_no_flags))
            else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { r.flags.forEachIndexed { i, f -> FlagRow(f, i) } }

            if (r.mode == ProofMode.AWAITING_CONFIRM) ConfirmWebCheck(session, r, labels)
            else if (r.claims.isNotEmpty()) {
                SectionLabel(AirlockIcons.Cloud, c.cloud, stringResource(R.string.proof_web_title))
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    r.claims.forEachIndexed { i, o -> ClaimBlock(o, i, r.entities, labels, session.services.mode == AppMode.DEMO) }
                }
            }

            if (share != null) AirButton(stringResource(R.string.proof_share), { sharing = !sharing }, icon = AirlockIcons.Share)
            Small(stringResource(R.string.proof_note))
            AnimatedVisibility(sharing && share != null, enter = revealIn(), exit = revealOut()) { ShareSheet(share ?: "") { sharing = false } }
        }
    }
}

@Composable
private fun SectionLabel(icon: ImageVector, tint: Color, text: String) {
    Row(Modifier.padding(top = 6.dp).semantics(mergeDescendants = true) { heading() }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, null, Modifier.size(15.dp), tint = tint)
        Text(text, style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = tint)
    }
}

@Composable
private fun FlagRow(flag: TacticFlag, index: Int) {
    val c = LocalAirlock.current
    Row(Modifier.enter(index).semantics(mergeDescendants = true) { }, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(28.dp).clip(CircleShape).background(c.riskTint), contentAlignment = Alignment.Center) { Icon(AirlockIcons.Flag, null, Modifier.size(15.dp), tint = c.risk) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val label = stringResource(tacticLabel(flag.tactic)) + if (flag.source == FlagSource.PATTERN) stringResource(R.string.proof_flag_rule) else ""
            Text(label, style = Type.bodyBold.copy(lineHeight = Type.small.lineHeight * 1.2f), color = c.text)
            Small(stringResource(flag.detail?.let(::detailText) ?: tacticWhy(flag.tactic)))
            // A quote from the user's message: shown on this phone only.
            flag.evidence?.let { Text("“$it”", style = Type.small.copy(fontStyle = FontStyle.Italic), color = c.text) }
        }
    }
}

/** FX-06: the sealed claims, exactly as they would leave. Nothing is sent until the user chooses. */
@Composable
private fun ConfirmWebCheck(session: AirlockSession, result: ProofResult, labels: Labels) {
    val c = LocalAirlock.current
    val claims = result.pending?.claims.orEmpty()
    var keep by remember(result) { mutableStateOf(claims.filter { it.sealed != null }.map { it.claim }.toSet()) }
    SectionLabel(AirlockIcons.Cloud, c.cloud, stringResource(R.string.proof_confirm_title))
    Small(stringResource(R.string.proof_confirm_body))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        claims.forEach { claim ->
            val sealed = claim.sealed
            val shape = RoundedCornerShape(12.dp)
            if (sealed == null) {
                Row(Modifier.fillMaxWidth().clip(shape).border(1.dp, c.stroke, shape).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(AirlockIcons.Phone, null, Modifier.padding(top = 2.dp).size(14.dp), tint = c.text2)
                    Small(stringResource(R.string.proof_confirm_kept), Modifier.weight(1f))
                }
            } else {
                val on = claim.claim in keep
                Row(
                    Modifier.fillMaxWidth().clip(shape).border(1.dp, if (on) c.cloud else c.stroke, shape)
                        .toggleable(on, role = Role.Checkbox) { keep = if (it) keep + claim.claim else keep - claim.claim }
                        .heightIn(min = 48.dp).padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val box = RoundedCornerShape(6.dp)
                    Box(Modifier.padding(top = 3.dp).size(22.dp).clip(box).background(if (on) c.seal else c.raised).border(1.8.dp, if (on) c.seal else c.text2, box), contentAlignment = Alignment.Center) {
                        if (on) Icon(AirlockIcons.Check, null, Modifier.size(14.dp), tint = c.onSeal)
                    }
                    Box(Modifier.weight(1f)) { FlowText(sealedTextSegs(sealed.value, result.entities, labels)) }
                }
            }
        }
    }
    Wrap {
        AirButton(stringResource(R.string.proof_confirm_send), { val k = keep; session.run { confirmProof(true, k) } }, kind = ButtonKind.PRIMARY, icon = AirlockIcons.Search, enabled = keep.isNotEmpty())
        AirButton(stringResource(R.string.proof_confirm_keep), { session.run { confirmProof(false) } })
    }
}

@Composable
private fun Tag(text: String, fg: Color, bg: Color, icon: ImageVector? = null) {
    Row(Modifier.clip(CircleShape).background(bg).padding(horizontal = 10.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        if (icon != null) Icon(icon, null, Modifier.size(13.dp), tint = fg)
        Text(text, style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = fg)
    }
}

@Composable
private fun ClaimBlock(outcome: ClaimOutcome, index: Int, entities: EntityMap, labels: Labels, demo: Boolean) {
    val c = LocalAirlock.current
    var showSealed by rememberSaveable { mutableStateOf(false) }
    val sealed = when (outcome) {
        is ClaimOutcome.Checked -> outcome.sealed
        is ClaimOutcome.Failed -> outcome.sealed
        is ClaimOutcome.NotSent -> outcome.sealed
        is ClaimOutcome.Kept -> null
    }
    val shape = RoundedCornerShape(14.dp)
    val a11y = stringResource(R.string.proof_claim_a11y, index + 1)
    Column(
        Modifier.enter(index + 2).fillMaxWidth().clip(shape).border(1.dp, c.stroke, shape).padding(12.dp).semantics { contentDescription = a11y },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (outcome) {
            is ClaimOutcome.Checked -> when (outcome.finding.verdict) {
                ClaimVerdict.LIKELY_SCAM -> Tag(stringResource(R.string.finding_scam), c.risk, c.riskTint)
                ClaimVerdict.UNCLEAR -> Tag(stringResource(R.string.finding_unclear), c.review, c.reviewTint)
                ClaimVerdict.LIKELY_LEGIT -> Tag(stringResource(R.string.finding_legit), c.seal, c.sealTint)
            }
            is ClaimOutcome.Kept -> Tag(stringResource(R.string.finding_kept), c.text2, c.bg, AirlockIcons.Phone)
            is ClaimOutcome.NotSent -> Tag(stringResource(R.string.finding_not_checked), c.text2, c.bg)
            is ClaimOutcome.Failed -> Tag(stringResource(R.string.finding_failed), c.text2, c.bg)
        }
        Small(stringResource(if (showSealed && sealed != null) R.string.proof_claim_sealed else R.string.proof_claim_says))
        if (showSealed && sealed != null) FlowText(sealedTextSegs(sealed.value, entities, labels)) else Text(outcome.claim, style = Type.body, color = c.text)
        if (sealed != null) {
            AirButton(
                stringResource(if (showSealed) R.string.proof_show_claim else if (outcome is ClaimOutcome.NotSent) R.string.proof_show_sealed_unsent else R.string.bubble_sealed_label),
                { showSealed = !showSealed }, kind = ButtonKind.GHOST, compact = true, icon = if (showSealed) AirlockIcons.Eye else AirlockIcons.Shield,
            )
        }
        when (outcome) {
            is ClaimOutcome.Kept -> Small(stringResource(R.string.proof_claim_kept))
            is ClaimOutcome.Failed -> Small(stringResource(checkError(outcome.error)))
            is ClaimOutcome.Checked -> Finding(outcome, labels, demo)
            is ClaimOutcome.NotSent -> {}
        }
    }
}

/** A line of Gemini's answer (placeholders restored on this phone) followed by its source numbers. */
@Composable
private fun Cited(item: CitedItem, sources: List<NumberedSource>, labels: Labels, bullet: Boolean = false) {
    val cites = item.cites.filter { n -> sources.any { it.n == n } }
    val segs = ArrayList<Seg>()
    if (bullet) segs.add(Seg.Txt("•  "))
    segs.addAll(restoredSegs(item.restored.segments, labels))
    if (cites.isNotEmpty()) segs.add(Seg.Txt("  " + cites.joinToString(" ") { "[$it]" }))
    FlowText(segs)
}

@Composable
private fun Finding(outcome: ClaimOutcome.Checked, labels: Labels, demo: Boolean) {
    val c = LocalAirlock.current
    val f: ClaimFinding = outcome.finding
    val uri = LocalUriHandler.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        f.why.forEach { Cited(it, f.sources, labels) }
        if (f.doThis.isNotEmpty()) {
            SectionLabel(AirlockIcons.Check, c.seal, stringResource(R.string.proof_do))
            f.doThis.forEach { Cited(it, f.sources, labels, bullet = true) }
        }
        if (f.dont.isNotEmpty()) {
            SectionLabel(AirlockIcons.Stop, c.risk, stringResource(R.string.proof_dont))
            f.dont.forEach { Cited(it, f.sources, labels, bullet = true) }
        }
        if (f.sources.isNotEmpty()) {
            Small(stringResource(R.string.proof_sources))
            f.sources.forEach { src ->
                val a11y = stringResource(R.string.proof_source_a11y, src.n, src.title)
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { runCatching { uri.openUri(src.uri) } }
                        .heightIn(min = 48.dp).semantics(mergeDescendants = true) { contentDescription = a11y }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("[${src.n}]", style = Type.mono, color = c.cloud)
                    Text(src.title, Modifier.weight(1f), style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.cloud)
                    Icon(AirlockIcons.Link, null, Modifier.size(14.dp), tint = c.cloud)
                }
            }
        }
        val html = f.searchEntryPointHtml
        if (html != null) SearchSuggestions(html)
        // Demo mode has no Google Search call, so there is no Google snippet to show; say so instead of faking one.
        else if (demo) Small(stringResource(R.string.proof_demo_search), Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).border(1.dp, c.stroke, RoundedCornerShape(12.dp)).padding(10.dp))
        Wrap(spacing = 10.dp) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(AirlockIcons.Cloud, null, Modifier.size(14.dp), tint = c.text2)
                Small(stringResource(R.string.badge_cloud, prettyModel(f.modelVersion), oneDecimal(f.latencyMs / 1000)))
            }
            outcome.receiptId?.let { id ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(AirlockIcons.Ledger, null, Modifier.size(14.dp), tint = c.text2)
                    Small(stringResource(R.string.receipt_line, id))
                }
            }
            Small(stringResource(R.string.proof_only_sealed))
        }
    }
}

/**
 * Google's Search Suggestions (`searchEntryPoint.renderedContent`), shown unmodified as Google requires. It is Google's own
 * HTML and CSS, so it is drawn in a WebView with JavaScript, file and content access off; a tapped suggestion opens in the
 * browser, never inside the app.
 */
@Composable
private fun SearchSuggestions(html: String) {
    val a11y = stringResource(R.string.proof_search_a11y)
    AndroidView(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { contentDescription = a11y },
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url
                        if (url.scheme == "https" || url.scheme == "http") runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        return true
                    }
                }
            }
        },
        update = { it.loadDataWithBaseURL(null, html, "text/html", "utf-8", null) },
    )
}

/** "Check before you share": the warning is built from fixed phrases only, and the user sees it first. */
@Composable
private fun ShareSheet(text: String, onClose: () -> Unit) {
    val c = LocalAirlock.current
    val ctx = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1600)
            copied = false
        }
    }
    val shape = RoundedCornerShape(14.dp)
    val chooser = stringResource(R.string.proof_share)
    Column(Modifier.fillMaxWidth().clip(shape).background(c.bg).border(1.dp, c.stroke, shape).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(AirlockIcons.Share, null, Modifier.size(16.dp), tint = c.text)
            Text(stringResource(R.string.proof_share_title), Modifier.semantics { heading() }, style = Type.bodyBold, color = c.text)
        }
        Small(stringResource(R.string.proof_share_body))
        Text(text, Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(c.raised).padding(12.dp), style = Type.body, color = c.text)
        Wrap {
            AirButton(
                stringResource(R.string.proof_share_send),
                { runCatching { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), chooser)) } },
                kind = ButtonKind.PRIMARY, icon = AirlockIcons.Share,
            )
            AirButton(stringResource(if (copied) R.string.copied else R.string.copy), { copyToClipboard(ctx, text, sensitive = false); copied = true }, icon = if (copied) AirlockIcons.Check else AirlockIcons.Copy)
            AirButton(stringResource(R.string.cancel), onClose, kind = ButtonKind.GHOST)
        }
    }
}

/** Ask's entry point into Proof (also where text shared from another app lands). Hidden when Proof is switched off. */
@Composable
fun CheckScamButton(session: AirlockSession, text: String) {
    if (!session.services.config.proofEnabled) return
    AirButton(stringResource(R.string.ask_check_scam), { session.openProof(text) }, kind = ButtonKind.GHOST, icon = AirlockIcons.Proof, trailingIcon = AirlockIcons.Arrow, enabled = text.isNotBlank())
}
