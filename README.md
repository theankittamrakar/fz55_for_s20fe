# FZ Look: simple camera app (S20 FE)

Takes a photo with CameraX, then applies an FZ55-style look (soft detail, flat contrast,
lifted blacks, slight vignette, grain that scales with the ISO of the shot) and saves it to
Pictures/FZLook. Buttons: Flash on/off, Capture, Look on/off.

## Build the APK with no Android Studio (GitHub Actions)
1. Create a free GitHub account and a new repository (private is fine).
2. Upload everything in this folder to the repository. IMPORTANT: the file
   `.github/workflows/build.yml` must exist. Dot-folders are often hidden when you drag
   files in. If it is missing, click "Add file > Create new file", type the name
   `.github/workflows/build.yml`, and paste the contents of `github-workflow-build.yml.txt`.
3. Open the repository's Actions tab. A "Build APK" run starts on every push. You can also
   start it manually with "Run workflow".
4. When it turns green, open the run and download the artifact `fzlook-debug-apk` (a zip).
5. Unzip it on your phone and install `app-debug.apk` (allow "install unknown apps" for your
   file manager or browser when asked).

If the build fails, open the failed step and copy the red error lines, then paste them to
Claude to get a fix.

## Tuning the look
Everything is a constant at the top of
`app/src/main/java/com/example/fzlook/FzLook.kt`: saturation, contrast, black lift,
softness, grain, vignette. Edit the numbers on GitHub and the Actions tab builds a new APK.
