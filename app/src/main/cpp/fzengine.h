#pragma once
#include <cstdint>

namespace fz {

// One RAW frame plus the metadata the engine needs.
struct Raw {
    const uint16_t* data = nullptr;
    int width = 0, height = 0;
    int cfa[4] = {1, 0, 2, 1};      // colour (0=R 1=G 2=B) at (0,0) (0,1) (1,0) (1,1)
    float black = 64, white = 1023;
    float wb[3] = {1, 1, 1};        // gains, green = 1
    float camToSrgb[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};  // white-balanced camera -> linear sRGB
    float noiseS = 0, noiseO = 0;   // reported noise: variance = S * signal + O
};

// Everything that defines the look. Defaults are tuned against FZ55 originals;
// see docs/2026-12-23-fz-look-design.md for what is measured and what is guessed.
struct Look {
    int outWidth = 4608, outHeight = 3456;
    float view = 26.8f / 28.0f;     // share of the RAW frame shown: lens mm / wanted mm
    float iso = 100;                // ISO an FZ55 would have needed
    float exposure = 0;             // linear gain; 0 = choose automatically
    float target = 0.18f;           // average brightness that automatic exposure aims for
    float localTone = 0.18f;        // how far large dark and bright areas move to the middle
    float contrast = 0.50f;         // strength of the S curve
    float maxBlack = 0.04f;         // haze up to this much light is cut to black
    float ev = 0;                   // exposure compensation in stops, on top of either
    float lensBlurCentre = 1.25f, lensBlurCorner = 2.6f;  // gaussian sigma, output pixels
    float fringe = 0.0005f;         // red/blue magnification difference
    float falloff = 0.12f;          // light lost in the far corners
    float shotNoise100 = 0.7e-3f, readNoise100 = 2.5e-7f;  // assumed 1/2.3" sensor at ISO 100
    float nrStrength = 2.2f;        // how far the smoothing reaches, in noise sigmas
    float nrLeak = 0.12f;           // share of the original noise left behind
    float nrIsoPower = 0.35f;       // how quickly smoothing strengthens with ISO
    float speckPartners = 22;       // pixels with fewer similar neighbours stay as specks
    float softness = 1.2f;          // blur before sharpening, 0..1.3
    float sharpen = 0.35f;
    float saturation = 1.12f;
    float shadowCb = -3.5f, shadowCr = -5.0f;  // green tint in the darks
    uint32_t seed = 1;
};

// The user's own taste. 1 is the FZ55 as measured, 0 leaves that part out, 2 doubles it.
void applyTaste(Look& look, float softness, float grain, float colour, float contrast);

// Writes full-range YCbCr 4:2:2 (YUY2 byte order), outWidth * outHeight * 2 bytes.
// The FZ55 saves 4:2:2 JPEGs, and Android's YuvImage takes this layout directly.
void render(const Raw& raw, const Look& look, uint8_t* yuy2);

}  // namespace fz
