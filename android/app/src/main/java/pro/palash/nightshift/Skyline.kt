package pro.palash.nightshift

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke as Outline
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*

/** Minimal warm parchment card with flat architectural ridge linework. */
@Composable
internal fun Skyline(title: String, detail: String, onOpen: (() -> Unit)? = null) {
    Box(
        Modifier.fillMaxWidth().clip(GroupShape).background(Panel)
            .then(if (onOpen == null) Modifier else Modifier.clickable(
                role = Role.Button, onClickLabel = "View monitors", onClick = onOpen,
            )).border(1.dp, Edge, GroupShape),
    ) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            drawRect(Brush.horizontalGradient(listOf(Panel, CanvasBg, Control.copy(alpha = 0.72f))))

            val disc = Offset(w * .85f, h * .30f)
            val r = minOf(18.dp.toPx(), w * .055f)
            drawCircle(Active.copy(alpha = 0.55f), r, disc)
            drawCircle(Accent.copy(alpha = 0.32f), r, disc, style = Outline(1.dp.toPx()))

            fun ridge(fill: Color, line: Color, vararg points: Float) {
                val path = Path().apply {
                    moveTo(w * points[0], h)
                    points.indices.step(2).forEach { lineTo(w * points[it], h * points[it + 1]) }
                    lineTo(w, h)
                    close()
                }
                val contour = Path().apply {
                    moveTo(w * points[0], h * points[1])
                    points.indices.step(2).drop(1).forEach { lineTo(w * points[it], h * points[it + 1]) }
                }
                drawPath(path, fill)
                drawPath(contour, line, style = Outline(1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }

            ridge(Raised.copy(alpha = 0.68f), Stroke, .36f, .92f, .56f, .60f, .66f, .70f, .75f, .50f, .86f, .68f, 1f, .56f)
            ridge(Active.copy(alpha = 0.55f), Accent.copy(alpha = 0.22f), .44f, 1f, .62f, .76f, .71f, .82f, .82f, .64f, .93f, .75f, 1f, .70f)
            drawRect(Brush.horizontalGradient(0f to Panel, .48f to Panel.copy(alpha = 0.88f), .78f to Color.Transparent))
        }
        Column(
            Modifier.padding(start = 18.dp, top = 22.dp, bottom = 22.dp)
                .fillMaxWidth(.74f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                title, color = Title, fontSize = 23.sp, lineHeight = 28.sp,
                letterSpacing = (-.5).sp, fontWeight = FontWeight.SemiBold,
            )
            Text(detail, color = Muted, fontSize = 14.sp, lineHeight = 20.sp)
        }
        if (onOpen != null) Box(Modifier.align(Alignment.BottomEnd).padding(14.dp)) {
            Symbol(Glyph.Next, Muted, 18.dp)
        }
    }
}
