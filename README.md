# Top-gallery source

The unpacked project behind `kelmasry-dev/Top-gallery`, as plain files at the repository root.

- `app/src/main/java/com/khaled/gallery/` — the app sources (10 classes).
- `app/src/main/AndroidManifest.xml`, `app/src/main/res/` — manifest and resources.
- `build.gradle`, `settings.gradle`, `gradle.properties`, `app/build.gradle` — the build.

## Two files are deliberately not here

1. **`app/src/main/assets/detect.onnx` and `recognize.onnx`** (232 KB and 38 MB). They are model
   binaries, not source, and are downloaded at build time from
   `https://github.com/opencv/opencv_zoo/raw/main/models` — exactly what `2-build.yml` does:
   ```
   curl -fL -o app/src/main/assets/detect.onnx   .../face_detection_yunet/face_detection_yunet_2023mar.onnx
   curl -fL -o app/src/main/assets/recognize.onnx .../face_recognition_sface/face_recognition_sface_2021dec.onnx
   ```
2. **`app/personal.keystore`** — the signing key. It lives only inside `1-Gallery-1.3.zip` in the
   build repository. For tests, the default debug keystore is enough.

## The version the code carries

`MainActivity.VERSION` is the number shown in the app header and used to name the APK.
