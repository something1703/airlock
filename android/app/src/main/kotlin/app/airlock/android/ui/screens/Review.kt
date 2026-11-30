package app.airlock.android.ui.screens

import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.isTraversalGroup
import app.airlock.android.ui.AckCheck
import app.airlock.android.ui.DisclosureRow
import app.airlock.android.ui.Hairline
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.airlock.android.LocalAirlock
import app.airlock.android.R
import app.airlock.android.session.AirlockSession
import app.airlock.android.session.AppMode
import app.airlock.android.session.Review
import app.airlock.android.session.State
import app.airlock.android.ui.AirButton
import app.airlock.android.ui.AirSwitch
import app.airlock.android.ui.AirlockIcons
import app.airlock.android.ui.Banner
import app.airlock.android.ui.ButtonKind
import app.airlock.android.ui.Card
import app.airlock.android.ui.CategoryBadge
import app.airlock.android.ui.EaseOutExpo
import app.airlock.android.ui.Field
import app.airlock.android.ui.FlowText
import app.airlock.android.ui.H1
import app.airlock.android.ui.H2
import app.airlock.android.ui.Labels
import app.airlock.android.ui.PulseDot
import app.airlock.android.ui.Segmented
import app.airlock.android.ui.Small
import app.airlock.android.ui.Sub
import app.airlock.android.ui.Tone
import app.airlock.android.ui.Type
import app.airlock.android.ui.Wrap
import app.airlock.android.ui.card
import app.airlock.android.ui.elapsedSeconds
import app.airlock.android.ui.enter
import app.airlock.android.ui.reduceMotion
import app.airlock.android.ui.revealIn
import app.airlock.android.ui.revealOut
import app.airlock.android.ui.rememberLabels
import app.airlock.android.ui.sealedPreviewSegs
import app.airlock.android.ui.withChipsSegs
import app.airlock.core.Action
import app.airlock.core.Confidence
import app.airlock.core.Entity
import app.airlock.core.GateCheckId
import app.airlock.core.Js
import app.airlock.core.PhoneAvailability
import app.airlock.core.PrivacyCategory
import app.airlock.core.ReplacementKind
import app.airlock.core.ReviewReason
import app.airlock.core.RulesPreview
import app.airlock.core.SealProgress
import androidx.compose.ui.platform.LocalConfiguration

@Composable
fun ReviewScreen(session: AirlockSession, s: State) {
    val review = s.review ?: return
    when {
        review.failed -> Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            H1(stringResource(R.string.review_title))
            Banner(Tone.RISK, stringResource(R.string.review_failed))
            AirButton(stringResource(R.string.back), { session.cancelReview() })
        }
        review.result == null -> Sealing(review, rulesOnly = session.services.mode == AppMode.LIVE && s.availability != PhoneAvailability.AVAILABLE)
        else -> Checked(session, review)
    }
}

// MARK: Sealing — the wait, made legible: the user's own text (local), a scanning beam, and the steps ticking off.

private enum class Step(val label: Int) { DETECT(R.string.step_detect), GENERALISE(R.string.step_generalise), RISKS(R.string.step_risks) }

@Composable
private fun Sealing(review: Review, rulesOnly: Boolean) {
    val c = LocalAirlock.current
    val still = reduceMotion()
    val elapsed = elapsedSeconds(review.startedAtNanos)
    val at = when (val p = review.progress) {
        null, is SealProgress.Detecting, is SealProgress.RulesReady, is SealProgress.RulesDraft -> 0
        SealProgress.Generalising -> 1
        SealProgress.CheckingRisks -> 2
        SealProgress.Done -> 3
    }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column {
            H1(stringResource(R.string.sealing_title))
            Sub(stringResource(R.string.sealing_sub))
        }
        val sweep = if (still) -1f else rememberInfiniteTransition(label = "scan").animateFloat(
            0f, 1f, infiniteRepeatable(tween(1800, easing = EaseOutExpo), RepeatMode.Restart), label = "sweep",
        ).value
        Column(
            Modifier
                .enter(0)
                .fillMaxWidth()
                .card(c)
                .drawWithContent {
                    drawContent()
                    if (sweep >= 0f) {
                        val w = size.width * 0.3f
                        val x = -w + (size.width + w) * sweep
                        drawRect(
                            Brush.horizontalGradient(listOf(Color.Transparent, c.seal.copy(alpha = 0.22f), Color.Transparent), startX = x, endX = x + w),
                            topLeft = Offset(x, -40f), size = Size(w, size.height + 80f),
                        )
                    }
                },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(AirlockIcons.Phone, null, Modifier.size(16.dp), tint = c.seal)
                Text(stringResource(R.string.sealing_lock), style = Type.small.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold), color = c.seal)
            }
            val found = review.found
            if (found != null) {
                Text(highlightedPreview(found, c), style = Type.body, color = c.text2)
                Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    Small(
                        if (found.count == 0) stringResource(R.string.sealing_found_none)
                        else pluralStringResource(R.plurals.sealing_found, found.count, found.count),
                        color = c.seal,
                    )
                }
            } else {
                Text(if (review.raw.length > 900) review.raw.take(900) + "…" else review.raw, style = Type.body, color = c.text2)
            }
        }
        Column(Modifier.enter(1).fillMaxWidth().card(c), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Step.entries.forEachIndexed { i, step ->
                    val p = review.progress
                    val label = if (step == Step.DETECT && p is SealProgress.Detecting && p.of > 1) stringResource(R.string.step_detect_part, p.section, p.of) else stringResource(step.label)
                    StepRow(label, done = i < at, active = i == at)
                }
            }
            // The ticking timer is visual only; announcing it every 100 ms would drown out the steps.
            Small(
                stringResource(if (rulesOnly) R.string.sealing_elapsed_rules else R.string.sealing_elapsed, String.format(LocalConfiguration.current.locales[0], "%.1f", elapsed)),
                Modifier.clearAndSetSemantics { },
            )
        }
    }
}

/** The user's text (first 900 chars) with rule hits tinted in their category colour. */
private fun highlightedPreview(found: RulesPreview, c: app.airlock.android.AirlockColors, limit: Int = 900) = buildAnnotatedString {
    val end = minOf(found.text.length, limit)
    var at = 0
    for (s in found.spans) {
        if (s.start >= end || s.start < at) continue
        if (s.start > at) append(found.text.substring(at, s.start))
        withStyle(SpanStyle(background = c.category(s.category).copy(alpha = 0.22f), color = c.text)) { append(found.text.substring(s.start, minOf(s.end, end))) }
        at = minOf(s.end, end)
    }
    if (at < end) append(found.text.substring(at, end))
    if (end < found.text.length) append("…")
}

@Composable
internal fun StepRow(label: String, done: Boolean, active: Boolean) {
    val c = LocalAirlock.current
    val still = reduceMotion()
    val a11y = when {
        done -> stringResource(R.string.step_done_a11y, label)
        active -> stringResource(R.string.step_active_a11y, label)
        else -> label
    }
    Row(Modifier.semantics(mergeDescendants = true) { contentDescription = a11y }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val ping = if (active && !still) rememberInfiniteTransition(label = "ping").animateFloat(0f, 1f, infiniteRepeatable(tween(1400, easing = LinearEasing)), label = "p").value else 0f
        val pop = remember { Animatable(if (done) 1f else 0f) }
        LaunchedEffect(done) { if (done) pop.animateTo(1f, if (still) tween(0) else spring(dampingRatio = 0.45f, stiffness = 500f)) }
        Box(
            Modifier
                .size(22.dp)
                .drawBehind {
                    if (active) {
                        drawCircle(c.sealTint, radius = size.minDimension / 2 + 4.dp.toPx())
                        if (!still) drawCircle(c.seal.copy(alpha = 0.45f * (1f - ping)), radius = size.minDimension / 2 + 10.dp.toPx() * ping, style = Stroke(2.dp.toPx()))
                    }
                }
                .clip(CircleShape)
                .background(if (done) c.seal else c.raised)
                .border(1.8.dp, if (done || active) c.seal else c.stroke, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (done) Icon(AirlockIcons.Check, null, Modifier.size(13.dp).graphicsLayer { scaleX = pop.value; scaleY = pop.value }, tint = c.onSeal)
        }
        Text(label, style = Type.small.copy(fontSize = 14.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal), color = if (done || active) c.text else c.text2)
    }
}

// MARK: Checked — exactly what will leave, with every control at the border.

@Composable
private fun reasonText(r: ReviewReason): String = when (r) {
    is ReviewReason.PhoneUnavailable -> stringResource(R.string.reason_phone_unavailable)
    is ReviewReason.LlmFailed -> stringResource(R.string.reason_llm_failed)
    is ReviewReason.Refused -> stringResource(R.string.reason_refused)
    is ReviewReason.ModelUnclear -> stringResource(R.string.reason_model_unclear)
    ReviewReason.LowConfidence -> stringResource(R.string.reason_low_confidence)
    ReviewReason.Ambiguous -> stringResource(R.string.reason_ambiguous)
    ReviewReason.SecretsFound -> stringResource(R.string.reason_secrets)
    is ReviewReason.Risks -> pluralStringResource(R.plurals.reason_risks, r.count, r.count)
    ReviewReason.RedTeamUnavailable -> stringResource(R.string.reason_redteam_unavailable)
}

@Composable
fun gateCheckName(id: GateCheckId): String = stringResource(
    when (id) {
        GateCheckId.G1 -> R.string.gate_g1
        GateCheckId.G2 -> R.string.gate_g2
        GateCheckId.G3 -> R.string.gate_g3
        GateCheckId.G4 -> R.string.gate_g4
        GateCheckId.G5 -> R.string.gate_g5
        GateCheckId.G6 -> R.string.gate_g6
        GateCheckId.G7 -> R.string.gate_g7
    },
)

@Composable
private fun describe(e: Entity): String = when (val a = e.action) {
    Action.Keep -> stringResource(R.string.detail_kept)
    is Action.Generalise -> stringResource(R.string.detail_general, e.generalisedText ?: stringResource(R.string.detail_general_default))
    Action.Block -> stringResource(R.string.detail_removed)
    Action.Placeholder -> stringResource(R.string.detail_replaced)
}

@Composable
private fun Checked(session: AirlockSession, review: Review) {
    val c = LocalAirlock.current
    val labels = rememberLabels()
    val haptics = LocalHapticFeedback.current
    val result = review.result ?: return
    var raw by rememberSaveable { mutableStateOf(false) }
    var phrase by rememberSaveable { mutableStateOf("") }
    var picked by remember { mutableStateOf(false) }
    val draft = result.draft
    val entities = draft.entities.sorted()
    // "Replaced" = a placeholder or removed; details sent in general words are counted under "made less specific".
    val replaced = entities.count { it.action != Action.Keep && it.action !is Action.Generalise }
    val applied = review.accepted.filter { it.suggestion != null }
    var showDetails by rememberSaveable { mutableStateOf(false) }
    val kept = entities.count { it.action == Action.Keep }
    val generalised = draft.replacements.count { it.kind == ReplacementKind.GENERALISED || it.kind == ReplacementKind.BUCKETED || it.kind == ReplacementKind.REDTEAM }
    val risks = session.pendingRisks(review)
    // FX-02: a rules-only draft shown while the on-device model is still reading. Read-only until it is replaced.
    val reading = result.modelPending
    val pending = result.redTeamPending == true && !reading

    LaunchedEffect(review.blocked) { if (review.blocked != null) haptics.performHapticFeedback(HapticFeedbackType.Reject) }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column {
            H1(stringResource(R.string.review_title))
            Sub(stringResource(R.string.review_sub))
        }
        Segmented(
            listOf(false to stringResource(R.string.review_view_sealed), true to stringResource(R.string.review_view_raw)), raw, { raw = it },
            Modifier.fillMaxWidth(), a11y = stringResource(R.string.review_view_a11y), icons = listOf(AirlockIcons.Shield, AirlockIcons.Eye),
        )

        AnimatedVisibility(reading, enter = revealIn(), exit = revealOut()) { ReadingCard(review) }

        if (result.requiresReview) result.reasons.forEach { r ->
            Banner(if (r is ReviewReason.SecretsFound || r is ReviewReason.PhoneUnavailable) Tone.RISK else Tone.WARN, reasonText(r))
        }

        review.blocked?.let { hits ->
            val names = hits.map { it.check }.distinct().map { gateCheckName(it) }
            Banner(Tone.RISK, stringResource(R.string.blocked_title), body = stringResource(R.string.blocked_body, names.joinToString(", ")))
        }

        Column(Modifier.enter(0).fillMaxWidth().card(c), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            AnimatedContent(
                raw,
                transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(120)) },
                label = "view",
            ) { showRaw ->
                if (showRaw) SelectableText(result.normalised.text) { sel ->
                    val t = sel.trim()
                    if (t.isNotEmpty() && t.length <= PROTECT_MAX && '\n' !in t) {
                        phrase = t
                        picked = true
                    }
                }
                else FlowText(sealedPreviewSegs(draft, labels, if (reading) null else { e -> toggle(session, e, haptics) }), popIn = true)
            }
            SummaryBar(replaced, generalised, kept, result.sealMs, reading)
            TimingDetails(result.timings)
        }

        AnimatedVisibility(pending, enter = revealIn(), exit = revealOut()) {
            Row(
                Modifier.fillMaxWidth().card(c).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PulseDot(c.seal)
                Column {
                    Text(stringResource(R.string.redteam_pending_title), style = Type.bodyBold, color = c.text)
                    Small(stringResource(R.string.redteam_pending_body))
                }
            }
        }

        // FX-07: rewrites applied by default, each with the old wording and Undo.
        if (applied.isNotEmpty()) {
            val changedTo = stringResource(R.string.applied_changed_to)
            val undoA11y = stringResource(R.string.undo_a11y)
            Card(Modifier.enter(1)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    H2(pluralStringResource(R.plurals.applied_title, applied.size, applied.size))
                    Small(stringResource(R.string.applied_body))
                }
                applied.forEach { r ->
                    androidx.compose.runtime.key(r.id) {
                        Hairline()
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                FlowText(withChipsSegs(r.evidence, draft.entities, labels), style = Type.body.copy(textDecoration = TextDecoration.LineThrough), color = c.text2)
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("→", Modifier.semantics { contentDescription = changedTo }, style = Type.body, color = c.text2)
                                    FlowText(withChipsSegs(r.suggestion.orEmpty(), draft.entities, labels), Modifier.weight(1f), style = Type.bodyBold)
                                }
                            }
                            AirButton(stringResource(R.string.undo), { session.undoRisk(r) }, kind = ButtonKind.GHOST, compact = true, contentDescription = undoA11y)
                        }
                    }
                }
            }
        }

        if (risks.isNotEmpty()) {
            LaunchedEffect(risks.size) { haptics.performHapticFeedback(HapticFeedbackType.ContextClick) }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                H2(stringResource(R.string.risks_title))
                risks.forEachIndexed { i, r ->
                    Column(
                        Modifier
                            .enter(i, baseDelayMs = 300)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(c.reviewTint)
                            .border(1.dp, c.review, RoundedCornerShape(16.dp))
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(Modifier.size(30.dp).clip(RoundedCornerShape(10.dp)).background(c.review.copy(alpha = 0.22f)), contentAlignment = Alignment.Center) {
                                Icon(AirlockIcons.Eye, null, Modifier.size(16.dp), tint = c.review)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                FlowText(listOf(app.airlock.android.ui.Seg.Txt(stringResource(R.string.risk_guess))) + withChipsSegs(r.guess, draft.entities, labels), style = Type.bodyBold)
                                FlowText(
                                    listOf(app.airlock.android.ui.Seg.Txt(stringResource(R.string.risk_because_prefix) + "“")) + withChipsSegs(r.evidence, draft.entities, labels) + app.airlock.android.ui.Seg.Txt("”"),
                                    style = Type.small, color = c.text2,
                                )
                                r.suggestion?.let { sug ->
                                    FlowText(
                                        listOf(app.airlock.android.ui.Seg.Txt(stringResource(R.string.risk_suggestion_prefix) + "“")) + withChipsSegs(sug, draft.entities, labels) + app.airlock.android.ui.Seg.Txt("”"),
                                        style = Type.small, color = c.text2,
                                    )
                                }
                            }
                        }
                        Wrap {
                            if (r.suggestion != null) AirButton(stringResource(R.string.risk_use), { session.acceptRisk(r) }, kind = ButtonKind.PRIMARY, compact = true)
                            AirButton(stringResource(R.string.risk_keep), { session.dismissRisk(r) }, compact = true)
                        }
                    }
                }
            }
        }

        if (!reading) ProtectCard(session, phrase, picked) { phrase = it; picked = false }

        if (entities.isNotEmpty()) {
            // Collapsed by default: the sealed text above is the thing to read; the list is for changing it.
            Card(Modifier.enter(3)) {
                DisclosureRow(showDetails, { showDetails = !showDetails }) {
                    H2(pluralStringResource(R.plurals.details_found, entities.size, entities.size), Modifier.weight(1f))
                    Small(stringResource(R.string.details_show))
                }
                AnimatedVisibility(showDetails, enter = revealIn(), exit = revealOut()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        entities.forEach { e -> EntityRow(e, labels, enabled = !reading) { toggle(session, e, haptics) } }
                    }
                }
            }
        }

        // The task pills and Seal & send live in [ReviewActionBar], pinned above the tabs.
        Small(stringResource(R.string.review_note))
    }
}

/**
 * Web `.action-bar` (FX-07): what to ask for, Seal & send and Cancel, pinned to the bottom of Review so they are in
 * reach however long the text is. In rules-only mode sending stays off until the confirmation is ticked.
 */
@Composable
fun ReviewActionBar(session: AirlockSession, s: State, onSeal: () -> Unit, modifier: Modifier = Modifier) {
    val review = s.review ?: return
    val result = review.result ?: return
    if (review.failed) return
    val c = LocalAirlock.current
    val reading = result.modelPending
    val pending = result.redTeamPending == true
    val locked = pending || reading || review.needsAck
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val maxBar = with(LocalDensity.current) { (LocalWindowInfo.current.containerSize.height * 0.55f).toDp() }
    Box(
        modifier.fillMaxWidth().background(c.bg).drawBehind { drawLine(c.stroke, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) },
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                // Very large fonts: the bar never takes more than about half the screen; it scrolls inside instead.
                .heightIn(max = maxBar)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .semantics { isTraversalGroup = true },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (review.rulesOnly) AckCheck(review.acknowledged, { session.acknowledgeRulesOnly(it) }, stringResource(R.string.ack_rules_only))
            TaskPills(review.task, scroll = true) { session.setReviewTask(it) }
            Wrap {
                AirButton(
                    stringResource(if (reading) R.string.seal_reading else if (pending) R.string.seal_finishing else R.string.seal_send), onSeal,
                    kind = ButtonKind.PRIMARY, icon = AirlockIcons.Shield, enabled = !locked,
                )
                // F-27: the same gate-checked text, for any other AI or person. Airlock sends nothing. Not for follow-ups.
                if (review.threadId == null) {
                    AirButton(
                        stringResource(R.string.copy_sealed), { session.scrubAndCopy()?.let { copyToClipboard(ctx, it, sensitive = false) } },
                        enabled = !locked, contentDescription = stringResource(R.string.copy_sealed_a11y),
                    )
                }
                AirButton(stringResource(R.string.cancel), { session.cancelReview() }, kind = ButtonKind.GHOST)
            }
        }
    }
}

private const val PROTECT_MAX = 120

private val PROTECT_AS = listOf(
    PrivacyCategory.PERSON to R.string.protect_person,
    PrivacyCategory.ORG to R.string.protect_org,
    PrivacyCategory.LOCATION to R.string.protect_place,
    PrivacyCategory.CONTACT to R.string.protect_contact,
    PrivacyCategory.ID to R.string.protect_id,
)

/**
 * "You wrote", selectable: a read-only text field, because it reports the selection (a SelectionContainer doesn't).
 * Selecting a phrase pre-fills "Protect something Airlock missed". The text stays on the phone.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SelectableText(text: String, onSelect: (String) -> Unit) {
    val c = LocalAirlock.current
    var value by remember(text) { mutableStateOf(TextFieldValue(text)) }
    CompositionLocalProvider(LocalTextToolbar provides NoTextToolbar) {
        BasicTextField(
            value = value,
            onValueChange = { v ->
                value = v.copy(text = text)
                val sel = v.selection
                if (!sel.collapsed && sel.max <= text.length) onSelect(text.substring(sel.min, sel.max))
            },
            readOnly = true,
            textStyle = Type.body.copy(color = c.text),
            cursorBrush = SolidColor(c.seal),
            // Compose's new text context menu ignores LocalTextToolbar; drop every item there too.
            modifier = Modifier.fillMaxWidth().filterTextContextMenuComponents { false },
        )
    }
}

/**
 * No Copy / Share / "Read aloud" menu on "You wrote": selecting there is only for marking what to protect, and the
 * system menu would hand the raw text to other apps' text actions (some of which use the cloud).
 */
private object NoTextToolbar : TextToolbar {
    override val status: TextToolbarStatus get() = TextToolbarStatus.Hidden
    override fun hide() {}
    override fun showMenu(rect: Rect, onCopyRequested: (() -> Unit)?, onPasteRequested: (() -> Unit)?, onCutRequested: (() -> Unit)?, onSelectAllRequested: (() -> Unit)?) {}
}

/** Mark something the detectors missed (web `ProtectBar`). Works fully without a selection, from the keyboard too. */
@Composable
private fun ProtectCard(session: AirlockSession, phrase: String, picked: Boolean, setPhrase: (String) -> Unit) {
    val haptics = LocalHapticFeedback.current
    var note by remember { mutableStateOf<String?>(null) }
    val done = stringResource(R.string.protect_done, Js.trim(phrase))
    val missing = stringResource(R.string.protect_missing, Js.trim(phrase))
    val groupA11y = stringResource(R.string.protect_as_a11y)
    Card(Modifier.enter(2)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            H2(stringResource(R.string.protect_title))
            Small(stringResource(R.string.protect_body))
        }
        Field(
            phrase, { setPhrase(it.take(PROTECT_MAX)); note = null }, stringResource(R.string.protect_hint), stringResource(R.string.protect_field_a11y),
            Modifier.fillMaxWidth(),
        )
        if (picked && phrase.isNotBlank()) Small(stringResource(R.string.protect_from_selection))
        Wrap(Modifier.semantics { contentDescription = groupA11y }) {
            PROTECT_AS.forEach { (category, label) ->
                val name = stringResource(label)
                val ready = phrase.isNotBlank()
                AirButton(
                    name,
                    {
                        val ok = session.protect(phrase, category)
                        haptics.performHapticFeedback(if (ok) HapticFeedbackType.Confirm else HapticFeedbackType.Reject)
                        note = if (ok) done else missing
                        if (ok) setPhrase("")
                    },
                    compact = true, enabled = ready,
                    contentDescription = if (ready) stringResource(R.string.protect_as_button_a11y, Js.trim(phrase), name) else null,
                )
            }
        }
        note?.let { Small(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

private fun toggle(session: AirlockSession, e: Entity, haptics: androidx.compose.ui.hapticfeedback.HapticFeedback) {
    haptics.performHapticFeedback(if (e.action == Action.Keep) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
    session.toggleEntity(e.id)
}

@Composable
private fun SummaryBar(replaced: Int, generalised: Int, kept: Int, sealMs: Double, reading: Boolean) {
    val c = LocalAirlock.current
    val still = reduceMotion()
    Wrap(spacing = 14.dp) {
        for ((n, label) in listOf(replaced to R.string.summary_replaced, generalised to R.string.summary_general, kept to R.string.summary_kept)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                AnimatedContent(
                    n,
                    transitionSpec = { if (still) fadeIn(tween(0)) togetherWith fadeOut(tween(0)) else (slideInVertically { it / 2 } + fadeIn()) togetherWith (slideOutVertically { -it / 2 } + fadeOut()) },
                    label = "count",
                ) { v -> Text("$v", style = Type.small.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold), color = c.text) }
                Text(stringResource(label), style = Type.small.copy(fontSize = 14.sp), color = c.text2)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(AirlockIcons.Phone, null, Modifier.size(14.dp), tint = c.seal)
            Text(
                if (reading) stringResource(R.string.summary_rules_checked) else stringResource(R.string.summary_sealed_in, String.format(LocalConfiguration.current.locales[0], "%.1f", sealMs / 1000)),
                style = Type.small.copy(fontSize = 14.sp), color = c.text2)
        }
    }
}

@Composable
private fun EntityRow(e: Entity, labels: Labels, enabled: Boolean = true, onToggle: () -> Unit) {
    val c = LocalAirlock.current
    val isProtected = e.action != Action.Keep
    val locked = e.category == PrivacyCategory.SECRET
    val label = labels.chip(e)
    var role = "$label · ${describe(e)}"
    if (e.vaultEntryId != null) role += stringResource(R.string.detail_from_vault)
    if (e.confidence != Confidence.HIGH) role += stringResource(R.string.detail_low)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).border(1.dp, c.stroke, RoundedCornerShape(12.dp)).padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CategoryBadge(c.category(e.category), app.airlock.android.ui.AirlockIcons.forCategory(e.category))
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(e.canonical, style = Type.bodyBold.copy(lineHeight = 22.sp), color = c.text)
            Text(role, style = Type.small.copy(fontSize = 14.sp), color = c.text2)
        }
        AirSwitch(isProtected, onToggle, stringResource(R.string.detail_switch_a11y, label), enabled = !locked && enabled)
    }
}

/** FX-02: shown above the rules-only draft while the on-device model reads. Local only; the timer is visual. */
@Composable
private fun ReadingCard(review: Review) {
    val c = LocalAirlock.current
    val elapsed = elapsedSeconds(review.startedAtNanos)
    val p = review.progress
    val title = if (p is SealProgress.Detecting && p.of > 1) stringResource(R.string.reading_title_part, p.section, p.of) else stringResource(R.string.reading_title)
    Row(
        Modifier.fillMaxWidth().card(c).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PulseDot(c.seal)
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.bodyBold, color = c.text)
            Small(stringResource(R.string.reading_body))
        }
        Small(stringResource(R.string.reading_elapsed, String.format(LocalConfiguration.current.locales[0], "%.0f", elapsed)), Modifier.clearAndSetSemantics { })
    }
}
