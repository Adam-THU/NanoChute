# NanoChute

**A Skydive-inspired mobile agent runtime for Android.** Give a goal by voice or text, interrupt a pending operation and continue from the screen the user actually sees.

NanoChute v0.2 在会话期间持续采样前台画面。听音、屏幕采样和动作规划可以同时进行。新指令立即使未提交的旧动作失效，已交给 Android 的操作保留。默认入口是**静音文字**，不需要麦克风，也不会外放。

[小米 17 实验与复现](docs/xiaomi17.md) · [运行时、协议与安全边界](docs/runtime.md) · [静音测试工具](tools/quiet.py)

## 在手机上试用

1. 构建并安装 APK，先点 **运行离线模拟**。这会用模拟界面和模型演示改口、丢弃旧动作、执行两步的过程，不接触其他应用。
2. 真实操作需要先启动兼容的模型服务，在 **配置模型** 填写端点与密钥。选择 **静音文字**，允许通知，在无障碍设置里启用 NanoChute。语音模式才需要麦克风权限。
3. 先打开无敏感数据的测试应用，再切到 NanoChute。输入完整目标，例如“先点击底部的秒表，再点击底部的世界时钟”。选择 **开始文字预览**，它会退回上一应用。回到 NanoChute 查看建议，预览不会点按。
4. 结束预览后打开 **允许执行低风险操作**，开始执行会话。一次授权后可连续导航。在通知里回复新的完整目标，或回到应用点 **替换目标**。部分系统会将通知操作折叠。
5. 从通知或应用停止。熄屏也会停止。文字会话上限 150 秒，语音会话上限 5 分钟。请勿依赖语音作为紧急停止按钮。

只在专用测试设备试用。模型和复审都可能出错。请避开私信、支付、真实账户、授权弹窗和敏感页面。只想在实验室静音复测时，也可以使用独立 ADB 探针，直接输入文字或注入 PCM，详见[复现步骤](docs/xiaomi17.md)。

## 持续感知怎样工作

```mermaid
flowchart LR
    Mic[PCM 40 ms] --> Edge[Speech boundaries]
    Edge -->|Cancel old permits| H[Harness]
    Edge --> Audio[Audio model]
    Audio --> H
    Text[Text / notification reply] --> H
    UI[Foreground app] --> Sampler[Window pixels + controls]
    Sampler --> Latest[Latest frame only]
    Latest --> Plan[Planner + review]
    H -->|Goal and history| Plan
    Plan -->|One proposal| H
    H --> Guard[Check turn, window and target]
    Guard -->|If still valid| UI
```

- **看屏**　独立线程每 650 ms 尝试采样。Android 14 及以上可组合窗口截图和控件，Android 13 或关闭截图时使用控件树。旧帧直接被替换。只在规划时把最新观察交给模型。
- **听音**　语音模型直接消费 WAV，可在声段未结束时收到音频前缀。没有任务关键词表、App 脚本或增量转写组件。声学检测只负责分段和暂停。
- **执行**　本机模型先判断任务类型，再从当前页面的真实操作中选择，另一次模型调用复审候选。可点按、滚动、返回、回桌面。有截图时支持归一化坐标点按。提交前复验画面与目标。客户端拦截输入文字到第三方应用的动作及标为敏感的操作。静音文字用于给 Agent 发指令。
- **研究边界**　这是使用并行有限请求的系统级双工原型。模型按需读图，目前没有逐帧视频推理、原生音画双工流、语音播报或自动异构调度。小米 17 已验证系统时钟中的标签切换和改口，尚未验证通用 App 成功率。

## 构建

使用 Python 3.9+、JDK 17、Android SDK Platform 34 和 Build Tools 35.0.0。设置 `JAVA_HOME`、`ANDROID_HOME` 或传入 `--jdk`、`--sdk`。最低版本为 Android 13。构建脚本不连接手机或下载依赖。

```sh
python build.py test
python build.py all
adb install -r /path/to/NanoChute-debug.apk
```

- `test` 运行 JVM 测试。`apk` 仅编译并校验调试签名，`all` 先测试再打包。`--probe` 另生成独立探针 JAR，探针不会进入 APK。
- Windows 默认输出到 `D:/CodexArtifacts/NanoChute`，其他系统为 `~/NanoChuteBuilds`。`--out` 只能选择源码树之外的目录。每次使用新子目录。
- 从 MobiDive 升级时保留应用 ID `io.mobidive.app` 及无障碍服务名。默认构建目录可沿用旧调试签名。曾自定义输出目录的开发者可继续传入原来的 `--out`。
- 仅专用实验机可选 `--lab`，生成可调试 APK，支持从应用私有文件读取本机密钥。普通构建不会加载这些文件。不要分发实验包、设备密钥或签名文件。

## 模型连接

APK 不含模型或推理服务器。本机地址指手机自身，以下为实验配置。

| 通道 | 默认地址 | 模型 ID | 端侧实验 |
| --- | --- | --- | --- |
| 语音 | `http://127.0.0.1:48780/v1` | `audio` | Gemma 4 E2B，接收 `input_audio` |
| 决策 | `http://127.0.0.1:48778/v1` | `intent` | Qwen3-VL-2B，接收 `image_url` 和控件信息 |

回环端点需要兼容 llama.cpp 的 Chat Completions、GBNF 和 `cache_prompt`。外部 HTTPS 端点使用[结构化 JSON 协议](docs/runtime.md)。配置远端时，请确认对方可接收音频、任务、控件文字、历史及所选截图。使用 ADB 反向转发也可能使数据离开手机。默认不保存音频、截图、原始模型请求或手动填写的密钥。
