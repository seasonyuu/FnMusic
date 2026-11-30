package com.seasonyuu.fnmusic.core.player

import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import java.nio.ByteBuffer

/** Decode-only sink: no platform audio objects, audio focus, volume, or output lifecycle. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class DecodeAudioSink(val pcm: PcmDecodeBuffer) : AudioSink {
    private var floating = false
    private var streamOffsetUs = 0L
    override fun setListener(listener: AudioSink.Listener) {}
    override fun supportsFormat(format: Format) = format.sampleMimeType == MimeTypes.AUDIO_RAW &&
        format.channelCount in 1..2 && format.pcmEncoding in setOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_FLOAT)
    override fun getFormatSupport(format: Format) = if (supportsFormat(format))
        AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY else AudioSink.SINK_FORMAT_UNSUPPORTED
    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        if (!supportsFormat(inputFormat) || inputFormat.sampleRate <= 0)
            throw AudioSink.ConfigurationException("Decode slot requires mono/stereo PCM", inputFormat)
        floating = inputFormat.pcmEncoding == C.ENCODING_PCM_FLOAT
        pcm.configure(inputFormat.sampleRate, inputFormat.channelCount)
    }
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int) =
        pcm.write(buffer, presentationTimeUs - streamOffsetUs, floating)
    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) { streamOffsetUs = outputStreamOffsetUs }
    override fun getCurrentPositionUs(sourceEnded: Boolean) = pcm.positionUs()?.plus(streamOffsetUs) ?: AudioSink.CURRENT_POSITION_NOT_SET
    override fun playToEndOfStream() = pcm.markEnded()
    override fun hasPendingData() = pcm.availableFrames() > 0
    override fun isEnded() = pcm.isDrained()
    override fun flush() = pcm.flush()
    override fun reset() = flush()
    override fun release() = flush()
    override fun play() {}
    override fun pause() {}
    override fun handleDiscontinuity() {}
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        require(playbackParameters == PlaybackParameters.DEFAULT)
    }
    override fun getPlaybackParameters() = PlaybackParameters.DEFAULT
    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {}
    override fun getSkipSilenceEnabled() = false
    override fun setAudioAttributes(audioAttributes: AudioAttributes) {}
    override fun getAudioAttributes() = AudioAttributes.DEFAULT
    override fun setAudioSessionId(audioSessionId: Int) {}
    override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {}
    override fun getAudioTrackBufferSizeUs() = C.TIME_UNSET
    override fun enableTunnelingV21() = error("Decode slots cannot tunnel encoded audio")
    override fun disableTunneling() {}
    override fun setVolume(volume: Float) {}
}
