@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package net.sdfgsdfg.dashboard

import kotlin.io.encoding.Base64
import kotlin.js.JsAny

private external interface VoiceStream : JsAny {
    fun stop()
}

private fun startStream(
    playback: String?, receive: (String) -> Unit, complete: () -> Unit, failed: (String) -> Unit,
): VoiceStream = js("""
    (() => {
        const ctx = new AudioContext({sampleRate:16000});
        let stream, source, processor, cancelled = false;
        function stop() {
            if (cancelled) return;
            cancelled = true;
            if (stream) stream.getTracks().forEach(t => t.stop());
            if (source) source.disconnect();
            if (processor) processor.disconnect();
            ctx.close();
        }
        async function start() {
            await ctx.resume();
            if (cancelled) return;
            if (playback) {
                const bytes = atob(playback);
                const buf = ctx.createBuffer(1, bytes.length / 2, 16000);
                const channel = buf.getChannelData(0);
                for (let i=0; i<channel.length; ++i) {
                    const word = bytes.charCodeAt(2*i) | bytes.charCodeAt(2*i+1)<<8;
                    channel[i] = (word<<16>>16) / 32768;
                }
                source = ctx.createBufferSource();
                source.buffer = buf;
                source.connect(ctx.destination);
                source.onended = () => { if (!cancelled) { stop(); complete(); } };
                source.start();
                return;
            }
            stream = await navigator.mediaDevices.getUserMedia({audio:true});
            if (cancelled) { stream.getTracks().forEach(t => t.stop()); return; }
            source = ctx.createMediaStreamSource(stream);
            processor = ctx.createScriptProcessor(1024, 1, 1);
            processor.onaudioprocess = event => {
                if (cancelled) return;
                const input = event.inputBuffer.getChannelData(0);
                let bytes = '';
                for (const value of input) {
                    const word = Math.max(-32768,Math.min(32767,Math.round(value*32768)));
                    bytes += String.fromCharCode(word & 255,(word>>8) & 255);
                }
                receive(btoa(bytes));
            };
            source.connect(processor);
            processor.connect(ctx.destination);
        }
        start().catch(() => { if (!cancelled) { stop(); failed("Voice unavailable. Check microphone and playback permissions."); } });
        return {stop};
    })()
""")

internal actual fun voiceDevice(): VoiceDevice = object : VoiceDevice {
    private var stream: VoiceStream? = null
    override fun record(audio: (ByteArray) -> Unit, failed: (String) -> Unit) {
        stream = startStream(null, { audio(Base64.decode(it)) }, {}, failed)
    }
    override fun play(pcm: ByteArray, complete: () -> Unit, failed: (String) -> Unit) {
        stream = startStream(Base64.encode(pcm), {}, complete, failed)
    }
    override fun stop() {
        stream?.stop()
        stream = null
    }
}
