#!/usr/bin/env bash
# BYDBridge R12 构建：官方原包 + native 接管层（9 个 so，含 mod 版 libmarsxlog.so）+ 1 dex + 1 receiver。
# R12 相对 R11：仅 manifest 前台服务声明（BridgeFgService exported=true + foregroundServiceType=
# connectedDevice；补 FOREGROUND_SERVICE / FOREGROUND_SERVICE_CONNECTED_DEVICE / POST_NOTIFICATIONS）。
# R11 相对 R10：仅 8007 改为完全异步（接收线程零 join/sleep，工作线程自回执 + 看门狗 10 s 抢锁
# 回 http_timeout，AtomicBoolean 保证只回一次）。8006、ping、9001/9002 语义不变。
# 只增不改 manifest 与原有 dex；包内不含任何 proximity 代码。
# 用法：bash build.sh                     （默认官方包 G:/Files/QQDownload/...9.16.apk）
#       OFFICIAL=/path/x.apk MOD=/path/mod.apk bash build.sh
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
cd "$HERE"
HERE_WIN="$(pwd -W 2>/dev/null || echo "$HERE")"   # 给 Java 工具用 Windows 路径，避免 /f/... 被解析成 \f\...

BT="${ANDROID_BUILD_TOOLS:-E:/wbtools/android-sdk/build-tools/34.0.0}"
JDK="${JDK_HOME:-E:/wbtools/jdk/jdk-17.0.20.1+1}"
ANDROID_JAR="${ANDROID_JAR_PATH:-E:/wbtools/android-sdk/platforms/android-34/android.jar}"
OFFICIAL="${OFFICIAL:?请先 export OFFICIAL=<官方 9.16.1 原包.apk>}"
MOD="${MOD:?请先 export MOD=<提供 9 个 so 的改包.apk>}"
KEY="${SIGNING_KEY:?请先 export SIGNING_KEY=<你的 sign key.pk8>}"
CERT="${SIGNING_CERT:?请先 export SIGNING_CERT=<你的 sign cert.pem>}"
NAME="${NAME:-BYDBridge2-R14}"
OUT="$HERE_WIN/$NAME-signed.apk"

# native 接管层：9 个 so，同一批必须齐全（libmarsxlog 是 libfridagadget/libbsh 的加载入口）
SO_LIST=(
  lib/arm64-v8a/libmarsxlog.so
  lib/arm64-v8a/libfridagadget.so
  lib/arm64-v8a/libbsh.so
  lib/arm64-v8a/libhdex.so
  lib/arm64-v8a/liblsplant.so
  lib/arm64-v8a/libxdl.so
  lib/arm64-v8a/libtransmap.so
  lib/arm64-v8a/libtransmap_ar.so
  lib/arm64-v8a/libtransmap_ru.so
)

export PATH="$JDK/bin:$PATH"
JAVAC="$JDK/bin/javac.exe"
D8="$BT/d8.bat"
ZIPALIGN="$BT/zipalign.exe"
APKSIGNER="$BT/apksigner.bat"

echo "== [0] 环境 =="
[ -f "$OFFICIAL" ] || { echo "[fatal] 找不到官方原包 $OFFICIAL"; exit 2; }
[ -f "$MOD" ] || { echo "[fatal] 找不到 mod 包 $MOD"; exit 2; }
ls -l "$OFFICIAL" | awk '{print "official:", $5, "B"}'
ls -l "$MOD" | awk '{print "mod     :", $5, "B"}'

echo "== [1] javac =="
rm -rf build && mkdir -p build/classes build/dex
"$JAVAC" -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
         -d build/classes src/com/byd/bridge/GuardBridge.java src/com/byd/bridge/BridgeFgService.java

echo "== [2] d8 -> classes2.dex =="
find build/classes -name "*.class" > build/classes.lst
"$D8" --min-api 24 --lib "$ANDROID_JAR" --output build/dex $(cat build/classes.lst)
ls -l build/dex/classes.dex | awk '{print "dex:", $5, "B"}'
mv build/dex/classes.dex build/dex/classes2.dex

echo "== [3] 重打包（改 manifest + 搬 9 个 so + 追加 dex）=="
SO_ARGS=()
for s in "${SO_LIST[@]}"; do SO_ARGS+=(--so "$s"); done
python work/repack.py \
  --official "$OFFICIAL" \
  --so-src "$MOD" \
  "${SO_ARGS[@]}" \
  --dex build/dex/classes2.dex \
  --out build/$NAME-unsigned.apk \
  --report build/compare.txt

echo "== [4] zipalign =="
"$ZIPALIGN" -p -f 4 build/$NAME-unsigned.apk build/$NAME-aligned.apk
"$ZIPALIGN" -c -p -v 4 build/$NAME-aligned.apk | tail -1

echo "== [5] apksigner (v1+v2+v3) =="
rm -f "$OUT" "$OUT.idsig"
"$APKSIGNER" sign --key "$KEY" --cert "$CERT" \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --min-sdk-version 24 --max-sdk-version 35 \
  --out "$OUT" build/$NAME-aligned.apk

echo "== [6] 产物 =="
ls -l "$OUT" | awk '{print "out:", $5, "B", $9}'
"$APKSIGNER" verify --print-certs -v "$OUT" | head -8

echo "== [7] 静态自检 =="
python work/verify.py "$OUT" "$OFFICIAL" "$MOD"
