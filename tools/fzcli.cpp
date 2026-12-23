// Desktop front end for the look engine. See tools/render.py.
// A RAW file holding several frames in a row is treated as a burst and merged first.
// usage: fzcli in.raw16 params.txt out.ppm [name=value ...]
#include "../app/src/main/cpp/fzengine.h"
#include "../app/src/main/cpp/merge.h"
#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <map>
#include <string>
#include <vector>

int main(int argc, char** argv) {
    if (argc < 4) { std::cerr << "usage: fzcli in.raw16 params.txt out.ppm [name=value ...]\n"; return 2; }
    fz::Raw r; fz::Look L;
    std::ifstream params(argv[2]);
    params >> r.width >> r.height;
    for (int& c : r.cfa) params >> c;
    params >> r.black >> r.white;
    for (float& g : r.wb) params >> g;
    for (float& m : r.camToSrgb) params >> m;
    params >> r.noiseS >> r.noiseO >> L.iso;
    if (!params) { std::cerr << "bad params file\n"; return 1; }
    const size_t frame = size_t(r.width) * r.height;
    std::ifstream in(argv[1], std::ios::binary | std::ios::ate);
    const size_t frames = size_t(in.tellg()) / 2 / frame;
    if (!frames) { std::cerr << "short raw file\n"; return 1; }
    std::vector<uint16_t> data(frame * frames);
    in.seekg(0);
    in.read(reinterpret_cast<char*>(data.data()), std::streamsize(data.size() * 2));
    if (frames > 1) {
        fz::Burst b;
        b.width = b.stride = r.width; b.height = r.height;
        b.black = r.black; b.white = r.white; b.noiseS = r.noiseS; b.noiseO = r.noiseO;
        for (size_t i = 0; i < frames; i++) b.frames.push_back(&data[i * frame]);
        std::vector<uint16_t> merged(frame);
        const auto start = std::chrono::steady_clock::now();
        const fz::Merged m = fz::merge(b, merged.data());
        std::fprintf(stderr, "merged %zu frames, reference %d, %.1f agreed, %.2fs\n", frames, m.reference, m.frames,
                     std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count());
        data.swap(merged);
        r.black *= fz::kMergedScale; r.white *= fz::kMergedScale;
        r.noiseS /= m.frames; r.noiseO /= m.frames;
    }
    r.data = data.data();
    float mySoftness = 1, myGrain = 1, myColour = 1, myContrast = 1;
    std::map<std::string, float*> knobs = {
        {"mySoftness", &mySoftness}, {"myGrain", &myGrain}, {"myColour", &myColour}, {"myContrast", &myContrast},
        {"iso", &L.iso}, {"ev", &L.ev}, {"target", &L.target}, {"local", &L.localTone}, {"contrast", &L.contrast}, {"maxBlack", &L.maxBlack}, {"exposure", &L.exposure}, {"view", &L.view}, {"blurCentre", &L.lensBlurCentre},
        {"blurCorner", &L.lensBlurCorner}, {"fringe", &L.fringe}, {"falloff", &L.falloff},
        {"shot", &L.shotNoise100}, {"read", &L.readNoise100}, {"nr", &L.nrStrength}, {"leak", &L.nrLeak},
        {"isopow", &L.nrIsoPower}, {"specks", &L.speckPartners}, {"softness", &L.softness}, {"sharpen", &L.sharpen}, {"saturation", &L.saturation}, {"shadowCb", &L.shadowCb}, {"shadowCr", &L.shadowCr}};
    for (int i = 4; i < argc; i++) {
        const char* eq = std::strchr(argv[i], '=');
        auto k = eq ? knobs.find(std::string(argv[i], eq - argv[i])) : knobs.end();
        if (k == knobs.end()) { std::cerr << "unknown setting " << argv[i] << "\n"; return 2; }
        *k->second = std::strtof(eq + 1, nullptr);
    }
    fz::applyTaste(L, mySoftness, myGrain, myColour, myContrast);
    const size_t n = size_t(L.outWidth) * L.outHeight;
    std::vector<uint8_t> yuv(n * 2), out(n * 3);
    fz::render(r, L, yuv.data());
    for (size_t i = 0; i < n; i++) {
        const uint8_t* pair = &yuv[(i & ~size_t(1)) * 2];
        const float y = yuv[i * 2], cb = pair[1] - 128.f, cr = pair[3] - 128.f;
        const float rgb[3] = {y + 1.402f * cr, y - .344f * cb - .714f * cr, y + 1.772f * cb};
        for (int c = 0; c < 3; c++) out[i * 3 + c] = uint8_t(std::min(255.f, std::max(0.f, rgb[c] + .5f)));
    }
    FILE* f = std::fopen(argv[3], "wb");
    if (!f) { std::cerr << "cannot write " << argv[3] << "\n"; return 1; }
    std::fprintf(f, "P6\n%d %d\n255\n", L.outWidth, L.outHeight);
    std::fwrite(out.data(), 1, out.size(), f);
    return std::fclose(f);
}
