#pragma once
#include <cstdint>
#include <vector>

namespace fz {

struct Burst {
    std::vector<const uint16_t*> frames;  // same exposure, same scene, a few milliseconds apart
    int width = 0, height = 0;
    int stride = 0;                       // samples per row in each frame
    float black = 64, white = 1023;
    float noiseS = 0, noiseO = 0;         // variance = S * signal + O, for one frame
};

struct Merged {
    int reference = 0;      // index of the sharpest frame; the others were lined up with it
    float frames = 1;       // average number of frames that agreed: noise variance falls by this
};

constexpr int kMergedScale = 16;  // merged samples keep 4 extra bits; black and white scale too

// Index of the least shaken frame.
int sharpest(const Burst& burst);

// Averages the burst into one cleaner RAW frame of width * height samples. Anything that
// moved is taken from the reference frame alone, so moving things do not leave ghosts.
Merged merge(const Burst& burst, uint16_t* out);

// Long exposures: the sensor stops at about 1/7 s, so many frames in a row are added up
// without lining them up. Movement blurs and lights leave trails, as in one long exposure.
constexpr int kLongScale = 64;  // the most that still fits 10-bit samples in 16 bits
void addFrame(const uint16_t* frame, int width, int height, int stride, uint32_t* sum);
void average(const uint32_t* sum, int width, int height, int frames, uint16_t* out);

}  // namespace fz
