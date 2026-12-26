package pro.palash.nightshift

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val BadgeShape = RoundedCornerShape(7.dp)
private val BarTrackShape = RoundedCornerShape(4.dp)

private val ProbabilityOrder = listOf("safe", "confirm", "block")
private val AuditTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

private data class BadgeStyle(val label: String, val text: Color, val background: Color)

@Composable
fun SafetyPanel(room: Room) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val decision = room.decision
    val policyStyle = policyBadge(room.policy, room.monitor)
    val latestAudit = remember(room.audit) { room.audit.sortedByDescending { it.at }.take(6) }
    val providedProbabilities = remember(decision) { extractProvidedProbabilities(decision?.probabilities) }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(Panel)
            .border(1.dp, Stroke, CardShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "SAFETY",
                    color = Faint,
                    fontSize = 11.sp,
                    letterSpacing = 1.2.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    policyStyle.label,
                    color = policyStyle.text,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .clip(BadgeShape)
                        .background(policyStyle.background)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
                Text(
                    if (expanded) "Hide ▲" else "Details ▼",
                    color = Accent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            if (decision != null) {
                val tierStyle = tierBadge(decision.tier)
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        tierStyle.label,
                        color = tierStyle.text,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(BadgeShape)
                            .background(tierStyle.background)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                    Text(
                        decision.source.ifBlank { "Decision recorded" },
                        color = Ink,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(Faint))
                    Text(
                        "No decision yet",
                        color = Faint,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(Stroke))

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "PROBABILITIES",
                        color = Faint,
                        fontSize = 11.sp,
                        letterSpacing = 1.2.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (providedProbabilities.isNotEmpty()) {
                        providedProbabilities.forEach { (tier, probability) ->
                            ProbabilityBarRow(tier = tier, probability = probability)
                        }
                    } else {
                        Text(
                            if (decision == null) "No decision probabilities yet." else "No probabilities provided for this decision.",
                            color = Faint,
                            fontSize = 12.sp,
                        )
                    }
                }

                Box(Modifier.fillMaxWidth().height(1.dp).background(Stroke))

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "AUDIT",
                            color = Faint,
                            fontSize = 11.sp,
                            letterSpacing = 1.2.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            "${latestAudit.size} of ${room.audit.size}",
                            color = Faint,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    if (latestAudit.isNotEmpty()) {
                        latestAudit.forEach { entry ->
                            AuditEntryRow(entry)
                        }
                    } else {
                        Text("No audit entries yet.", color = Faint, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ProbabilityBarRow(tier: String, probability: Double) {
    val clamped = probability.coerceIn(0.0, 1.0)
    val percent = (clamped * 100.0).roundToInt()
    val tone = tierTone(tier)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                tier.replaceFirstChar { it.titlecase(Locale.US) },
                color = Ink,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.weight(1f))
            Text(
                "$percent%",
                color = tone,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(BarTrackShape)
                .background(Night),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(clamped.toFloat())
                    .fillMaxHeight()
                    .clip(BarTrackShape)
                    .background(tone),
            )
        }
    }
}

@Composable
private fun AuditEntryRow(entry: AuditEntry) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .padding(top = 5.dp)
                .size(7.dp)
                .clip(CircleShape)
                .background(tierTone(entry.tier)),
        )
        Text(
            formatAuditTime(entry.at),
            color = Faint,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            entry.message,
            color = Ink,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

private fun extractProvidedProbabilities(probabilities: Map<String, Double>?): List<Pair<String, Double>> {
    if (probabilities.isNullOrEmpty()) return emptyList()
    val normalized = probabilities.entries
        .filter { (_, value) -> !value.isNaN() && !value.isInfinite() }
        .associate { (key, value) -> key.lowercase(Locale.US) to value }
    return ProbabilityOrder.mapNotNull { key -> normalized[key]?.let { key to it } }
}

private fun policyBadge(policy: String?, monitor: Boolean): BadgeStyle =
    when (policy?.trim()?.lowercase(Locale.US)) {
        "observe" -> BadgeStyle("Observe", Accent, Color(0xFF202039))
        "assisted" -> BadgeStyle("Assisted", Mint, Color(0xFF163028))
        "autonomous" -> BadgeStyle("Autonomous", Amber, Color(0xFF2A2416))
        null, "" -> BadgeStyle(if (monitor) "Monitor" else "Sandbox", Faint, Raised)
        else -> BadgeStyle(policy.trim().replaceFirstChar { it.titlecase(Locale.US) }, Faint, Raised)
    }

private fun tierBadge(tier: String): BadgeStyle =
    when (tier.trim().lowercase(Locale.US)) {
        "safe" -> BadgeStyle("SAFE", Mint, Color(0xFF163028))
        "confirm" -> BadgeStyle("CONFIRM", Amber, Color(0xFF2A2416))
        "block" -> BadgeStyle("BLOCK", Rose, Color(0xFF3A1C24))
        else -> BadgeStyle(
            tier.trim().ifEmpty { "UNKNOWN" }.uppercase(Locale.US),
            Accent,
            Color(0xFF202039),
        )
    }

private fun tierTone(tier: String): Color =
    when (tier.trim().lowercase(Locale.US)) {
        "safe" -> Mint
        "confirm" -> Amber
        "block" -> Rose
        "info" -> Accent
        else -> Faint
    }

private fun formatAuditTime(epochMillis: Long): String {
    if (epochMillis <= 0L) return "--:--:--"
    return runCatching {
        Instant.ofEpochMilli(epochMillis)
            .atZone(ZoneId.systemDefault())
            .toLocalTime()
            .format(AuditTimeFormatter)
    }.getOrDefault("--:--:--")
}
