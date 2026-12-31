#!/usr/bin/env bash
# Reproducible build of ios-shell.apk with no Gradle:
#   cargo test (host) -> cargo (Rust core) -> aapt2 -> javac -> d8 -> zip -> zipalign -> apksigner
set -euo pipefail
cd "$(dirname "$0")"

# Pinned to the toolchain this was verified with; override SDK=... to relocate.
SDK="${SDK:-$HOME/Library/Android/sdk}"
BT="$SDK/build-tools/36.0.0"
PLATFORM="$SDK/platforms/android-36/android.jar"
NDK_BIN="$SDK/ndk/27.1.12297006/toolchains/llvm/prebuilt/darwin-x86_64/bin"
R8="${R8:-$(command -v r8 || true)}"
export PATH="/opt/homebrew/opt/openjdk/bin:$PATH"
# apksigner's bundled conscrypt trips a JDK 24+ native-access warning; silence it.
export JAVA_TOOL_OPTIONS="--enable-native-access=ALL-UNNAMED"
for f in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$PLATFORM" \
         "$NDK_BIN/aarch64-linux-android33-clang"; do
  [ -e "$f" ] || { echo "missing toolchain piece: $f" >&2; exit 1; }
done

OUT=ios-shell.apk
LIB=libiosshell.so
KS=debug.keystore
MIN_SDK=31
TARGET_SDK=28
LIMIT=1048576

rm -rf build && mkdir -p build/classes build/dex build/apk/lib/arm64-v8a

echo "==> [1/8] Rust core tests (host)"
if [ "${SKIP_TESTS:-0}" != 1 ]; then
  ( cd rust_core && { cargo test --lib --quiet > "$OLDPWD/build/test.log" 2>&1 \
      || { cat "$OLDPWD/build/test.log"; echo "Rust tests failed"; exit 1; }; } \
    && grep -E "^test result" "$OLDPWD/build/test.log" )
fi

echo "==> [2/8] Rust core (aarch64-linux-android, no_std, opt-level=s, LTO)"
( cd rust_core && \
  RUSTFLAGS="-C link-arg=-Wl,--gc-sections -C link-arg=-Wl,--icf=all -C link-arg=-Wl,--build-id=none" \
  CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_BIN/aarch64-linux-android33-clang" \
  cargo build --release --target aarch64-linux-android --quiet )
SO=rust_core/target/aarch64-linux-android/release/$LIB
cp "$SO" build/apk/lib/arm64-v8a/$LIB

# Not part of the APK: after-restart.sh puts it on the phone and starts it as the shell user.
( cd rust_helper && { [ "${SKIP_TESTS:-0}" = 1 ] || cargo test --quiet > "$OLDPWD/build/helper-test.log" 2>&1 \
    || { cat "$OLDPWD/build/helper-test.log"; echo "Helper tests failed"; exit 1; }; } && \
  CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_BIN/aarch64-linux-android33-clang" \
  cargo build --release --target aarch64-linux-android --quiet )
cp rust_helper/target/aarch64-linux-android/release/iosshell_helper iosshell_helper

echo "==> [3/8] Resources (aapt2)"
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$PLATFORM" --manifest AndroidManifest.xml \
    --min-sdk-version $MIN_SDK --target-sdk-version $TARGET_SDK --java build/gen \
    --proguard build/aapt2.pro build/res.zip

echo "==> [4/8] Java (javac --release 11)"
javac --release 11 -g:none -encoding UTF-8 -Xlint:-options -XDstringConcat=inline -nowarn \
    -cp "$PLATFORM" -d build/classes $(find src build/gen -name '*.java')

if [ -n "$R8" ] && [ -f r8.pro ]; then
  echo "==> [5/8] Shrink & Dex (r8 --release)"
  "$R8" --release --min-api $MIN_SDK --lib "$PLATFORM" --output build/dex \
      --pg-conf build/aapt2.pro --pg-conf r8.pro \
      $(find build/classes -name '*.class')
else
  echo "==> [5/8] Dex (d8 --release)"
  "$BT/d8" --release --min-api $MIN_SDK --lib "$PLATFORM" --output build/dex \
      $(find build/classes -name '*.class')
fi

echo "==> [6/8] Package"
cp build/base.apk build/unaligned.apk
( cd build/dex && zip -q -9 ../unaligned.apk classes.dex )
# Stored uncompressed + page aligned so Android maps it straight out of the APK.
( cd build/apk && zip -q -0 ../unaligned.apk lib/arm64-v8a/$LIB )

echo "==> [7/8] Align"
"$BT/zipalign" -f -p 4 build/unaligned.apk build/aligned.apk

echo "==> [8/8] Sign"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass android -keypass android \
      -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --min-sdk-version $MIN_SDK --v1-signing-enabled false --v2-signing-enabled true \
    --out "$OUT" build/aligned.apk
rm -f "$OUT.idsig"
"$BT/apksigner" verify --min-sdk-version $MIN_SDK "$OUT"
"$BT/zipalign" -c -p 4 "$OUT"

sz() { stat -f%z "$1" 2>/dev/null || stat -c%s "$1"; }
SIZE=$(sz "$OUT")
echo
echo "$LIB : $(sz "$SO") bytes"
echo "classes.dex   : $(sz build/dex/classes.dex) bytes"
echo "$OUT : $SIZE bytes ($(( SIZE / 1024 )) KB)"
if [ "$SIZE" -ge "$LIMIT" ]; then
  echo "FAIL: APK is not under 1 MB" >&2
  exit 1
fi
echo "OK: under the 1 MB budget"
