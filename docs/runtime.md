# NanoChute v0.2 运行时与实验边界

**会话期间持续采样，模型按需决策，每次只提交一步。** 手机可以在推理和执行期间继续听音、观察前台窗口。当前用有限的 Chat Completions 请求实现重叠处理，尚未接入原生双工音画流、语音播报或 NPU 调度。

## 会话与打断

[DiveService](../app/src/main/java/io/mobidive/app/DiveService.java) 在前台运行，每次会话单独授权。真实会话需要无障碍服务和通知权限。预览也会采样并调用模型，给出候选动作后暂停。执行模式允许连续导航，无需逐步确认。

| 入口 | 更新目标 | 会话上限 |
| --- | --- | --- |
| 静音文字 | `Harness.text` 去掉首尾空白后接受 1 至 2048 个字符，直接交给决策模型。应用或通知回复可替换完整目标 | 150 秒，不启用麦克风 |
| 语音 | 需麦克风权限，语音模型决定替换、追加、等待、忽略或取消 | 300 秒 |

[Harness](../app/src/main/java/io/mobidive/app/Harness.java) 用轮次标识输入，用版本控制动作许可。语音理解、规划与执行、取消请求各用一个串行工作线程，每个线程至多排队一项，拥塞时旧待办会被覆盖。新声段或文字目标到达时，旧许可同步失效。网络断开只尽力执行，旧推理仍可能占用硬件。

**停止整个会话请用通知栏或应用中的停止按钮。** 熄屏和超时也会停止采样并撤销许可。语音取消只清除当前任务。等待、完成和暂停后仍会采样，直到会话停止。已交给 Android 的动作不回滚。

## 连续听音

[AudioPump](../app/src/main/java/io/mobidive/app/AudioPump.java) 接收 16 kHz 单声道 PCM16，每帧 40 ms，保留最多 200 ms 前导音频。[SpeechEdges](../app/src/main/java/io/mobidive/app/SpeechEdges.java) 通过能量和周期性检测声段。没有增量转写或任务关键词匹配。

- 声段累计约 2 秒时可发一次前缀请求，约 12 秒强制分段。模型直接接收 Base64 WAV 和上下文，返回含 `kind` 与 `goal` 的 JSON。只有 `replace`、`append` 携带非空目标，`wait`、`ignore`、`cancel` 的目标为空。
- 前缀仅接受替换或追加，最多提前提交一个动作。完整声段送出后暂缓待发动作。若目标一致可复用进行中的决策，已提交的操作保留在历史里。连续讲话时，语义改口可能到整段返回才生效。
- 不足 2 秒的短段若仍在等待理解，且未产生临时计划或提前操作，在随后最多 18 个空闲帧内再次起声时，可把旧音频拼到新段前。新轮次仍撤销旧许可。短暂停顿和环境噪声可能导致误切或误合并。

## 连续观察与提交

[ContinuousSurface](../app/src/main/java/io/mobidive/app/ContinuousSurface.java) 的独立线程默认每 650 ms 尝试采样一次，只保留最新一帧。读取失败立即清空旧帧。规划只读取帧龄小于 1500 ms 的画面，缺帧时最多等待 2600 ms。采样和提交复验串行，录音与推理可并行。

1. [ScreenService](../app/src/main/java/io/mobidive/app/ScreenService.java) 读取已解锁主屏上获得焦点的前台应用，跳过自身、部分系统窗口及含可见密码或敏感控件的页面。Android 13 或关闭截图时只读控件树。
2. Android 14 起，启用截图时由 [AndroidFrames](../app/src/main/java/io/mobidive/app/AndroidFrames.java) 调用 `takeScreenshotOfWindow`。请求至少间隔 360 ms，等待回调最多 750 ms。截图前后重读控件树，窗口、签名或文字变化就丢弃。截图受阻时跳过该帧，禁止退回整屏截图。
3. 编码前遮住识别出的编辑框与跨应用控件，等比缩放至短边至多 416、长边至多 840 像素，以质量 78 编码 JPEG。没有可操作节点时，画面签名还包含 JPEG 摘要。
4. 规划返回时核对最新窗口和签名。提交前重新采集，刷新目标节点，复核身份、可见性、支持的动作及任务许可。坐标点击另要求新旧 JPEG 逐字节一致，落点在窗口内、未被遮挡且属于最上层目标窗口。动画可能导致拒绝。
5. 设备尝试提交后清空旧帧，成功后通常等待 400 ms 再规划。连续两次画面失效或提交被拒、同屏重复同一动作、用尽 10 步预算都会暂停。最后一次检查和系统实际输入之间仍有竞争窗口。

## 模型协议

[ChatBackend](../app/src/main/java/io/mobidive/app/ChatBackend.java) 分别配置语音和决策端点。请求使用 `temperature=0`、`max_tokens=256`、`stream=false`，要求 `choices[0].finish_reason` 为 `stop` 且内容为字符串。单次请求设 25 秒断开定时器，一步可能包含多次请求。

**回环端点**使用 llama.cpp 的 `grammar` 和 `cache_prompt=true`，缓存命中取决于服务实现。决策模型先分类，复用最近相同目标的分解结果。

| 分类 | 下一步如何产生 |
| --- | --- |
| `single` | 按用户明确指定的一个动作选择目标 |
| `multi` | 模型拆出最多 10 项明确动作，按已提交的历史条数推进 |
| `open` | 模型结合结果目标、历史和当前画面逐步规划 |
| `wait` | 暂停并等待新指令 |

[ActionMenu](../app/src/main/java/io/mobidive/app/ActionMenu.java) 从当前控件生成最多 128 个字母候选，包含点按、上滚、下滚。模型也可选 `home`、`back`、`wait`、`done`，有截图时可输出 `xy x y`。每个可执行候选还要由同一模型另行核对对象和风险，只有回答“是”才放行。候选和格式由程序约束，任务分解与目标选择由模型完成。

**远端决策**通过 HTTPS 发送目标、历史、控件文字及可选 JPEG，直接返回一个动作 JSON。必填字段为 `op`、`target`、`text`、`sensitive`。节点操作用当前正整数编号，其余用 0。有截图时 `tap_xy` 另带整数 `x` 和 `y`，以窗口左上角为原点，两轴均为 0 至 999。远端依赖模型自报风险，不经过本机第二次复审。[DecisionCodec](../app/src/main/java/io/mobidive/app/DecisionCodec.java) 校验协议。两条路径均拦截文字输入和标为敏感的动作。

## 日志和评估

应用在内存保留最近 32 条相对会话起点计时的事件。比较实验时请分别记录以下信号。

| 信号 | 含义 |
| --- | --- |
| `voice.onset`、`text.onset` | 检测到声段或接受文字的时间，语音还存在录音和检测延迟 |
| `prefix.*`、`voice.*` | 前缀或整段的理解结果与调用耗时 |
| `input.* age`、`plan.*` | 模型输入帧龄和本步规划耗时，后者可能包含分解、复审和等待完整语音的时间 |
| `dispatch.*` | Android 接受了一次操作请求 |
| `task.submitted` | 已提交的操作数达到本机明确步骤数 |
| `task.done` | 模型判断目标完成 |
| `screen` | `ms` 为采样会话时长，`frames` 为有效帧数，`images` 为含图帧数，`replaced` 为未读即被替换的帧数，`reads` 为规划读取次数，`unavailable` 为无可用帧的采样次数 |

**任务成功需独立核对应用终态。** 固定初始界面、模型和输入，分别改变改口时间与界面变化时间。报告首个正确动作、改口后首个正确动作的 P50/P95、旧指令误发率与任务成功率。用 `python build.py test` 检查[调度](../tests/io/mobidive/app/HarnessTest.java)、[采样](../tests/io/mobidive/app/ContinuousSurfaceTest.java)和协议行为，真机结果需单独测量。

## 凭据与数据边界

手动填写的密钥只保留在内存。用 `python build.py apk --lab` 构建的可调试 APK 允许在专用实验机通过 `adb shell run-as io.mobidive.app` 预置应用私有文件。[LabEndpoints](../app/src/main/java/io/mobidive/app/LabEndpoints.java) 读到有效的 `files/intent.key` 后启用本机配置，`files/audio.key` 可选，分别绑定回环端口 48778 和 48780。文件使用可见 ASCII 密钥，大小上限 4096 字节，停止会话后仍会保留。勿提交密钥或分发实验包。

应用不把原始音频、截图或模型请求写入会话日志。本机语音端点接收录音和前缀标志，旧目标由调度器保留，减少音频模型在闲聊时复述它的机会。远端语音请求还会包含当前目标。决策端点可收到含控件标签的历史和当前画面。开启 ADB 反向转发时，即使地址为 `127.0.0.1`，数据也可能离开手机。遮挡和模型审查都可能漏判，测试应避开真实账户、支付、私信与授权页面。
