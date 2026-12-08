#!/usr/bin/env bash
# Builds PlayerRemote.apk (phone) and PlayerRemoteTV.apk (receiver for TVs and tablets).
# Uses only the Android SDK build-tools 30.0.3, platform android-32 and a JDK (11 or 17).
# No Gradle and no internet needed. Runs on Linux, or on Windows in Git Bash:  ./build_apk.sh
set -euo pipefail
cd "$(dirname "$0")"

if command -v cygpath >/dev/null; then
    SDK=$(cygpath -u "${ANDROID_HOME:-$LOCALAPPDATA\\Android\\Sdk}")
    JDK=$(cygpath -u "${JAVA_HOME:-C:\\Program Files\\Java\\jdk-11.0.17}")
else
    SDK=${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK folder}
    JDK=${JAVA_HOME:?Set JAVA_HOME to a JDK folder}
fi
BT="$SDK/build-tools/30.0.3"
JAR="$SDK/platforms/android-32/android.jar"
VERSION_CODE=2
VERSION_NAME=1.2

# The key that signs releases. Updates must be signed with the same key, so back it up and keep it private.
mkdir -p keystore
if [ ! -f keystore/remote.jks ]; then
    "$JDK/bin/keytool" -genkeypair -keystore keystore/remote.jks -alias remote -keyalg RSA \
        -keysize 2048 -validity 10000 -storepass android -keypass android -dname "CN=Player Remote"
fi

# build <module> <package> <min sdk> <output> [assets folder]
build() {
    local module=$1 package=$2 min=$3 apk=$4 assets=${5:-} out=build/apk/$1
    echo "> $apk"
    rm -rf "$out"
    mkdir -p "$out/gen" "$out/classes" "$out/dex"
    # Gradle takes the package from `namespace`; aapt2 needs it in the manifest.
    sed "s#<manifest #<manifest package=\"$package\" #" "$module/src/main/AndroidManifest.xml" > "$out/AndroidManifest.xml"
    "$BT/aapt2" compile --dir "$module/src/main/res" -o "$out/res.zip"
    "$BT/aapt2" link -I "$JAR" --manifest "$out/AndroidManifest.xml" ${assets:+-A "$assets"} \
        --min-sdk-version "$min" --target-sdk-version 32 --version-code $VERSION_CODE --version-name $VERSION_NAME \
        --java "$out/gen" -o "$out/unsigned.apk" "$out/res.zip"
    "$JDK/bin/javac" -encoding UTF-8 -nowarn -source 8 -target 8 -bootclasspath "$JAR" -classpath "$BT/core-lambda-stubs.jar" \
        -d "$out/classes" $(find "$module/src/main/java" "$out/gen" -name '*.java')
    "$JDK/bin/java" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api "$min" --lib "$JAR" \
        --output "$out/dex" $(find "$out/classes" -name '*.class')
    (cd "$out/dex" && "$JDK/bin/jar" uMf ../unsigned.apk classes.dex)
    "$BT/zipalign" -f -p 4 "$out/unsigned.apk" "$out/aligned.apk"
    "$JDK/bin/java" -jar "$BT/lib/apksigner.jar" sign --ks keystore/remote.jks --ks-pass pass:android --key-pass pass:android \
        --out "$apk" "$out/aligned.apk"
    "$JDK/bin/java" -jar "$BT/lib/apksigner.jar" verify "$apk"
}

# The TV receiver serves the same web remote as the PC receivers.
rm -rf build/apk/tv-assets && mkdir -p build/apk/tv-assets
cp pc-receiver/web/remote.html pc-receiver/web/icon.png build/apk/tv-assets/

build app com.btremote.app 28 PlayerRemote.apk
build tv com.btremote.tv 23 PlayerRemoteTV.apk build/apk/tv-assets
echo "Done: $(pwd)/PlayerRemote.apk and PlayerRemoteTV.apk"
