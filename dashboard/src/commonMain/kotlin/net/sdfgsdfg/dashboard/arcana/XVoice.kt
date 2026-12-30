package net.sdfgsdfg.dashboard

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.innerShadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.asComposeShader
import androidx.compose.ui.graphics.shadow.Shadow
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.SamplingMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.io.encoding.Base64
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.log10
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonPrimitive
import net.sdfgsdfg.data.model.OpsStructuredEventDto
import net.sdfgsdfg.data.model.OpsVoiceDto
import net.sdfgsdfg.data.model.VOICE_BYTES_PER_SECOND
import net.sdfgsdfg.data.model.VOICE_CLIP_SECONDS
import net.sdfgsdfg.data.model.VOICE_PASSAGE_BYTES

internal interface VoiceDevice {
    fun record(audio: (ByteArray) -> Unit, failed: (String) -> Unit)
    fun play(pcm: ByteArray, complete: () -> Unit, failed: (String) -> Unit)
    fun stop()
}

internal expect fun voiceDevice(): VoiceDevice
internal expect fun requestVoice(request: OpsVoiceDto, complete: (OpsVoiceDto) -> Unit, failed: (String) -> Unit)

// A conservative UTF-8 ceiling also bounds unbroken strings and multi-byte text.
internal fun voicePassages(text: String): List<String> {
    val result = mutableListOf<String>()
    var remaining = text.trim()
    while (remaining.isNotEmpty()) {
        // Include the low surrogate when a non-BMP character straddles the last UTF-16 slot.
        val prefix = remaining.take(VOICE_PASSAGE_BYTES + 1).encodeToByteArray()
        var end = minOf(prefix.size, VOICE_PASSAGE_BYTES)
        while (end < prefix.size && prefix[end].toInt() and 0xc0 == 0x80) end--
        val full = prefix.decodeToString(0, end)
        val split = if (full.length == remaining.length) full.length else {
            val sentence = (full.lastIndex downTo full.length / 2).firstOrNull {
                full[it].isWhitespace() && (full[it] == '\n' || full[it - 1] in ".!?。！？")
            }
            sentence ?: full.indexOfLast(Char::isWhitespace).takeIf { it > 0 } ?: full.length
        }
        result += remaining.take(split).trim()
        remaining = remaining.drop(split).trimStart()
    }
    return result
}

// 32 ms Hann windows at 16 kHz. Each output band spans a logarithmic range of speech frequencies.
internal class SpeechSpectrum {
    private val real = FloatArray(512)
    private val imaginary = FloatArray(512)
    private val cosine = FloatArray(512) { cos(2 * PI * it / 512).toFloat() }
    private val sine = FloatArray(512) { -sin(2 * PI * it / 512).toFloat() }
    private val edges = IntArray(25) { (2.0 * 112.0.pow(it / 24.0)).roundToInt() }
    private var count = 0
    val bands = FloatArray(edges.lastIndex)
    var level by mutableFloatStateOf(0f)
        private set
    var hasSignal by mutableStateOf(false)
        private set

    fun feed(pcm: ByteArray, start: Int, end: Int) {
        for (i in start until end - 1 step 2) {
            val sample = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 255)
            real[count] = sample / 32768f * (.5f - .5f * cosine[count])
            if (++count == real.size) {
                transform()
                count = 0
            }
        }
    }

    private fun transform() {
        imaginary.fill(0f)
        var j = 0
        for (i in 1 until real.size) {
            var bit = real.size shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val swap = real[i]
                real[i] = real[j]
                real[j] = swap
            }
        }
        var half = 1
        while (half < real.size) {
            val stride = real.size / (2 * half)
            for (base in real.indices step 2 * half) {
                for (k in 0 until half) {
                    val a = base + k
                    val b = a + half
                    val c = cosine[k * stride]
                    val s = sine[k * stride]
                    val re = c * real[b] - s * imaginary[b]
                    val im = s * real[b] + c * imaginary[b]
                    real[b] = real[a] - re
                    imaginary[b] = imaginary[a] - im
                    real[a] += re
                    imaginary[a] += im
                }
            }
            half *= 2
        }
        var peak = 0f
        for (band in bands.indices) {
            var power = 0f
            for (i in edges[band] until maxOf(edges[band] + 1, edges[band + 1])) {
                power += real[i] * real[i] + imaginary[i] * imaginary[i]
            }
            val measured = ((10f * log10(power + 1e-9f) + 29f) / 59f).coerceIn(0f, 1f)
            bands[band] += (measured - bands[band]) * if (measured > bands[band]) .79f else .22f
            peak = maxOf(peak, bands[band])
        }
        if (peak > .015f) hasSignal = true
        level = peak
    }
}

internal class XVoice(private val device: VoiceDevice = voiceDevice()) {
    private val recording = ByteArray(VOICE_CLIP_SECONDS * VOICE_BYTES_PER_SECOND)
    private var size by mutableIntStateOf(0)
    private var generation = 0
    private var pending = false
    var recordingNow by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set
    var spectrum = SpeechSpectrum()
        private set
    var playing by mutableStateOf<ByteArray?>(null)
        private set
    var narrating by mutableStateOf(false)
        private set
    var fetching by mutableStateOf(false)
        private set
    private val passages = ArrayDeque<String>()
    private var prepared: ByteArray? = null
    private var lastRound = -1
    val elapsed get() = size / VOICE_BYTES_PER_SECOND
    val hasRetry get() = pending && !busy
    val active get() = recordingNow || busy

    fun cancel() {
        generation++
        device.stop()
        recordingNow = false
        busy = false
        pending = false
        recording.fill(0, 0, size)
        size = 0
        spectrum = SpeechSpectrum()
        playing = null
        narrating = false
        fetching = false
        passages.clear()
        prepared = null
        lastRound = -1
        message = ""
    }

    private fun fail(message: String) {
        device.stop()
        busy = false
        recordingNow = false
        playing = null
        this.message = message
    }

    fun record(onLimit: () -> Unit) {
        cancel()
        val token = generation
        recordingNow = true
        device.record({ pcm ->
            if (token == generation && recordingNow) {
                val count = minOf(pcm.size, recording.size - size)
                pcm.copyInto(recording, size, 0, count)
                size += count
                spectrum.feed(pcm, 0, count)
                if (size >= recording.size) onLimit()
            }
        }, { if (generation == token) fail(it) })
    }

    fun transcribe(insert: (String) -> Unit) {
        if (!recordingNow && !hasRetry) return
        recordingNow = false
        device.stop()
        if (size < 3200) return fail("Hold a little longer to dictate")
        if (!spectrum.hasSignal) {
            cancel()
            message = "No microphone signal. Check input volume and allow microphone access for ARCANA."
            return
        }
        pending = true
        busy = true
        message = "Transcribing…"
        val token = ++generation
        requestVoice(OpsVoiceDto(pcm16 = Base64.encode(recording, 0, size)), { reply ->
            if (generation == token) {
                if (reply.text.isBlank()) fail(reply.error ?: "No speech detected")
                else {
                    cancel()
                    insert(reply.text)
                }
            }
        }, { if (generation == token) fail(it) })
    }

    fun toggleNarration(current: OpsStructuredEventDto?) {
        if (narrating) return cancel()
        if (active || hasRetry) return
        message = ""
        narrating = true
        current?.let(::enqueue)
    }

    fun enqueue(response: OpsStructuredEventDto) {
        if (!narrating || response.type != "agent_response") return
        val round = response.round ?: return
        if (round <= lastRound) return
        lastRound = round
        val text = response.payload["text"] as? JsonPrimitive ?: return
        if (!text.isString || text.content.isBlank()) return
        passages.addAll(voicePassages(text.content))
        advance()
    }

    // At most one passage ahead of the speaker. Only the audible samples drive VoiceLight.
    private fun advance() {
        val token = generation
        val failed: (String) -> Unit = {
            if (token == generation) {
                cancel()
                message = it
            }
        }
        if (playing == null) prepared?.let { samples ->
            prepared = null
            spectrum = SpeechSpectrum()
            playing = samples
            device.play(samples, {
                if (token == generation) {
                    playing = null
                    advance()
                }
            }, failed)
        }
        if (fetching || prepared != null || passages.isEmpty()) return
        fetching = true
        requestVoice(OpsVoiceDto(text = passages.removeFirst()), { reply ->
            if (token == generation) {
                fetching = false
                if (reply.pcm16.isEmpty()) failed(reply.error ?: "No audio returned")
                else runCatching {
                    prepared = Base64.decode(reply.pcm16)
                    advance()
                }.onFailure { failed("Could not play the audio") }
            }
        }, failed)
    }
}

@Composable
internal fun XNarrationButton(voice: XVoice, onToggle: () -> Unit) {
    val on = voice.narrating
    val speaking = voice.playing != null
    val waiting = voice.fetching && !speaking
    val tone = if (on) Color(0xFFF2CB88) else Color(0xFF99AFBF)
    val shape = RoundedCornerShape(50)
    val status = when {
        speaking -> "Playing"
        waiting -> "Preparing speech"
        on -> "On"
        else -> "Off"
    }
    Box(
        Modifier.size(42.dp).clip(shape)
            .background(Brush.verticalGradient(listOf(
                if (on) Color(0xFF473254) else Color(0xFF0A1019),
                Color(0xFF090E16), if (on) Color(0xFF3F3024) else Color(0xFF1A2630),
            )))
            .innerShadow(shape, Shadow(6.dp, offset = DpOffset(0.dp, 2.dp), color = Color.Black, alpha = .65f))
            .border(1.dp, tone.copy(alpha = if (on) .68f else .32f), shape)
            .semantics {
                contentDescription = "Read Arcana rounds aloud"
                stateDescription = status
            }
            .toggleable(on, enabled = !voice.active && !voice.hasRetry, role = Role.Switch) { onToggle() },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(22.dp)) {
            val u = size.minDimension / 24f
            val stroke = 1.8f * u
            drawPath(Path().apply {
                moveTo(2*u, 9*u); lineTo(6*u, 9*u); lineTo(12*u, 4*u)
                lineTo(12*u, 20*u); lineTo(6*u, 15*u); lineTo(2*u, 15*u); close()
            }, tone)
            if (on) {
                val energy = if (speaking) voice.spectrum.level else 0f
                for (r in listOf(6f, 10f)) {
                    val radius = (r + energy) * u
                    drawArc(tone, -45f, 90f, false, Offset(11*u - radius, center.y - radius),
                        Size(radius * 2, radius * 2), alpha = if (r == 6f) 1f else .55f + .45f * energy,
                        style = Stroke(stroke, cap = StrokeCap.Round))
                }
            } else {
                drawLine(tone, Offset(16*u, 10*u), Offset(21*u, 15*u), stroke, StrokeCap.Round)
                drawLine(tone, Offset(16*u, 15*u), Offset(21*u, 10*u), stroke, StrokeCap.Round)
            }
        }
        if (waiting) androidx.compose.material3.CircularProgressIndicator(
            Modifier.size(38.dp), color = Color(0xFFC7AFDA), strokeWidth = 1.5.dp,
        )
    }
}

@Composable
internal fun XVoicePanel(
    voice: XVoice, enabled: Boolean, onToggle: () -> Unit, onCancel: () -> Unit,
    onAttach: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(22.dp)
    val lavender = Color(0xFFC7AFDA)
    val gold = Color(0xFFE1BF85)
    val listening = voice.recordingNow
    Box(Modifier.fillMaxWidth().padding(bottom = 10.dp), contentAlignment = Alignment.Center) {
        Row(
            Modifier.widthIn(max = 540.dp).background(Color(0x9A100D19), shape)
                .border(1.dp, lavender.copy(alpha = if (listening) .27f else .14f), shape)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onAttach != null && !voice.active && !voice.hasRetry) {
                Text("+  Attach", Modifier.clickable(role = Role.Button, onClick = onAttach).padding(10.dp),
                    color = gold, fontSize = 12.sp)
            }
            if (listening || enabled && voice.message.isBlank()) {
                Row(
                    Modifier.then(if (listening) Modifier else Modifier.clickable(role = Role.Button, onClick = onToggle))
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Canvas(Modifier.size(16.dp)) {
                        val energy = voice.spectrum.level.takeIf { listening } ?: 0f
                        for (i in 0..4) {
                            val x = size.width * (.10f + .20f * i)
                            val half = size.height * (if (listening) .075f + energy * (.35f - .10f * kotlin.math.abs(2 - i))
                                else .36f - .12f * kotlin.math.abs(2 - i))
                            drawLine(if (energy > .62f) gold else lavender, Offset(x, center.y-half),
                                Offset(x, center.y+half), 1.6.dp.toPx(), StrokeCap.Round)
                        }
                    }
                    val silent = listening && voice.elapsed >= 1 && !voice.spectrum.hasSignal
                    Text(when {
                        silent -> "No mic signal"
                        listening -> "Listening"
                        else -> "Dictate"
                    }, fontSize = 12.sp, color = if (silent) gold else Color(0xFFE6DCED))
                    val seconds = voice.elapsed
                    Text(if (listening) "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')} / ${VOICE_CLIP_SECONDS / 60}:00" else "Ctrl Space",
                        color = lavender.copy(alpha = .79f), fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                }
            } else if (voice.message.isNotBlank()) {
                Text(voice.message, Modifier.weight(1f, fill = false).padding(10.dp),
                    fontSize = 12.sp, color = lavender, maxLines = 2)
            }
            if (voice.hasRetry) Text("Retry clip", Modifier.clickable(role = Role.Button, onClick = onToggle).padding(10.dp),
                color = gold, fontSize = 12.sp)
            if (voice.active || voice.hasRetry || voice.message.isNotBlank()) {
                Text(if (voice.active || voice.hasRetry) "Cancel" else "Dismiss",
                    Modifier.clickable(role = Role.Button, onClick = onCancel).padding(10.dp),
                    color = lavender, fontSize = 12.sp)
            }
        }
    }
}

@Composable
internal fun VoiceLight(voice: XVoice, modifier: Modifier) {
    var time by remember { mutableFloatStateOf(0f) }
    val bands = remember { FloatArray(24) }
    val pixels = remember { ByteArray(24 * 20 * 4) }
    LaunchedEffect(voice) {
        val start = withFrameNanos { it }
        var last = start
        var playbackOffset = 0
        val spectrum = voice.spectrum
        while (true) withFrameNanos { now ->
            if (now - last < 15_000_000L) return@withFrameNanos
            val seconds = (now - start) / 1e9f
            voice.playing?.let { samples ->
                val end = minOf(samples.size, (seconds * VOICE_BYTES_PER_SECOND).toInt() and -2)
                spectrum.feed(samples, playbackOffset, end)
                playbackOffset = end
            }
            val ease = 1f - exp((last - now) / 75_000_000f)
            for (i in bands.indices) bands[i] += (spectrum.bands[i] - bands[i]) * ease
            // Resample the analysis at 24 Hz so the spectrum history spans the same time on fast displays.
            val slice = (seconds * 24).toInt()
            val rows = (slice - (time * 24).toInt()).coerceIn(0, 19)
            if (rows > 0) {
                pixels.copyInto(pixels, 96 * rows, 0, pixels.size - 96 * rows)
                for (row in 1 until rows) pixels.copyInto(pixels, 96 * row, 0, 96)
            }
            for (i in bands.indices) {
                val level = (bands[i] * 255).roundToInt().coerceIn(0, 255).toByte()
                pixels.fill(level, i * 4, i * 4 + 4)
            }
            last = now
            time = seconds
        }
    }
    val effect = remember { RuntimeEffect.makeForShader(VOICE_SMOKE) }
    val builder = remember(effect) { RuntimeShaderBuilder(effect) }
    val paint = remember { Paint() }
    DisposableEffect(effect) {
        onDispose { builder.close(); effect.close() }
    }
    Canvas(modifier) {
        if (minOf(size.width, size.height) < 4f) return@Canvas
        val depth = minOf(size.height, 62.dp.toPx())
        val reach = depth * 2.5f
        val image = Image.makeRaster(ImageInfo.makeN32Premul(24, 20), pixels, 96)
        val spectrum = image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, SamplingMode.LINEAR)
        builder.child("spectrum", spectrum)
        builder.uniform("halfSize", center.x, center.y)
        builder.uniform("height", depth)
        builder.uniform("time", time)
        builder.uniform("strength", bands.max())
        val shader = builder.makeShader()
        paint.shader = shader.asComposeShader()
        drawContext.canvas.drawRect(Rect(-reach, -depth * 5.5f, size.width + reach, size.height + depth * 2.25f), paint)
        paint.shader = null
        shader.close()
        spectrum.close()
        image.close()
    }
}

private const val VOICE_SMOKE = """
    uniform shader spectrum;
    uniform float2 halfSize;
    uniform float height;
    uniform float time;
    uniform float strength;

    float hash21(float2 p) {
        float3 a = fract(p.xyx * float3(.1031,.1030,.0973));
        a += dot(a, a.yzx + 33.33);
        return fract((a.x + a.y) * a.z);
    }

    float mist(float2 p) {
        float2 grid = floor(p);
        float2 u = fract(p);
        u = u*u*(3.0-2.0*u);
        return mix(mix(hash21(grid), hash21(grid+float2(1,0)), u.x),
                   mix(hash21(grid+float2(0,1)),hash21(grid+1.0), u.x), u.y);
    }

    half4 main(float2 pixel) {
        float2 p = (pixel-halfSize)/height;
        float2 h = halfSize/height;
        float2 delta = abs(p)-h+.32;
        float distance = length(max(delta,0.0)) + min(max(delta.x,delta.y),0.0)-.32;
        float upper = smoothstep(.0,.65,-p.y);
        float reach = mix(2.18,5.45,upper);
        if (distance < -.06 || distance > reach) return half4(0);
        // Perspective stretches the air above the glass while its reflection hugs the lower edge.
        float d = max(distance, 0.0) / mix(.79, 1.97, upper);
        float x = p.x/(h.x+1.4);
        float coverage = (1.0-smoothstep(.66,1.10,abs(x))) * (1.0-smoothstep(1.34,2.63,d));
        float drift = time*.28;
        float2 uv = float2(p.x*.66 + 4.0, p.y*.63 + drift * clamp(p.y*-1.9,-1.0,1.0));
        uv.x += .14*sin(uv.y*2.7 + drift + uv.x*.81);
        float2 warp = float2(mist(uv+drift*.5),mist(uv*.78 + float2(-drift,8.13)))-.5;
        uv += warp * (1.12 + .52*upper);
        uv.y += .18*sin(uv.x*3.5 + drift*1.4);
        float fog = .57*mist(uv) + .28*mist(uv*2.24+drift) + .15*mist(uv*5.2-drift);
        float f = clamp(.49 + x*.53 + warp.x*.068, 0.0,1.0);
        float loud = spectrum.eval(float2(.5+23.0*f,.5)).a;
        float air = clamp(.32*strength + .68*loud,0.0,1.0);
        float width = .24 + air * (1.12 + 1.55*upper);
        float shadow = exp(-d*(1.68-.82*air))*(.30+.37*fog);
        float wisp = 1.0 - smoothstep(.0,.22,abs(fog + .18*warp.x - .50));
        float smoke = (.7*smoothstep(.20,.75,fog) + .5*wisp) * exp(-d/width);
        float3 col = float3(.017,.009,.028);
        col += float3(.206,.067,.342) * smoke * (.15 + 1.50*air);
        float opacity = shadow + .54*smoke;
        // Time slices form overlapping ridges, each displaced by its own measured spectrum.
        float ridges = 0.0;
        float glint = 0.0;
        for (int i=0; i<7; ++i) {
            float z = float(i)/6.0;
            float fx = clamp(f + .028*warp.y + z*x*.13, .0,1.0);
            float value = spectrum.eval(float2(.5+23.0*fx, .5+max(0.0,18.0*z-fract(time*24.0)))).a;
            float crest = (.09 + 1.37*value + .26*strength) * (.49+1.02*z) * (.64 + .66*fog);
            crest *= .93 + .14*sin(uv.x*3.0 + z*3.2 + drift);
            float diff = d - crest * (.46 + .54*upper);
            float contour = exp(-abs(diff)*(27.0 - 14.0*z)) * value;
            float veil = exp(-abs(diff)*4.7)*value;
            // A dark face below each ridge and a fine, translucent highlight above it.
            col *= 1.0 - .32*veil*smoothstep(.0,.12,-diff);
            col += float3(.049,.018,.086)*veil*(.4+fog);
            ridges += contour * (1.0 - .40*z);
            glint += exp(-abs(diff)*46.0) * value * value * (1.0-z);
        }
        float azimuth = (x+warp.x*.023)/(1.0+.32*d);
        float rays = mist(float2(azimuth*86.0,drift)) * mist(float2(azimuth*21.0,drift+5.0));
        float lift = smoothstep(.28,.91,strength) * smoothstep(.14,.86,loud);
        float gold = upper * lift * (.41*rays*exp(-.68*d) + .17*glint + .073*smoke);
        gold += .06 * upper * glint * strength;
        opacity += .21*ridges + gold;
        col = mix(col, float3(.41,.207,.615), min(.68,ridges*.62));
        // A thin amber caustic on peaks. Fade the violet underneath to avoid a pink cast.
        float warmth = smoothstep(.014,.17,gold);
        col *= 1.0 - float3(.24,.12,.85)*warmth;
        col += float3(1.0,.80,.37) * gold / max(.08,opacity);
        float alpha = clamp(opacity * coverage, .0, .72);
        return half4(half3(col*alpha), half(alpha));
    }
"""
