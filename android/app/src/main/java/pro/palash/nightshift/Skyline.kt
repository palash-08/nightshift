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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*

/** A small night landscape. Keep the left side clear for large type. */
@Composable
internal fun Skyline(title: String, detail: String, onOpen: (() -> Unit)? = null) {
    Box(
        Modifier.fillMaxWidth().clip(GroupShape).background(Color(0xFF152342))
            .then(if (onOpen == null) Modifier else Modifier.clickable(
                role = Role.Button, onClickLabel = "View monitors", onClick = onOpen,
            )).border(1.dp, Periwinkle.copy(.26f), GroupShape),
    ) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val moon = Offset(w * .82f, h * .32f)
            val r = minOf(19.dp.toPx(), w * .06f)
            drawRect(Brush.radialGradient(listOf(Color(0xFF639DCC), Color(0xFF414F97),
                Color(0xFF243766), Color(0xFF162342)), Offset(w * .84f, h * .72f), w * .72f))
            repeat(40) { i ->
                val star = Offset(w * (.4f + .59f * (i * 37 % 53) / 53f), h * (.05f + .52f * (i * 17 % 43) / 43f))
                drawCircle(Ink.copy(.28f + (i % 5) * .12f), ((i % 3 + 1) * .29f).dp.toPx(), star)
            }
            drawCircle(Brush.radialGradient(listOf(Cyan.copy(.4f), Color.Transparent), moon, r * 3.4f), r * 3.4f, moon)
            drawCircle(Brush.verticalGradient(listOf(Ink, Color(0xFFAFF2FF)), moon.y - r, moon.y + r), r, moon)
            fun ridge(color: Color, vararg points: Float) {
                val path = Path().apply {
                    moveTo(0f, h)
                    points.indices.step(2).forEach { lineTo(w * points[it], h * points[it + 1]) }
                    lineTo(w, h)
                    close()
                }
                drawPath(path, color)
            }
            ridge(Color(0xFF374C86), .25f,.86f, .52f,.56f, .59f,.65f, .68f,.48f, .79f,.67f, .9f,.47f, 1f,.62f)
            ridge(Color(0xFF243764), .3f,.95f, .56f,.67f, .63f,.74f, .72f,.57f, .84f,.79f, 1f,.53f)
            ridge(Color(0xFF132240), .34f,1f, .53f,.83f, .63f,.88f, .71f,.77f, .78f,.86f, .94f,.66f, 1f,.71f)
            drawRect(Brush.horizontalGradient(0f to Panel, .45f to Panel.copy(.84f), .77f to Color.Transparent))
        }
        Column(
            Modifier.padding(start = 18.dp, top = 22.dp, bottom = 22.dp)
                .fillMaxWidth(.72f),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Text(title, color = Ink, fontSize = 24.sp, lineHeight = 29.sp, letterSpacing = (-.7).sp,
                fontWeight = FontWeight.SemiBold)
            Text(detail, color = Color(0xFFD3E3FF), fontSize = 14.sp, lineHeight = 20.sp)
        }
        if (onOpen != null) Box(Modifier.align(Alignment.BottomEnd).padding(12.dp)) {
            Symbol(Glyph.Next, Ink, 18.dp)
        }
    }
}
