# task130 实际运行命令

中文 · [English](COMMANDS.en.md)

## 构建与 release 单测 / lint / 桌面打包

```bash
cd /tmp/opencode/task130-src
export JAVA_HOME=/mnt/d/tools/jdk-17/usr/lib/jvm/java-17-openjdk-amd64
export ANDROID_HOME=/mnt/d/android-sdk
export ANDROID_SDK_ROOT=/mnt/d/android-sdk
export GRADLE_USER_HOME=/mnt/d/gradle-home
/mnt/d/tools/gradle-8.9/bin/gradle --no-daemon --console=plain \
  -I /mnt/d/tools/reduction-init.gradle.kts \
  -PappVersionCode=108 -PappVersionName=1.0.77 \
  -PupdateManifestUrl=http://8.136.241.1/dsassist/manifest.json \
  :app:testReleaseUnitTest :app:lintRelease :desktop:test :desktop:installDist :app:assembleRelease
```

## 桌面分词：直接调用桌面发行包

```bash
cd /tmp/opencode/task130-src
export JAVA_HOME=/mnt/d/tools/jdk-17/usr/lib/jvm/java-17-openjdk-amd64
CP='desktop/build/install/reduction/lib/*'
$JAVA_HOME/bin/javac -cp "$CP" -d /tmp/opencode/task130-checks \
  /tmp/opencode/task130-checks/DesktopTokenizerCheck.java
$JAVA_HOME/bin/java -cp "/tmp/opencode/task130-checks:$CP" DesktopTokenizerCheck
```

## 桌面派发：直接调用桌面发行包

```bash
cd /tmp/opencode/task130-src
export JAVA_HOME=/mnt/d/tools/jdk-17/usr/lib/jvm/java-17-openjdk-amd64
CP='desktop/build/install/reduction/lib/*'
$JAVA_HOME/bin/javac -cp "$CP" -d /tmp/opencode/task130-checks \
  /tmp/opencode/task130-checks/DesktopDispatchCheck.java
$JAVA_HOME/bin/java -cp "/tmp/opencode/task130-checks:$CP" DesktopDispatchCheck
```

## 额外桌面端到端检查（未全部通过，见 README 第 10 节）

```bash
cd /tmp/opencode/task130-src
export JAVA_HOME=/mnt/d/tools/jdk-17/usr/lib/jvm/java-17-openjdk-amd64
CHROME_PATH=/mnt/d/tools/chrome/chrome-linux64/chrome node tools/desktop-check/run.mjs
```

## APK 对比与签名检查

```bash
cd /home/mindtravel/Reduction
export JAVA_HOME=/mnt/d/tools/jdk-17/usr/lib/jvm/java-17-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"
/mnt/d/android-sdk/build-tools/35.0.0/aapt dump badging dist/Reduction-v1.0.77.apk
/mnt/d/android-sdk/build-tools/35.0.0/aapt dump badging verification/task130/artifacts/Reduction-v1.0.77-task130-rebuild.apk
/mnt/d/android-sdk/build-tools/35.0.0/apksigner verify --verbose --print-certs dist/Reduction-v1.0.77.apk
/mnt/d/android-sdk/build-tools/35.0.0/apksigner verify --verbose --print-certs verification/task130/artifacts/Reduction-v1.0.77-task130-rebuild.apk
```

## 没有执行

```text
tools/release/publish.sh
任何 scp / ssh 上传或清单切换
```

## 旧包哈希

```text
1b5faee8168125293d4170781afa809f88f9e44979add7d80a7773f482df3959  dist/Reduction-v1.0.77.apk
```
