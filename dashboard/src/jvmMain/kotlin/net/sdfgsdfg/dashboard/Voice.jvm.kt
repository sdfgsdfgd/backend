package net.sdfgsdfg.dashboard

import java.awt.EventQueue
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine
import kotlin.concurrent.thread

internal actual fun voiceDevice(): VoiceDevice = object : VoiceDevice {
    private val format = AudioFormat(16000f, 16, 1, true, false)
    @Volatile private var current: DataLine? = null
    @Volatile private var generation = 0

    override fun record(audio: (ByteArray) -> Unit, failed: (String) -> Unit) {
        val token = ++generation
        thread(isDaemon = true, name = "arcana-microphone") {
            try {
                val mic = AudioSystem.getTargetDataLine(format)
                mic.use {
                    mic.open(format)
                    current = mic
                    if (generation != token) return@thread
                    mic.start()
                    val block = ByteArray(1280)
                    while (generation == token) {
                        val count = mic.read(block, 0, block.size)
                        if (count <= 0) break
                        val samples = block.copyOf(count)
                        EventQueue.invokeLater { if (generation == token) audio(samples) }
                    }
                }
                EventQueue.invokeLater { if (generation == token) failed("Microphone disconnected") }
            } catch (_: Exception) {
                EventQueue.invokeLater {
                    if (generation == token) failed("Microphone unavailable. Check the input device and microphone permission.")
                }
            }
        }
    }

    override fun play(pcm: ByteArray, complete: () -> Unit, failed: (String) -> Unit) {
        val token = ++generation
        thread(isDaemon = true, name = "arcana-playback") {
            try {
                val speaker = AudioSystem.getSourceDataLine(format)
                speaker.use {
                    speaker.open(format)
                    current = speaker
                    if (generation != token) return@thread
                    speaker.start()
                    speaker.write(pcm, 0, pcm.size)
                    speaker.drain()
                }
                EventQueue.invokeLater { if (generation == token) complete() }
            } catch (_: Exception) {
                EventQueue.invokeLater { if (generation == token) failed("Audio output unavailable") }
            }
        }
    }

    override fun stop() {
        generation++
        val line = current
        current = null
        if (line != null) thread(isDaemon = true, name = "arcana-audio-stop") {
            line.stop()
            line.flush()
            line.close()
        }
    }
}
