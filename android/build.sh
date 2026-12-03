#!/bin/bash
set -e
SDK=/home/user/android-sdk
BT=$SDK/build-tools/34.0.0
AJ=$SDK/platforms/android-34/android.jar
ROOT=$(cd "$(dirname "$0")" && pwd)
OUT=$ROOT/build
rm -rf "$OUT"; mkdir -p "$OUT/gen" "$OUT/obj" "$OUT/dex"

echo "[1/6] aapt2 compile"
$BT/aapt2 compile --dir "$ROOT/res" -o "$OUT/res.zip"

echo "[2/6] aapt2 link"
$BT/aapt2 link -o "$OUT/base.apk" -I "$AJ" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --java "$OUT/gen" \
  -R "$OUT/res.zip" \
  --auto-add-overlay

echo "[3/6] javac"
find "$ROOT/src" -name '*.java' > "$OUT/sources.txt"
find "$OUT/gen" -name 'R.java' >> "$OUT/sources.txt"
if ! /home/user/jdk17/bin/javac -source 8 -target 8 -encoding UTF-8 -nowarn \
  -classpath "$AJ" \
  -d "$OUT/obj" \
  @"$OUT/sources.txt" 2>"$OUT/javac.err"; then
  echo "!! javac 编译失败"
  grep -v "^warning:" "$OUT/javac.err" | head -40
  exit 1
fi
grep -v "^warning:" "$OUT/javac.err" | grep -v "^Note:" | head -10 || true

echo "[4/6] d8"
find "$OUT/obj" -name '*.class' > "$OUT/classes.txt"
$BT/d8 --lib "$AJ" --min-api 21 --output "$OUT/dex" @"$OUT/classes.txt"

echo "[5/6] 打包 dex"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
cd "$OUT"
zip -q -j "$OUT/unsigned.apk" "$OUT/dex/classes.dex"

echo "[6/6] 对齐 + 签名"
$BT/zipalign -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
if [ ! -f "$ROOT/keystore.jks" ]; then
  /home/user/jdk17/bin/keytool -genkeypair -keystore "$ROOT/keystore.jks" -alias rc2bridge \
    -keyalg RSA -keysize 2048 -validity 10950 \
    -storepass rc2bridge -keypass rc2bridge \
    -dname "CN=RC2 Bridge, O=Local, C=CN" 2>/dev/null
fi
$BT/apksigner sign --ks "$ROOT/keystore.jks" \
  --ks-pass pass:rc2bridge --key-pass pass:rc2bridge \
  --out "$ROOT/RC2网桥.apk" "$OUT/aligned.apk"

ls -lh "$ROOT/RC2网桥.apk"
echo "=== 验证 ==="
$BT/apksigner verify --print-certs "$ROOT/RC2网桥.apk" 2>&1 | head -5
