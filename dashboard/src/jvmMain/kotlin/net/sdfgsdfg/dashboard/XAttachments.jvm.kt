@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package net.sdfgsdfg.dashboard

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.*
import net.sdfgsdfg.data.model.ArcanaModelOption
import net.sdfgsdfg.data.model.ArcanaAttachment
import org.jetbrains.skia.*
import java.awt.FileDialog
import java.awt.Frame
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.exp
import kotlin.math.roundToInt

// Decode once off the event thread. The preview and provider see the same orientation,
// with local metadata removed and bounded memory on the socket and in the thumbnail row.
private fun File.prepareAttachment(): XAttachment {
    val max = 20 * 1024 * 1024
    require(isFile && length() in 1..max.toLong()) { "Choose a file up to 20 MiB." }
    val source = inputStream().use { it.readNBytes(max + 1) }
    require(source.size <= max) { "Image exceeds 20 MiB." }
    val id = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(source))
    val base = nameWithoutExtension.replace(Regex("""[^\p{L}\p{N}_ .()-]"""), "_").trim().take(108).ifBlank { "file" }
    fun part(ext: String, bytes: ByteArray) = ArcanaAttachment("$base.$ext", Base64.getEncoder().encodeToString(bytes))
    val ext = extension.lowercase()
    val document = ext in setOf("pdf", "doc", "docx", "ppt", "pptx", "xls", "xlsx")
    val plain = ext in setOf("txt", "csv", "md", "json", "log", "py", "kt", "java", "js", "ts", "swift",
        "rs", "go", "c", "cpp", "h", "sql", "yaml", "yml", "xml", "sh", "toml")
    if (document || plain) {
        require(source.size in 1..ArcanaModelOption.MAX_ATTACHMENT_BYTES) { "Documents must be between 1 byte and 6 MiB." }
        if (plain) {
            require(!source.contains(0.toByte())) { "Choose a UTF-8 text file." }
            source.decodeToString(throwOnInvalidSequence = true)
        }
        val suffix = if (document || ext in setOf("md", "csv", "json")) ext else "txt"
        return XAttachment(id, name, null, part(suffix, source))
    }
    val origin = Data.makeFromBytes(source).use { data ->
        Codec.makeFromData(data).use { codec ->
            require(codec.encodedImageFormat in setOf(EncodedImageFormat.PNG, EncodedImageFormat.JPEG,
                EncodedImageFormat.WEBP, EncodedImageFormat.GIF) && codec.frameCount <= 1) {
                "Choose a still PNG, JPEG, WebP or GIF."
            }
            require(codec.width.toLong() * codec.height in 1..40_000_000L) { "Image exceeds 40 megapixels." }
            codec.encodedOrigin.ordinal
        }
    }
    return Image.makeFromEncoded(source).use { image ->
        fun <T> render(limit: Int, read: (Image) -> T): T {
            val scale = minOf(1f, limit.toFloat() / maxOf(image.width, image.height))
            val w = (image.width * scale).roundToInt().coerceAtLeast(1)
            val h = (image.height * scale).roundToInt().coerceAtLeast(1)
            val swap = origin >= 5
            return Surface.makeRasterN32Premul(if (swap) h else w, if (swap) w else h).use { surface ->
                with(surface.canvas) {
                    clear(0)
                    translate(surface.width / 2f, surface.height / 2f)
                    if (origin in listOf(2, 4, 5, 7)) scale(-1f, 1f)
                    rotate(when (origin) { 3, 4 -> 180f; 5, 6 -> 90f; 7, 8 -> -90f; else -> 0f })
                    drawImageRect(image, Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
                        Rect.makeXYWH(-w / 2f, -h / 2f, w.toFloat(), h.toFloat()), SamplingMode.LINEAR, null, true)
                }
                surface.makeImageSnapshot().use(read)
            }
        }
        val preview = render(216) { it.toComposeImageBitmap() }
        val budget = ArcanaModelOption.MAX_ATTACHMENT_BYTES / ArcanaModelOption.MAX_ATTACHMENTS
        for (side in listOf(2400, 1920, 1440, 1024, 720, 480)) {
            val bytes = render(side) { frame ->
                val png = if (!image.isOpaque || source[0] == 0x89.toByte()) frame.encodeToData(EncodedImageFormat.PNG)?.use { it.bytes } else null
                if (png != null && (png.size <= budget || !image.isOpaque)) png
                else requireNotNull(frame.encodeToData(EncodedImageFormat.JPEG, 91)).use { it.bytes }
            }
            if (bytes.size <= budget) return XAttachment(id, name, preview, part(if (bytes[0] == 0x89.toByte()) "png" else "jpg", bytes))
        }
        error("Image could not fit the upload limit.")
    }
}

@Stable
private class WaterDrop(val attachments: XAttachments, val scope: CoroutineScope, val density: Float) : DragAndDropTarget {
    var origin = Offset.Zero
    var point = Offset.Zero
    var holding by mutableStateOf(false)
    var release by mutableIntStateOf(0)

    override fun onEntered(event: DragAndDropEvent) = onMoved(event)
    override fun onMoved(event: DragAndDropEvent) {
        val p = (event.nativeEvent as? DropTargetDragEvent)?.location ?: return
        point = Offset(p.x * density, p.y * density) - origin
        holding = true
    }
    override fun onExited(event: DragAndDropEvent) { holding = false }
    override fun onEnded(event: DragAndDropEvent) { holding = false }
    override fun onDrop(event: DragAndDropEvent): Boolean {
        holding = false
        val files = runCatching {
            (event.awtTransferable.getTransferData(DataFlavor.javaFileListFlavor) as List<*>).filterIsInstance<File>()
        }.getOrNull().orEmpty()
        (event.nativeEvent as? DropTargetDropEvent)?.location?.let { point = Offset(it.x * density, it.y * density) - origin }
        return stage(files, drop = true)
    }

    fun stage(files: List<File>, drop: Boolean): Boolean {
        if (files.isEmpty() || attachments.preparing) return false
        if (files.size + attachments.items.size > ArcanaModelOption.MAX_ATTACHMENTS) {
            attachments.error = "Up to six files per turn. Click to dismiss."
            return false
        }
        val releasePoint = point + origin
        if (drop) release++
        attachments.error = null
        attachments.preparing = true
        attachments.job = scope.launch {
            try {
                val added = withContext(Dispatchers.IO) { files.map { ensureActive(); it.prepareAttachment() } }
                val unique = added.distinctBy { it.id }.filter { new -> attachments.items.none { it.id == new.id } }
                require((attachments.items + unique).sumOf { it.file.data.length / 4 * 3 - it.file.data.takeLast(2).count { c -> c == '=' } }
                    <= ArcanaModelOption.MAX_ATTACHMENT_BYTES) { "Choose files totaling at most 6 MiB after image resizing." }
                if (drop && unique.isNotEmpty()) attachments.flight = XAttachments.Flight(releasePoint, unique)
                attachments.items.addAll(unique)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attachments.error = (e.message?.takeIf { e is IllegalArgumentException && it.endsWith('.') }
                    ?: "Choose an image, PDF, Office document or text file.") + " Click to dismiss."
            } finally {
                attachments.preparing = false
            }
        }
        return true
    }
}

@Composable
internal actual fun Modifier.xAttachmentDrop(attachments: XAttachments, enabled: Boolean): Modifier {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current.density
    val water = remember(attachments, density) { WaterDrop(attachments, scope, density) }
    val accept by rememberUpdatedState(enabled)
    val effect = remember { RuntimeEffect.makeForShader(WATER) }
    val shader = remember { RuntimeShaderBuilder(effect) }
    DisposableEffect(shader, water) {
        attachments.pick = {
            val dialog = FileDialog(Frame.getFrames().firstOrNull { it.isActive }, "Attach files", FileDialog.LOAD)
            try {
                dialog.isMultipleMode = true
                dialog.isVisible = true
                if (accept) water.stage(dialog.files.toList(), drop = false)
            } finally {
                dialog.dispose()
            }
        }
        onDispose { attachments.pick = null }
    }
    DisposableEffect(shader) { onDispose { shader.close(); effect.close() } }
    val lift = remember { Animatable(0f) }
    val wave = remember { Animatable(1f) }
    // Prime the Metal pipeline with one identity pass when X opens, off the first drag.
    var priming by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        repeat(2) { withFrameNanos { } }
        priming = false
    }
    var center by remember { mutableStateOf(Offset.Zero) }
    var inertia by remember { mutableStateOf(Offset.Zero) }
    var elapsed by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(water.holding, water.release) {
        if (water.holding) {
            wave.snapTo(1f)
            center = water.point
            inertia = Offset.Zero
            launch { lift.animateTo(1f, spring(.68f, 245f)) }
            val start = withFrameNanos { it }
            var previous = start
            while (isActive) withFrameNanos { now ->
                val dt = (now - previous) * 1e-9f
                val lag = water.point - center
                center += lag * (1f - exp(-dt * 28f))
                val pressure = lag / (lag.getDistance() + 44f * density)
                inertia += (pressure - inertia) * (1f - exp(-dt * 17f))
                elapsed = (now - start) * 1e-9f
                previous = now
            }
        } else {
            lift.animateTo(0f, tween(225, easing = FastOutSlowInEasing))
        }
    }
    LaunchedEffect(water.release) {
        if (water.release == 0) return@LaunchedEffect
        center = water.point
        wave.snapTo(0f)
        wave.animateTo(1f, tween(1450, easing = LinearEasing))
    }
    return onGloballyPositioned { water.origin = it.positionInRoot() }
        .dragAndDropTarget({ accept && it.awtTransferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor) }, water)
        .graphicsLayer {
            if (!priming && lift.value <= .001f && wave.value >= 1f) {
                renderEffect = null
            } else {
                shader.uniform("center", center.x, center.y)
                shader.uniform("inertia", inertia.x, inertia.y)
                shader.uniform("extent", size.width, size.height)
                shader.uniform("scale", density)
                shader.uniform("lift", lift.value)
                shader.uniform("clock", elapsed)
                shader.uniform("wave", wave.value)
                renderEffect = ImageFilter.makeRuntimeShader(shader, "scene", null).asComposeRenderEffect()
            }
        }
}

private const val WATER = """
uniform shader scene;
uniform float2 center;
uniform float2 extent;
uniform float2 inertia;
uniform float scale;
uniform float lift;
uniform float clock;
uniform float wave;

half4 main(float2 p) {
    float2 v = (p - center) / scale;
    float r = max(length(v), 0.01);
    float reach = length(max(center, extent - center)) / scale;
    float front = r - (reach + 65.) * wave * (1.46 - .46 * wave);
    // The untouched part of the window needs only the original texture sample.
    if ((lift < .001 || r > 300.) && (wave >= 1. || abs(front) > 240.)) return scene.eval(p);
    float2 n = v / r;
    float angle = n.x * .62 + n.y * .78;
    float soft = lift * lift;
    float velocity = dot(inertia,n);
    float stretch = 23. * (2. * velocity * velocity - dot(inertia, inertia));
    float radius = 83. + 2.6 * sin(clock * 2.8) + 2.0 * sin(clock * 2.1 + 3.0 * n.x) * n.y
                  + stretch - 11. * velocity * velocity * velocity;
    float edge = r - radius;
    float bead = (1.0 - smoothstep(-20., 0., edge)) * lift;
    float rim = exp(-abs(edge + 3.) * .26) * lift;
    float sheen = pow(max(0., -angle), 7.) + .46 * pow(max(0., angle), 12.);
    float halo = exp(-abs(edge) * .019) * soft;
    float drift = sin(0.17 * edge - clock * 4.0) * exp(-abs(edge) * .027) * lift;
    float envelope = exp(-abs(front) * .020) * (1. - smoothstep(.38, 1., wave));
    float crest = sin(front * .096) * envelope;
    float caustic = exp(-abs(front - 10.) * .20) * (1. - smoothstep(.44, 1., wave));
    float pressure = -min(r * .18, 11.) * bead + 3.2 * rim + 1.6 * drift + 7.6 * crest;
    float2 pos = clamp(p + scale * n * pressure, float2(.5), extent - .5);
    half4 color = scene.eval(pos);
    float3 violet = float3(.43,.26,.76);
    float3 gold = float3(1.,.77,.44);
    float3 tint = mix(violet, gold, smoothstep(-.38, .95, -angle));
    float fade = min(.36, .24 * rim + .19 * halo + .31 * max(-crest, 0.));
    float light = .10 * halo + .105 * bead + .54 * rim + .14 * drift +
                  (.32 + .38 * sheen) * max(crest, 0.) + .075 * envelope + .23 * caustic;
    float glint = exp(-abs(edge + 3.) * .78) * lift;
    // Grazing reflection, a moving softbox and a narrow caustic on the opposite wall.
    float2 uv = v / radius;
    float2 reflection = uv + float2(.39,.53) + .13 * inertia;
    float lens = reflection.x * .74 + reflection.y * .67;
    float streak = reflection.y * .74 - reflection.x * .67;
    float fresnel = exp(-abs(edge + 1.6) * .9) * lift;
    float highlight = exp(-lens*lens*190. - streak*streak*13.) * bead;
    float focus = exp(-abs(edge + 10.) * .39) * pow(max(0., angle), 14.) * lift;
    float gloss = (.65 * rim + .24 * glint + .11 * bead * smoothstep(.0, 55., r)) * sheen
                + .30 * crest * crest * sheen + .16 * caustic + .16 * fresnel + .40 * highlight + .52 * focus;
    float3 glow = max(float3(0.), light * tint + gloss * float3(1.,.94,.89));
    float alpha = min(1., max(max(glow.r, glow.g), glow.b) + fade);
    color.a += half((1. - color.a) * alpha);
    color.rgb = half3(min(float3(color.a), color.rgb * (1. - fade) + glow));
    return color;
}
"""
