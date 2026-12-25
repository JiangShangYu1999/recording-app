# 说话人和转写对照测试

本地研究使用 [AliMeeting 中文测试集远场版](https://huggingface.co/datasets/ggfox00000/dia-alimeeting-test)，镜像标注 [CC BY-NC 4.0](https://creativecommons.org/licenses/by-nc/4.0/)。只用于非商业评估，不随产品分发。下载脚本锁定数据版本，取每场开头 90 秒的第一通道，并为其中六场另取第 90 到 180 秒。WAV 和原始 RTTM 在 app/build/meetingTest 中缓存，通过 checksums.txt 校验。运行前要确保该目录没有其他同名后缀的测试文件。

共 12 场会议，4 场三人和 8 场双人，开头共 18 分钟，加上后续片段合计 27 分钟。M8014、M8016、M8017、M8021、M8024、M8027 属于上一批六场，已用于调试。M8015、M8022、M8025、M8028 为首轮新增，收紧补识别条件前已检查过结果。M8023、M8026 在收紧条件后首次验证。结果要按批次分别看。

## 复测

使用 PowerShell 7.4+，准备一台有本项目的 Android 测试模拟器。应用内安装好 SenseVoice 和说话人模型，adb 放入 PATH。在工程根目录执行下列命令。若打算 clean，先 clean 再准备音频。

```powershell
pwsh -File accuracy/prepare.ps1
.\gradlew.bat -I accuracy/test.gradle "-Pandroid.testInstrumentationRunnerArguments.class=com.example.recordingmvp.MeetingAccuracy" connectedDebugAndroidTest
pwsh -File accuracy/results.ps1
pwsh -File accuracy/fragments.ps1
```

额外传入 Gradle 参数 `"-Pandroid.testInstrumentationRunnerArguments.compareDenoise=true"` 可复测 GTCRN 后固定阈值分离结果。测试不上传音频，不读取个人录音，不写入声纹库。日志只包含公开样本编号、得分和统计。常规仪器测试不加 accuracy/test.gradle，会议数据不会进入普通 APK。

## 指标

- DER 每 10 毫秒采样，包含重叠、漏检、误报和混淆，不忽略发言边界。按全场最优标签排列匹配，分母为参考发言人帧数。未分配标签按未检出处理。base 使用 2.8.2 的自适应聚类，current 在相同输出上评估 2.8.3 补识别。ms 记录初次分离耗时，extra 是新增步骤耗时，均不含解码、ASR、评分和身份匹配。
- 声纹单独使用标注区间，前 45 秒登记，后 45 秒查询。legacy 模拟 2.8.1 的选段，current 使用 2.8.2 起的筛选。每人只有一个样本来源，无人工纠正。correct 和 wrong 包含候选及自动标记。missing 表示没有注册或查询片段，abstain 表示未达匹配条件。负例移除本人后以其他人的声纹作干扰，unknown=missing 表示无干扰人物或查询不足 3 秒。这项无法代表跨设备、跨日期的真实自动认人能力。
- CER 使用 [Google FLEURS](https://huggingface.co/datasets/google/fleurs) 三段内置朗读及应用校订稿，忽略标点和空白并统一 6 与六。按编辑距离除以参考字数。校订稿参与过示例制作，仅用于回归。
- 仪器测试还校验纯静音与朗读后的长静音。通过测试表示执行完整且断言成立，发布前仍需核对每场指标、拒识数和误认数。


## Batch 2.8.4 孤立片段复核

单独运行这项对照可以使用以下命令。

```powershell
pwsh -File accuracy/prepare.ps1
.\gradlew.bat -I accuracy/test.gradle "-Pandroid.testInstrumentationRunnerArguments.class=com.example.recordingmvp.MeetingAccuracy#compareFragments" connectedDebugAndroidTest
pwsh -File accuracy/fragments.ps1
```

以 2.8.3 为 old，以 2.8.4 为 new。对同一条波形先执行原有分离和补识别条件判断，发生补识别时再按旧规则重算聚类并校验新版输出。没有触发补识别的样本继续使用初次分离结果。分别统计起始和后续片段的时间错误率、人数判断正确数。人数正确只表示数量吻合，不能证明每句话都分对了。后续 6 段取自同一批会议的不同时间，不代表新房间或新讲话人。holdout.txt 校验后续片段的 WAV，时间标注复用原会议 RTTM 并扣除 90 秒，跨越边界的发言截取到窗口内。
