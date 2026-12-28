package pro.palash.nightshift

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke as Outline
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

// Warm parchment + light-brown light tokens matching the web console.
internal val Frame = Color(0xFFF4EFE6)
internal val CanvasBg = Color(0xFFF8F4ED)
internal val Panel = Color(0xFFFCFAF6)
internal val Control = Color(0xFFEFE8DC)
internal val Raised = Color(0xFFE8DFD1)
internal val Active = Color(0xFFDFD1BD)
internal val PrimaryFill = Color(0xFFD6C1A6)
internal val PrimaryEdge = Color(0x3D4F3B28)
internal val Stroke = Color(0x242F261E)
internal val Edge = Color(0x3D2F261E)
internal val Ink = Color(0xFF2F261E)
internal val Title = Color(0xFF4F3B28)
internal val Muted = Color(0xFF655443)
internal val Faint = Color(0xFF8A7763) // Decorative only.
internal val Accent = Color(0xFF8C6D4E)
internal val Focus = Color(0xFF6E543B)
internal val Safe = Color(0xFF255A3E)
internal val SafeTint = Color(0xFF3B825B)
internal val Confirm = Color(0xFF7A4B10)
internal val ConfirmTint = Color(0xFFB8741E)
internal val ConfirmFill = Color(0xFFE0B370)
internal val Block = Color(0xFF942E22)
internal val BlockTint = Color(0xFFB54033)

internal val GroupShape = RoundedCornerShape(20.dp)
internal val FieldShape = RoundedCornerShape(16.dp)
internal val Pill = RoundedCornerShape(50)
internal val Hairline = BorderStroke(1.dp, Stroke)
internal val Mono = FontFamily.Monospace

@Composable
internal fun NightshiftTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = Title,
            onPrimary = Panel,
            primaryContainer = PrimaryFill,
            onPrimaryContainer = Ink,
            secondary = Accent,
            onSecondary = Panel,
            secondaryContainer = Active,
            onSecondaryContainer = Ink,
            tertiary = Safe,
            onTertiary = Panel,
            background = Frame,
            onBackground = Ink,
            surface = Panel,
            onSurface = Ink,
            surfaceVariant = Control,
            onSurfaceVariant = Muted,
            surfaceContainerLowest = Panel,
            surfaceContainerLow = CanvasBg,
            surfaceContainer = Control,
            surfaceContainerHigh = Raised,
            surfaceContainerHighest = Active,
            surfaceTint = Color.Transparent,
            outline = Edge,
            outlineVariant = Stroke,
            error = Block,
            onError = Panel,
            errorContainer = BlockTint.copy(alpha = 0.14f),
            onErrorContainer = Block,
        ),
        content = content,
    )
}

internal fun Modifier.parchment(canvas: Boolean = false) =
    background(if (canvas) CanvasBg else Frame)

@Composable
internal fun CardPanel(tint: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    val edge = tint?.copy(alpha = 0.30f) ?: Stroke
    Column(
        Modifier.fillMaxWidth().clip(GroupShape).background(Panel)
            .background(tint?.copy(alpha = 0.06f) ?: Color.Transparent)
            .border(1.dp, edge, GroupShape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
internal fun Heading(text: String, modifier: Modifier = Modifier) {
    Text(
        text, modifier, color = Title, fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp, letterSpacing = (-.3).sp,
    )
}

@Composable
internal fun Caption(text: String, color: Color = Muted, mono: Boolean = false, modifier: Modifier = Modifier) {
    Text(text, modifier, color, fontSize = 13.sp, lineHeight = 19.sp, fontFamily = if (mono) Mono else null)
}

@Composable
internal fun Dot(tone: Color, pulse: Boolean = false) {
    val glow = if (pulse) {
        rememberInfiniteTransition(label = "heartbeat").animateFloat(
            .12f, .32f, infiniteRepeatable(tween(1200), RepeatMode.Reverse), label = "halo",
        )
    } else null
    Canvas(Modifier.size(14.dp)) {
        drawCircle(tone.copy(glow?.value ?: .16f))
        drawCircle(tone, size.minDimension * .24f)
    }
}

@Composable
internal fun Badge(
    text: String,
    tone: Color,
    pulse: Boolean = false,
    maxLines: Int = 1,
    fill: Color = tone,
) {
    Row(
        Modifier.clip(FieldShape)
            .background(fill.copy(alpha = 0.12f))
            .border(1.dp, fill.copy(alpha = 0.22f), FieldShape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (pulse) Dot(fill, pulse = true)
        Text(
            text, color = tone, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun Choice(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    tone: Color = Title,
    mono: Boolean = false,
    minHeight: Dp = 48.dp,
    onClick: () -> Unit,
) {
    val neutral = tone == Title || tone == Accent || tone == Focus || tone == Muted
    val bg = when {
        !enabled && !selected -> Raised
        selected && neutral -> Active
        selected -> tone.copy(alpha = 0.14f)
        else -> Control
    }
    val border = when {
        selected && neutral -> PrimaryEdge
        selected -> tone.copy(alpha = 0.36f)
        else -> Stroke
    }
    val textColor = when {
        !enabled -> Muted.copy(alpha = 0.6f)
        selected -> tone
        else -> Muted
    }
    Box(
        Modifier.heightIn(min = minHeight).widthIn(min = 48.dp).clip(Pill)
            .background(bg)
            .border(1.dp, border, Pill)
            .semantics { this.selected = selected }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = textColor,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            fontFamily = if (mono) Mono else null,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun Primary(
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    icon: Glyph? = null,
    onClick: () -> Unit,
) {
    val textColor = if (enabled) Ink else Muted.copy(alpha = 0.65f)
    Row(
        modifier.heightIn(min = 50.dp).clip(FieldShape)
            .background(if (enabled) PrimaryFill else Raised)
            .border(1.dp, if (enabled) PrimaryEdge else Stroke, FieldShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) Symbol(icon, textColor)
        Text(
            label, color = textColor, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
        )
    }
}

internal enum class Glyph(val path: String) {
    Stop("M6 5h12q1 0 1 1v12q0 1 -1 1H6q-1 0 -1 -1V6q0 -1 1 -1Z"),
    Bell("M6 9a6 6 0 0 1 12 0c0 5 2 6 3 8H3c1 -2 3 -3 3 -8ZM10 21h4"),
    More("M5 12h.3M12 12h.3M19 12h.3"),
    Next("M9 6l6 6 -6 6"),
    Copy("M9 9h12v12H9ZM15 6V3H3v12h3"),
    Check("M4 12l5 5 11 -11"),
    Eye("M2 12q10 -15 20 0q-10 15 -20 0ZM9 12a3 3 0 1 1 6 0a3 3 0 1 1 -6 0"),
    Hide("M3 3l18 18M9 5q7 -2 13 7l-3 4M5 8l-3 4q6 9 14 6"),
    Shield("M12 2l8 3v6q0 7 -8 11q-8 -4 -8 -11V5ZM8 12l3 3 5 -6"),
    Search("M3 10a7 7 0 1 1 14 0a7 7 0 1 1 -14 0ZM15 15l6 6"),
    Pause("M8 5v14M16 5v14"),
    Phone("M7 3H4q-2 0 -1 5q3 10 13 13q5 1 5 -1v-4l-5 -2 -3 2 -5 -5 2 -3Z"),
    Hangup("M2 15v-3q10 -8 20 0v3l-5 1 -1 -4q-4 -2 -8 0l-1 4Z"),
    Mic("M9 5a3 3 0 0 1 6 0v7a3 3 0 0 1 -6 0ZM5 11v1a7 7 0 0 0 14 0v-1M12 19v3M9 22h6"),
    Send("M12 20V4M5 11l7 -7 7 7"),
    Audio("M3 9h4l5 -4v14l-5 -4H3ZM16 9q3 3 0 6M19 5q7 7 0 14"),
    Muted("M3 9h4l5 -4v14l-5 -4H3ZM16 9l6 6M22 9l-6 6"),
    Chat("M5 4h14q2 0 2 2v10q0 2 -2 2H9l-6 4V6q0 -2 2 -2ZM8 9h8M8 13h4"),
    Pulse("M2 12h5l3 -8 4 16 3 -8h5"),
    History("M3 5v5h5M3 10a9 9 0 1 1 2 8M12 7v5l3 2"),
    Plus("M5 12h14M12 5v14"),
    Sun("M4 17h16M7 21h10M6 14a6 6 0 0 1 12 0M12 2v3M3 5l2 2M21 5l-2 2M1 13h2M21 13h2"),
    Exit("M10 4H5q-2 0 -2 2v12q0 2 2 2h5M9 12h12M16 7l5 5 -5 5"),
    Down("M6 9l6 6 6 -6"),
    Up("M6 15l6 -6 6 6"),
    Server("M3 4h18v6H3ZM3 14h18v6H3ZM6 7h1M6 17h1"),
    Close("M6 6l12 12M18 6L6 18"),
}

@Composable
internal fun Symbol(icon: Glyph, tint: Color, size: Dp = 20.dp, description: String? = null) {
    val path = remember(icon) { PathParser().parsePathString(icon.path).toPath() }
    Canvas(Modifier.size(size).semantics { if (description != null) contentDescription = description }) {
        scale(this.size.width / 24f, pivot = Offset.Zero) {
            if (icon == Glyph.Stop) drawPath(path, tint)
            else drawPath(
                path, tint,
                style = Outline(if (icon == Glyph.More) 3.2f else 1.8f,
                    cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
}

/** Matches the web console favicon: oat tile, espresso crescent, sage pulse. */
@Composable
internal fun BrandMark(size: Dp) {
    val shape = RoundedCornerShape(28)
    val crescent = remember {
        PathParser().parsePathString("M26,22 A13,13 0 0,1 12,4 A13,13 0 1,0 26,22 Z").toPath()
    }
    val pulse = remember {
        PathParser().parsePathString("M15,13 H19 L21,7 L25,17 L27,13 H30").toPath()
    }
    Box(
        Modifier.size(size)
            .clip(shape)
            .background(Control)
            .border(1.dp, PrimaryEdge, shape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize().padding(size * 0.1f)) {
            scale(this.size.width / 32f, pivot = Offset.Zero) {
                val stroke = Outline(2.2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                drawPath(crescent, Title, style = stroke)
                drawPath(pulse, SafeTint, style = stroke)
            }
        }
    }
}

@Composable
internal fun SpeakingWave() {
    val phase = rememberInfiniteTransition(label = "speech").animateFloat(
        0f, (2 * PI).toFloat(), infiniteRepeatable(tween(850, easing = LinearEasing)), label = "amplitude",
    )
    Canvas(Modifier.size(20.dp)) {
        repeat(5) { i ->
            val x = size.width * (.1f + i * .2f)
            val amplitude = size.height * (.25f + .14f * sin(phase.value + i * 1.45f))
            drawLine(Title, Offset(x, center.y - amplitude), Offset(x, center.y + amplitude),
                2.4.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

@Composable
internal fun CallOrb(incoming: Boolean = false, diameter: Dp = 164.dp) {
    val transition = rememberInfiniteTransition(label = "voice")
    val phase = transition.animateFloat(
        0f, (2 * PI).toFloat(),
        infiniteRepeatable(tween(if (incoming) 2200 else 3800, easing = LinearEasing)),
        label = "wave",
    )
    val ringTone = if (incoming) BlockTint else SafeTint
    val barTone = if (incoming) Block else Safe
    Canvas(Modifier.size(diameter)) {
        val angle = phase.value
        val beat = (1f + sin(angle)) / 2f
        val r = size.width / 2
        repeat(3) { i ->
            drawCircle(
                ringTone.copy(alpha = 0.28f - 0.08f * i),
                r * (.62f + .12f * i + .05f * beat),
                style = Outline(1.2.dp.toPx()),
            )
        }
        drawCircle(Control, r * .56f)
        drawCircle(ringTone.copy(alpha = 0.12f), r * .56f)
        drawCircle(ringTone.copy(alpha = 0.42f), r * .56f, style = Outline(1.4.dp.toPx()))
        for (i in -4..4) {
            val x = center.x + i * r * .085f
            val half = r * (.065f + (.5f + .5f * sin(2 * angle + i * 1.32f)) * (.22f - .04f * abs(i)))
            drawLine(barTone, Offset(x, center.y - half), Offset(x, center.y + half), .045f * r, StrokeCap.Round)
        }
    }
}

@Composable
internal fun FilterStrip(options: List<Pair<String, Int>>, selectedIndex: Int, onSelect: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(FieldShape).background(Raised)
            .border(1.dp, Stroke, FieldShape).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEachIndexed { index, (label, count) ->
            val active = index == selectedIndex
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                    .background(if (active) Panel else Color.Transparent)
                    .then(if (active) Modifier.border(1.dp, Stroke, RoundedCornerShape(12.dp)) else Modifier)
                    .semantics { selected = active }.clickable(role = Role.Tab) { onSelect(index) }
                    .padding(horizontal = 2.dp, vertical = 9.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(count.toString(), color = if (active) Title else Muted, fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                Text(label, color = if (active) Ink else Muted, fontSize = 12.sp, lineHeight = 17.sp,
                    maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }
}
