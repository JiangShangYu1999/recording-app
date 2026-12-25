# 我的录音 · Batch 2.8.4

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

Pyannote 与 CAM++ 已内置。在「我的 → 设置 → 说话人分离模型」点「安装模型」，无需联网，安装后占用约 30 MB。已安装的完整模型可直接复用。新转写成功后会尝试从安装包安装缺失的说话人模型，模型就绪后自动尝试区分说话人，也可以在详情页手动操作。

点文字稿上方的说话人名称，可只调本句、只改本录音显示名、关联已有的人物或新建人物。同名人物按编号区分。默认仅保存姓名和关联。征得本人同意后，可勾选保存声纹。后续新录音分离后会尝试识别，高置信结果直接显示，候选需要确认。请回听核实，尤其是噪声、多人重叠或短句。未确认的自动结果不会成为新样本。

在「人物」页可改名、查看关联录音或删除人物。声纹仅保存在本机。删除人物会删除其声纹和关联，保留录音与文字稿。删除录音会删除来源于它的声纹和关联，保留人物与其他录音的样本。

## 人物管理和转写降噪

Room v6 新增人物备注、标签、字形头像配色和筛选偏好。默认正常识别。在人物页点「编辑」设置偏好，在录音详情点「按人物偏好筛选文字稿」才会标出重点、隐藏忽略人物的明确句段。候选、未知和混合句段保留，点击显示全部即可恢复。播放使用原始录音。

在「人物 → 对话」按关键词搜索该人物的历史句段，点击回听。在「声纹」可回听样本出处、单独删除样本。回听会从对应时间开始继续播放。通过「更多」可合并同一人的重复条目。合并保留目标资料，转移关联，声纹最多保留 30 条。合并和删除需要确认且不可撤销。

生成、继续或重试转写时默认开启「本次转写使用 AI 降噪」，可以手动取消勾选。内置 GTCRN 仅处理本次送给转写器的声音，无法运行时回退到低频滤波。不会改写音频或已有文字稿。目标人声提取模型未随应用发布。

## 构建内置模型

首次构建由 prepareSpeakerAssets 从魔搭 JiangShangYu/recording-app-models 获取说话人模型和许可，从 sherpa-onnx GitHub Releases 获取 GTCRN 和 Silero VAD，校验后生成到 app/build/generated/speakerAssets。离线构建可在 Gradle 命令后追加 -PspeakerAssets=本机目录，目录需包含以下原始文件，禁止提交二进制或本机配置。

- sherpa-onnx-pyannote-segmentation-3-0.tar.bz2
- 3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx
- LICENSE-campplus.txt
- gtcrn_simple.onnx
- silero_vad.onnx

## 逐字回听与自动转写

录音页「保存后自动转写」默认开启。SenseVoice 已就绪时，新录音正常保存后在本机启动转写和降噪。恢复中断录音或重复保存不会触发。模型尚未下载时，请安装后从详情手动生成。Room v7 仅追加句段时间戳，旧稿可按需补齐，仅在文字和时间范围一致时补写。缺少可靠时间戳时按段回听。

## 首页试听示例

「自然漫游」采用 [Google FLEURS](https://huggingface.co/datasets/google/fleurs) 中文验证集 cmn_hans_cn dev，许可为 [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)。原片段编号为 10149760684641961155、10291819997967779677、10338323678123157612。经转码、拼接、插入静音和文字校订，A/B/C 为演示标签。示例使用预制稿，不写入个人录音库，不登记声纹。

Windows 首次构建需要 PowerShell 7、tar.exe 和网络。可提前执行 pwsh -NoProfile -File app/prepareDemo.ps1 缓存素材，再离线构建。Gradle 校验生成的 WAV 长度和 SHA-256。音频只在构建目录生成，手机端无需联网。

[说话人分离、声纹匹配和转写对照测试](accuracy/README.md) 使用独立测试素材，不增加正式安装包中的音频或模型。

## 远场说话人补识别

对至少 12 秒的录音，原分离结果覆盖不足 75% 时才尝试本地 Silero VAD。若检测到至少 8 秒人声，原分离结果比检测结果少至少 4 秒且覆盖不到检测人声的 75%，才用原始音频和 CAM++ 重分组。补识别不写入登记声纹，不修改原音，不主动重跑已完成的录音。手动确认保存声纹时仍使用原有同意流程。

模型取自 [sherpa-onnx 的 Silero VAD](https://k2-fsa.github.io/sherpa/onnx/vad/silero-vad.html)，随包提供 [MIT 许可](app/src/main/assets/licenses/Silero-VAD.txt)。首次构建自动下载并校验 SHA-256，手机侧无需下载该模型。


## 补识别后的短片段复核

仅当补识别给出三组、其中一组只有一段不足 3.6 秒的发言，且共有 6 到 128 个声学样本时，额外检查一次。先找有多个片段支持的声音分组，再用这些分组的平均特征核对每个片段。支持不足或出现匹配很弱的片段时保留原分组。只处理本次分离的内存数据，无新模型、无后台批量重算。已有人工纠正和登记声纹不变。
