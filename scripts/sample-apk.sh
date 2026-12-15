#!/bin/bash
# 生成仅用于本机验收的 Android 示例。签名密钥在测试目录内临时生成。
set -euo pipefail
umask 077
: "${ANDROID_JAR:?请指定 SDK 中的 android.jar}"
out=${1:?用法 sample-apk.sh 测试输出目录}
mkdir -p "$out"
cd "$out"
test ! -e sample.jks || { echo '请使用新的测试目录' >&2; exit 1; }
export SAMPLE_PASSWORD="$(openssl rand -hex 20)"
keytool -genkeypair -alias test -keyalg RSA -keystore sample.jks -storepass:env SAMPLE_PASSWORD \
  -keypass:env SAMPLE_PASSWORD -validity 3 -dname 'CN=Local Test' >/dev/null
cat > Main.java <<'JAVA'
package test.dist.example;
public class Main extends android.app.Activity {
    public void onCreate(android.os.Bundle state) {
        super.onCreate(state);
        android.widget.TextView label = new android.widget.TextView(this);
        label.setText("Distribution test");
        label.setGravity(android.view.Gravity.CENTER);
        setContentView(label);
    }
}
JAVA
javac --release 8 -classpath "$ANDROID_JAR" Main.java
d8 --min-api 26 --lib "$ANDROID_JAR" Main.class
for v in 1 2; do
cat > AndroidManifest.xml <<XML
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="test.dist.example"
 android:versionCode="$v" android:versionName="1.$v">
 <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35"/>
 <application android:label="Distribution">
  <activity android:name=".Main" android:exported="true">
   <intent-filter>
    <action android:name="android.intent.action.MAIN"/>
    <category android:name="android.intent.category.LAUNCHER"/>
   </intent-filter>
  </activity>
 </application>
</manifest>
XML
aapt package -f -M AndroidManifest.xml -I "$ANDROID_JAR" -F "unsigned-$v.apk"
aapt add "unsigned-$v.apk" classes.dex
zipalign -f 4 "unsigned-$v.apk" "aligned-$v.apk"
apksigner sign --ks sample.jks --ks-pass env:SAMPLE_PASSWORD --out "test-$v.apk" "aligned-$v.apk"
done
