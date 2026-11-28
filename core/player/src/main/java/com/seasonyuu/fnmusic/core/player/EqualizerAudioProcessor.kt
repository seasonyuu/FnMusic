package com.seasonyuu.fnmusic.core.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import java.nio.ByteBuffer

@androidx.annotation.OptIn(UnstableApi::class)
internal class EqualizerAudioProcessor(private val settings: () -> EqualizerSettings) : BaseAudioProcessor() {
    private var filter: PcmEqualizer? = null
    override fun onConfigure(input: AudioFormat): AudioFormat =
        if (input.encoding == C.ENCODING_PCM_16BIT) input else AudioFormat.NOT_SET

    override fun onFlush() {
        filter = if (isActive) PcmEqualizer(inputAudioFormat.sampleRate, inputAudioFormat.channelCount) else null
    }

    override fun queueInput(input: ByteBuffer) {
        // Media3 drains the pipeline by queuing its shared empty buffer.
        if (!input.hasRemaining()) return
        val engine = checkNotNull(filter)
        engine.configure(settings())
        val output = replaceOutputBuffer(input.remaining())
        if (engine.bypass) output.put(input)
        else while (input.hasRemaining()) output.putShort(engine.sample(input.short))
        output.flip()
    }
    override fun onReset() { filter = null }
}
