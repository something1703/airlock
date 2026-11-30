// Private tools UI (port of web/src/ui/tools.tsx): the consent card (Gemini asks, you decide), the per-answer log of
// exactly what was shared, the Settings card for the imported calendar, and the hint under "Propose a meeting time".
package app.airlock.android.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.airlock.android.LocalAirlock
import app.airlock.android.R
import app.airlock.android.session.AirlockSession
import app.airlock.android.session.PendingConsent
import app.airlock.android.session.Screen
import app.airlock.android.session.State
import app.airlock.android.ui.AirButton
import app.airlock.android.ui.AirlockIcons
import app.airlock.android.ui.ButtonKind
import app.airlock.android.ui.Card
import app.airlock.android.ui.DisclosureRow
import app.airlock.android.ui.H2
import app.airlock.android.ui.Small
import app.airlock.android.ui.Type
import app.airlock.android.ui.Wrap
import app.airlock.android.ui.enter
import app.airlock.android.ui.revealIn
import app.airlock.android.ui.revealOut
import app.airlock.core.AnswerPreference
import app.airlock.core.ConsentDecision
import app.airlock.core.JsJson
import app.airlock.core.ToolActivity
import app.airlock.core.ToolName
import app.airlock.core.ToolStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

private fun toolIcon(tool: String): ImageVector = when (ToolName.fromWire(tool)) {
    ToolName.TODAY_CONTEXT -> AirlockIcons.Today
    ToolName.FIND_FREE_SLOTS -> AirlockIcons.FreeTime
    ToolName.GET_ENTITY_ROLE -> AirlockIcons.Role
    null -> AirlockIcons.AskFirst
}

private fun toolName(tool: String): Int = when (ToolName.fromWire(tool)) {
    ToolName.TODAY_CONTEXT -> R.string.tool_today
    ToolName.FIND_FREE_SLOTS -> R.string.tool_free_time
    ToolName.GET_ENTITY_ROLE -> R.string.tool_role
    null -> R.string.tool_unknown
}

/**
 * Inline card: what Gemini asked for, exactly what would be shared, and the choice. The title and the "what is shared"
 * line are written by the shared engine (`Tools.describe`), from fixed wording plus the request's own dates and numbers.
 */
@Composable
fun ConsentCard(session: AirlockSession, consent: PendingConsent, index: Int = 0) {
    val c = LocalAirlock.current
    val shape = RoundedCornerShape(18.dp)
    val always = stringResource(R.string.consent_always_a11y, stringResource(toolName(consent.tool.wire)))
    Column(
        Modifier.enter(index).fillMaxWidth().clip(shape).background(c.cloudTint).border(1.dp, c.cloud, shape).padding(14.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(36.dp).clip(CircleShape).background(c.raised), contentAlignment = Alignment.Center) { Icon(toolIcon(consent.tool.wire), null, Modifier.size(20.dp), tint = c.cloud) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(AirlockIcons.AskFirst, null, Modifier.size(14.dp), tint = c.cloud)
                    Text(stringResource(R.string.consent_kicker), style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.cloud)
                }
                Text(consent.title, Modifier.semantics { heading() }, style = Type.bodyBold.copy(lineHeight = Type.small.lineHeight * 1.25f), color = c.text)
                Text(consent.shares, style = Type.small, color = c.text)
            }
        }
        Wrap {
            AirButton(stringResource(R.string.consent_allow), { session.answerConsent(consent.id, ConsentDecision.ALLOW) }, kind = ButtonKind.PRIMARY)
            AirButton(stringResource(R.string.consent_deny), { session.answerConsent(consent.id, ConsentDecision.DENY) })
            AirButton(stringResource(R.string.consent_always), { session.answerConsent(consent.id, ConsentDecision.ALLOW, always = true) }, kind = ButtonKind.GHOST, contentDescription = always)
        }
        Small(stringResource(R.string.consent_note), color = c.text)
    }
}

private fun pretty(json: String?): String {
    if (json == null) return ""
    fun render(v: Any?, indent: String): String = when (v) {
        is Map<*, *> -> if (v.isEmpty()) "{}" else v.entries.joinToString(",\n", "{\n", "\n$indent}") { (k, x) -> "$indent  \"$k\": ${render(x, "$indent  ")}" }
        is List<*> -> if (v.isEmpty()) "[]" else v.joinToString(",\n", "[\n", "\n$indent]") { "$indent  ${render(it, "$indent  ")}" }
        is String -> "\"$v\""
        is Double -> if (v == Math.rint(v)) v.toLong().toString() else v.toString()
        else -> v.toString()
    }
    return runCatching { render(JsJson.parse(json), "") }.getOrDefault(json)
}

/** What Gemini asked for while answering, and the exact (gate-checked) reply each request got. */
@Composable
fun ToolLog(tools: List<ToolActivity>) {
    if (tools.isEmpty()) return
    val c = LocalAirlock.current
    val a11y = stringResource(R.string.tool_log_a11y)
    Column(Modifier.semantics { contentDescription = a11y }, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        tools.forEach { t ->
            var open by rememberSaveable(t.id) { mutableStateOf(false) }
            val (label, tint, mark) = when (t.status) {
                ToolStatus.ASKING -> Triple(R.string.tool_status_asking, c.cloud, null)
                ToolStatus.ALLOWED -> Triple(R.string.tool_status_shared, c.seal, AirlockIcons.Check)
                ToolStatus.DECLINED -> Triple(R.string.tool_status_declined, c.text2, null)
                ToolStatus.WITHHELD -> Triple(R.string.tool_status_withheld, c.risk, AirlockIcons.Blocked)
                ToolStatus.INVALID -> Triple(R.string.tool_status_invalid, c.text2, null)
                ToolStatus.LIMIT -> Triple(R.string.tool_status_limit, c.text2, null)
            }
            val shape = RoundedCornerShape(12.dp)
            Column(Modifier.fillMaxWidth().clip(shape).border(1.dp, c.stroke, shape).padding(horizontal = 10.dp)) {
                DisclosureRow(open, { open = !open }) {
                    Icon(toolIcon(t.tool), null, Modifier.size(16.dp), tint = c.text2)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(toolName(t.tool)), style = Type.small.copy(fontWeight = FontWeight.SemiBold), color = c.text)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (mark != null) Icon(mark, null, Modifier.size(13.dp), tint = tint)
                            Text(stringResource(label), style = Type.small, color = tint)
                        }
                    }
                }
                AnimatedVisibility(open && t.shared != null, enter = revealIn(), exit = revealOut()) {
                    Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Small(stringResource(R.string.tool_shared_exactly))
                        Text(pretty(t.shared), Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(c.bg).horizontalScroll(rememberScrollState()).padding(8.dp), style = Type.mono, color = c.text)
                    }
                }
            }
        }
    }
}

/** Shown with "Propose a meeting time": where the free times come from, and how to add them. */
@Composable
fun MeetingHint(session: AirlockSession, s: State) {
    val c = LocalAirlock.current
    val enabled = session.services.config.calendarToolEnabled
    val cal = s.calendar
    val phoneOnly = s.prefs.preference == AnswerPreference.PHONE_ONLY
    val shape = RoundedCornerShape(14.dp)
    Column(Modifier.enter(0).fillMaxWidth().clip(shape).background(c.cloudTint).padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(AirlockIcons.FreeTime, null, Modifier.padding(top = 2.dp).size(18.dp), tint = c.cloud)
            Text(
                when {
                    phoneOnly -> stringResource(R.string.meeting_hint_phone_only)
                    cal != null && enabled -> stringResource(if (cal.sample) R.string.meeting_hint_sample else R.string.meeting_hint_calendar)
                    else -> stringResource(R.string.meeting_hint_none)
                },
                Modifier.weight(1f), style = Type.small, color = c.text,
            )
        }
        if (cal == null && enabled && !phoneOnly) {
            Wrap {
                AirButton(stringResource(R.string.tools_use_sample), { session.useSampleCalendar() }, kind = ButtonKind.GHOST, compact = true)
                AirButton(stringResource(R.string.meeting_hint_import), { session.go(Screen.SETTINGS) }, kind = ButtonKind.GHOST, compact = true)
            }
        }
    }
}

private const val MAX_ICS_BYTES = 5_000_000

/** Reads at most 5 MB of the chosen file. Returns null when it is larger or can't be read. The text never leaves the phone. */
private suspend fun readIcs(ctx: android.content.Context, uri: Uri): String? = withContext(Dispatchers.IO) {
    runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_ICS_BYTES) return@use null
            }
            out.toString(Charsets.UTF_8.name())
        }
    }.getOrNull()
}

/** Settings → Private tools: import or remove the calendar, reset "Always allow". */
@Composable
fun PrivateToolsSettings(session: AirlockSession, s: State, modifier: Modifier = Modifier) {
    val c = LocalAirlock.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf<Pair<Boolean, Int>?>(null) }
    val cal = s.calendar
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val text = readIcs(ctx, uri)
            note = when {
                text == null -> false to R.string.tools_too_large
                session.importCalendar(text) -> true to R.string.tools_imported
                else -> false to R.string.tools_no_events
            }
        }
    }
    Card(modifier) {
        H2(stringResource(R.string.tools_title))
        Small(stringResource(R.string.tools_body))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(36.dp).clip(CircleShape).background(c.cloudTint), contentAlignment = Alignment.Center) { Icon(AirlockIcons.FreeTime, null, Modifier.size(20.dp), tint = c.cloud) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(if (cal == null) R.string.tools_cal_none else if (cal.sample) R.string.tools_cal_sample else R.string.tools_cal_yours), style = Type.bodyBold, color = c.text)
                Small(
                    if (cal == null) stringResource(R.string.tools_cal_none_body)
                    else pluralStringResource(R.plurals.tools_cal_summary, cal.events, cal.events, DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(cal.importedAt))),
                )
            }
        }
        if (!session.services.config.calendarToolEnabled) Small(stringResource(R.string.tools_cal_off))
        Wrap {
            // Calendar apps export .ics with different types; the parser decides whether the file is a calendar.
            AirButton(stringResource(if (cal == null) R.string.tools_import else R.string.tools_replace), { picker.launch(arrayOf("text/calendar", "application/ics", "text/plain", "application/octet-stream")) }, icon = AirlockIcons.Upload)
            if (cal == null) AirButton(stringResource(R.string.tools_use_sample), { session.useSampleCalendar(); note = true to R.string.tools_sample_loaded }, kind = ButtonKind.GHOST)
            else AirButton(stringResource(R.string.tools_remove), { session.removeCalendar(); note = null }, kind = ButtonKind.DANGER_GHOST)
        }
        note?.let { (ok, text) -> Small(stringResource(text), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = if (ok) c.seal else c.risk) }
        if (s.prefs.toolsAlwaysAllow.isNotEmpty()) {
            val names = s.prefs.toolsAlwaysAllow.map { stringResource(toolName(it.wire)) }.joinToString(", ")
            Small(stringResource(R.string.tools_always_allowed, names))
            AirButton(stringResource(R.string.tools_ask_every_time), { session.resetAlwaysAllow() }, kind = ButtonKind.GHOST, compact = true)
        }
    }
}
