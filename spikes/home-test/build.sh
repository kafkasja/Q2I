set -e
export JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"
cd "$(dirname "$0")"
SDK="$LOCALAPPDATA/Android/Sdk"; BT="$SDK/build-tools/36.0.0"; JAR="$SDK/platforms/android-36/android.jar"; JBR="/c/Program Files/Android/Android Studio/jbr/bin"
rm -rf out && mkdir -p out/classes out/dex
"$BT/aapt2.exe" compile --dir res -o out/res.zip
"$BT/aapt2.exe" link -o out/unsigned.apk -I "$JAR" --manifest AndroidManifest.xml --min-sdk-version 32 --target-sdk-version 34 out/res.zip
"$JBR/javac.exe" -source 11 -target 11 -classpath "$JAR" -d out/classes $(find src -name '*.java') 2>&1 | grep -v warning || true
"$BT/d8.bat" --lib "$JAR" --min-api 32 --output out/dex $(find out/classes -name '*.class')
cp out/unsigned.apk out/withdex.apk && "$JBR/jar.exe" -uMf out/withdex.apk -C out/dex classes.dex
"$BT/zipalign.exe" -f 4 out/withdex.apk out/aligned.apk
"$BT/apksigner.bat" sign --ks "$USERPROFILE/.android/debug.keystore" --ks-pass pass:android --out out/q2i-spike.apk out/aligned.apk
echo BUILT; ls -la out/q2i-spike.apk
