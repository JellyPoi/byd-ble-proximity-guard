#!/usr/bin/env bash
# BydGuard 构建脚本（Windows Git Bash 可跑，无 Gradle、无第三方依赖）
# 产物：<本目录>/BydGuard-v12b30.apk
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE"   # aapt2 在 Windows 下不认非 ASCII 绝对路径，全部用相对路径
JDK="${JDK_HOME:-E:/wbtools/jdk/jdk-17.0.20.1+1}"
BT="${ANDROID_BUILD_TOOLS:-E:/wbtools/android-sdk/build-tools/34.0.0}"
ANDROID_JAR="${ANDROID_JAR_PATH:-E:/wbtools/android-sdk/platforms/android-34/android.jar}"
KEY="${SIGNING_KEY:?请先 export SIGNING_KEY=<你的 sign key.pk8>}"
CERT="${SIGNING_CERT:?请先 export SIGNING_CERT=<你的 sign cert.pem>}"

export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$BT:$PATH"

OUT="build"
APK="BydGuard-v12b52.apk"
# 构建前备份上一版（v12b20），防止 :rm -f "$APK" 之外的回退包被毁
[ -f BydGuard-v12b20.apk ] && cp -p BydGuard-v12b20.apk BydGuard-v12b20-rollback.apk

echo "== 0. 清理 =="
# 默认只删产物（2~3 项），远离批量删除阈值，避免每次弹授权
# 需要全清时：FULL_CLEAN=1 bash build.sh
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/apk"
if [ "${FULL_CLEAN:-0}" = "1" ]; then
  N=$(find "$OUT" -mindepth 1 2>/dev/null | wc -l | tr -d ' ')
  echo "   全清 $N 项（手动触发，可能弹一次授权）"
  rm -rf "$OUT/classes" "$OUT/dex" "$OUT/apk" "$OUT/res.zip" 2>/dev/null
  mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/apk"
else
  rm -f "$OUT/dex/"*.dex "$OUT/apk/"*.apk "$OUT/res.zip" 2>/dev/null
  echo "   只清产物（默认，避免弹授权）"
fi

echo "== 1. aapt2 compile 资源 =="
"$BT/aapt2.exe" compile --dir "res" -o "$OUT/res.zip"

echo "== 2. aapt2 link 生成 base.apk =="
"$BT/aapt2.exe" link \
  -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "AndroidManifest.xml" \
  -R "$OUT/res.zip" \
  --min-sdk-version 28 \
  --target-sdk-version 28 \
  --version-code 58 \
  --version-name 1.2b52 \
  --auto-add-overlay

echo "== 3. javac 编译 Java 源码 =="
SRC_LIST="$OUT/sources.txt"
: > "$SRC_LIST"
find "src" -name '*.java' > "$SRC_LIST"
wc -l "$SRC_LIST"
"$JDK/bin/javac.exe" -J-Duser.language=en -J-Duser.country=US \
  -encoding UTF-8 -source 8 -target 8 -Xlint:-options \
  -bootclasspath "$ANDROID_JAR" \
  -d "$OUT/classes" \
  @"$SRC_LIST"

echo "== 4. d8 生成 classes.dex =="
CLASS_LIST="$OUT/classes.txt"
: > "$CLASS_LIST"
find "$OUT/classes" -name '*.class' > "$CLASS_LIST"
"$BT/d8.bat" --release --min-api 28 --lib "$ANDROID_JAR" \
  --output "$OUT/dex" @"$CLASS_LIST"

ls -l "$OUT/dex/classes.dex"

echo "== 5. 打包 classes.dex 进 APK（resources.arsc / dex 不压缩）=="
cat > "$OUT/adddex.py" <<'PY'
import sys, zipfile
base, dex, dst = sys.argv[1], sys.argv[2], sys.argv[3]
src = zipfile.ZipFile(base, 'r')
out = zipfile.ZipFile(dst, 'w')
for info in src.infolist():
    data = src.read(info.filename)
    name = info.filename
    if name == 'resources.arsc' or name.endswith('.dex'):
        zi = zipfile.ZipInfo(name, date_time=info.date_time)
        zi.compress_type = zipfile.ZIP_STORED
        zi.external_attr = info.external_attr
        zi.internal_attr = info.internal_attr
        zi.create_system = info.create_system
        out.writestr(zi, data)
        print("STORED  ", name, len(data))
    else:
        out.writestr(info, data)
dexdata = open(dex, 'rb').read()
zi = zipfile.ZipInfo('classes.dex', date_time=(2026, 1, 1, 0, 0, 0))
zi.compress_type = zipfile.ZIP_STORED
zi.external_attr = 0o644 << 16
out.writestr(zi, dexdata)
print("STORED   classes.dex", len(dexdata))
out.close()
src.close()
PY
python "$OUT/adddex.py" "$OUT/base.apk" "$OUT/dex/classes.dex" "$OUT/unsigned.apk"

echo "== 6. zipalign =="
"$BT/zipalign.exe" -p -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/zipalign.exe" -c -p 4 "$OUT/aligned.apk"

echo "== 7. apksigner 签名（key.pk8 + cert.pem）=="
rm -f "$APK"
"$BT/apksigner.bat" sign \
  --key "$KEY" \
  --cert "$CERT" \
  --min-sdk-version 28 \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$APK" \
  "$OUT/aligned.apk"

echo "== 8. 校验 =="
"$BT/apksigner.bat" verify --print-certs "$APK"
"$BT/aapt2.exe" dump badging "$APK" | head -5
ls -l "$APK"
echo "== DONE: $APK =="
