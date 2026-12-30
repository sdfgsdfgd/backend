package net.sdfgsdfg.dashboard

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job

@Immutable
internal class XImage(val id: String, val name: String, val preview: ImageBitmap, val encoded: String)

@Stable
internal class XImages {
    val items = mutableStateListOf<XImage>()
    val payload by derivedStateOf { items.map { it.encoded } }
    var preparing by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var job: Job? = null
    var pick by mutableStateOf<(() -> Unit)?>(null)

    fun clear() {
        job?.cancel()
        preparing = false
        items.clear()
        error = null
    }

    fun message(text: String) = if (items.isNotEmpty() && text.isBlank())
        "Describe the attached " + if (items.size == 1) "image." else "images in order."
    else text
}

@Composable
internal expect fun Modifier.xImageDrop(images: XImages, enabled: Boolean): Modifier

@Composable
internal fun XImageStrip(images: XImages, locked: Boolean, modifier: Modifier) {
    val scroll = rememberLazyListState()
    LaunchedEffect(images.items.lastOrNull()?.id) {
        if (images.items.isNotEmpty()) scroll.animateScrollToItem(images.items.lastIndex)
    }
    AnimatedVisibility(
        visible = images.items.isNotEmpty(),
        enter = expandVertically(spring(dampingRatio = .79f, stiffness = 320f)) + fadeIn(tween(230)),
        exit = shrinkVertically(tween(210)) + fadeOut(tween(140)),
        modifier = modifier,
    ) {
        LazyRow(
            state = scroll, modifier = Modifier.fillMaxWidth().height(76.dp),
            contentPadding = PaddingValues(horizontal = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(images.items, key = { it.id }) { item ->
                val shape = RoundedCornerShape(13.dp)
                Box(Modifier.animateItem(placementSpec = spring(dampingRatio = .78f, stiffness = 370f))
                    .size(88.dp, 62.dp).shadow(6.dp, shape).clip(shape)
                    .background(Color(0xff16121d))
                    .border(1.dp, Brush.linearGradient(listOf(Color(0xaef8d9a3), Color(0x40574864), Color(0x818f7dc1))), shape)) {
                    Image(item.preview, item.name, Modifier.fillMaxSize().padding(2.dp).clip(RoundedCornerShape(11.dp)),
                        contentScale = ContentScale.Fit)
                    Box(Modifier.align(Alignment.TopEnd).size(28.dp)
                        .clickable(enabled = !locked, role = Role.Button, onClickLabel = "Remove ${item.name}") {
                            images.items.remove(item)
                            images.error = null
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
}
