# FZ Look

A camera app for one phone, the Snapdragon Galaxy S20 FE 5G (SM-G781B), that imitates the
Kodak PIXPRO FZ55. It takes a burst of 4 to 8 RAW frames, merges them into one clean picture,
and does all the processing itself: lens softness, light noise, colour and contrast.

- **Photos** go to `Pictures/FZLook`. With RAW saving on, each also saves one DNG of about 24 MB.
- **Auto** has a brightness dial. **Manual** has the FZ55's ISO and shutter speed. Tap a dial to reset it.
- **Volume keys** take a photo. Tap to focus, pinch to zoom.
- **Flash photos** are a single frame, because the flash fires once.
- **Settings** has grid lines, a date stamp, and a one-frame copy of each photo to compare with.
- The live preview shows colour and contrast only. Softness and noise appear in the saved photo.

## Getting the APK
GitHub Actions builds every push. Open the run in the Actions tab and download
`fzlook-debug-apk`. Builds are signed with the key in the `DEBUG_KEYSTORE_BASE64` repository
secret, so updates install over each other. Without that secret each build needs an uninstall first.

## Tuning the look
The settings are in `app/src/main/cpp/fzengine.h`. To try them on a computer:

    g++ -std=c++17 -O3 -march=native -ffast-math -pthread tools/fzcli.cpp app/src/main/cpp/{fzengine,merge}.cpp -o fzcli
    python tools/render.py ./fzcli out.jpg photo.dng sharpen=0.5 saturation=1.2   # several DNGs = a burst
    python tests/test_engine.py ./fzcli     # compares with figures measured on real FZ55 photos

Python needs `rawpy numpy scipy pillow`, plus `exiftool`. The design and measurements are in `docs/`.
