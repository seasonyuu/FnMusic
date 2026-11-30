#pragma once
#include "signalsmith-stretch.h"
#include <stdexcept>
#include <vector>

// Finite, planar internal buffers. The Java worker owns lifetime and checks cancellation per block.
class StretchStream {
public:
    const int channels;
    signalsmith::stretch::SignalsmithStretch<float> engine{0};
    std::vector<std::vector<float>> input, output;
    explicit StretchStream(int channels, int rate) : channels(channels), input(channels), output(channels) {
        if ((channels != 2 && channels != 8) || rate < 8000 || rate > 192000) throw std::invalid_argument("stretch format");
        engine.presetDefault(channels, rate);
    }
    int inputLatency() const { return engine.inputLatency(); }
    int outputLatency() const { return engine.outputLatency(); }
    void deinterleave(const float *data, int frames) {
        for (int c = 0; c < channels; ++c) {
            input[c].resize(frames);
            for (int f = 0; f < frames; ++f) input[c][f] = data[f * channels + c];
        }
    }
    void prime(const float *data, int frames, double rate) {
        if (!std::isfinite(rate) || rate < .92 || rate > 1.08) throw std::invalid_argument("stretch rate");
        deinterleave(data, frames);
        engine.seek(input, frames, rate);
    }
    void render(const float *data, int inFrames, float *destination, int outFrames, bool flush = false) {
        for (auto &channel : output) channel.resize(outFrames);
        if (flush) engine.flush(output, outFrames);
        else {
            deinterleave(data, inFrames);
            engine.process(input, inFrames, output, outFrames);
        }
        for (int c = 0; c < channels; ++c)
            for (int f = 0; f < outFrames; ++f) destination[f * channels + c] = output[c][f];
    }
};
