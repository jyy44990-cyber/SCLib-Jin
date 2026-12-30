#!/bin/bash
# 构建「图书馆预约」APK
# 流程：javac(android-35 jar) -> d8 -> aapt 打资源包(生成 resources.arsc + 二进制清单 + res/)
#       -> pack.py 插入 classes.dex 并对齐 -> apksigner 签名
set -e
cd "$(dirname "$0")"

AJ=${AJ:-deps/platform-35/android-35/android.jar}        # 编译用（API 35）
AJ_AAPT=${AJ_AAPT:-deps/platform-33/android-13/android.jar}  # aapt 读资源用（API 33；aapt 读不了 API 35 的新 ResTable 格式）
BT=${BT:-deps/build-tools/android-14}
D8="$BT/lib/d8.jar"
APKSIGNER="$BT/lib/apksigner.jar"
OUTNAME=${OUTNAME:-SCLib-Jin.apk}

rm -rf build && mkdir -p build/classes build/dex build/gen

echo "[1/6] javac 编译"
# 先由 aapt 生成 R.java（要 -S 两套 res：我们的 + MDC 的）
aapt package -f --auto-add-overlay -M AndroidManifest.xml -S res -S res_mdc -A assets -I "$AJ_AAPT" -F build/base.apk -J build/gen > /dev/null
MDC_CP=$(ls mdc-jars/*.jar | tr '\n' ':')
javac --release 8 -nowarn -encoding UTF-8 -cp "$AJ:jni/ort-classes.jar:$MDC_CP" -d build/classes src/cn/sxufe/igolib/*.java build/gen/R.java $(find libr-src -name "*.java")

echo "[2/6] d8 生成 classes.dex"
CLASSES=$(find build/classes -name '*.class')
MDC_JARS=$(ls mdc-jars/*.jar)
java -cp "$D8" com.android.tools.r8.D8 --lib "$AJ" --min-api 26 --output build/dex $CLASSES jni/ort-classes.jar $MDC_JARS 2>&1 | tail -5


echo "[4/6] 插入 classes.dex 并做 4 字节对齐"
python3 pack.py build/base.apk build/dex/classes.dex build/app-aligned.apk

echo "[5/6] 签名 (v1 + v2 + v3)"
if [ ! -f ks.jks ]; then
  keytool -genkeypair -keystore ks.jks -alias igolib -keyalg RSA -keysize 2048 -validity 10000 \
          -storepass android -keypass android -dname "CN=igolib, O=igolib, C=CN" 2>/dev/null
fi
java -cp "$APKSIGNER" com.android.apksigner.ApkSignerTool sign \
     --ks ks.jks --ks-pass pass:android --key-pass pass:android \
     --min-sdk-version 26 --max-sdk-version 34 \
     --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
     --out "$OUTNAME" build/app-aligned.apk

echo "[6/6] 用 aapt 自己校验清单能被正常解析"
aapt dump badging "$OUTNAME" | grep -E "^package|^sdkVersion|^targetSdkVersion|^launchable-activity|^application-label:"

ls -l "$OUTNAME"
echo "构建完成"
