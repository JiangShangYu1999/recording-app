# 我的录音 · Batch 2.6.0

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

首次转写请打开「我的 → 设置 → 本地转写模型」，手动下载 SenseVoice（约 163 MB，解压后约 228 MB）。先尝试魔搭，再尝试 GitHub。每次均核对长度和 SHA-256。

Pyannote 与 CAM++ 已内置。在「我的 → 设置 → 说话人分离模型」点「安装模型」，无需联网，安装后占用约 30 MB。已安装的完整模型可直接复用。模型就绪时，新转写成功后自动尝试区分说话人，也可以在详情页手动操作。

在转写句段点「纠正」，可只调本句、只改本录音显示名、关联已有的人物或新建人物。同名人物按编号区分。默认仅保存姓名和关联。征得本人同意后，可勾选保存声纹。后续新录音分离后会尝试识别，高置信结果直接显示，候选需要确认。请回听核实，尤其是噪声、多人重叠或短句。未确认的自动结果不会成为新样本。

在「人物」页可改名、查看关联录音或删除人物。声纹仅保存在本机。删除人物会删除其声纹和关联，保留录音与文字稿。删除录音会删除来源于它的声纹和关联，保留人物与其他录音的样本。

## 构建内置模型

首次构建由 prepareSpeakerAssets 从魔搭 JiangShangYu/recording-app-models 获取小模型和许可，校验后生成到 app/build/generated/speakerAssets。离线构建可在 Gradle 命令后追加 -PspeakerAssets=本机目录，目录需包含以下原始文件，禁止提交二进制或本机配置。

- sherpa-onnx-pyannote-segmentation-3-0.tar.bz2
- 3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx
- LICENSE-campplus.txt
