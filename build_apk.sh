#!/usr/bin/env bash
# Builds PlayerRemote.apk using only the Android SDK build-tools + JDK already on this PC.
# No Gradle and no internet needed. Run from Git Bash:  ./build_apk.sh
set -euo pipefail
cd "$(dirname "$0")"

SDK=$(cygpath -u "${ANDROID_HOME:-$LOCALAPPDATA\\Android\\Sdk}")
JDK=$(cygpath -u "${JAVA_HOME:-C:\\Program Files\\Java\\jdk-11.0.17}")
BT="$SDK/build-tools/30.0.3"
JAR="$SDK/platforms/android-32/android.jar"
OUT=build/apk

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "> resources"
# Gradle takes the package from `namespace`; aapt2 needs it in the manifest.
sed 's#<manifest #<manifest package="com.btremote.app" #' app/src/main/AndroidManifest.xml > "$OUT/AndroidManifest.xml"
"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res.zip"
"$BT/aapt2" link -I "$JAR" --manifest "$OUT/AndroidManifest.xml" \
    --min-sdk-version 28 --target-sdk-version 32 --version-code 1 --version-name 1.0 \
    --java "$OUT/gen" -o "$OUT/unsigned.apk" "$OUT/res.zip"

echo "> java"
"$JDK/bin/javac" -encoding UTF-8 -nowarn -source 8 -target 8 -bootclasspath "$JAR" -classpath "$BT/core-lambda-stubs.jar" -d "$OUT/classes" \
    $(find app/src/main/java "$OUT/gen" -name '*.java')

echo "> dex"
"$JDK/bin/java" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 28 --lib "$JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
(cd "$OUT/dex" && "$JDK/bin/jar" uMf ../unsigned.apk classes.dex)

echo "> sign"
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
mkdir -p keystore
if [ ! -f keystore/remote.jks ]; then
    "$JDK/bin/keytool" -genkeypair -keystore keystore/remote.jks -alias remote -keyalg RSA \
        -keysize 2048 -validity 10000 -storepass android -keypass android -dname "CN=Player Remote"
fi
"$JDK/bin/java" -jar "$BT/lib/apksigner.jar" sign --ks keystore/remote.jks --ks-pass pass:android --key-pass pass:android \
    --out PlayerRemote.apk "$OUT/aligned.apk"
"$JDK/bin/java" -jar "$BT/lib/apksigner.jar" verify PlayerRemote.apk

echo "Done: $(pwd)/PlayerRemote.apk"
