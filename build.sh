#!/bin/sh
# Builds ReelGrab v3.0 APK using kotlinc 2.1.0, Android API 34 SDK, and official D8 desugaring.
set -e

TOOLCHAIN="${TOOLCHAIN:-../toolchain}"
SDK="${ANDROID_JAR:-$TOOLCHAIN/android.jar}"
R8_JAR="${R8_JAR:-$TOOLCHAIN/r8.jar}"
KOTLIN_HOME="${KOTLIN_HOME:-$TOOLCHAIN/kotlinc}"

rm -rf build && mkdir -p build/dex

# 1. Compile Kotlin sources against Android API 34
java -Xmx1024m -jar "$KOTLIN_HOME/lib/kotlin-compiler.jar" \
  src \
  -nowarn -no-reflect \
  -classpath "$SDK" \
  -jvm-target 1.8 \
  -Xlambdas=class -Xsam-conversions=class \
  -d build/app.jar

# 2. Strip multi-release META-INF/versions from kotlin-stdlib before D8
python3 -c '
import zipfile, sys
with zipfile.ZipFile(sys.argv[1], "r") as zin, zipfile.ZipFile(sys.argv[2], "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        if not item.filename.startswith("META-INF/versions/"):
            zout.writestr(item, zin.read(item.filename))
' "$KOTLIN_HOME/lib/kotlin-stdlib.jar" build/std.jar

# 3. Convert to DEX with official Google D8 (properly desugars all invokedynamic/LambdaMetafactory!)
java -Xmx1024m -cp "$R8_JAR" com.android.tools.r8.D8 \
  --release \
  --min-api 29 \
  --lib "$SDK" \
  --output build/dex \
  build/app.jar build/std.jar

# 4. Package resources and assets with aapt against Android API 34
aapt package -f -M AndroidManifest.xml -S res -A assets -I "$SDK" -F build/unsigned.apk
(cd build/dex && aapt add ../unsigned.apk classes.dex >/dev/null)

# 5. Page-align (4-byte zipalign) and sign with v1 + v2 + v3 APK Signature Schemes
zipalign -f -p 4 build/unsigned.apk build/aligned.apk
[ -f "$TOOLCHAIN/debug.keystore" ] || keytool -genkeypair \
  -keystore "$TOOLCHAIN/debug.keystore" \
  -storepass android -keypass android \
  -alias key -keyalg RSA -keysize 2048 \
  -validity 10000 -dname "CN=ReelGrab"

apksigner sign \
  --ks "$(cd "$TOOLCHAIN" && pwd)/debug.keystore" \
  --ks-pass pass:android \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$PWD/build/ReelGrab.apk" \
  "$PWD/build/aligned.apk"

apksigner verify -v "$PWD/build/ReelGrab.apk"
