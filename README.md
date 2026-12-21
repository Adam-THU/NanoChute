# NanoChute

**A Skydive-inspired mobile agent runtime for Android.** Speak while the agent navigates. Interrupt a pending action, change the goal and let the model decide the next step from the current UI.

NanoChute 是一个 Android 研究原型。它将持续录音、模型决策和手机操作放在互不阻塞的工作线程上。用户可以在模型思考时插话，已提交给 Android 的操作会保留。普通导航在单次会话授权后可连续执行。

> **v0.1 的范围**　支持控件树导航、音频直接交给模型、可中途改口的多步执行和离线模拟。真实语音模式需要另行提供模型服务。APK 不包含模型权重。当前通过重叠的有限请求实现交互，尚未集成原生双工音画模型、语音播报或硬件调度器。与 OpenAI 无隶属关系。

## 先试一次离线模拟

构建并打开应用，选择 **运行离线模拟**。无需麦克风、无障碍权限或 API key。模拟器会故意拖延旧决策，触发改口，再让旧结果返回。目标是丢弃旧点击，只让新目标完成两步虚拟操作。它使用实际的 [Harness](app/src/main/java/io/mobidive/app/Harness.java) 和隔离的 [模型与屏幕替身](app/src/main/java/io/mobidive/app/Replay.java)，不接触真实应用。

## 构建与测试

需要 Python 3.9+ 和 JDK 17。打包还需要 Android SDK Platform 34 与 Build Tools 35.0.0，最低设备版本为 Android 13。构建脚本只调用本地工具，不安装依赖、不连接手机。

```sh
# JAVA_HOME and ANDROID_HOME may also be passed as --jdk and --sdk.
python build.py test
python build.py all
```

- `test` 运行不依赖 Android 的 JVM 测试。覆盖合成 PCM、WAV 封装、协议校验、离线模拟、插话、取消、重复提交及过期界面。
- `apk` 仅打包，`all` 先测试再编译并验证调试签名。Windows 默认输出到 `D:/CodexArtifacts/NanoChute`，其他系统默认使用 `~/NanoChuteBuilds`。通过 `--out` 可指定源码树外的目录。每次使用新的子目录，保留同一枚本地调试签名。调试密钥不用于发布。
- 从 MobiDive 0.1.0 升级时，NanoChute 保留 Android 应用 ID `io.mobidive.app` 和无障碍服务组件名。使用默认构建目录时，若尚未生成新密钥，构建脚本会复用旧默认目录中的调试密钥。曾自定义输出目录的开发者可继续传入原来的 `--out`。
- 安装时使用构建结束打印的文件路径。只在专用测试设备和不含个人数据的应用内试用。

```sh
adb install -r /path/to/NanoChute-debug.apk
```

## 连接语音与决策模型

在应用内设置两个兼容 Chat Completions 的模型端点。可以使用同一服务的不同模型，也可以分别部署。默认端口仅为开发配置，应用不会替你启动推理服务器。

| 通道 | 默认地址 | 模型 ID | 要求 |
| --- | --- | --- | --- |
| 音频理解 | `http://127.0.0.1:48780/v1` | `audio` | 支持 `input_audio` 和 16 kHz 单声道 WAV，直接返回结构化意图 |
| 下一步决策 | `http://127.0.0.1:48778/v1` | `intent` | 根据任务、历史和可见控件返回一个 JSON 动作 |

这里的回环地址指手机自身。服务可在手机上独立运行，也可在开发时通过 ADB 反向端口转发访问测试电脑上的服务。使用转发时，音频或界面文字会离开手机，不能将这种测试计作本机推理。

```sh
# Optional. Only when the two compatible servers run on the development host.
adb reverse tcp:48780 tcp:48780
adb reverse tcp:48778 tcp:48778
```

1. 先运行离线模拟，再配置模型地址、模型名和你自己的凭据。非回环地址需使用 HTTPS。请勿将凭据写进源码。
2. 在应用中授予麦克风、通知权限，在系统无障碍设置中启用 NanoChute。仅在你信任系统和模型提供方时授权。
3. 先用 **语音预览**，切换到一个普通测试页面后，说出目标。回到应用查看模型建议的动作和控件编号。预览不会点击，但仍会执行音频理解及 UI 观察。
4. 如需真实导航，切换到 **允许执行低风险操作** 并确认本次会话。试着在第一次点击前修改目的地。可随时从通知栏或应用中停止。锁屏或达到五分钟也会结束会话。

**数据与权限。** 录音片段与当前目标交给语音端点，任务、操作历史与控件文字交给决策端点。客户端不写入音频、界面文本和 API 密钥文件。服务提供方的数据处理另计。模型可能误判敏感动作或受屏幕内容误导，请避开支付、通信、真实账户和敏感页面。语音取消会受模型和环境影响，紧急停止请使用通知按钮。

## 运行机制

```mermaid
flowchart LR
    Mic[PCM 16 kHz] --> Gate[Speech edges]
    Gate -->|Revoke old permits| H[Harness]
    Gate --> Audio[Audio model]
    Audio -->|Intent update| H
    H -->|Goal + history| Plan[Decision model]
    UI[Android UI tree] --> Plan
    Plan -->|One action| H
    H --> Check[Window and target recheck]
    Check -->|If authorized| UI
```

- **感知**　麦克风每 40 ms 读取一帧。声学检测仅用于分段与暂停待发动作。模型直接读取音频，应用没有按任务关键词匹配的指令表。
- **调度**　当前声段累计约两秒可发一次前缀请求。明确目标最多允许一步提前导航，完整声段交给模型核对。语音线程继续工作，尚未提交的旧动作在新声段开始时失效。
- **执行**　每次观察后只产生一个候选动作。提交前复查当前窗口、控件树、目标和任务版本。每次操作后重新观察，直到模型判断完成、等待、遇到拦截或达到步数上限。
- **适用范围**　支持点按、前后滚动、返回和桌面。文字输入和标记为敏感的动作会被拦截。依赖无障碍树，无可靠节点的画布、游戏与部分 WebView 无法导航。预览与动作回执都不代表最终任务成功。
- **可观测性**　会话内保留最近 32 条带时间戳的事件。日志只含阶段、动作类别、控件编号与时间，不含原始请求响应。

详细协议、并发边界和验证建议见 [研究说明](docs/runtime.md)。测试通过只说明受控条件下的运行时行为，不能推断具体模型的真机成功率。
