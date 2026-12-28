package pro.palash.nightshift

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke as Outline
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlin.math.PI
import kotlin.math.sin

internal val Night = Color(0xFF090E1C)
internal val Panel = Color(0xFF131D31)
internal val Raised = Color(0xFF1C2943)
internal val Chip = Color(0xFF263550)
internal val Stroke = Color(0xFF94A3B8).copy(alpha = .18f)
internal val Ink = Color(0xFFF2F6FF)
internal val Faint = Color(0xFFAABBD6)
internal val Mint = Color(0xFF54E0B2)
internal val Amber = Color(0xFFFBBF24)
internal val Rose = Color(0xFFFB7185)
internal val Cyan = Color(0xFF69D7FA)
internal val Violet = Color(0xFFA78BFA)
internal val Indigo = Color(0xFF6366F1)
internal val Periwinkle = Color(0xFF9EABFF)
internal val Lavender = Color(0xFFC3CDFF)
internal val Brand = Brush.linearGradient(listOf(Indigo, Periwinkle, Cyan))
internal val Action = Brush.linearGradient(listOf(Color(0xFF5149BB), Color(0xFF4353BC), Color(0xFF3564AC)))
internal val GroupShape = RoundedCornerShape(20.dp)
internal val FieldShape = RoundedCornerShape(16.dp)
internal val Pill = RoundedCornerShape(50)
internal val Hairline = BorderStroke(1.dp, Stroke)
internal val Mono = FontFamily.Monospace

@Composable
internal fun NightshiftTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Periwinkle, onPrimary = Night, secondary = Cyan,
            background = Night, surface = Panel, surfaceContainer = Raised,
            onBackground = Ink, onSurface = Ink, onSurfaceVariant = Faint,
            outline = Stroke, outlineVariant = Stroke, error = Rose,
            primaryContainer = Chip, onPrimaryContainer = Ink, secondaryContainer = Raised,
            onSecondaryContainer = Ink, onSecondary = Night, surfaceVariant = Raised,
            surfaceContainerHigh = Panel, surfaceTint = Color.Transparent,
        ),
        content = content,
    )
}

internal fun Modifier.midnight(hero: Boolean = false) = background(
    Brush.verticalGradient(listOf(Night, Color(0xFF0D1527), Night)),
).drawBehind {
    val r = if (hero) 400.dp.toPx() else 280.dp.toPx()
    drawRect(Brush.radialGradient(listOf(Indigo.copy(if (hero) .28f else .13f), Color.Transparent),
        Offset(size.width * .12f, 0f), r))
    drawRect(Brush.radialGradient(listOf(Cyan.copy(.065f), Color.Transparent),
        Offset(size.width, size.height * .08f), r * .76f))
}

@Composable
internal fun CardPanel(tint: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    val edge = tint?.copy(.36f) ?: Stroke
    Column(
        Modifier.fillMaxWidth().clip(GroupShape).background(Panel)
            .background(tint?.copy(.08f) ?: Color.Transparent)
            .border(1.dp, edge, GroupShape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
internal fun Heading(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, letterSpacing = (-.35).sp)
}

@Composable
internal fun Caption(text: String, color: Color = Faint, mono: Boolean = false, modifier: Modifier = Modifier) {
    Text(text, modifier, color, fontSize = 13.sp, lineHeight = 19.sp, fontFamily = if (mono) Mono else null)
}

@Composable
internal fun Dot(tone: Color, pulse: Boolean = false) {
    val glow = if (pulse) {
        rememberInfiniteTransition(label = "heartbeat").animateFloat(
            .1f, .34f, infiniteRepeatable(tween(1200), RepeatMode.Reverse), label = "halo",
        )
    } else null
    Canvas(Modifier.size(14.dp)) {
        drawCircle(tone.copy(glow?.value ?: .14f))
        drawCircle(tone, size.minDimension * .24f)
    }
}

@Composable
internal fun Badge(text: String, tone: Color, pulse: Boolean = false, maxLines: Int = 1) {
    Row(
        Modifier.clip(FieldShape).background(tone.copy(.14f)).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (pulse) Dot(tone, pulse = true)
        Text(
            text, color = tone, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun Choice(
    label: String, selected: Boolean, enabled: Boolean = true, tone: Color = Lavender,
    mono: Boolean = false, onClick: () -> Unit,
) {
    Box(
        Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(Pill)
            .background(if (selected) tone.copy(.16f) else Raised)
            .border(1.dp, if (selected) tone.copy(.44f) else Stroke, Pill)
            .semantics { this.selected = selected }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (selected && enabled) tone else Faint, fontSize = 13.sp,
            fontWeight = FontWeight.Medium, fontFamily = if (mono) Mono else null)
    }
}

@Composable
internal fun Primary(
    label: String, enabled: Boolean, modifier: Modifier = Modifier, icon: Glyph? = null, onClick: () -> Unit,
) {
    Row(
        modifier.heightIn(min = 50.dp).clip(FieldShape).background(if (enabled) Action else SolidColor(Chip))
            .border(1.dp, if (enabled) Periwinkle.copy(.66f) else Stroke, FieldShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) Symbol(icon, if (enabled) Color.White else Faint)
        Text(label, color = if (enabled) Color.White else Faint, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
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
            else drawPath(path, tint, style = Outline(if (icon == Glyph.More) 3.2f else 1.8f,
                cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
internal fun BrandMark(size: Dp) {
    val shape = RoundedCornerShape(30)
    val crescent = remember {
        PathParser().parsePathString("M12 2C2 3 -1 16 8 21C14 24 21 20 22 14C17 18 11 16 9 12C7 8 9 4 12 2Z").toPath()
    }
    Box(
        Modifier.size(size).drawBehind {
            drawCircle(Brush.radialGradient(listOf(Indigo.copy(.6f), Color.Transparent),
                radius = this.size.width), radius = this.size.width)
        }.clip(shape).background(Brush.linearGradient(listOf(Color(0xFF404895), Color(0xFF1B2B52), Color(0xFF12567B))))
            .border(1.dp, Brand, shape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(size * .73f)) {
            scale(this.size.width / 24f, pivot = Offset.Zero) {
                drawPath(crescent, Brush.linearGradient(listOf(Color.White, Cyan, Periwinkle), end = Offset(13f, 21f)))
            }
        }
        Box(Modifier.align(Alignment.TopEnd).padding(top = size * .2f, end = size * .10f)) {
            Symbol(Glyph.Pulse, Mint, size * .45f)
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
            drawLine(Brand, Offset(x, center.y - amplitude), Offset(x, center.y + amplitude),
                2.5.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

@Composable
internal fun CallOrb(incoming: Boolean = false, diameter: Dp = 164.dp) {
    val transition = rememberInfiniteTransition(label = "voice")
    val phase = transition.animateFloat(
        0f, (2 * PI).toFloat(), infiniteRepeatable(tween(if (incoming) 2200 else 3800, easing = LinearEasing)),
        label = "wave",
    )
    Canvas(Modifier.size(diameter)) {
        val angle = phase.value
        val beat = (1f + sin(angle)) / 2f
        val r = size.width / 2
        val halo = if (incoming) Rose else Cyan
        drawCircle(Brush.radialGradient(listOf(Indigo.copy(.5f), halo.copy(.18f), Color.Transparent),
            radius = r * 1.36f), r * 1.36f)
        repeat(3) { i ->
            drawCircle(halo.copy(.36f - .1f * i), r * (.64f + .12f * i + .07f * beat), style = Outline(1.dp.toPx()))
        }
        drawCircle(Brush.linearGradient(listOf(Cyan, Indigo, if (incoming) Rose else Violet)), r * .6f)
        drawCircle(Brush.radialGradient(listOf(Color(0xFF394C9B), Color(0xFF121D43)), center - Offset(.19f*r, .24f*r), r), r * .55f)
        for (i in -4..4) {
            val x = center.x + i * r * .09f
            val half = r * (.07f + (.5f + .5f * sin(2 * angle + i * 1.32f)) * (.25f - .047f * kotlin.math.abs(i)))
            drawLine(Brush.verticalGradient(listOf(Color.White, Cyan), center.y - half, center.y + half),
                Offset(x, center.y - half), Offset(x, center.y + half), .047f * r, StrokeCap.Round)
        }
    }
}

@Composable
internal fun FilterStrip(options: List<Pair<String, Int>>, selectedIndex: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(FieldShape).background(Panel).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        options.forEachIndexed { index, (label, count) ->
            val active = index == selectedIndex
            Column(Modifier.weight(1f).clip(RoundedCornerShape(13.dp))
                .background(if (active) Chip else Color.Transparent)
                .semantics { selected = active }.clickable(role = Role.Tab) { onSelect(index) }
                .padding(horizontal = 2.dp, vertical = 9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(count.toString(), color = if (active) Cyan else Ink, fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                Text(label, color = if (active) Ink else Faint, fontSize = 12.sp, lineHeight = 17.sp,
                    maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }
}
