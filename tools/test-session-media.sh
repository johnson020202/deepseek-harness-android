#!/bin/bash
# Self-instrumenting media smoke APK only; no Gradle build or product APK.
set -eu
root="$(cd "$(dirname "$0")/.." && pwd)"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
: "${ANDROID_SERIAL:?Choose the adb device for synthetic test fixtures}"
t="$(mktemp -d)"
pkg="com.deepseek.dsh.mediasmoke.t${t##*.}"
installed=0
cleanup() {
    if [ "$installed" = 1 ]; then adb uninstall "$pkg" || exit 1; fi
    rm -rf "$t"
}
trap cleanup EXIT
mkdir "$t/classes" "$t/dex" "$t/assets"
bt="$sdk/build-tools/35.0.0"
jarfile="$sdk/platforms/android-35/android.jar"
javac --release 8 -cp "$jarfile" -d "$t/classes" "$root/app-shell/app/src/main/java/com/deepseek/dsh/android/SessionMediaFiles.java" "$root/app-shell/app/src/main/java/com/deepseek/dsh/android/SessionMedia.java" "$root/tools/SessionMediaSmoke.java"
jar cf "$t/test.jar" -C "$t/classes" .
"$bt/d8" --min-api 26 --lib "$jarfile" --output "$t/dex" "$t/test.jar"
ffmpeg="${FFMPEG:-ffmpeg}"
"$ffmpeg" -loglevel error -f lavfi -i color=c=blue:s=96x64:d=2 -pix_fmt yuv420p -c:v libx264 "$t/assets/sample.mp4"
"$ffmpeg" -loglevel error -i "$t/assets/sample.mp4" -frames:v 1 "$t/assets/sample.png"
"$ffmpeg" -loglevel error -f lavfi -i anullsrc -t 0.2 -c:a aac "$t/assets/audio.mp4"
cat > "$t/AndroidManifest.xml" <<EOF
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35"/>
    <application android:testOnly="true" android:allowBackup="false"/>
    <instrumentation android:name="com.deepseek.dsh.android.SessionMediaSmoke" android:targetPackage="$pkg"/>
</manifest>
EOF
"$bt/aapt" package -f -M "$t/AndroidManifest.xml" -I "$jarfile" -A "$t/assets" -F "$t/raw.apk"
(cd "$t/dex" && zip -q "$t/raw.apk" classes.dex)
"$bt/zipalign" -f 4 "$t/raw.apk" "$t/test.apk"
keytool -genkeypair -keystore "$t/test.p12" -storepass android -keypass android -alias smoke -keyalg RSA -keysize 2048 -validity 2 -dname CN=MediaSmoke
"$bt/apksigner" sign --ks "$t/test.p12" --ks-pass pass:android "$t/test.apk"
adb install --user current -t "$t/test.apk"
installed=1
result="$(adb shell am instrument --user current -w "$pkg/com.deepseek.dsh.android.SessionMediaSmoke")"
printf '%s\n' "$result"
grep -Fxq 'INSTRUMENTATION_CODE: -1' <<<"$result"
