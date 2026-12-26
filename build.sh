#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
sdk=${ANDROID_HOME:-"$HOME/android-sdk"}
export PATH="$sdk/build-tools/36.0.0:$PATH"
jar="$sdk/platforms/android-36/android.jar"
test -f "$jar"
umask 077
mkdir -p build
out=$(mktemp -d build/run.XXXXXXXX)
trap 'rm -rf -- "$out"' EXIT
mkdir "$out"/{gen,obj,dex}
aapt2 compile --dir res -o "$out/res.zip"
aapt2 link -I "$jar" --manifest AndroidManifest.xml --java "$out/gen" -o "$out/base.apk" "$out/res.zip"
mapfile -d '' sources < <(find src "$out/gen" -name '*.java' -print0)
javac --release 11 -cp "$jar" -d "$out/obj" "${sources[@]}"
mapfile -d '' classes < <(find "$out/obj" -name '*.class' -print0)
d8 --lib "$jar" --min-api 36 --output "$out/dex" "${classes[@]}"
zip -qj "$out/base.apk" "$out/dex/classes.dex"
zipalign -f 4 "$out/base.apk" "$out/aligned.apk"
if [[ -n ${ISLAND_KEYSTORE:-} ]]; then
  apksigner sign --ks "$ISLAND_KEYSTORE" --out "$out/app.apk" "$out/aligned.apk"
else
  key=debug.keystore
  if [[ ! -f "$key" ]]; then
    keytool -genkeypair -keystore "$key" -keyalg RSA -keysize 3072 -validity 3650 -alias androiddebugkey -storepass android -keypass android -dname 'CN=Local development'
  fi
  apksigner sign --ks "$key" --ks-pass pass:android --out "$out/app.apk" "$out/aligned.apk"
fi
apksigner verify "$out/app.apk"
mv "$out/app.apk" islandbridge.apk
if [[ -f "$out/app.apk.idsig" ]];then mv "$out/app.apk.idsig" islandbridge.apk.idsig;fi
