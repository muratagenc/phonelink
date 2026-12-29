#!/bin/bash
# Builds PhoneLink.apk with the SDK tools only (no Gradle, no downloads).
set -e
cd "$(dirname "$0")"
SDK=$HOME/Android/Sdk; BT=$SDK/build-tools/35.0.0; JAR=$SDK/platforms/android-35/android.jar
B=build; rm -rf $B; mkdir -p $B/classes $B/dex
$BT/aapt2 compile --dir app/src/main/res -o $B/res.zip
$BT/aapt2 link -I $JAR --manifest app/src/main/AndroidManifest.xml -o $B/base.apk $B/res.zip
java -m jdk.compiler/com.sun.tools.javac.Main -source 11 -target 11 -Xlint:-options -encoding UTF-8 -cp $JAR -d $B/classes $(find app/src/main/java -name '*.java')
$BT/d8 --min-api 26 --lib $JAR --output $B/dex $(find $B/classes -name '*.class')
(cd $B/dex && zip -q ../base.apk classes.dex)
$BT/zipalign -f 4 $B/base.apk $B/aligned.apk
KS=$HOME/.config/phonelink/release.jks
KSPASS="${PHONELINK_KS_PASS:?set PHONELINK_KS_PASS to your keystore password}"; export KSPASS
if [ ! -f $KS ]; then
  mkdir -p "$(dirname $KS)"
  keytool -genkeypair -keystore $KS -alias phonelink -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KSPASS" -keypass "$KSPASS" -dname "CN=PhoneLink" >/dev/null 2>&1
fi
$BT/apksigner sign --ks $KS --ks-pass env:KSPASS --out $B/PhoneLink.apk $B/aligned.apk
echo "Built $(pwd)/$B/PhoneLink.apk"
