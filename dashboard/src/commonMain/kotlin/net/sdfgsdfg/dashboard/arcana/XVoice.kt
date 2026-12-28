package net.sdfgsdfg.dashboard

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.asComposeShader
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.SamplingMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.io.encoding.Base64
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.log10
import kotlin.math.roundToInt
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
        val prefix = remaining.take(VOICE_PASSAGE_BYTES).encodeToByteArray()
        var end = minOf(prefix.size, VOICE_PASSAGE_BYTES)
        while (end < prefix.size && prefix[end].toInt() and 0xc0 == 0x80) end--
        val full = prefix.decodeToString(0, end)
        val split = if (full.length == remaining.length) full.length
            else full.indexOfLast(Char::isWhitespace).takeIf { it > 0 } ?: full.length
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

    fun speak(text: String) {
        cancel()
        val token = generation
        val passages = voicePassages(text)
        fun read(index: Int) {
            if (token != generation) return
            if (index == passages.size) return cancel()
            busy = true
            message = "Read aloud · ${index + 1}/${passages.size}"
            val failed: (String) -> Unit = { if (token == generation) fail(it) }
            requestVoice(OpsVoiceDto(text = passages[index]), { reply ->
                if (token == generation) {
                    if (reply.pcm16.isEmpty()) fail(reply.error ?: "No audio returned")
                    else runCatching {
                        val samples = Base64.decode(reply.pcm16)
                        spectrum = SpeechSpectrum()
                        playing = samples
                        device.play(samples, { playing = null; read(index + 1) }, failed)
                    }.onFailure { fail("Could not play the audio") }
                }
            }, failed)
        }
        read(0)
    }
}

@Composable
internal fun XVoicePanel(
    voice: XVoice, speak: String, enabled: Boolean, onToggle: () -> Unit, onCancel: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().background(Color(0x9910121E), RoundedCornerShape(17.dp)).padding(horizontal = 10.dp),
    ) {

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (voice.recordingNow) {
                Text("Listening · ${voice.elapsed}s / ${VOICE_CLIP_SECONDS}s", color = Color(0xFFE5EAF4), fontSize = 12.sp)

            } else if (voice.message.isNotEmpty()) {
                Text(voice.message, Modifier.weight(1f), fontSize = 12.sp, color = Color(0xFFE1CFFF), maxLines = 2)
            }
            if (!voice.busy) {
                TextButton(onClick = onToggle, enabled = enabled || voice.recordingNow || voice.hasRetry) {
                    Text(when {
                        voice.recordingNow -> "Transcribe"
                        voice.hasRetry -> "Retry clip"
                        else -> "Dictate"
                    }, color = Color(0xFF94F0DE))
                }
            }
            if (!voice.active && !voice.hasRetry && speak.isNotBlank()) {
                TextButton(onClick = { voice.speak(speak) }) { Text("Read aloud", color = Color(0xFFF7D494)) }
            }
            if (voice.active || voice.hasRetry) {
                TextButton(onClick = onCancel) { Text("Cancel", color = Color(0xFFFFADBF)) }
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
            for (i in bands.indices) bands[i] += (spectrum.bands[i] - bands[i]) * .34f
            // Resample the analysis at 24 Hz so the spectrum history spans the same time on fast displays.
            val slice = (seconds * 24).toInt()
            if (slice != (time * 24).toInt()) pixels.copyInto(pixels, 96, 0, pixels.size - 96)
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
        val reach = depth * 3f
        val image = Image.makeRaster(ImageInfo.makeN32Premul(24, 20), pixels, 96)
        val spectrum = image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, SamplingMode.LINEAR)
        builder.child("spectrum", spectrum)
        builder.uniform("halfSize", center.x, center.y)
        builder.uniform("height", depth)
        builder.uniform("time", time)
        builder.uniform("strength", bands.max())
        val shader = builder.makeShader()
        paint.shader = shader.asComposeShader()
        drawContext.canvas.drawRect(Rect(-reach, -reach, size.width + reach, size.height + reach), paint)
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
        if (distance < -.06 || distance > 2.98) return half4(0);
        float d = max(distance, 0.0);
        float x = p.x/(h.x+1.4);
        float coverage = (1.0-smoothstep(.68,1.12,abs(x))) * (1.0-smoothstep(1.12,2.95,d));
        float upper = p.y < 0.0 ? 1.0 : .0;
        float drift = time*.28;
        float2 uv = float2(p.x*.63 + 4.0, p.y*.89 - drift * clamp(p.y*1.9,-1.0,1.0));
        float2 warp = float2(mist(uv+drift*.5),mist(uv*.78 + float2(-drift,8.13)))-.5;
        uv += warp*1.47;
        float fog = .57*mist(uv) + .28*mist(uv*2.24+drift) + .15*mist(uv*5.2-drift);
        float f = clamp(.49 + x*.51 + warp.x*.08, 0.0,1.0);
        float loud = spectrum.eval(float2(.5+23.0*f,.5)).a;
        float air = clamp(.32*strength + .68*loud,0.0,1.0);
        float width = .26 + air * (1.1 + .8*upper);
        float shadow = exp(-d*(1.7-.52*air))*(.27+.35*fog);
        float wisp = 1.0 - smoothstep(.0,.22,abs(fog + .18*warp.x - .50));
        float smoke = (.7*smoothstep(.20,.75,fog) + .5*wisp) * exp(-d/width);
        float3 col = float3(.017,.009,.028);
        col += float3(.14,.028,.235) * smoke * (.22 + 1.18*air);
        float opacity = shadow + .42*smoke;
        // Time slices form overlapping ridges, each displaced by its own measured spectrum.
        float ridges = 0.0;
        float glint = 0.0;
        for (int i=0; i<7; ++i) {
            float z = float(i)/6.0;
            float fx = clamp(f + .04*warp.y + z*x*.14, .0,1.0);
            float value = spectrum.eval(float2(.5+23.0*fx, .5+18.0*z)).a;
            float crest = (.065 + .78*value + .21*strength) * (.48+.9*z) * (.30 + 1.22*fog);
            float diff = d - crest * (.65 + .35*upper);
            float contour = exp(-abs(diff)*(27.0 - 14.0*z)) * value;
            // A dark face below each ridge and a fine, translucent highlight above it.
            col *= 1.0 - .28*contour*smoothstep(.0,.04,-diff);
            ridges += contour * (.9 - .48*z);
            glint += exp(-abs(diff)*46.0) * value * value * (1.0-z);
        }
        float rays = mist(float2((x+warp.x*.026)/(1.0+.32*d)*93.0,drift))-.35;
        float lift = smoothstep(.28,.91,strength) * smoothstep(.14,.86,loud);
        float gold = upper * lift * (.15*max(0.0,rays)*exp(-.94*d) + .12*glint + .063*smoke);
        gold += .038 * upper * glint * strength;
        opacity += .11*ridges + gold;
        col = mix(col, float3(.36,.17,.49), min(.58,ridges*.42));
        // A thin amber caustic on peaks. Fade the violet underneath to avoid a pink cast.
        float warmth = smoothstep(.012,.155,gold);
        col *= 1.0 - float3(.24,.12,.85)*warmth;
        col += float3(1.0,.78,.28) * gold / max(.08,opacity);
        float alpha = clamp(opacity * coverage, .0, .72);
        return half4(half3(col*alpha), half(alpha));
    }
"""
