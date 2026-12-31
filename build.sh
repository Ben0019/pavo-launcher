#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-$HOME/Work/.local-toolchain/sdk}"
BT="$SDK/build-tools/35.0.0"
PLATFORM="$SDK/platforms/android-35/android.jar"
JAVA_HOME="${JAVA_HOME:-$HOME/Work/.local-toolchain/jdk}"
PATH="$JAVA_HOME/bin:$PATH"

# Signing material is never committed. Override these for your own key.
KS="${PAVO_KEYSTORE:-keystore.jks}"
KS_PASS="${PAVO_KEYSTORE_PASS:-aurora}"
KEY_PASS="${PAVO_KEY_PASS:-$KS_PASS}"

if [[ ! -x "$BT/aapt2" ]]; then
  echo "Android build-tools 35.0.0 not found in $SDK" >&2
  exit 1
fi

cd "$ROOT"
rm -rf build
mkdir -p build/gen build/classes build/dex build/apk

echo "==> native remapper"
NDK="${ANDROID_NDK_ROOT:-$HOME/Work/.local-toolchain/android-ndk-r27c}"
NATIVE_CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android31-clang"
if [[ -x "$NATIVE_CC" ]]; then
  mkdir -p assets
  "$NATIVE_CC" -O2 -Wall -Wextra -fPIE -pie -s \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    -o assets/pavo-remap native/pavo-remap.c -lm
  "$NATIVE_CC" -O2 -Wall -Wextra -fPIE -pie -s \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    -o assets/pavo-touchmap native/pavo-touchmap.c -lm
else
  echo "Android NDK compiler not found at $NATIVE_CC" >&2
  exit 1
fi

echo "==> resources"
"$BT/aapt2" compile --dir res -o build/res.zip

echo "==> link"
"$BT/aapt2" link \
  -o build/apk/base.apk \
  -I "$PLATFORM" \
  --manifest AndroidManifest.xml \
  -A assets \
  build/res.zip \
  --java build/gen \
  --min-sdk-version 31 \
  --target-sdk-version 35

echo "==> compile"
javac -Xlint:-options -source 17 -target 17 \
  -classpath "$PLATFORM" \
  -d build/classes \
  $(find src build/gen -name '*.java')

echo "==> dex"
"$BT/d8" --lib "$PLATFORM" --min-api 31 --release \
  --output build/dex \
  $(find build/classes -name '*.class')

echo "==> package"
cp build/apk/base.apk build/apk/unsigned.apk
python3 - <<'PYZIP'
import os, zipfile
with zipfile.ZipFile("build/apk/unsigned.apk", "a", zipfile.ZIP_DEFLATED) as z:
    z.write("build/dex/classes.dex", "classes.dex")
    ffmpeg = "libs/arm64-v8a/libpavo_ffmpeg.so"
    if os.path.isfile(ffmpeg):
        z.write(ffmpeg, "lib/arm64-v8a/libpavo_ffmpeg.so")
PYZIP

"$BT/zipalign" -f 4 build/apk/unsigned.apk build/apk/aligned.apk

export PAVO_SIGN_KS_PASS="$KS_PASS"
export PAVO_SIGN_KEY_PASS="$KEY_PASS"
if [[ ! -f "$KS" ]]; then
  mkdir -p "$(dirname "$KS")"
  keytool -genkeypair -keystore "$KS" -alias pavo \
    -storepass:env PAVO_SIGN_KS_PASS -keypass:env PAVO_SIGN_KEY_PASS \
    -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Pavo, O=Pavo, C=US" >/dev/null 2>&1
fi

"$BT/apksigner" sign \
  --ks "$KS" --ks-pass env:PAVO_SIGN_KS_PASS \
  --key-pass env:PAVO_SIGN_KEY_PASS \
  --out Pavo.apk build/apk/aligned.apk
unset PAVO_SIGN_KS_PASS PAVO_SIGN_KEY_PASS

"$BT/apksigner" verify Pavo.apk
ls -lh Pavo.apk
