#include "fzengine.h"

#include <algorithm>
#include <cmath>
#include <vector>

#include "parallel.h"

namespace fz {
namespace {

using Plane = std::vector<float>;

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

// Smooths the phone's own noise in the RAW mosaic. Each 2x2 block is averaged with blocks
// whose neighbourhood has the same colour and brightness, judged against the known noise.
// share: 0 leaves the picture alone, 1 smooths fully.
void quieten(Plane& m, int w, int h, const Raw& r, float share) {
    const int gw = w / 2, gh = h / 2;
    const size_t cells = size_t(gw) * gh;
    Plane plane[4], guide[4];
    float wb[4];
    for (int k = 0; k < 4; k++) { plane[k].resize(cells); guide[k].resize(cells); wb[k] = r.wb[r.cfa[k]]; }
    parallelRows(gh, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) for (int x = 0; x < gw; x++) for (int k = 0; k < 4; k++)
            plane[k][size_t(y) * gw + x] = m[size_t(2 * y + k / 2) * w + 2 * x + k % 2];
    });
    parallelRows(gh, [&](int y0, int y1) {
        for (int k = 0; k < 4; k++) for (int y = y0; y < y1; y++) {
            const float* rows[3];
            for (int j = 0; j < 3; j++) rows[j] = &plane[k][size_t(mirror(y + j - 1, gh)) * gw];
            for (int x = 0; x < gw; x++) {
                const int a = mirror(x - 1, gw), b = mirror(x + 1, gw);
                float s = 0;
                for (const float* q : rows) s += q[a] + q[x] + q[b];
                guide[k][size_t(y) * gw + x] = s / 9;
            }
        }
    });
    parallelRows(gh, [&](int y0, int y1) {
        std::vector<float> weight(gw), sum[4], tolerance[4];
        for (int k = 0; k < 4; k++) { sum[k].resize(gw); tolerance[k].resize(gw); }
        for (int y = y0; y < y1; y++) {
            const size_t row = size_t(y) * gw;
            for (int x = 0; x < gw; x++) weight[x] = 1;
            for (int k = 0; k < 4; k++) for (int x = 0; x < gw; x++) {
                sum[k][x] = plane[k][row + x];
                // Variance of the difference of two 9-sample averages, with room for three sigma.
                const float v = (r.noiseS * std::max(0.f, guide[k][row + x]) * wb[k] + r.noiseO * wb[k] * wb[k]) * 2 / 9;
                tolerance[k][x] = 1 / (4 * 3 * v + 1e-9f);
            }
            for (int dy = -3; dy <= 3; dy++) {
                const size_t other = size_t(mirror(y + dy, gh)) * gw;
                for (int dx = -3; dx <= 3; dx++) {
                    if (!dx && !dy) continue;
                    const int from = std::max(0, -dx), to = std::min(gw, gw - dx);
                    const float *g0 = &guide[0][row], *g1 = &guide[1][row], *g2 = &guide[2][row], *g3 = &guide[3][row];
                    const float *o0 = &guide[0][other] + dx, *o1 = &guide[1][other] + dx, *o2 = &guide[2][other] + dx, *o3 = &guide[3][other] + dx;
                    const float *p0 = &plane[0][other] + dx, *p1 = &plane[1][other] + dx, *p2 = &plane[2][other] + dx, *p3 = &plane[3][other] + dx;
                    const float *t0 = tolerance[0].data(), *t1 = tolerance[1].data(), *t2 = tolerance[2].data(), *t3 = tolerance[3].data();
                    float *s0 = sum[0].data(), *s1 = sum[1].data(), *s2 = sum[2].data(), *s3 = sum[3].data(), *n = weight.data();
                    #pragma GCC ivdep
                    for (int x = from; x < to; x++) {
                        const float a = g0[x] - o0[x], b = g1[x] - o1[x], c = g2[x] - o2[x], d = g3[x] - o3[x];
                        const float q = a * a * t0[x] + b * b * t1[x] + c * c * t2[x] + d * d * t3[x];
                        const float k = 1 / (1 + q * q * q * q);
                        s0[x] += k * p0[x]; s1[x] += k * p1[x]; s2[x] += k * p2[x]; s3[x] += k * p3[x]; n[x] += k;
                    }
                }
            }
            for (int k = 0; k < 4; k++) {
                float* o = &m[size_t(2 * y + k / 2) * w + k % 2];
                for (int x = 0; x < gw; x++) o[2 * x] += share * (sum[k][x] / weight[x] - o[2 * x]);
            }
        }
    });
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

// Contrasty compact-camera curve on linear light, starting from the given black point.
float tone(float x, float black, float contrast) {
    x = std::max(0.f, x - black) / (1 - black);
    const float g = x <= .0031308f ? 12.92f * x : 1.055f * std::pow(x, 1 / 2.4f) - .055f;
    const float v = clamp01(g);
    const float s = v * v * (3 - 2 * v);
    return clamp01((v * (1 - contrast) + s * contrast) * 1.02f);
}

// Straight up to the knee, then bends so light up to about 3x white still shows some detail.
inline float shoulder(float v) {
    constexpr float knee = .55f;
    return v <= knee ? v : knee + (1 - knee) * (1 - std::exp(-(v - knee) / (1 - knee)));
}

void boxBlur(Plane& p, int w, int h, int r) {
    Plane t(p.size());
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
        float s = 0; int n = 0;
        for (int i = std::max(0, x - r); i <= std::min(w - 1, x + r); i++, n++) s += p[size_t(y) * w + i];
        t[size_t(y) * w + x] = s / n;
    }
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
        float s = 0; int n = 0;
        for (int j = std::max(0, y - r); j <= std::min(h - 1, y + r); j++, n++) s += t[size_t(j) * w + x];
        p[size_t(y) * w + x] = s / n;
    }
}

// Sets brightness on the developed linear picture and returns the black point to use.
// Large dark areas are lifted and large bright ones held back, a little. The guided filter
// (He et al. 2010) keeps the change from bleeding across edges, which would show as halos.
float setBrightness(Plane img[3], int W, int H, const float* M, const Look& L, float& gain) {
    float k[3];
    for (int c = 0; c < 3; c++) k[c] = .2126f * M[c] + .7152f * M[3 + c] + .0722f * M[6 + c];
    auto light = [&](size_t i) { return std::max(1e-5f, k[0] * img[0][i] + k[1] * img[1][i] + k[2] * img[2][i]); };

    constexpr int STEP = 16;
    const int w = W / STEP, h = H / STEP;
    const size_t n = size_t(w) * h;
    Plane mean(n);  // average light per cell, in stops
    parallelRows(h, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) for (int x = 0; x < w; x++) {
            float s = 0;
            for (int j = 2; j < STEP; j += 4) for (int i = 2; i < STEP; i += 4)
                s += light(size_t(y * STEP + j) * W + x * STEP + i);
            mean[size_t(y) * w + x] = std::log2(s / 16 + 1e-4f);
        }
    });
    if (L.exposure > 0) {
        gain = L.exposure;
    } else {
        // Centre-weighted average in stops, so one lamp cannot darken the whole picture.
        double sum = 0, weights = 0;
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            const float dx = 2.f * x / w - 1, dy = 2.f * y / h - 1;
            const float a = 1.4f - .5f * (dx * dx + dy * dy);
            sum += a * mean[size_t(y) * w + x]; weights += a;
        }
        gain = std::min(24.f, std::max(.4f, L.target / float(std::exp2(sum / weights))));
    }
    gain *= std::exp2(L.ev);
    const float stops = std::log2(gain), middle = std::log2(L.target);

    // Guided filter with the picture as its own guide.
    Plane a(n), b(n);
    {
        Plane square(n), avg = mean;
        for (size_t i = 0; i < n; i++) square[i] = mean[i] * mean[i];
        const int radius = std::max(2, w / 14);
        boxBlur(avg, w, h, radius); boxBlur(square, w, h, radius);
        for (size_t i = 0; i < n; i++) {
            const float var = std::max(0.f, square[i] - avg[i] * avg[i]);
            a[i] = var / (var + .8f); b[i] = avg[i] * (1 - a[i]);
        }
        boxBlur(a, w, h, radius); boxBlur(b, w, h, radius);
    }
    auto factor = [&](float base, float y) {
        const float lift = std::min(1.1f, std::max(-.8f, -L.localTone * (base + stops - middle)));
        const float v = y * gain * std::exp2(lift);
        return shoulder(v) / y;
    };

    // Black point: just under the darkest half percent of the picture, within reason.
    Plane dark(n);
    for (size_t i = 0; i < n; i++) {
        const size_t at = (i / w * STEP + STEP / 2) * W + i % w * STEP + STEP / 2;
        dark[i] = light(at) * factor(a[i] * mean[i] + b[i], light(at));
    }
    std::nth_element(dark.begin(), dark.begin() + n / 200, dark.end());
    const float black = L.exposure > 0 ? .0025f : std::min(L.maxBlack, .0015f + .9f * dark[n / 200]);

    parallelRows(H, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) {
            const float fy = std::min(h - 1.001f, std::max(0.f, (y + .5f) / STEP - .5f));
            const int iy = int(fy); const float ay = fy - iy;
            for (int x = 0; x < W; x++) {
                const float fx = std::min(w - 1.001f, std::max(0.f, (x + .5f) / STEP - .5f));
                const int ix = int(fx); const float ax = fx - ix;
                auto up = [&](const Plane& q) {
                    const float* t = &q[size_t(iy) * w + ix]; const float* u = t + w;
                    return (t[0] * (1 - ax) + t[1] * ax) * (1 - ay) + (u[0] * (1 - ax) + u[1] * ax) * ay;
                };
                const size_t i = size_t(y) * W + x;
                const float v = light(i);
                const float f = factor(up(a) * std::log2(v + 1e-4f) + up(b), v);
                for (int c = 0; c < 3; c++) img[c][i] *= f;
            }
        }
    });
    return black;
}

}  // namespace

void applyTaste(Look& L, float softness, float grain, float colour, float contrast) {
    auto range = [](float v) { return std::min(2.f, std::max(0.f, v)); };
    softness = range(softness); grain = range(grain); colour = range(colour); contrast = range(contrast);
    L.lensBlurCentre = std::max(.3f, L.lensBlurCentre * softness);
    L.lensBlurCorner = std::max(.3f, L.lensBlurCorner * softness);
    L.softness = std::min(1.3f, L.softness * softness);
    L.shotNoise100 *= grain * grain;  // variances, so visible grain follows the setting itself
    L.readNoise100 *= grain * grain;
    L.saturation *= colour;
    L.shadowCb *= std::min(1.f, colour); L.shadowCr *= std::min(1.f, colour);  // no tint in black and white
    L.contrast *= contrast;
    L.maxBlack *= contrast;
}

void render(const Raw& raw, const Look& L, uint8_t* out) {
    const int W = L.outWidth, H = L.outHeight;
    const size_t N = size_t(W) * H;
    const float* M = raw.camToSrgb;

    // --- Phone RAW to clean linear light ---
    Plane src[3];
    float quiet;
    {
        Plane m = normalise(raw);
        // Noise the finished picture would show in its middle greys, before any smoothing.
        double mean = 0; size_t n = 0;
        for (size_t i = 0; i < m.size(); i += 97, n++) mean += std::log2(std::max(0.f, m[i]) + 1e-4f);
        const float level = float(std::exp2(mean / n)), boost = L.target / level;
        const float seen = std::sqrt(raw.noiseS * level + raw.noiseO) * boost;
        quiet = clamp01((seen - .006f) / .014f);
        if (quiet > 0) quieten(m, raw.width, raw.height, raw, quiet);
        demosaic(m, raw.width, raw.height, raw.cfa, src);
    }

    // --- FZ55 lens ---
    Plane img[3];
    const float view = std::min(1.f, std::max(.05f, L.view));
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

    float gain;
    const float black = setBrightness(img, W, H, M, L, gain);

    // --- FZ55 sensor: back to a mosaic, with that sensor's noise ---
    // Real samples stop at ISO 637. Past that, noise grows slowly instead of by guesswork.
    const float iso = L.iso <= 640 ? L.iso : 640 * std::pow(L.iso / 640, .25f);
    const float isoGain = std::max(1.f, iso / 100.f);
    const float S = L.shotNoise100 * isoGain, O = L.readNoise100 * isoGain * isoGain;
    // Phone noise that survives resampling and blur; roughly a tenth of its variance.
    const float left = .1f * (1 - .9f * quiet);
    const float phoneS = raw.noiseS * left, phoneO = raw.noiseO * left;
    Plane mosaic(N);
    static const int grbg[4] = {1, 0, 2, 1};
    parallelRows(H, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) {
            Rng rng(L.seed * 7919u + y);
            for (int x = 0; x < W; x++) {
                const int c = grbg[(y & 1) * 2 + (x & 1)];
                const float wb = raw.wb[c];
                const float clean = img[c][size_t(y) * W + x];
                const float sensor = std::min(1.f, clean / wb);  // signal on the sensor itself
                const float phone = sensor / gain;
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
    for (int i = 0; i <= 4096; i++) curve[i] = 255.f * tone(i / 4096.f * (i / 4096.f), black, L.contrast);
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
