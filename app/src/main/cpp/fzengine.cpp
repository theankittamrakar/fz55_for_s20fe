#include "fzengine.h"

#include <algorithm>
#include <cmath>
#include <functional>
#include <thread>
#include <vector>

namespace fz {
namespace {

using Plane = std::vector<float>;

void parallelRows(int rows, const std::function<void(int, int)>& work) {
    const int n = std::max(1u, std::min(8u, std::thread::hardware_concurrency()));
    std::vector<std::thread> pool;
    for (int t = 0; t < n; t++)
        pool.emplace_back(work, int(int64_t(rows) * t / n), int(int64_t(rows) * (t + 1) / n));
    for (auto& t : pool) t.join();
}

inline float clamp01(float v) { return std::min(1.f, std::max(0.f, v)); }
// Mirror without repeating the edge, which keeps the CFA phase intact.
inline int mirror(int i, int n) { return i < 0 ? -i : i >= n ? 2 * n - 2 - i : i; }

struct Rng {
    uint32_t s;
    explicit Rng(uint32_t seed) : s(seed * 2654435761u ^ 0x9E3779B9u) { if (!s) s = 1; next(); next(); }
    uint32_t next() { s ^= s << 13; s ^= s >> 17; s ^= s << 5; return s; }
    float uniform() { return (next() >> 8) * (1.f / 16777216.f); }
    float gauss() {
        return std::sqrt(-2.f * std::log(uniform() + 1e-7f)) * std::cos(6.2831853f * uniform());
    }
};

// Malvar-He-Cutler demosaic.
void demosaic(const Plane& m, int w, int h, const int cfa[4], Plane out[3]) {
    for (int c = 0; c < 3; c++) out[c].resize(size_t(w) * h);
    parallelRows(h, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) for (int x = 0; x < w; x++) {
            auto p = [&](int dy, int dx) { return m[size_t(mirror(y + dy, h)) * w + mirror(x + dx, w)]; };
            const int own = cfa[(y & 1) * 2 + (x & 1)];
            const float c = p(0, 0);
            const float h2 = p(0, -2) + p(0, 2), v2 = p(-2, 0) + p(2, 0);
            const size_t i = size_t(y) * w + x;
            if (own == 1) {
                const float diag = p(-1, -1) + p(-1, 1) + p(1, -1) + p(1, 1);
                const float hor = (5 * c + 4 * (p(0, -1) + p(0, 1)) - diag - h2 + .5f * v2) / 8;
                const float ver = (5 * c + 4 * (p(-1, 0) + p(1, 0)) - diag - v2 + .5f * h2) / 8;
                const int rowColour = cfa[(y & 1) * 2 + ((x + 1) & 1)];
                out[1][i] = c;
                out[rowColour][i] = hor;
                out[2 - rowColour][i] = ver;
            } else {
                const float cross = p(0, -1) + p(0, 1) + p(-1, 0) + p(1, 0);
                const float diag = p(-1, -1) + p(-1, 1) + p(1, -1) + p(1, 1);
                out[own][i] = c;
                out[1][i] = (4 * c + 2 * cross - h2 - v2) / 8;
                out[2 - own][i] = (6 * c + 2 * diag - 1.5f * (h2 + v2)) / 8;
            }
        }
    });
}

Plane normalise(const Raw& r) {
    Plane m(size_t(r.width) * r.height);
    parallelRows(r.height, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) for (int x = 0; x < r.width; x++) {
            const int c = r.cfa[(y & 1) * 2 + (x & 1)];
            const float v = (r.data[size_t(y) * r.width + x] - r.black) / (r.white - r.black);
            // Clip after white balance so blown areas are neutral, not magenta.
            m[size_t(y) * r.width + x] = std::min(1.f, v * r.wb[c]);
        }
    });
    return m;
}

float sampleCubic(const Plane& p, int w, int h, float x, float y) {
    const int ix = int(std::floor(x)), iy = int(std::floor(y));
    float wx[4], wy[4];
    auto weights = [](float t, float* o) {
        o[0] = ((-.5f * t + 1) * t - .5f) * t;
        o[1] = (1.5f * t - 2.5f) * t * t + 1;
        o[2] = ((-1.5f * t + 2) * t + .5f) * t;
        o[3] = (.5f * t - .5f) * t * t;
    };
    weights(x - ix, wx); weights(y - iy, wy);
    float s = 0;
    for (int j = 0; j < 4; j++) {
        const float* row = &p[size_t(mirror(iy + j - 1, h)) * w];
        float t = 0;
        for (int i = 0; i < 4; i++) t += wx[i] * row[mirror(ix + i - 1, w)];
        s += wy[j] * t;
    }
    return s;
}

// Separable gaussian whose width grows from centre to corner.
void lensBlur(Plane& p, int w, int h, float centre, float corner) {
    constexpr int R = 6, BINS = 64;
    float table[BINS + 1][R + 1];
    for (int b = 0; b <= BINS; b++) {
        const float sigma = centre + (corner - centre) * b / BINS;
        float norm = 0;
        for (int d = 0; d <= R; d++) {
            table[b][d] = std::exp(-.5f * d * d / (sigma * sigma));
            norm += d ? 2 * table[b][d] : table[b][d];
        }
        for (float& t : table[b]) t /= norm;
    }
    Plane tmp(p.size());
    auto pass = [&](const Plane& in, Plane& out, bool horizontal) {
        parallelRows(h, [&](int y0, int y1) {
            std::vector<float> pad(w + 2 * R);
            for (int y = y0; y < y1; y++) {
                const float dy = 2.f * y / h - 1;
                const float* rows[2 * R + 1];
                for (int d = -R; d <= R; d++) rows[d + R] = &in[size_t(mirror(y + d, h)) * w];
                if (horizontal) for (int x = -R; x < w + R; x++) pad[x + R] = rows[R][mirror(x, w)];
                float* o = &out[size_t(y) * w];
                for (int x = 0; x < w; x++) {
                    const float dx = 2.f * x / w - 1;
                    const float* t = table[int((dx * dx + dy * dy) * .5f * BINS)];
                    float sum = 0;
                    if (horizontal) {
                        const float* q = &pad[x + R];
                        sum = q[0] * t[0];
                        for (int d = 1; d <= R; d++) sum += t[d] * (q[-d] + q[d]);
                    } else {
                        sum = rows[R][x] * t[0];
                        for (int d = 1; d <= R; d++) sum += t[d] * (rows[R - d][x] + rows[R + d][x]);
                    }
                    o[x] = sum;
                }
            }
        });
    };
    pass(p, tmp, true);
    pass(tmp, p, false);
}

// Contrasty compact-camera curve on linear light: deep blacks, quick highlight clip.
float tone(float x) {
    x = std::max(0.f, x - .0025f);
    const float g = x <= .0031308f ? 12.92f * x : 1.055f * std::pow(x, 1 / 2.4f) - .055f;
    const float v = clamp01(g);
    const float s = v * v * (3 - 2 * v);
    return clamp01((v * .62f + s * .38f) * 1.03f);
}

float autoExposure(const Plane rgb[3], const float* m) {
    // Log-average brightness, centre weighted at source resolution by simple striding.
    double sum = 0; size_t n = 0;
    for (size_t i = 0; i < rgb[0].size(); i += 97) {
        const float y = .2126f * (m[0] * rgb[0][i] + m[1] * rgb[1][i] + m[2] * rgb[2][i]) +
                        .7152f * (m[3] * rgb[0][i] + m[4] * rgb[1][i] + m[5] * rgb[2][i]) +
                        .0722f * (m[6] * rgb[0][i] + m[7] * rgb[1][i] + m[8] * rgb[2][i]);
        sum += std::log(std::max(y, 0.f) + .002f); n++;
    }
    const float mean = float(std::exp(sum / std::max<size_t>(n, 1)));
    return std::min(8.f, std::max(.5f, .16f / mean));
}

}  // namespace

void render(const Raw& raw, const Look& L, uint8_t* out) {
    const int W = L.outWidth, H = L.outHeight;
    const size_t N = size_t(W) * H;
    const float* M = raw.camToSrgb;

    // --- Phone RAW to clean linear light ---
    Plane src[3];
    { Plane m = normalise(raw); demosaic(m, raw.width, raw.height, raw.cfa, src); }
    const float gain = (L.exposure > 0 ? L.exposure : autoExposure(src, M)) * std::exp2(L.ev);

    // --- FZ55 lens ---
    Plane img[3];
    const float view = L.fovScale / std::max(1.f, L.zoom);
    const float sx = raw.width * view / W, sy = raw.height * view / H;
    const float scale = std::min(sx, sy);
    for (int c = 0; c < 3; c++) {
        img[c].resize(N);
        const float s = scale * (1 + (c == 0 ? L.fringe : c == 2 ? -L.fringe : 0));
        parallelRows(H, [&](int y0, int y1) {
            for (int y = y0; y < y1; y++) for (int x = 0; x < W; x++) {
                const float dx = x + .5f - W * .5f, dy = y + .5f - H * .5f;
                const float r2 = (dx * dx + dy * dy) / (W * W * .25f + H * H * .25f);
                const float v = sampleCubic(src[c], raw.width, raw.height,
                                            raw.width * .5f - .5f + dx * s, raw.height * .5f - .5f + dy * s);
                img[c][size_t(y) * W + x] = std::max(0.f, v) * (1 - L.falloff * r2 * r2);
            }
        });
        Plane().swap(src[c]);
        lensBlur(img[c], W, H, L.lensBlurCentre, L.lensBlurCorner);
    }

    // --- FZ55 sensor: back to a mosaic, with that sensor's noise ---
    const float isoGain = std::max(1.f, L.iso / 100.f);
    const float S = L.shotNoise100 * isoGain, O = L.readNoise100 * isoGain * isoGain;
    // Phone noise that survives resampling and blur; roughly a tenth of its variance.
    const float phoneS = raw.noiseS * .1f, phoneO = raw.noiseO * .1f;
    Plane mosaic(N);
    static const int grbg[4] = {1, 0, 2, 1};
    parallelRows(H, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) {
            Rng rng(L.seed * 7919u + y);
            for (int x = 0; x < W; x++) {
                const int c = grbg[(y & 1) * 2 + (x & 1)];
                const float wb = raw.wb[c];
                const float clean = img[c][size_t(y) * W + x];
                const float sensor = std::min(1.f, clean * gain / wb);  // signal on the sensor itself
                const float phone = clean / wb;
                const float have = (phoneS * phone + phoneO) * gain * gain;
                const float var = std::max(0.f, S * sensor + O - have);
                const float v = sensor + std::sqrt(var) * rng.gauss();
                mosaic[size_t(y) * W + x] = std::round(std::max(-.02f, v) * 1023.f) / 1023.f * wb;
            }
        }
    });
    for (auto& p : img) Plane().swap(p);

    // --- FZ55 processing ---
    Plane rgb[3];
    demosaic(mosaic, W, H, grbg, rgb);
    Plane().swap(mosaic);
    std::vector<float> curve(4097);
    for (int i = 0; i <= 4096; i++) curve[i] = 255.f * tone(i / 4096.f * (i / 4096.f));
    auto toned = [&](float v) {
        const float f = std::sqrt(clamp01(v)) * 4096.f;
        const int i = std::min(4095, int(f));
        return curve[i] + (curve[i + 1] - curve[i]) * (f - i);
    };
    // rgb becomes Y, Cb, Cr (0..255, chroma centred on 0)
    parallelRows(H, [&](int y0, int y1) {
        for (size_t i = size_t(y0) * W; i < size_t(y1) * W; i++) {
            const float a = std::min(1.f, rgb[0][i]), b = std::min(1.f, rgb[1][i]), c = std::min(1.f, rgb[2][i]);
            const float R = toned(M[0] * a + M[1] * b + M[2] * c);
            const float G = toned(M[3] * a + M[4] * b + M[5] * c);
            const float B = toned(M[6] * a + M[7] * b + M[8] * c);
            const float y = .299f * R + .587f * G + .114f * B;
            rgb[0][i] = y; rgb[1][i] = (B - y) * .564f; rgb[2][i] = (R - y) * .713f;
        }
    });

    // Luma: average only similar neighbours. Pixels far from everything around them find
    // few partners and survive, which is where the FZ55's isolated specks come from.
    Plane luma(N);
    // Compacts smooth harder as ISO rises, so visible noise grows much slower than sensor noise.
    const float leak = L.nrLeak * std::pow(isoGain, -L.nrIsoPower);
    parallelRows(H, [&](int y0, int y1) {
        // Display-space noise sigma per brightness, from the sensor noise and curve slope.
        float sigma[256];
        for (int v = 0; v < 256; v++) {
            int i = 0;
            while (i < 4096 && curve[i] < v) i++;
            const float lin = (i / 4096.f) * (i / 4096.f);
            const float sd = std::sqrt(S * lin + O);
            sigma[v] = std::max(.6f, (toned(lin + sd) - toned(std::max(0.f, lin - sd))) * .5f);
        }
        // Whole rows at a time, one neighbour offset per sweep, so the compiler can vectorise.
        std::vector<float> reach(W), sum(W), count(W), pad(W + 6);
        for (int y = y0; y < y1; y++) {
            const float* c = &rgb[0][size_t(y) * W];
            for (int x = 0; x < W; x++) {
                reach[x] = L.nrStrength * sigma[std::min(255, std::max(0, int(c[x])))];
                sum[x] = count[x] = 0;
            }
            for (int dy = -3; dy <= 3; dy++) {
                const float* row = &rgb[0][size_t(mirror(y + dy, H)) * W];
                for (int x = -3; x < W + 3; x++) pad[x + 3] = row[mirror(x, W)];
                for (int dx = 0; dx <= 6; dx++) {
                    const float* v = &pad[dx];
                    float* s = sum.data(); float* n = count.data(); const float* lim = reach.data();
                    for (int x = 0; x < W; x++) {
                        const float in = std::fabs(v[x] - c[x]) <= lim[x] ? 1.f : 0.f;
                        s[x] += in * v[x]; n[x] += in;
                    }
                }
            }
            float* o = &luma[size_t(y) * W];
            for (int x = 0; x < W; x++) {
                // count includes the pixel itself; a lone outlier keeps most of its value.
                const float lonely = std::max(0.f, 1 - (count[x] - 1) / L.speckPartners);
                const float keep = leak + (1 - leak) * lonely;
                o[x] = c[x] * keep + sum[x] / count[x] * (1 - keep);
            }
        }
    });

    // Chroma: averaged down 4x, then smoothed over a wide area guided by luma. Colour
    // smears and bleeds, but almost no colour noise is left, as measured on the FZ55.
    const int cw = (W + 3) / 4, ch = (H + 3) / 4;
    Plane small[3];  // Y, Cb, Cr
    for (auto& p : small) p.resize(size_t(cw) * ch);
    parallelRows(ch, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) for (int x = 0; x < cw; x++) {
            float t[3] = {0, 0, 0}; int n = 0;
            for (int j = y * 4; j < std::min(H, y * 4 + 4); j++)
                for (int i = x * 4; i < std::min(W, x * 4 + 4); i++, n++) {
                    const size_t k = size_t(j) * W + i;
                    t[0] += luma[k]; t[1] += rgb[1][k]; t[2] += rgb[2][k];
                }
            for (int c = 0; c < 3; c++) small[c][size_t(y) * cw + x] = t[c] / n;
        }
    });
    const int passes = isoGain > 3 ? 3 : 2;
    const float lumaReach = 10.f + 3.f * std::sqrt(isoGain), colourReach = 10.f + 5.f * std::sqrt(isoGain);
    for (int pass = 0; pass < passes; pass++) {
        Plane next[2] = {Plane(small[1].size()), Plane(small[1].size())};
        const int step = 1 << pass;  // widening rings reach far for little work
        parallelRows(ch, [&](int y0, int y1) {
            for (int y = y0; y < y1; y++) for (int x = 0; x < cw; x++) {
                const size_t o = size_t(y) * cw + x;
                float cb = 0, cr = 0, n = 0;
                for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) {
                    const size_t i = size_t(mirror(y + dy * step, ch)) * cw + mirror(x + dx * step, cw);
                    const float a = (small[0][i] - small[0][o]) / lumaReach;
                    const float u = small[1][i] - small[1][o], v = small[2][i] - small[2][o];
                    const float q = a * a + (u * u + v * v) / (colourReach * colourReach);
                    const float k = 1 / (1 + q * q);
                    cb += k * small[1][i]; cr += k * small[2][i]; n += k;
                }
                next[0][o] = cb / n; next[1][o] = cr / n;
            }
        });
        small[1].swap(next[0]); small[2].swap(next[1]);
    }
    for (auto& p : rgb) Plane().swap(p);

    // Sharpen, final softness, tint, and out.
    parallelRows(H, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) {
            float cbPair = 0, crPair = 0;
            for (int x = 0; x < W; x++) {
                auto p = [&](int dy, int dx) { return luma[size_t(mirror(y + dy, H)) * W + mirror(x + dx, W)]; };
                const float c = p(0, 0);
                const float near = p(0, 1) + p(0, -1) + p(1, 0) + p(-1, 0);
                const float diag = p(1, 1) + p(1, -1) + p(-1, 1) + p(-1, -1);
                const float far = p(0, 3) + p(0, -3) + p(3, 0) + p(-3, 0) + p(2, 2) + p(2, -2) + p(-2, 2) + p(-2, -2);
                const float soft = c * (1 - L.softness) + L.softness * (4 * c + 2 * near + diag) / 16;
                const float Y = std::min(255.f, std::max(0.f, soft + L.sharpen * (soft - far / 8)));
                const float dark = std::max(0.f, 1 - Y / 110.f);
                const float fx = std::min(cw - 1.001f, std::max(0.f, (x - 1.5f) / 4));
                const float fy = std::min(ch - 1.001f, std::max(0.f, (y - 1.5f) / 4));
                const int ix = int(fx), iy = int(fy);
                const float ax = fx - ix, ay = fy - iy;
                auto up = [&](const Plane& q) {
                    const float* a = &q[size_t(iy) * cw + ix]; const float* b = a + cw;
                    return (a[0] * (1 - ax) + a[1] * ax) * (1 - ay) + (b[0] * (1 - ax) + b[1] * ax) * ay;
                };
                const float cb = up(small[1]) * L.saturation + L.shadowCb * dark;
                const float cr = up(small[2]) * L.saturation + L.shadowCr * dark;
                auto put = [](float v) { return uint8_t(std::min(255.f, std::max(0.f, v + .5f))); };
                uint8_t* o = out + (size_t(y) * W + x) * 2;
                o[0] = put(Y);
                if (x & 1) {
                    o[-1] = put((cbPair + cb) * .5f + 128);
                    o[1] = put((crPair + cr) * .5f + 128);
                } else { cbPair = cb; crPair = cr; }
            }
        }
    });
}

}  // namespace fz
