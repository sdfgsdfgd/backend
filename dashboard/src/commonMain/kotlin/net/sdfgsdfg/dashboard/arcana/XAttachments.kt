package net.sdfgsdfg.dashboard

import net.sdfgsdfg.data.model.ArcanaAttachment
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.center
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skia.ImageFilter
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import kotlin.math.PI
import kotlin.math.sin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job

@Immutable
internal class XAttachment(val id: String, val name: String, val preview: ImageBitmap?, val file: ArcanaAttachment)

@Stable
internal class XAttachments {
    val items = mutableStateListOf<XAttachment>()
    val payload by derivedStateOf { items.map { it.file } }
    var preparing by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    class Flight(val start: Offset, val files: List<XAttachment>) {
        val slots = mutableStateMapOf<String, Offset>()
        val progress = Animatable(0f)
    }
    var flight by mutableStateOf<Flight?>(null)
    var job: Job? = null
    var pick by mutableStateOf<(() -> Unit)?>(null)

    fun clear() {
        job?.cancel()
        flight = null
        preparing = false
        items.clear()
        error = null
    }

    fun message(text: String) = if (items.isNotEmpty() && text.isBlank())
        "Describe the attached " + if (items.size == 1) "file." else "files in order."
    else text
}

@Composable
internal expect fun Modifier.xAttachmentDrop(attachments: XAttachments, enabled: Boolean): Modifier

@Composable
internal fun XAttachmentStage(
    attachments: XAttachments, enabled: Boolean, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit,
) {
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }) {
        Column(Modifier.fillMaxSize().xAttachmentDrop(attachments, enabled), content = content)
        val effect = remember { RuntimeEffect.makeForShader(FLIGHT_GLASS) }
        val glass = remember { RuntimeShaderBuilder(effect) }
        DisposableEffect(glass) { onDispose { glass.close(); effect.close() } }
        val flight = attachments.flight ?: return@Box
        LaunchedEffect(flight) {
            if (withTimeoutOrNull(900) { snapshotFlow { flight.slots.isNotEmpty() }.first { it } } == true)
                flight.progress.animateTo(1f, tween(780, easing = FastOutSlowInEasing))
            if (attachments.flight === flight) attachments.flight = null
        }
        flight.files.forEachIndexed { i, item -> key(item.id) {
            XAttachmentCard(item, Modifier.graphicsLayer {
                val end = flight.slots[item.id]
                if (end == null) { alpha = 0f; return@graphicsLayer }
                val t = flight.progress.value
                val arc = sin(PI.toFloat() * t)
                val side = if (end.x >= flight.start.x) 1f else -1f
                val distance = (end - flight.start).getDistance()
                val fan = i - (flight.files.size - 1) / 2f
                val point = lerp(flight.start, end, t) - origin - size.center
                translationX = point.x + arc * (fan * 32.dp.toPx() + side * 13.dp.toPx())
                translationY = point.y - arc * minOf(distance * .24f, 95.dp.toPx(), flight.start.y * .72f)
                scaleX = 1f + .52f * (1f - t) + .17f * arc
                scaleY = scaleX - .15f * arc
                rotationZ = arc * (side * 8f + fan * 6f)
                alpha = ((1f - t) * 58f).coerceIn(0f, 1f)
                clip = true
            }.graphicsLayer {
                val t = flight.progress.value
                glass.uniform("sizePx", size.width, size.height)
                glass.uniform("travel", t)
                renderEffect = ImageFilter.makeRuntimeShader(glass, "card", null).asComposeRenderEffect()
            })
        } }
    }
}

// Refract only the 88 x 62 dp moving card. The last frame resolves to the unmodified thumbnail.
private const val FLIGHT_GLASS = """
uniform shader card;
uniform float2 sizePx;
uniform float travel;
half4 main(float2 p) {
    float2 q = (p / sizePx - .5) * 2.;
    if (max(abs(q.x),abs(q.y)) > 1.) return half4(0.);
    float2 q2 = q * q;
    float surface = max(0., (1. - q2.x) * (1. - q2.y));
    float wet = (1. - travel) * surface;
    half4 c = card.eval(p - .105 * sizePx * q * wet);
    float k = q.x * .82 + q.y * .58 - 3.2 * travel + 1.3;
    float glow = exp(-k * k * 15.) * (.1 + .23 * surface) + .17 * exp(-abs(k + .17) * 68.);
    c.rgb += half3(c.a * (1. - travel) * (glow * float3(1.,.89,.68) +
        (.09 + .08 * q.y) * (1. - surface) * float3(.62,.4,1.)));
    return c;
}
"""

@Composable
internal fun XAttachmentStrip(attachments: XAttachments, locked: Boolean, height: Dp, modifier: Modifier) {
    val scroll = rememberLazyListState()
    LaunchedEffect(attachments.items.lastOrNull()?.id) {
        if (attachments.items.isNotEmpty()) scroll.animateScrollToItem(attachments.items.lastIndex)
    }
    // Mount the empty row with the composer, before the first drop. One spring controls both.
    LazyRow(
        state = scroll, modifier = modifier.height(if (attachments.items.isEmpty()) 0.dp else 76.dp).graphicsLayer {
            alpha = (height / 76.dp).coerceIn(0f, 1f)
            scaleX = .91f + .09f * alpha
            scaleY = scaleX
        },
        contentPadding = PaddingValues(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(attachments.items, key = { it.id }) { item ->
            val flight = attachments.flight
            val flying = flight != null && item in flight.files
            Box(Modifier.animateItem(placementSpec = spring(dampingRatio = .78f, stiffness = 370f))
                .onGloballyPositioned {
                    if (flying) flight.slots[item.id] = it.positionInRoot() + it.size.toSize().center
                }.graphicsLayer {
                    alpha = if (flying) ((flight.progress.value - .982f) / .018f).coerceIn(0f, 1f) else 1f
                }) {
                XAttachmentCard(item)
                Box(Modifier.align(Alignment.TopEnd).size(28.dp)
                    .clickable(enabled = !locked, role = Role.Button, onClickLabel = "Remove ${item.name}") {
                        attachments.items.remove(item)
                        attachments.error = null
                    }, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(18.dp).background(Color(0xdc110f19), CircleShape)
                        .border(1.dp, Color(0x65ffffff), CircleShape), contentAlignment = Alignment.Center) {
                        Text("×", fontSize = 14.sp, lineHeight = 15.sp, color = Color(0xfff3e7d9))
                    }
                }
            }
        }
    }
}

@Composable
private fun XAttachmentCard(item: XAttachment, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(13.dp)
    Box(modifier.size(88.dp, 62.dp).clip(shape)
        .background(Color(0xff16121d))
        .border(1.dp, Brush.linearGradient(listOf(Color(0xaef8d9a3), Color(0x40574864), Color(0x818f7dc1))), shape)) {
        if (item.preview != null) Image(item.preview, item.name,
            Modifier.fillMaxSize().padding(2.dp).clip(RoundedCornerShape(11.dp)), contentScale = ContentScale.Fit)
        else Column(Modifier.align(Alignment.BottomStart).padding(start = 8.dp, bottom = 8.dp, end = 6.dp)) {
            Text(item.file.name.substringAfterLast('.').uppercase(), color = Color(0xffefca8c), fontSize = 11.sp)
            Text(item.name, color = Color(0xffdfd6ed), fontSize = 10.sp, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}
