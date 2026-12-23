# FZ Look: design

Status: approach approved 2026-12-23. APKs are built by GitHub Actions, not locally.
Labels: **[measured]** from FZ55 originals or by arithmetic, **[reported]** from a source we have not checked, **[my call]** a choice you can overrule.

## Goal
A full camera app for one phone (Snapdragon Galaxy S20 FE 5G) whose photos pass for Kodak PIXPRO FZ55 photos, for someone who does not own an FZ55.

**Not goals:** other phones, Play Store release, video, cleaner-than-Samsung photos, GCam libraries.

**It has failed if** it is still a filter over Samsung's processed photo, or if the look only holds up at thumbnail size.

## Approaches
| | Trade-off |
|---|---|
| **1. RAW, own processing (chosen)** | Closest match. Most work; slower per photo. |
| 2. Filter on Samsung's JPEG | Quick, but Samsung's sharpening, noise reduction and HDR stay in. |
| 3. Multi-frame merge, then degrade | Most complex. Little benefit, see "Light" below. |

## What we know
**FZ55 [official spec sheet]:** 16MP (4608x3456), 1/2.3" CMOS, 28-140mm equivalent, f/3.9-6.3, ISO 100-3200, 1/2000-4s (30s manual), exposure compensation +/-3EV.

**FZ55 [measured, first 6 originals only]**
- Noise is smeared with isolated specks. Neighbouring pixels correlate at 0.5-0.85 (random grain would be 0). Fine colour noise is about 0.2-0.6 levels.
- Centre edges are about 2-4 px wide; corners are often softer. Purple fringing is visible.
- JPEGs use 4:2:2 colour sampling, with compression varying per photo.
- From the settings of 50 photos: all seven between ISO 117 and 320 used 1/34s, which suggests auto mode raises ISO rather than go slower. A fully zoomed ISO 637 shot used 1/60s.

These come from uncontrolled scenes, so texture contaminates some noise figures. Highest ISO so far is 637.

**Phone main camera [reported]:** 4032x3024, 26.8mm equivalent, f/1.8, 39.5mm2 sensor, ISO 50-3200, RAW available.

**Light [arithmetic]:** (3.9/1.8)^2 x (39.5/28.1) = about 6.6x more light than the FZ55 at the same shutter speed. One frame should be cleaner than the target, so there is room to add the FZ55's noise.

## Phone check results (2026-12-23, Android 13)
- **Main camera:** highest support level (LEVEL_3), RAW works: 4032x3024, 10-bit, black 64, white 1023. Files show normal unsmoothed sensor noise. Measured noise is within about 10% (shot) and 25% (read) of the reported profile.
- **3x camera: not visible to apps.** Only ids 0-3 exist (main, ultrawide, two views of the front camera). Zoom therefore crops the main camera.
- **Ultrawide:** RAW works, but its reported read noise is about 10x too high. Do not trust that profile.
- **Longest RAW exposure is 0.147 s** on the main camera (0.67 s ultrawide), so the FZ55's 4-30 s exposures would need several frames added together.

The original check list follows.

## Check first, on the phone
Done by "FZ Check", a second icon in the APK. It writes a report and test DNGs to the phone; no USB or adb needed.
1. RAW on the main camera. **If missing, stop: approach 1 does not work.**
2. RAW and access for the 3x camera. If missing, zoom crops the main camera and long zoom will be soft.
3. Noise profile, lens shading map, colour matrices, black and white levels.

Reported capability is not proof. The first test build must save a DNG that opens correctly.

## How a photo is made
1. **Capture** one RAW frame plus its metadata.
2. **Clean up:** black level, lens shading, bad pixels, white balance, convert to linear colour.
3. **FZ55 lens:** scale to 4608x3456 and 28mm framing; add softness that grows toward the corners, purple fringing, slight falloff.
4. **FZ55 sensor:** go back to a sensor mosaic, add signal-dependent noise, clip highlights where a small sensor would.
5. **FZ55 processing:** simple demosaic, smearing noise reduction that leaves specks, colour table, tone curve, sharpening.
6. **Save** a 4:2:2 JPEG with FZ55-like compression, optionally the DNG too.

Adding noise *before* noise reduction is the key step: it is what should produce the smear and specks.

**Virtual ISO.** Noise follows the ISO an FZ55 would have needed, not the phone's:
`virtual ISO = phone ISO x (phone shutter / FZ55 shutter) x (3.9 / 1.8)^2`, with the FZ55 shutter chosen by its own auto rules, limited to 100-3200. Noise already in the phone's frame is subtracted from what we add.

## Matching without an FZ55
- **Noise, sharpness, corners, compression:** measured directly from originals.
- **Tone and colour:** harder, because we never have the same scene from both cameras. Many samples show US road signs in daylight, whose paint colours are standardised; those plus skies, grass and neutral greys anchor the colour table. This gives a plausible match, not a certified one.
- **Samples needed:** at least 25 originals, 8 of them ISO 400 or higher. If those cannot be found, high-ISO behaviour is extrapolated and labelled as such.
- Some samples are kept out of tuning and used only for checking.

Sample photos stay out of the repo; a list of links and licences goes in.

## The app
- **Main screen:** live preview with an approximate look, shutter, last-photo thumbnail, zoom 28/50/140mm plus pinch, flash off/auto/on, timer.
- **Auto mode** follows FZ55 behaviour. **Manual mode:** ISO, shutter, white balance, focus, exposure compensation.
- **Settings:** keep DNG, look strength, noise strength, photo size, grid.
- **Gallery:** app photos, before/after, re-process a kept DNG with other settings, share, delete.
- Photos queue in the background, so you can keep shooting. A failed photo keeps its DNG and shows an error rather than vanishing.
- EXIF records the real phone and "FZ Look", not a fake Kodak. **[my call]**

The preview will not match the final photo exactly; fine noise and smearing are only in the saved file.

## How it is built **[my call]**
- Kotlin with Camera2 directly, because we need each frame's metadata and manual control. Replaces CameraX.
- Processing in C++, so the same code runs on this computer against sample files and on the phone. libjpeg-turbo writes the JPEG, since Android's encoder does not let us choose 4:2:2 or the compression tables.
- OpenGL for the live preview.
- APKs come from GitHub Actions. The processing code is also compiled here with plain g++ for tuning.
- Actions must sign every build with the same key, or each update needs an uninstall first. Set up before the main app work.
- PhotonCamera (GPL-3) and GCam are references only; no code copied.

## Known limits
- The LED cannot fully copy the FZ55's flash. Flash shots will be the weakest match.
- 140mm uses only about 1/27 of the main sensor's area (under 0.5MP). It will be much softer than an FZ55. 50mm is fine.
- The phone's focus blur differs from a small sensor's; close-ups will have more background blur.

## Built in the first version
Capture queue, auto and manual ISO/shutter, zoom, flash, timer, tap to focus, DNG copies, live colour preview, look engine.
**Not built yet:** in-app gallery, re-processing old DNGs, manual white balance and focus, exposures beyond 0.147 s, look-strength settings.
**Estimates, not measurements:** tone curve, saturation, auto brightness target, manual brightness (`MANUAL_GAIN`), flash ISO cap of 400.
The live preview uses Android's RuntimeShader instead of OpenGL, and Android's own JPEG encoder writes 4:2:2, so libjpeg-turbo is not needed.

## Version 3: burst merging and new interface
- **Merge** (`merge.cpp`): coarse-to-fine tile alignment to the sharpest of the first four frames, then a per-pixel average that only trusts a frame where the known sensor noise explains the difference. Written from the HDR+ paper (Hasinoff et al. 2016); no code copied. Shifts are whole pixels, so no extra zoom detail yet.
- **Exposure**: burst frames are one stop darker, by ISO where possible, and no slower than 1/30 s unless ISO runs out.
- **Brightness**: centre-weighted average, soft highlight shoulder, mild local lift, black point taken from the picture.
- **Noise**: real FZ55 samples stop at ISO 637, so noise barely grows above ISO 640. Specks are deliberately at the light end of what was measured.
- **Tested on** eight handheld bursts from Google's HDR+ dataset (CC BY-SA, not stored here) and two DNGs from the phone.
- **Still estimates**: contrast 0.5, brightness target 0.18, saturation, manual brightness. No daylight RAW from the phone yet.

## Version 3.1: Pro controls
- The old manual mode used an imaginary FZ55 ISO scale with six stops. Pro uses the phone's real values in third stops, and every dial mark is a setting.
- With only one of ISO and shutter fixed, the app meters the preview (24x32 pixels, 5 times a second) and drives the other.
- White balance uses the black-body curve and the phone's own colour matrices, for both preview and photo.
- Long exposures sum up to 205 frames unaligned. Untested on the phone: gaps between frames, and black level errors at high gain.

## Version 3.2: what the preview shows is what you get
- Photos used to be levelled to one average brightness, which threw away tapping on a subject. Now the preview is measured (32x42 pixels) when the shutter is pressed and the engine aims for the same brightness. On finished photos: measured value = -2.92 + 1.33 x stops from the usual target of 0.18.
- `MANUAL_GAIN` is 0.9, which matches the phone's own JPEG on both lenses (one scene). The 3.2 used for one build was wrong: it compared with an ordinary average, not with the phone's picture.
- The app's light meter works from the light the measured frame really had. A simulated preview lag of up to 0.8 s no longer makes it swing.
- Lenses: main (id 0) and ultrawide (id 2, 13.4 mm, f/2.2, fixed focus) both give RAW. The telephoto is not listed, and ids 0-130 were refused on this phone. `Lens.kt` tries the ids known from other Samsung phones and shows a button if one opens.
- Taste settings scale the look: softness the blurs, grain the sensor noise (as amplitude), colour the saturation and shadow tint, contrast the curve and black point.
- Waiting for a missing frame ends after 5 s without progress. Unfinished photos get 6 tries, then wait for "Try again" in the settings.

## Order of work
1. **Proof:** FZ Check build: capability report plus test DNGs from each lens.
2. **Look engine** on this computer, tuned against samples. You judge side-by-sides before any app work.
3. **Camera app:** capture, queue, saving, main screen, auto mode.
4. **Manual mode, zoom, flash, gallery, re-processing.**

## Done when
- Measured noise pattern, edge width and clipping fall inside the range of held-out FZ55 samples at similar ISO.
- In a mixed set at 100% zoom, you cannot reliably pick out the app's photos.
- A photo is ready in under 5 seconds on the phone, and 20 quick shots in a row are all saved.
