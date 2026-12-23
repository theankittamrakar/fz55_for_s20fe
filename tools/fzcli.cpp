// Desktop front end for the look engine. See tools/render.py.
// usage: fzcli in.raw16 params.txt out.ppm [name=value ...]
#include "../app/src/main/cpp/fzengine.h"
#include <algorithm>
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
    std::vector<uint16_t> data(size_t(r.width) * r.height);
    std::ifstream in(argv[1], std::ios::binary);
    if (!in.read(reinterpret_cast<char*>(data.data()), std::streamsize(data.size() * 2))) { std::cerr << "short raw file\n"; return 1; }
    r.data = data.data();
    std::map<std::string, float*> knobs = {
        {"iso", &L.iso}, {"ev", &L.ev}, {"zoom", &L.zoom}, {"exposure", &L.exposure}, {"fov", &L.fovScale}, {"blurCentre", &L.lensBlurCentre},
        {"blurCorner", &L.lensBlurCorner}, {"fringe", &L.fringe}, {"falloff", &L.falloff},
        {"shot", &L.shotNoise100}, {"read", &L.readNoise100}, {"nr", &L.nrStrength}, {"leak", &L.nrLeak},
        {"isopow", &L.nrIsoPower}, {"specks", &L.speckPartners}, {"softness", &L.softness}, {"sharpen", &L.sharpen}, {"saturation", &L.saturation}, {"shadowCb", &L.shadowCb}, {"shadowCr", &L.shadowCr}};
    for (int i = 4; i < argc; i++) {
        const char* eq = std::strchr(argv[i], '=');
        auto k = eq ? knobs.find(std::string(argv[i], eq - argv[i])) : knobs.end();
        if (k == knobs.end()) { std::cerr << "unknown setting " << argv[i] << "\n"; return 2; }
        *k->second = std::strtof(eq + 1, nullptr);
    }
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
