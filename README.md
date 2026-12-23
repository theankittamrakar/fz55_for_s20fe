# FZ Look

A camera app for one phone, the Snapdragon Galaxy S20 FE 5G (SM-G781B), that imitates the
Kodak PIXPRO FZ55. It takes one RAW frame and does all the processing itself: lens softness,
sensor noise, smearing noise reduction, colour and contrast.

- **Photos** go to `Pictures/FZLook`. With "RAW kept" on, each also saves a DNG of about 24 MB.
- **Auto** has a brightness slider. **Manual** has the FZ55's ISO and shutter speed.
- **Volume keys** take a photo. Tap to focus, pinch to zoom.
- The live preview shows colour and contrast only. Noise and smearing appear in the saved photo.

## Getting the APK
GitHub Actions builds every push. Open the run in the Actions tab and download
`fzlook-debug-apk`. Builds are signed with the key in the `DEBUG_KEYSTORE_BASE64` repository
secret, so updates install over each other. Without that secret each build needs an uninstall first.

## Tuning the look
The settings are in `app/src/main/cpp/fzengine.h`. To try them on a computer:

    g++ -std=c++17 -O3 -march=native -ffast-math -pthread tools/fzcli.cpp app/src/main/cpp/fzengine.cpp -o fzcli
    python tools/render.py ./fzcli photo.dng out.jpg sharpen=0.5 saturation=1.2
    python tests/test_engine.py ./fzcli     # compares with figures measured on real FZ55 photos

Python needs `rawpy numpy scipy pillow`, plus `exiftool`. The design and measurements are in `docs/`.
