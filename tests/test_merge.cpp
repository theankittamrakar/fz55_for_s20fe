// Checks burst merging on a made-up scene with known hand shake, noise and one moving object.
// g++ -std=c++17 -O2 -pthread tests/test_merge.cpp app/src/main/cpp/merge.cpp -o /tmp/test_merge && /tmp/test_merge
#include "../app/src/main/cpp/merge.h"
#include <cmath>
#include <cstdio>
#include <random>

int main() {
    const int W = 1024, H = 768, N = 8, STRIDE = W + 16;  // rows are padded, as on the phone
    const float S = 2e-3f, O = 2e-5f, range = 959;
    auto scene = [](float x, float y) {  // soft texture with enough detail to line up
        return .10f + .04f * std::sin(x * .061f) * std::cos(y * .047f) + .03f * std::sin((x + 2 * y) * .023f);
    };
    std::mt19937 rng(5);
    std::normal_distribution<float> gauss;
    std::vector<std::vector<uint16_t>> frames(N, std::vector<uint16_t>(size_t(STRIDE) * H));
    fz::Burst b;
    b.width = W; b.height = H; b.stride = STRIDE; b.noiseS = S; b.noiseO = O;
    const auto square = [](int f) { return 300 + 40 * f; };  // moves 40 px every frame
    for (int f = 0; f < N; f++) {
        const int dx = 6 * f - 20, dy = 14 - 4 * f;
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            float v = scene(x + dx, y + dy);
            if (x >= square(f) && x < square(f) + 80 && y >= 300 && y < 380) v = .6f;
            v += std::sqrt(S * v + O) * gauss(rng);
            frames[f][size_t(y) * STRIDE + x] = uint16_t(std::min(1023.f, std::max(0.f, v * range + 64 + .5f)));
        }
        b.frames.push_back(frames[f].data());
    }
    std::vector<uint16_t> out(size_t(W) * H);
    const fz::Merged m = fz::merge(b, out.data());

    const int r = m.reference, dx = 6 * r - 20, dy = 14 - 4 * r;
    double before = 0, after = 0, ghost = 0; int n = 0, g = 0;
    for (int y = 40; y < H - 40; y++) for (int x = 40; x < W - 40; x++) {
        const bool path = y >= 290 && y < 390 && x > 250 && x < 700;
        const bool object = x >= square(r) && x < square(r) + 80 && y >= 300 && y < 380;
        const double want = object ? .6 : scene(x + dx, y + dy);
        const double got = (out[size_t(y) * W + x] / 16. - 64) / range;
        if (path) { ghost += got - want; g++; if (std::fabs(got - want) > .25) { std::printf("FAIL ghost at %d,%d\n", x, y); return 1; } continue; }
        const double one = (frames[r][size_t(y) * STRIDE + x] - 64) / range;
        before += (one - want) * (one - want); after += (got - want) * (got - want); n++;
    }
    const double gain = std::sqrt(before / after);
    std::printf("reference %d, %.1f frames agreed, noise %.2fx lower, moving area off by %.4f\n", r, m.frames, gain, ghost / g);
    // Eight frames can at best lower noise 2.83x.
    // Long exposure: the average of known frames, including the padded rows.
    std::vector<uint32_t> total(size_t(W) * H);
    for (const auto& f : frames) fz::addFrame(f.data(), W, H, STRIDE, total.data());
    std::vector<uint16_t> mean(size_t(W) * H);
    fz::average(total.data(), W, H, N, mean.data());
    bool exact = true;
    for (size_t i = 0; i < mean.size(); i += 977) {
        unsigned s = 0;
        for (const auto& f : frames) s += f[i / W * STRIDE + i % W];
        exact = exact && std::abs(mean[i] - double(s) * fz::kLongScale / N) <= .51;
    }
    std::puts(exact ? "long exposure ok" : "FAIL long exposure");
    const bool ok = exact && gain > 2.4 && m.frames > 6 && std::fabs(ghost / g) < .01;
    std::puts(ok ? "ok" : "FAIL");
    return !ok;
}
