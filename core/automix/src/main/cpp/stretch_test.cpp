#include "stretch_stream.h"
#include <cassert>
#include <cmath>
#include <iostream>

int main() {
    for (double rate : {.92, 1.0, 1.08}) {
        constexpr int sampleRate = 44100, frames = sampleRate * 3;
        StretchStream s(2, sampleRate);
        std::vector<float> source(frames * 2);
        for (int f = 0; f < frames; ++f)
            source[2*f] = source[2*f+1] = .2f * std::sin(2 * 3.141592653589793 * 440 * f / sampleRate);
        const int lookahead = s.inputLatency();
        s.prime(source.data(), lookahead, rate);
        std::vector<float> all;
        int processed = 0, produced = 0;
        for (int at = lookahead; at < frames + lookahead;) {
            const int n = std::min(1024, frames + lookahead - at);
            std::vector<float> input(n*2, 0);
            for (int f = 0; f < n && at+f < frames; ++f) for (int c = 0; c < 2; ++c) input[f*2+c] = source[(at+f)*2+c];
            processed += n;
            int target = std::lround(processed / rate);
            std::vector<float> output((target - produced)*2);
            s.render(input.data(), n, output.data(), target - produced);
            all.insert(all.end(), output.begin(), output.end());
            produced = target; at += n;
        }
        std::vector<float> tail(s.outputLatency()*2);
        s.render(nullptr, 0, tail.data(), s.outputLatency(), true);
        all.insert(all.end(), tail.begin(), tail.end());
        const int first = s.outputLatency(), wanted = std::lround(frames / rate);
        assert(int(all.size()/2) == wanted + first);
        int crossings = 0; double energy = 0;
        for (int f = first + sampleRate/2; f < first + wanted - sampleRate/2; ++f) {
            assert(std::isfinite(all[f*2]));
            assert(std::abs(all[f*2] - all[f*2+1]) < 1e-4);
            energy += all[f*2]*all[f*2];
            if (all[(f-1)*2] <= 0 && all[f*2] > 0) ++crossings;
        }
        const double frequency = crossings * double(sampleRate) / (wanted - sampleRate);
        assert(std::abs(frequency - 440) < 2);
        assert(energy / (wanted - sampleRate) > .01);
        std::cout << rate << ": " << wanted << " frames, " << frequency << " Hz\n";
    }
}
