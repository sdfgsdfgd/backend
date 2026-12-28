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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.io.encoding.Base64
import kotlin.math.PI
import kotlin.math.exp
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
            val measured = ((10f * log10(power + 1e-9f) + 26f) / 54f).coerceIn(0f, 1f)
            bands[band] += (measured - bands[band]) * if (measured > bands[band]) .65f else .19f
            peak = maxOf(peak, bands[band])
        }
        level = peak
    }
}

internal class XVoice {
    private val device = voiceDevice()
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
            if (voice.recordingNow || voice.playing != null) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { key(voice.playing) { VoiceLight(voice) } }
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
private fun VoiceLight(voice: XVoice) {
    var time by remember { mutableFloatStateOf(0f) }
    val bands = remember { FloatArray(24) }
    LaunchedEffect(voice) {
        val start = withFrameNanos { it }
        var last = start
        var playbackOffset = 0
        val spectrum = voice.spectrum
        while (true) withFrameNanos { now ->
            if (now - last < 22_000_000L) return@withFrameNanos
            val seconds = (now - start) / 1e9f
            voice.playing?.let { samples ->
                val end = minOf(samples.size, (seconds * VOICE_BYTES_PER_SECOND).toInt() and -2)
                spectrum.feed(samples, playbackOffset, end)
                playbackOffset = end
            }
            for (i in bands.indices) bands[i] += (spectrum.bands[i] - bands[i]) * .34f
            last = now
            time = seconds
        }
    }
    Canvas(Modifier.widthIn(max = 500.dp).fillMaxWidth().height(60.dp).padding(horizontal = 12.dp)) {
        val t = time
        val w = size.width
        val h = size.height
        if (w < 4f) return@Canvas
        val horizon = h * .61f
        val energy = voice.spectrum.level
        val dusk = Color(0xFFB9C8E5)
        val sun = Color(0xFFFFDBA6)
        val rim = Brush.horizontalGradient(listOf(Color.Transparent, dusk.copy(.45f),
            Color(0xFFF5ECDA), Color(0xFFC7BFD9).copy(.55f), Color.Transparent))
        // A low pool of reflected light behind the near edge.
        val origin = Offset(w * .5f, horizon)
        drawCircle(Brush.radialGradient(listOf(sun.copy(.13f * energy), Color.Transparent), origin, h * .68f),
            h * .68f, origin)
        for (i in bands.indices) {
            val level = bands[i]
            if (level < .015f) continue
            val spread = (i - 11.5f) / 12f
            val x = w * (.5f + spread * .42f)
            val reach = h * (.12f + .45f * level)
            val tip = x + spread * w * .065f + sin(t * .8f + i) * h * .07f
            val ray = Path().apply {
                moveTo(x - w * .009f, horizon)
                lineTo(tip - w * .028f, horizon - reach)
                lineTo(tip + w * .031f, horizon - reach)
                lineTo(x + w * .005f, horizon)
                close()
            }
            drawPath(ray, Brush.verticalGradient(listOf(Color.Transparent, sun.copy(.035f),
                dusk.copy(.12f)), horizon - reach, horizon), alpha = level * level)
        }
        for (layer in -7..7) {
            val z = layer / 7f
            val path = Path()
            for (i in 0..160) {
                val x = i / 160f
                val band = x * bands.lastIndex
                val k = band.toInt()
                val amplitude = bands[k] + (bands[minOf(k + 1, bands.lastIndex)] - bands[k]) * (band - k)
                val envelope = sin(PI * x).toFloat()
                val height = (.018f + .26f * amplitude) * h * envelope
                val curl = sin(10f * x - t * 1.9f + z + sin(16f * x + .74f * t) * .78f) * .62f +
                    sin(21f * x + 2.2f * z + t * 1.2f) * .23f
                val y = horizon + height * (curl + z * .57f - .36f)
                if (i == 0) path.moveTo(0f, y) else path.lineTo(x * w, y)
            }
            drawPath(path, Color.Black, alpha = .045f, style = Stroke(12.dp.toPx()))
            drawPath(path, rim, alpha = .028f + .024f * energy, style = Stroke(7.dp.toPx()))
            drawPath(path, rim, alpha = .085f + .52f * exp(-z * z * 16f), style = Stroke(.85.dp.toPx()))
        }
    }
}
