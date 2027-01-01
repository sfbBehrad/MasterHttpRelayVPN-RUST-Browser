# Building mhrv-rs Android Zero-Install Browser

## Option A: Automatic Build on GitHub Actions (Zero Local Setup)
1. Extract this ZIP into your repository and push to `main`.
2. Open the **Actions** tab on GitHub and run **Build mhrv-rs Android APK**.
3. Download the compiled `mhrv-rs-android-debug-apk` artifact when the workflow completes.

## Option B: Local Build
```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk --locked

cargo ndk \
  -t arm64-v8a -t armeabi-v7a -t x86_64 \
  -o android/app/src/main/jniLibs \
  build --manifest-path rust/mhrv-android-jni/Cargo.toml --release

cd android
./gradlew assembleDebug
```
