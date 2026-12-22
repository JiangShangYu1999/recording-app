# 我的录音 · Batch 1.3.2

Gradle Wrapper 8.9，AGP 8.7.3，Kotlin 与 Compose 编译插件 2.0.21，Compose UI 1.7.2，Material 3 1.3.1。Windows 中文目录使用 JDK 21 的 COMPAT 编码，避免 JVM 测试进程无法定位测试类。首次运行需缓存 JUnit 4.13.2 和 Hamcrest 1.3，之后可在构建命令末尾加 `--offline`。

Android 10（API 29）起，编译和目标 API 35。com.example.recordingmvp 是占位包名，正式上架前替换。

在 Android Studio 打开本目录，将 Gradle JDK 设为本机 JDK 21，并配置 Android SDK。需要 Platform 35、Build Tools 34.0.0。用终端构建时，将 `JAVA_HOME` 指向本机 JDK 21，并通过 `ANDROID_HOME` 或本地 `local.properties` 指定 SDK。

在工程目录用 PowerShell 构建和安装。构建按 CPU 架构生成独立 APK，安装前用 `adb shell getprop ro.product.cpu.abi` 查看设备架构。以下以 x86_64 模拟器为例，常见 ARM64 手机使用 `app-arm64-v8a-debug.apk`。

```powershell
.\gradlew.bat assembleDebug lintDebug testDebugUnitTest
adb install -r .\app\build\outputs\apk\debug\app-x86_64-debug.apk
adb shell am start -n com.example.recordingmvp/.MainActivity
```

空闲时点击底部录音即可开始，首次使用需允许麦克风权限。已有录音或待处理文件时只打开录音页。只在获得同意后录制。文件保存在应用私有目录，卸载会丢失。录音过程中退出页面不停止录音。后续更新 Room 表结构时须添加显式迁移，保留已有 ID 和文件映射。

首次使用本地转写时，在「我的 → 设置 → 本地转写模型」手动下载，再到录音详情生成文字稿。模型权重单独存放在应用私有目录。

生成文字稿后，在详情页点「区分说话人」。首次使用需在「我的 → 设置 → 说话人分离模型」下载约 35 MB。点句段上的「纠正」可以调整本句，或为整组改名。名字仅对这条录音有效。重叠语音可能分错，请回听确认。
