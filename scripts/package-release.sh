#!/bin/bash
# Produce ARM64 and universal packages from the current Android release output.
set -euo pipefail
cd "$(dirname "$0")/.."
tools="${ANDROID_HOME:?}/build-tools/37.0.0"
keydir="$HOME/.w2t"
version=$(sed -n 's/^appVersion = "\(.*\)"/\1/p' gradle/libs.versions.toml)
code=$(sed -n 's/^appVersionCode = "\(.*\)"/\1/p' gradle/libs.versions.toml)
./gradlew :android:assembleRelease --offline -PsplitAbis=true -Pw2tCompactApk=true --max-workers=3
out="android/build/distribution/$version"
mkdir -p "$out"
name="W2T-$version-android.apk"
apk="$out/$name"
"$tools/apksigner" sign --ks "$keydir/release.p12" --ks-pass "file:$keydir/release.pass" \
  --ks-key-alias w2t --v4-signing-enabled false --out "$apk" \
  "android/build/outputs/apk/release/W2T-$version-universal-release.apk"
cert=5e960e073fd78752344261c871d4edb5f9d5a8f0e89f18a4c991ab6b27e1a540
"$tools/apksigner" verify --verbose --print-certs "$apk" | grep -F "certificate SHA-256 digest: $cert"
"$tools/zipalign" -c -P 16 4 "$apk"
"$tools/aapt" dump badging "$apk" > "$out/../manifest-check.txt"
grep -F "package: name='com.menis10tec.w2t' versionCode='$code' versionName='$version'" "$out/../manifest-check.txt"
for permission in INTERNET ACCESS_NETWORK_STATE; do
  grep -Fq "uses-permission: name='android.permission.$permission'" "$out/../manifest-check.txt"
done
unzip -Z1 "$apk" > "$out/../apk-entries.txt"
for abi in arm64-v8a armeabi-v7a x86 x86_64; do
  grep -Fxq "lib/$abi/libtdjni.so" "$out/../apk-entries.txt"
done
if grep -E 'application-debuggable|android.permission.(MANAGE_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE|READ_EXTERNAL_STORAGE|READ_MEDIA_)' "$out/../manifest-check.txt"; then
  exit 1
fi
arm="W2T-$version-arm64-v8a.apk"
"$tools/apksigner" sign --ks "$keydir/release.p12" --ks-pass "file:$keydir/release.pass" \
  --ks-key-alias w2t --v4-signing-enabled false --out "$out/$arm" \
  "android/build/outputs/apk/release/W2T-$version-arm64-v8a-release.apk"
"$tools/apksigner" verify --verbose --print-certs "$out/$arm" | grep -F "certificate SHA-256 digest: $cert"
"$tools/zipalign" -c -P 16 4 "$out/$arm"
"$tools/aapt" dump badging "$out/$arm" > "$out/../manifest-check-arm64.txt"
grep -F "package: name='com.menis10tec.w2t' versionCode='$code' versionName='$version'" "$out/../manifest-check-arm64.txt"
grep -Fx "native-code: 'arm64-v8a'" "$out/../manifest-check-arm64.txt"
ln -f "$apk" "$out/W2T-android.apk"
ln -f "$out/$arm" "$out/W2T-arm64-v8a.apk"
(cd "$out" && shasum -a 256 "$name" "$arm" W2T-android.apk W2T-arm64-v8a.apk > SHA256SUMS.txt && shasum -a 256 -c SHA256SUMS.txt)

# Publish all four names with SHA256SUMS.txt on the same vX.Y.Z release.
# The in-app installer checks the GitHub asset digest on that exact tag.
printf 'Stable URLs after publishing as latest\n'
printf 'https://github.com/MeniViner/W2T/releases/latest/download/%s\n' W2T-android.apk W2T-arm64-v8a.apk
