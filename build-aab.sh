#!/bin/bash
# Play Console 内部テスト用 AAB を手作業で作るスクリプト。
# 先に build-manual.sh を実行して dex とコンパイル済みリソースを用意すること。
# 生成物: DailyChecklist.aab（統一署名鍵で署名。Play ではアップロード鍵）
# バージョン: versionCode 9 / versionName 1.8 (build-manual.sh と合わせて変更)
set -e
cd "$(dirname "$0")"
TC="${ANDROID_TOOLCHAIN:-$HOME/workspace/android-toolchain}"
export JAVA_HOME="${JAVA_HOME:-$TC/jdk}"
BT="$TC/sdk/build-tools/36.0.0"
AJAR="$TC/sdk/platforms/android-36/android.jar"
PATH="$JAVA_HOME/bin:$BT:$PATH"
OUT=build-manual
AAB_OUT=build-aab
BUNDLETOOL="${BUNDLETOOL:-$TC/dl/bundletool-all-1.18.3.jar}"

if [ ! -f "$OUT/dex/classes.dex" ] || [ ! -f "$OUT/res.zip" ]; then
  echo "ERROR: run build-manual.sh first" >&2
  exit 1
fi
if [ ! -f "$BUNDLETOOL" ]; then
  echo "ERROR: bundletool not found: $BUNDLETOOL" >&2
  exit 1
fi
# 署名鍵は build-manual.sh と同じ環境変数方式。鍵とパスワードは
# リポジトリ/Drive に出さないこと。鍵が無い場合は勝手に代替鍵を作らず、
# エラーで止める (別鍵で署名すると Play のアップロード鍵と食い違うため)。
UNIFIED_KS="${MUSE_UNIFIED_KS:-$HOME/workspace/signing/muse-unified.keystore}"
UNIFIED_PW_FILE="${MUSE_UNIFIED_PW_FILE:-$HOME/workspace/signing/.keystore-password}"
if [ ! -f "$UNIFIED_KS" ] || [ ! -f "$UNIFIED_PW_FILE" ]; then
  echo "ERROR: unified signing key not found: $UNIFIED_KS" >&2
  exit 1
fi

rm -rf "$AAB_OUT"; mkdir -p "$AAB_OUT/base/manifest" "$AAB_OUT/base/dex"

echo "[1/4] aapt2 link (proto format)"
aapt2 link --proto-format -o "$AAB_OUT/proto.apk" -I "$AJAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --min-sdk-version 24 --target-sdk-version 36 \
  --version-code 9 --version-name 1.8 --auto-add-overlay \
  "$OUT/res.zip"

echo "[2/4] assemble base module"
(cd "$AAB_OUT" && unzip -q -o proto.apk -d proto && \
  mv proto/AndroidManifest.xml base/manifest/AndroidManifest.xml && \
  mv proto/res base/res && mv proto/resources.pb base/resources.pb)
cp "$OUT/dex/classes"*.dex "$AAB_OUT/base/dex/"
(cd "$AAB_OUT/base" && zip -q -r ../base.zip .)

echo "[3/4] bundletool build-bundle + validate"
java -jar "$BUNDLETOOL" build-bundle --modules="$AAB_OUT/base.zip" \
  --output="$AAB_OUT/unsigned.aab" --overwrite
java -jar "$BUNDLETOOL" validate --bundle="$AAB_OUT/unsigned.aab"

echo "[4/4] sign (upload key)"
MUSE_KS_PASS="$(head -n 1 "$UNIFIED_PW_FILE")"
export MUSE_KS_PASS
cp "$AAB_OUT/unsigned.aab" DailyChecklist.aab
jarsigner -keystore "$UNIFIED_KS" -storepass:env MUSE_KS_PASS \
  -keypass:env MUSE_KS_PASS -sigalg SHA256withRSA -digestalg SHA-256 \
  DailyChecklist.aab muse
unset MUSE_KS_PASS
jarsigner -verify DailyChecklist.aab
java -jar "$BUNDLETOOL" validate --bundle=DailyChecklist.aab
ls -la DailyChecklist.aab
