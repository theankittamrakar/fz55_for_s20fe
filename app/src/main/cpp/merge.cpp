#include "merge.h"

#include <climits>
#include <cmath>

#include "parallel.h"

// Follows the ideas in Hasinoff et al., "Burst photography for high dynamic range and
// low-light imaging on mobile cameras" (2016): coarse-to-fine tile alignment, then a merge
// that trusts each frame only as far as the known sensor noise explains the difference.
// Written from the paper. The merge works on pixels rather than in the frequency domain.

namespace fz {
namespace {

struct Grey {
    int w = 0, h = 0;
    std::vector<uint16_t> p;
    uint16_t at(int y, int x) const {
        return p[size_t(std::min(h - 1, std::max(0, y))) * w + std::min(w - 1, std::max(0, x))];
    }
};

// One grey pixel per 2x2 colour block, so colour never confuses the alignment.
Grey greyOf(const Burst& b, const uint16_t* f) {
    Grey g; g.w = b.width / 2; g.h = b.height / 2; g.p.resize(size_t(g.w) * g.h);
    parallelRows(g.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) {
            const uint16_t* a = f + size_t(2 * y) * b.stride; const uint16_t* c = a + b.stride;
            uint16_t* o = &g.p[size_t(y) * g.w];
            for (int x = 0; x < g.w; x++) o[x] = uint16_t(a[2 * x] + a[2 * x + 1] + c[2 * x] + c[2 * x + 1]);
        }
    });
    return g;
}

Grey quarter(const Grey& in) {
    Grey g; g.w = in.w / 4; g.h = in.h / 4; g.p.resize(size_t(g.w) * g.h);
    parallelRows(g.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) for (int x = 0; x < g.w; x++) {
            unsigned s = 0;
            for (int j = 0; j < 4; j++) for (int i = 0; i < 4; i++) s += in.p[size_t(y * 4 + j) * in.w + x * 4 + i];
            g.p[size_t(y) * g.w + x] = uint16_t(s / 16);
        }
    });
    return g;
}

struct Shift { int dx = 0, dy = 0; };

constexpr int kTile = 16;

// Sum of absolute differences for a tile, giving up once it is worse than the best so far.
int difference(const Grey& ref, const Grey& alt, int tx, int ty, Shift s, int limit) {
    int sum = 0;
    const bool inside = tx + s.dx >= 0 && ty + s.dy >= 0 && tx + s.dx + kTile <= alt.w && ty + s.dy + kTile <= alt.h;
    for (int y = 0; y < kTile && sum < limit; y++) {
        const uint16_t* r = &ref.p[size_t(ty + y) * ref.w + tx];
        if (inside) {
            const uint16_t* a = &alt.p[size_t(ty + y + s.dy) * alt.w + tx + s.dx];
            int row = 0;
            for (int x = 0; x < kTile; x++) row += std::abs(int(r[x]) - int(a[x]));
            sum += row;
        } else {
            for (int x = 0; x < kTile; x++) sum += std::abs(int(r[x]) - int(alt.at(ty + y + s.dy, tx + x + s.dx)));
        }
    }
    return sum;
}

struct Field {
    int w = 0, h = 0;  // tiles
    std::vector<Shift> s;
    Shift at(int y, int x) const { return s[size_t(std::min(h - 1, std::max(0, y))) * w + std::min(w - 1, std::max(0, x))]; }
};

Field align(const std::vector<Grey>& ref, const std::vector<Grey>& alt) {
    Field f;
    for (int level = int(ref.size()) - 1; level >= 0; level--) {
        const Grey& r = ref[level]; const Grey& a = alt[level];
        const bool top = level == int(ref.size()) - 1;
        const int radius = top ? 4 : level ? 3 : 2;
        Field next; next.w = std::max(1, r.w / kTile); next.h = std::max(1, r.h / kTile);
        next.s.resize(size_t(next.w) * next.h);
        parallelRows(next.h, [&](int y0, int y1) {
            for (int ty = y0; ty < y1; ty++) for (int tx = 0; tx < next.w; tx++) {
                Shift start;
                int best = INT_MAX;
                auto attempt = [&](Shift s) {
                    const int d = difference(r, a, tx * kTile, ty * kTile, s, best);
                    if (d < best) { best = d; start = s; }
                };
                attempt({0, 0});
                // The parent tile and its nearest neighbours: tiles on an edge need the choice.
                if (!top) {
                    const int px = tx / 4, py = ty / 4;
                    const int nx = tx % 4 < 2 ? -1 : 1, ny = ty % 4 < 2 ? -1 : 1;
                    for (Shift p : {f.at(py, px), f.at(py, px + nx), f.at(py + ny, px)}) attempt({p.dx * 4, p.dy * 4});
                }
                const Shift centre = start;
                for (int dy = -radius; dy <= radius; dy++) for (int dx = -radius; dx <= radius; dx++)
                    if (dx || dy) attempt({centre.dx + dx, centre.dy + dy});
                next.s[size_t(ty) * next.w + tx] = start;
            }
        });
        f = std::move(next);
    }
    return f;
}

double sharpness(const Grey& g) {
    // Mean gradient energy over a grid of the frame; noise adds the same to every frame.
    double sum = 0;
    for (int y = 4; y < g.h - 4; y += 4) {
        const uint16_t* p = &g.p[size_t(y) * g.w];
        for (int x = 4; x < g.w - 4; x += 2) {
            const double a = int(p[x + 2]) - int(p[x - 2]), b = int(p[x + 2 * g.w]) - int(p[x - 2 * g.w]);
            sum += a * a + b * b;
        }
    }
    return sum;
}

}  // namespace

int sharpest(const Burst& b) {
    // Only the first few: later ones are further from the moment the button was pressed.
    int best = 0; double top = -1;
    for (int i = 0; i < std::min<int>(4, int(b.frames.size())); i++) {
        const double s = sharpness(greyOf(b, b.frames[i]));
        if (s > top) { top = s; best = i; }
    }
    return best;
}

Merged merge(const Burst& b, uint16_t* out) {
    Merged result;
    result.reference = sharpest(b);
    const uint16_t* ref = b.frames[result.reference];
    const int gw = b.width / 2, gh = b.height / 2;
    const size_t cells = size_t(gw) * gh;

    auto pyramid = [&](const uint16_t* f) {
        std::vector<Grey> p{greyOf(b, f)};
        while (p.size() < 4 && std::min(p.back().w, p.back().h) >= 4 * kTile * 2) p.push_back(quarter(p.back()));
        return p;
    };
    const std::vector<Grey> refLevels = pyramid(ref);

    // Sums per sample. The reference always counts fully.
    std::vector<float> sum(size_t(b.width) * b.height), weight(cells, 1.f), squares(cells, 1.f);
    parallelRows(b.height, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) for (int x = 0; x < b.width; x++)
            sum[size_t(y) * b.width + x] = ref[size_t(y) * b.stride + x];
    });

    const float range = b.white - b.black;
    // Expected squared difference between two frames, for the four samples of a block.
    auto expected = [&](float grey) {
        const float signal = std::max(0.f, (grey * .25f - b.black) / range);
        return 4 * 2 * (b.noiseS * signal + b.noiseO) * range * range + 4 * .17f;  // rounding noise
    };

    std::vector<float> ratio(cells), smooth(cells);
    for (int i = 0; i < int(b.frames.size()); i++) {
        if (i == result.reference) continue;
        const uint16_t* alt = b.frames[i];
        const Field field = align(refLevels, pyramid(alt));
        auto shiftAt = [&](int y, int x) { return field.at(y / kTile, x / kTile); };
        auto inside = [&](int y, int x) { return y >= 0 && x >= 0 && y < gh && x < gw; };
        // How far each block differs, measured in units of plain sensor noise.
        parallelRows(gh, [&](int y0, int y1) {
            for (int y = y0; y < y1; y++) for (int x = 0; x < gw; x++) {
                const Shift s = shiftAt(y, x);
                float& r = ratio[size_t(y) * gw + x];
                if (!inside(y + s.dy, x + s.dx)) { r = 100; continue; }
                const uint16_t* p = ref + size_t(2 * y) * b.stride + 2 * x;
                const uint16_t* q = alt + size_t(2 * (y + s.dy)) * b.stride + 2 * (x + s.dx);
                float d = 0;
                for (int k : {0, 1, b.stride, b.stride + 1}) { const float e = float(p[k]) - float(q[k]); d += e * e; }
                r = std::min(100.f, d / expected(refLevels[0].p[size_t(y) * gw + x]));
            }
        });
        // Average over 5x5 blocks: one block alone is too noisy to judge movement by.
        parallelRows(gh, [&](int y0, int y1) {
            for (int y = y0; y < y1; y++) for (int x = 0; x < gw; x++) {
                float t = 0;
                for (int j = -2; j <= 2; j++) {
                    const float* row = &ratio[size_t(std::min(gh - 1, std::max(0, y + j))) * gw];
                    for (int k = -2; k <= 2; k++) t += row[std::min(gw - 1, std::max(0, x + k))];
                }
                smooth[size_t(y) * gw + x] = t / 25;
            }
        });
        parallelRows(gh, [&](int y0, int y1) {
            for (int y = y0; y < y1; y++) for (int x = 0; x < gw; x++) {
                const size_t c = size_t(y) * gw + x;
                // 1 = pure noise. Full trust to 1.6, none from 4.
                const float w = std::min(1.f, std::max(0.f, (4.f - smooth[c]) / 2.4f));
                if (w <= 0) continue;
                const Shift s = shiftAt(y, x);
                if (!inside(y + s.dy, x + s.dx)) continue;
                const uint16_t* q = alt + size_t(2 * (y + s.dy)) * b.stride + 2 * (x + s.dx);
                float* o = &sum[size_t(2 * y) * b.width + 2 * x];
                o[0] += w * q[0]; o[1] += w * q[1];
                o[b.width] += w * q[b.stride]; o[b.width + 1] += w * q[b.stride + 1];
                weight[c] += w; squares[c] += w * w;
            }
        });
    }

    std::vector<double> agreed(gh);
    parallelRows(gh, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) for (int x = 0; x < gw; x++) {
            const size_t c = size_t(y) * gw + x;
            const float k = kMergedScale / weight[c];
            for (int j = 0; j < 2; j++) for (int i = 0; i < 2; i++) {
                const size_t at = size_t(2 * y + j) * b.width + 2 * x + i;
                out[at] = uint16_t(std::min(65535.f, sum[at] * k + .5f));
            }
            agreed[y] += weight[c] * weight[c] / squares[c];
        }
    });
    double total = 0;
    for (double a : agreed) total += a;
    result.frames = float(total / double(cells));
    return result;
}

void addFrame(const uint16_t* frame, int width, int height, int stride, uint32_t* sum) {
    parallelRows(height, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) {
            const uint16_t* f = frame + size_t(y) * stride; uint32_t* s = sum + size_t(y) * width;
            for (int x = 0; x < width; x++) s[x] += f[x];
        }
    });
}

void average(const uint32_t* sum, int width, int height, int frames, uint16_t* out) {
    const float k = float(kLongScale) / float(frames);
    parallelRows(height, [&](int y0, int y1) {
        for (size_t i = size_t(y0) * width; i < size_t(y1) * width; i++)
            out[i] = uint16_t(std::min(65535.f, float(sum[i]) * k + .5f));
    });
}

}  // namespace fz
