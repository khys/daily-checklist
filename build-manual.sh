#!/bin/bash
# Gradleを使わず Android SDK build-tools だけで APK を作るスクリプト
set -e
cd "$(dirname "$0")"
TC="${ANDROID_TOOLCHAIN:-$HOME/workspace/android-toolchain}"
export JAVA_HOME="${JAVA_HOME:-$TC/jdk}"
BT="$TC/sdk/build-tools/34.0.0"
AJAR="$TC/sdk/platforms/android-34/android.jar"
PATH="$JAVA_HOME/bin:$BT:$PATH"
OUT=build-manual; rm -rf "$OUT"; mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "[1/6] aapt2 compile"
aapt2 compile --dir app/src/main/res -o "$OUT/res.zip"
echo "[2/6] aapt2 link"
aapt2 link -o "$OUT/unsigned.apk" -I "$AJAR" --manifest app/src/main/AndroidManifest.xml \
  --java "$OUT/gen" --min-sdk-version 24 --target-sdk-version 34 --version-code 7 --version-name 1.6 "$OUT/res.zip"
echo "[3/6] javac"
find app/src/main/java "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -cp "$AJAR" -d "$OUT/classes" @"$OUT/sources.txt" 2>/dev/null || \
javac -encoding UTF-8 -cp "$AJAR" -d "$OUT/classes" @"$OUT/sources.txt"
echo "[4/6] d8"
d8 --lib "$AJAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
echo "[5/6] package + zipalign"
cp "$OUT/unsigned.apk" "$OUT/withdex.apk"
(cd "$OUT/dex" && zip -q "../withdex.apk" classes.dex)
zipalign -f 4 "$OUT/withdex.apk" "$OUT/aligned.apk"
echo "[6/6] sign (unified key)"
# 中央管理の統一署名鍵で署名する (v1.6 でプロジェクト固有の debug.keystore から移行。
# 旧鍵ファイルは残してあるが今後のビルドでは使わない)。鍵とパスワードは
# リポジトリ/Drive に出さないこと。鍵が無い場合は勝手に代替鍵を作らず、
# エラーで止める (別鍵で署名すると上書きインストールできなくなるため)。
UNIFIED_KS="${MUSE_UNIFIED_KS:-$HOME/workspace/signing/muse-unified.keystore}"
UNIFIED_PW_FILE="${MUSE_UNIFIED_PW_FILE:-$HOME/workspace/signing/.keystore-password}"
if [ ! -f "$UNIFIED_KS" ] || [ ! -f "$UNIFIED_PW_FILE" ]; then
  echo "ERROR: unified signing key not found: $UNIFIED_KS" >&2
  exit 1
fi
MUSE_KS_PASS="$(head -n 1 "$UNIFIED_PW_FILE")"
export MUSE_KS_PASS
apksigner sign --ks "$UNIFIED_KS" --ks-key-alias muse \
  --ks-pass env:MUSE_KS_PASS --key-pass env:MUSE_KS_PASS \
  --out DailyChecklist.apk "$OUT/aligned.apk"
unset MUSE_KS_PASS
apksigner verify --print-certs DailyChecklist.apk | head -3
ls -la DailyChecklist.apk
