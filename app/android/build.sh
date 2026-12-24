#!/usr/bin/env bash
# 手工打包安卓 APK：不依赖 Gradle / Android Studio。
# 用法：bash app/android/build.sh
# 项目路径含中文时 aapt2 会找不到目录，所以中间步骤统一放到纯英文的临时目录里做，
# 最后只把成品 APK 拷回项目根目录。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TOOLS="$ROOT/.tools"
JDK="$TOOLS/jdk-17.0.21.1+2"
BT="$TOOLS/android-16"
SDK="$TOOLS/android-36"

P="$ROOT/app/android"
KS_SRC="$P/keystore/riji-release.keystore"

# 签名口令不进仓库：优先读环境变量 RIJI_KS_PASS，其次读本地文件 keystore/keystore.pass（两者都被 .gitignore 忽略）
KS_PASS="${RIJI_KS_PASS:-}"
if [ -z "$KS_PASS" ] && [ -f "$P/keystore/keystore.pass" ]; then
  KS_PASS="$(tr -d '\r\n' < "$P/keystore/keystore.pass")"
fi

WIN_TMP="$(cygpath -m "${TEMP:-/tmp}")/riji-build"
W="$WIN_TMP"
m() { cygpath -m "$1"; }

export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$PATH"

if [ ! -x "$JDK/bin/javac.exe" ] || [ ! -f "$BT/aapt2.exe" ] || [ ! -f "$SDK/android.jar" ]; then
  echo "Toolchain missing under .tools (need jdk-17.0.21.1+2, android-16, android-36)" >&2
  exit 1
fi

if [ ! -f "$KS_SRC" ] || [ -z "$KS_PASS" ]; then
  echo "Keystore missing: need app/android/keystore/riji-release.keystore and RIJI_KS_PASS (or keystore/keystore.pass)" >&2
  exit 1
fi

# 版本号以 AndroidManifest.xml 为准
VERSION="$(grep -o 'android:versionName="[^"]*"' "$P/AndroidManifest.xml" | head -1 | sed 's/.*="\(.*\)"/\1/')"

echo "[1/7] prepare workspace"
rm -rf "$WIN_TMP"
mkdir -p "$W/project/assets" "$W/out/classes" "$W/out/dex" "$W/out/gen"
cp "$P/AndroidManifest.xml" "$W/project/"
cp -r "$P/res" "$P/src" "$P/tools" "$W/project/"
cp -r "$ROOT/app/www" "$W/project/assets/www"
cp "$KS_SRC" "$W/riji.keystore"

echo "[2/7] aapt2 compile resources"
"$BT/aapt2.exe" compile --dir "$(m "$W/project/res")" -o "$(m "$W/out/res.zip")"

echo "[3/7] aapt2 link"
"$BT/aapt2.exe" link \
  -o "$(m "$W/out/base.apk")" \
  -I "$(m "$SDK/android.jar")" \
  --manifest "$(m "$W/project/AndroidManifest.xml")" \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --java "$(m "$W/out/gen")" \
  "$(m "$W/out/res.zip")"

echo "[4/7] javac"
JAVA_SRCS=()
while IFS= read -r f; do JAVA_SRCS+=("$(m "$f")"); done < <(find "$W/project/src" "$W/out/gen" -name '*.java' | sort)
"$JDK/bin/javac.exe" -encoding UTF-8 -source 8 -target 8 -Xlint:-options \
  -bootclasspath "$(m "$SDK/android.jar")" \
  -d "$(m "$W/out/classes")" \
  "${JAVA_SRCS[@]}"

echo "[5/7] d8 to classes.dex"
CLASSES=()
while IFS= read -r f; do CLASSES+=("$(m "$f")"); done < <(find "$W/out/classes" -name '*.class' | sort)
"$BT/d8.bat" --release --lib "$(m "$SDK/android.jar")" --min-api 26 --output "$(m "$W/out/dex")" "${CLASSES[@]}"

echo "[6/7] repackage apk (resources + web + dex)"
python "$(m "$W/project/tools/package.py")" "$(m "$W/out/base.apk")" "$(m "$W/out/unsigned.apk")" "$(m "$W/project/assets")" "$(m "$W/out/dex")"
"$BT/zipalign.exe" -f -p 4 "$(m "$W/out/unsigned.apk")" "$(m "$W/out/aligned.apk")"

echo "[7/7] sign and verify"
"$BT/apksigner.bat" sign \
  --ks "$(m "$W/riji.keystore")" --ks-key-alias riji \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out "$(m "$W/out/final.apk")" "$(m "$W/out/aligned.apk")"
"$BT/apksigner.bat" verify "$(m "$W/out/final.apk")"

# 根目录只留一份中文名安装包（英文名 riji-v*.apk 是早期多拷的一份，容易看成两个重复文件）
OUT_APK="$ROOT/日迹-v${VERSION}.apk"
cp "$W/out/final.apk" "$OUT_APK"

# 同步一份纯静态站点目录：给网页版/手机浏览器访问用，里面附一份 APK 供安卓下载
SITE="$ROOT/site"
mkdir -p "$SITE/download"
cp -r "$ROOT/app/www/." "$SITE/"
cp "$OUT_APK" "$SITE/download/riji.apk"
# 让 GitHub Pages 原样提供静态文件，不走 Jekyll 处理
: > "$SITE/.nojekyll"
# 生成线上版本清单（“检查更新”读取它）；附 changelog 供前端按当前版本裁剪更新说明
python "$(m "$P/tools/make_version.py")" "$(m "$SITE/version.json")" "$VERSION" "$(m "$P/release-notes.txt")" "$(m "$P/tools/changelog.json")"

rm -rf "$WIN_TMP"

echo "output: $OUT_APK"
unzip -l "$OUT_APK" | tail -n +4 | head -n -2
