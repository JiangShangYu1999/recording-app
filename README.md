# 我的录音 · Batch 1.3.2

Gradle Wrapper 8.9，AGP 8.7.3，Kotlin 与 Compose 编译插件 2.0.21，Compose UI 1.7.2，Material 3 1.3.1。Windows 中文目录使用 JDK 21 的 COMPAT 编码，避免 JVM 测试进程无法定位测试类。首次运行需缓存 JUnit 4.13.2 和 Hamcrest 1.3，之后可在构建命令末尾加 `--offline`。

Android 10（API 29）起，编译和目标 API 35。com.example.recordingmvp 是占位包名，正式上架前替换。

在 Android Studio 打开本目录，将 Gradle JDK 设为本机 JDK 21，并配置 Android SDK。需要 Platform 35、Build Tools 34.0.0。用终端构建时，将 `JAVA_HOME` 指向本机 JDK 21，并通过 `ANDROID_HOME` 或本地 `local.properties` 指定 SDK。

在工程目录用 PowerShell 构建和安装，以下命令假设只有一个测试设备。

```powershell
.\gradlew.bat assembleDebug lintDebug testDebugUnitTest
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
adb shell am start -n com.example.recordingmvp/.MainActivity
```

点击底部录音后点开始录音。只在获得同意后录制。文件保存在应用私有目录，卸载会丢失。录音过程中退出页面不停止录音。后续更新 Room 表结构时须添加显式迁移，保留已有 ID 和文件映射。
