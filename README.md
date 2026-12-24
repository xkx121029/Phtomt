<div align="center">

<img src="docs/assets/banner-light.svg#gh-light-mode-only" width="860" alt="Happy Phone Agent">
<img src="docs/assets/banner-dark.svg#gh-dark-mode-only" width="860" alt="Happy Phone Agent">

<p><b>一句话交给手机，它自己把事做完。</b></p>

<p>
  <a href="https://github.com/xkx121029/Phtomt/actions/workflows/android-ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/xkx121029/Phtomt/android-ci.yml?branch=main&label=CI&logo=github" alt="CI"></a>
  <a href="https://github.com/xkx121029/Phtomt/releases"><img src="https://img.shields.io/github/v/release/xkx121029/Phtomt?include_prereleases&label=version" alt="Version"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0-0E7C66" alt="License"></a>
  <a href="https://github.com/xkx121029/Phtomt/wiki"><img src="https://img.shields.io/badge/docs-Wiki-063A2E" alt="Wiki"></a>
  <a href="https://xkx121029.github.io/Phtomt/"><img src="https://img.shields.io/badge/site-online-5FD9B4" alt="Site"></a>
</p>

<p>
  <img src="https://img.shields.io/badge/Android-8.0%2B%20%C2%B7%20API%2026-3DDC84?logo=android&logoColor=white" alt="Android 8.0+">
  <img src="https://img.shields.io/badge/Kotlin-2.4-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin 2.4">
  <img src="https://img.shields.io/badge/Compose-M3%20Expressive-4285F4" alt="Compose Material 3">
  <img src="https://img.shields.io/badge/tests-1%2C412-5FD9B4" alt="1412 tests">
  <img src="https://img.shields.io/badge/PRs-welcome-0E7C66" alt="PRs welcome">
</p>

<p>
  <a href="https://xkx121029.github.io/Phtomt/">在线官网</a> ·
  <a href="promo/app.html">离线 UI 复刻</a> ·
  <a href="https://github.com/xkx121029/Phtomt/wiki">Wiki</a> ·
  <a href="CHANGELOG.md">更新日志</a>
</p>

<p>
  <b>简体中文</b> · <a href="README.en.md">English</a>
</p>

</div>

---

**Happy Phone Agent** 是一个跑在 Android 上的 AI 智能体。你说「把微信消息全部标为已读」「订一份外卖」，它自己看屏幕、拆步骤、点按钮、填输入框，在你授权的范围内把事做完。

它和「AI 遥控器」式实现有两条硬边界：

| | |
|---|---|
| **权限代码不在主应用里** | 无障碍、内置 Shizuku server、Termux 三条通道全部封装在独立的 Provider APK，主应用经 AIDL 远程驱动。权限收敛到一个可单独审计的进程。 |
| **AI 不写命令、不算坐标、不选通道** | 它只输出 65 个语义意图之一；坐标换算、命令拼装、通道选择全在端侧转译层完成。模型换谁都能跑。 |

> **一次真实任务长什么样**
> 你说「把微信消息全部标为已读」→ 云端分流器判定这是「操控」而不是闲聊 → 读当前页面的元素树 → 决定点右上角「更多」→「标为已读」→ 执行后比对页面指纹，确认列表真的清空了 → 给你一张完成卡。全程可以在悬浮窗里随时叫停。

## 30 秒速览

<p align="center">
  <img src="docs/assets/stats-light.svg#gh-light-mode-only" width="900" alt="Happy Phone Agent 项目数据">
  <img src="docs/assets/stats-dark.svg#gh-dark-mode-only" width="900" alt="Happy Phone Agent 项目数据">
</p>

| | |
|---|---|
| **形态** | Android 原生应用（Kotlin + Compose），21 个 Gradle 模块 |
| **能力** | 65 个语义意图（4 档风险）→ 24 种动作类型，3 条执行通道 |
| **模型** | 任意 OpenAI 兼容端点；默认 `glm-4.7-flash`，无强制云依赖 |
| **系统** | Android 8.0+（API 26），无需 Root、无需单独安装 Shizuku |
| **许可** | AGPL-3.0（早期版本为 MIT） |

## 为什么不一样

| 能力 | 一句话 |
|---|---|
| 🧭 **两形态分流** | 先判断「要不要动手」，不为一句「你好」启动整条感知循环 |
| 🎯 **AI 只说意图** | 65 个意图 → 24 种动作类型，坐标、命令、通道都由端侧决定 |
| 🔐 **三档授权** | 动作模式管「允不允许提这类请求」，通道模式管「设备有没有权限」，两者正交 |
| ⚡ **端侧优先决策** | 弹窗、加载、广告等高频页面本地处理，不烧云端额度 |
| 👁 **多源视觉** | 端侧 3B、云端视觉模型、ML Kit 中文 OCR 三路按页面复杂度自动分流 |
| ✅ **带验证执行** | 页面指纹前后比对，结论分「已确认生效」「已交付但未确认」「已交付但未见效」三态 |
| 🧠 **长任务不跑偏** | 任务记忆、检查点、熔断计数、模板复用，外加中途掉线检测与敏感页只读 |

## 界面

<table>
  <tr>
    <td align="center"><img src="docs/ui-shots/01-home-agent.png" width="180"><br><sub>主页 · Agent</sub></td>
    <td align="center"><img src="docs/ui-shots/09-task-card.png" width="180"><br><sub>执行中的任务卡</sub></td>
    <td align="center"><img src="docs/ui-shots/10-done-card.png" width="180"><br><sub>完成结果卡</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/ui-shots/14-workbench-agent-light.png" width="180"><br><sub>Agent 工作台 · 浅色</sub></td>
    <td align="center"><img src="docs/ui-shots/19-settings-landing-dark.png" width="180"><br><sub>设置 · 深色</sub></td>
    <td align="center"><img src="docs/ui-shots/21-appearance-effects.png" width="180"><br><sub>外观与效果</sub></td>
  </tr>
</table>

不想装设备先看界面：直接打开 [promo/app.html](promo/app.html)——一份**零依赖单文件**的交互式复刻，浏览器双击即开，图标与插画全为内联 SVG，不联网、不引 CDN。覆盖主页、对话、操控（计划审批 / 执行 / 完成）、记忆图谱与页面记忆下钻、设置全套二级页、技能与 MCP、内置浏览器、文档阅读、测试工作台、调试页，以及开屏引导、协助浮层、不可逆动作确认卡、语音录入浮层。跟随系统深浅色，四套色板（玄青 / 赭石 / 黛蓝 / 绛紫）在「设置 → 主题」即时切换。

## 快速开始

### 1. 装应用

从 [Releases](https://github.com/xkx121029/Phtomt/releases) 下载 APK 安装。首次打开按引导安装「服务组件 Provider」——它内含无障碍服务与内置 Shizuku server，是执行通道的载体。

### 2. 授权

| 权限 | 是否必需 | 用途 |
|---|---|---|
| 无障碍服务 | **必需** | 读元素树、点击、输入 |
| 悬浮窗 | 可选 | 计划批准、歧义澄清、任务停止 |
| 通知使用权 | 可选 | 读取与清理通知 |
| 屏幕录制 | 可选 | 截图与视觉链路 |
| 电池优化白名单 | 可选 | 长任务不被系统杀掉 |

### 3. 接模型

```text
设置 → AI 接入 → 云端模型：填端点与 Key，点「测试连接」
设置 → 设备接入 → 权限与执行通道：跑一次「执行通道自检」
```

> [!TIP]
> 自检会把「装没装 → 开没开 → 绑没绑 → 元素树能不能读 → 截图能不能取 → Termux 三步」拆成可观察的步骤，每步都给实际数值（版本号 / 字节数 / 元素个数）。全部通过再下任务，比出事后再回头查快得多。

模型配置不完整时任务**不会启动**，直接给「去配置」入口，而不是跑到链路异常才报错。

### 从源码构建

```bash
git clone https://github.com/xkx121029/Phtomt.git
cd Phtomt

./gradlew :app:syncProviderDebug :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

环境要求：JDK 17、Android SDK 36、Android Studio Hedgehog 或更新版本。

> [!IMPORTANT]
> Provider 是独立 APK，`*.apk` 不入库。干净检出后 `assets/` 下只有 `version.txt`，必须先跑 `:app:syncProviderDebug`（它会顺带编译 `:provider`），否则装到手机后所有通道不可用。
>
> `:app:syncProviderAssets` 是 debug + release 的合并入口，release 分支需要 `app/upload-signing.properties`，没有上传密钥时会 fail-closed 直接失败——本地只编 debug 时用 `:app:syncProviderDebug` 即可。

版本号只有 [version.properties](version.properties) 一个真值来源：`versionCode = buildNumber`、`versionName = "0.2.$buildNumber-$channel"`。优先级是 `-PbuildNumber=NN`（CI 用 `github.run_number` 注入）> `max(文件记录值, 已发布 tag 的最大 versionCode)`；只有真正产出 APK 的任务（`assemble` / `bundle` / `build`）才 +1，并在打包成功后回写，跑 detekt / 单测不吃版本号。

## 它能做什么

| 类别 | 意图 |
|---|---|
| 屏幕操作 | `tap` `long_press` `input` `swipe` `press` `scroll_to` `back` `home` `refresh` `search` `send` `confirm` `close` `share` `collect` `copy` `delete` `download` `add` `switch` `clear_input` |
| 应用与页面 | `open_app` `open` `wait` `wait_for` `write_doc` `say` `show_agent` `assistant` `finish` `give_up` |
| 系统直连 | `device_info` `device_control` `settings_op` `clipboard` `set_alarm` `set_timer` `alarm_manage` `calendar_op` `app_manage` |
| 文件与个人数据 | `file_read` `file_write` `personal_read` `notif_read` `notif_clear` |
| 记忆 | `remember` `memory_get` `memory_write` |
| 内置浏览器 | `browse_open` `browse_read` `browse_click` `browse_input` `browse_scroll` `browse_back` `browse_info` `browse_reload` `browse_wait` `web_search` |
| 视觉与检索 | `see` `fetch` `device_query` |
| 自由模式专属 | `shell` `a11y` `terminal_op` `virtual_display` |

三档授权决定 AI 能提哪些请求：

| 档位 | 放行范围 |
|---|---|
| 🛡 保守 CONSERVATIVE | 35 项可执行动作（只读 / 导航 / 滚动 / 本地读写 / 只读浏览） |
| ⚖️ 均衡 BALANCED（默认） | 61 项可执行动作（低风险 35 + 中风险 21 + 高风险 5） |
| 🔓 自由 FREE | 65 项全部可执行，其中 `terminal_op` / `shell`（AI 自写命令）/ `virtual_display` / `a11y` 这 4 项为自由档专属（18 个无障碍端点直调，坐标类端点按 0~1 比例，首次执行前需确认） |

### 漫游模式（持续运行）

底部 Tab「漫游模式」是独立入口（操控页输入栏也有同名的快捷开关）：页面只有一个醒目的「开始漫游」按钮，点一下即启动**没有终点**的运行（无需先想好目标）：

- 不以"完成任务"为终点：做完一段就用 `say` 汇报并继续找下一件事；`finish` / `give_up` 都只算一个回合产出，不会结束会话。
- 不设步数上限；同一页面走不通时自动换路线继续，而不是停止。
- 运行中随时可在输入框补充指令或提问：新指令在下一步立刻生效（不排队、不等当前回合结束），AI 也可以主动提问。
- 停止键在漫游下变为「结束漫游」，会话归档为「已中断」而不是失败；不可逆操作的确认门照常生效。

## 配置与入口

<details>
<summary><b>模型配置</b></summary>

| 模型职责 | 用途 | 默认 | 必需 |
|---|---|---|---|
| 主模型 | 每步决策、意图理解、对话直答 | `glm-4.7-flash` | ✅ |
| 视觉模型 | 截图描述、坐标定位 | `glm-4.6v-flash` | 可选 |
| 思考模型 | 规划、歧义检测、重规划 | `glm-4.7-flash` | 可选 |

端点（Base URL + Key）与模型分离管理，能力徽章来自真实请求探测；「职责分配」把模型绑到主 / 视觉 / 思考三个槽位。链路聚合默认关闭，开启后思考模型参与复杂规划。任意 OpenAI 兼容端点都能接，默认指向智谱开放平台。

</details>

<details>
<summary><b>关键开关</b></summary>

| 设置项 | 默认 | 说明 |
|---|---|---|
| `executionChannel` | AUTO | AUTO / SHIZUKU / TERMUX；历史 `ADB` 值读取时归一为 AUTO |
| `actionMode` | BALANCED | CONSERVATIVE / BALANCED / FREE |
| `attachScreenshot` | 开 | 每步附送截图给模型 |
| `enableExternalVision` | 开 | 启用端侧 3B |
| `smartVisionRoute` | 开 | 混合路由：简单任务走端侧，复杂任务走云端 |
| `pageMemoryEnabled` | 开 | 页面记忆 + 屏幕热点标记 |
| `floatingWindowEnabled` | 开 | 悬浮窗（关闭不影响任务执行） |
| `enableReview` | 开 | 独立审核者 AI 复核每步动作是否基于页面证据 |
| `virtualDisplayEnabled` | 关 | 副屏模式：任务在模拟显示上运行，不抢用户前台（需 Shizuku） |
| `promptLanguage` | CN | 提示词语言（中文 / 英文） |

</details>

<details>
<summary><b>从哪些地方唤起</b></summary>

| 入口 | 实现 |
|---|---|
| 应用主界面 | 可配置 Tab：主页 / 对话 / 操控 / 记忆 / 设置。默认「合并形态」下对话并入 Agent 页，由云端判定的意图自动选择直答还是操控；切到「分隔形态」则对话独立占位 |
| 桌面悬浮窗 | `FloatingWindowService` — 计划批准、歧义澄清、手动指导、任务停止 |
| 系统通知 | `TaskProgressNotifier` 任务进度 + `ActiveNotifier` 主动反馈（卡顿 / 死循环 / 模板失效） |
| 桌面 Widget | `AgentStatusWidgetProvider` — 任务名 + 状态 + 步数 |
| 快捷设置磁贴 | `AgentTileService` — 一键唤起 / 收起悬浮窗与任务 |
| App Shortcuts | 静态快捷方式（新建任务 / 继续上次 / 打开记忆）+ App Actions `GET_THING` 语音直达 |
| 分享目标 | `ACTION_SEND` / `ACTION_SEND_MULTIPLE` / `ACTION_PROCESS_TEXT` / `ACTION_VIEW` |
| 系统数字助理 | `HpaVoiceInteractionService` — 长按电源键 / 边缘手势唤起，带屏带电回到 Agent 页 |
| 语音输入 | 系统 `SpeechRecognizer` 或配置的 OpenAI 兼容转写端点 |
| 外部广播 | `TaskControlReceiver` — 供 Tasker / MacroDroid 等下发任务（默认关闭，需口令校验） |

</details>

## 怎么做到的

<details>
<summary><b>分流：先判断「要不要动手」</b></summary>

每次输入进执行体前，先由云端分流器判定「操控 / 直答」两类之一。判不准时降级为操控——操控链路能力最全，判错还能补救；判成直答则会让一个要动手的任务只回一句话。

端侧词表（[TaskKindDetector](app/src/main/java/com/phoneagent/engine/TaskKindDetector.kt)）不再承担路由，只负责提示词裁块：网页任务省掉无关大块，编码 / 对话 / 语音助手只在明确命中时注入引导块。

</details>

<details>
<summary><b>ReAct 主循环：观察 → 决策 → 执行 → 验证</b></summary>

```mermaid
flowchart LR
    A["观察"] --> B["广告过滤"] --> C["敏感页判定"] --> D["页面记忆"] --> E["宏接力"]
    E --> F["端侧 / 云端决策"] --> G["技能归一化"] --> H["动作模式门控"]
    H --> I["浏览器分流"] --> J["意图转译"] --> K["带验证执行"] --> L["留痕"]
    L -.->|下一步| A
```

- **端侧优先**：弹窗、加载、广告这类高频页面本地处理；连续 5 次端侧决策强制走一次云端复核。
- **决策异常不计步**：云端抖动时 `step--` 后重试，避免网络问题烧光步数预算；连续 5 次异常才收尾。
- **提前完成拦截**：有计划时门槛是规划步数的 60%，无计划时是 3 步；但页面已出现明确完成证据时直接放行。
- **不加「不确定就完成」**：系统提示词要求卡住时输出 `give_up`，而不是含糊收尾。
- **中途掉线检测**：无障碍服务在任务中途消失（厂商安全守护清权限）立即暂停并引导重新授权，不进入盲循环。

</details>

<details>
<summary><b>执行通道：Shizuku → ADB → Termux</b></summary>

| 通道 | 权限级别 | 能做什么 |
|---|---|---|
| 内置 Shizuku | shell（adb） | `am` / `pm` / `settings` / `input` 等系统命令 |
| ADB 引导会话 | shell（adb） | **不能**执行任何命令：只用于把内置 Shizuku server 拉起来，能力快照里最多算「降级」，对用户统一呈现为 Shizuku |
| Termux | **普通应用权限** | curl / python / jq / 文本处理，**不能**执行系统命令 |

通道选择的唯一判据是 [ShellRules.pickChannel](app/src/main/java/com/phoneagent/engine/execution/ShellRules.kt)。Provider 侧四个硬处理：

- **只有通道真死了才清代理**：`DeadObjectException` / `RemoteException` 才作废；`TransactionTooLargeException` 属于业务失败（回包过大），保留连接。
- **作废即真正解绑**：只清引用不解绑的话，系统认为连接仍活动，下次 `bindService` 不再回调——这正是「显示已连接但命令全发不出去」的成因。
- **大块数据分片**：截图与元素树走 `beginPayload` / `readPayload` / `endPayload`，单片 128 KB，避开 Binder 约 1 MB 的事务上限。
- **执行通道自检**：把「装没装 → 开没开 → 绑没绑 → 树能不能读 → 图能不能截 → Termux 三步」拆成可观察的步骤，每步给实际数值。

</details>

<details>
<summary><b>视觉：三路按页面复杂度分流</b></summary>

| 来源 | 触发条件 | 产物 |
|---|---|---|
| 端侧 3B（GGUF + JNI） | 已下载、加载成功，且（未开混合路由或页面简单） | 控件类型 + 用途 + 归一化坐标 |
| 云端视觉模型 | 混合路由判为复杂页，或端侧不可用 | 截图文字描述 |
| ML Kit 中文 OCR | 前两者都没产出 | 文字区域聚类成控件 |

「页面复杂度」的判据是**元素树稀疏度**：`elements.size ≤ 3` 视为复杂页（无障碍读不到控件，需强语义理解），走云端；否则走端侧 3B。配套约束：主模型能否直接读图走三态（`AUTO` 听模型库真实探测 / `ON` / `OFF` 强制覆盖）；端侧 3B 原生层自带 120 秒推理看门狗，超时返回 `__ERR_TIMEOUT__` 由 Kotlin 侧回退 OCR；整条视觉链路有 25 秒外层看门狗；页面指纹 + 截图尺寸 + 任务 ID 命中时复用上一步视觉结果，整段跳过三路调用。

</details>

<details>
<summary><b>记忆：六类，跨任务生效</b></summary>

| 类型 | 存储 | 用途 |
|---|---|---|
| 用户画像 | `MemoryStore` | 偏好、习惯，跨任务生效 |
| AI 记忆 | `MemoryStore`（去重合并） | 任务结束由模型提炼的长期事实 |
| 经验规则 | `EvolvedRule` | 带作用域的规则，按前台应用计数推断适用范围 |
| 异常经验 | 异常记忆引擎 | 同类页面异常的历史处置，命中即复用 |
| 任务记忆 | `MemoryStore`（`task_memory` 键） | 目标 / 需求 / 已验证方法 / 状态 / 步骤，容量 30 条 |
| 页面记忆 | `MemoryStore` | 页面控件空间树 + 热点，绘制纯线框虚拟手机画面 |

页面记忆会在屏幕上用淡色圆环标记已记忆控件（不挡触摸），并在决策提示里注入「这个页面可以从哪里去哪里」。

</details>

<details>
<summary><b>安全：动作通过的七道闸</b></summary>

| 机制 | 实现 |
|---|---|
| 敏感页只读 | `SensitivePageDetector` 识别支付 / 密码 / 验证码等关键词；连续 5 次接管仍敏感即收尾 |
| 数据脱敏 | 18 位身份证 → 16~19 位银行卡 → 11 位手机号，按长度降序掩码；少于 11 位数字走快速通道直接返回 |
| 不可逆动作确认 | `needsUserConfirmation` 的动作、目标控件命中危险词表的动作（含网页里按真实元素文字判，取不到控件时也问）、幂等判据要求复问的动作，执行前都问一次，120 秒超时视为取消；同一页面上同一动作 60 秒内不重复问，换页面必重新问 |
| 自由模式命令确认 | AI 自写命令（含 `terminal_op op=exec`）在本任务首次执行前确认一次，拒绝后回注「别重试这条」 |
| 外部入口确认 | 从 extras / 深链 / 分享文字进来的任务先过一次确认；只有来源可证是本应用自己发起的才免问（`EntryTrust`，取不到调用方 uid 一律按外部处理） |
| 幂等保护 | 只认本任务内的执行历史：同一动作已下发、且页面仍显示完成确认句才跳过重复副作用（提交 / 发送 / 下单 / 支付 / 删除） |
| 密钥存储 | `SecretCodec` 加密后再落 DataStore |

</details>

## 架构

### 21 个模块，按「谁能碰系统权限」切开

```mermaid
flowchart TB
    subgraph APP[":app · 主应用"]
        direction LR
        UI["ui<br/>Compose 界面"]
        ENG["engine<br/>ReAct 编排"]
        DEV["device<br/>能力接入"]
        DOM["domain / core / data"]
    end

    subgraph BOUNDARY["AIDL 进程边界"]
        PA[":provider-api<br/>IDeviceProvider"]
        EA[":env-api<br/>IEnvProvider"]
    end

    subgraph SVC["独立 APK"]
        P[":provider<br/>无障碍 · Shizuku · ADB · Termux"]
        E[":env<br/>PRoot + Alpine + 工具链"]
    end

    SZ[":shizuku-* ×9<br/>vendor 自 RikkaApps/Shizuku"]

    UI --> ENG --> DEV
    DEV --> PA --> P
    DEV --> EA --> E
    P --> SZ
    E --> SZ
    DOM -.-> ENG
```

| 模块 | 职责 |
|---|---|
| `:app` | 主应用：UI、引擎编排、AI 客户端、数据存储（不碰系统权限代码） |
| `:provider` | 独立权限服务 APK：无障碍桥 + 内嵌 Shizuku server + 无线 ADB 引导 + Termux |
| `:provider-api` | 跨进程契约：AIDL `IDeviceProvider` + Parcelable，两端共用 |
| `:env` / `:env-api` | 设备内编码环境（PRoot + Alpine + 工具链）及其 AIDL `IEnvProvider` |
| `:feature:coding` | 编码 Agent 宿主 / 工作区 / 编辑器 / 预览（独立模块，当前主应用未接入） |
| `:core:*` / `:domain` / `:data` | 纯逻辑与持久化：文本转换、日志、安全、性能打点、领域模型、DataStore |
| `:shizuku-*` ×9 | 客户端四件套 + server/starter 内嵌，用户无需安装 Shizuku 官方 App |

### 主应用分层

依赖方向单向，`core` / `domain` 在最底层：

| 层 | 内容 |
|---|---|
| `core` | 跨层基础设施：AiClient / ModelCatalog / VisionRouting / 日志 / 脱敏 / 通知 |
| `domain` | 纯模型与规则：AgentIntent / AgentAction / CapabilityRegistry / EngineRules |
| `data` | DataStore 配置、MemoryStore / TaskStore / DebugRecordsStore、日志导出 |
| `device` | 设备接入：Provider 转发、shell、视觉、屏幕捕获、设备操作（FileOps / AlarmOps …） |
| `engine` | ReAct 编排：`loop` / `runtime` / `planning` / `decision` / `execution` / `perception` / `prompt` |
| `feature` | 功能域：browser / mcp / skill / adskip / document / assistant / notify / update |
| `ui` | Compose 界面（页面 = 入口 + 单一职责拆分文件） |

`engine/AgentEngine.kt` 只留主循环骨架与状态暴露，具体职责按 `loop/`（观察·决策·执行三阶段）、`runtime/`（生命周期、门控、遥测、收尾）、`execution/`（转译、通道阶梯、带验证执行）等子包拆开。

## 工程质量

<details>
<summary><b>质量闸门</b></summary>

```bash
./gradlew :app:detekt                       # 静态检查（规则见 config/detekt/detekt.yml）
./gradlew :app:checkDetektBaseline          # 基线只减不增，已挂到 check
./gradlew :app:checkDetektBaselineBreakdown # 基线分类合计必须等于总条目数
./gradlew :app:testDebugUnitTest
./gradlew :app:checkPureLogicCoverage       # 纯逻辑包覆盖率防回落
./gradlew :app:lintDebug
```

- **基线不只看总数。** 清 100 条超长行和修 1 个巨型类，在总数上看起来一样，所以额外维护 [baseline-breakdown.txt](config/detekt/baseline-breakdown.txt) 记录规则分布。当前 1301 条里 `MaxLineLength`(383) + `MagicNumber`(322) 就占了 54%，真正反映结构的 `LongMethod` / `CyclomaticComplexMethod` / `LargeClass` 合计约 14%。
- **覆盖率阈值只对纯逻辑包生效。** 主体逻辑依赖无障碍、Shizuku、悬浮窗，只能在真机跑，全局阈值只会逼人写无意义测试。阈值取「当前实测值」用于防回落而非追求目标：`domain/rules` 85%、`core/text` 87%（HumanTranslator 74%）、`engine/execution` 45%、`device/ops` 17%、`domain/model` 21%。
- **`detekt` 任务在 CI 里仍是 `continue-on-error`。** 基线之外还有一批新增未清（数量随提交浮动），清理完即可恢复阻断；基线守卫本身是确定性阻断的。

CI（[android-ci.yml](.github/workflows/android-ci.yml)）在 PR / push 到 main 时按 detekt + lint（非阻断）→ 基线守卫 → 单测 + 覆盖率闸门 → release 变体闸门（R8 + lintVital）→ 同步资产 + `assembleDebug` 的顺序跑完整条门禁。

</details>

<details>
<summary><b>技术栈</b></summary>

| 类别 | 技术 | 版本 |
|---|---|---|
| 语言 | Kotlin | 2.4.20 |
| 构建 | AGP / Gradle Wrapper | 8.13.2 / 8.14.4 |
| UI | Jetpack Compose（BOM） | 2026.06.01 |
| 设计 | Material 3 Expressive | 1.4.0 |
| 图标 / 毛玻璃 | Lucide Compose / Haze | 1.1.0 / 1.4.0 |
| 架构 | MVVM + 状态流 | StateFlow / Coroutines |
| 依赖注入 | Koin | 4.0.0 |
| 网络 | OkHttp | 4.12.0 |
| 序列化 | kotlinx-serialization | 1.7.3 |
| 存储 | DataStore Preferences | 1.1.1 |
| 端侧视觉 | Qwen2.5-VL-3B（GGUF + JNI `visionbridge`） | 双通路 |
| 本地 OCR | ML Kit 中文文字识别 | 16.0.1 |
| 静态检查 | detekt（基线只减不增） | 1.23.8 |
| Java / SDK | JDK 17 · minSdk 26 · compileSdk 36 · targetSdk 36 | — |

> [!NOTE]
> `:env` 的 targetSdk 固定 **28**：Android 10+ 的 W^X 只允许 targetSdk < 29 的应用 `execve` 私有目录下的程序，这是它必须独立成 APK 的唯一原因。

</details>

<details>
<summary><b>代码规模</b></summary>

| 范围 | 源文件 | 行数 |
|---|---|---|
| `app/src/main` 主代码 | **342** | **77,435** |
| 单元测试（`app/src/test`） | **153** | **19,490**，含 1,412 个 `@Test` |
| 全仓 `.kt`（含 `env` / `third_party`） | **746** | **127,629** |

> 口径是 `git ls-files` 列出的 `.kt` 文件、逐文件累计行数，不含 `cpp`。数字随代码增长，以生成时的提交为准。

</details>

<details>
<summary><b>可选构建模块</b></summary>

默认 Android 构建之外，另有四类可选模块，由 [config/build-modules.properties](config/build-modules.properties) 的开关控制。它们的任务不挂到 `build` / `check` / `assemble` 上，启停不改变默认构建的任务图与耗时。

| 模块 | 开关 | 默认 | 主要任务 |
|---|---|---|---|
| Android 平台构建 | `hpa.modules.android.enabled` | 启用 | `androidCheck`、`androidPackage` |
| Vue 开发服务器 | `hpa.modules.vue.enabled` | 关闭 | `vueCheck`、`vueInstall`、`vueDev`、`vueBuild` |
| Git 工具链 | `hpa.modules.git.enabled` | 关闭 | `gitCheck`、`gitStatus`、`gitInfo` |
| GitHub 关联与同步 | `hpa.modules.github.enabled` | 关闭 | `githubCheck`、`githubLink`、`githubSync` |

`./gradlew buildModules` 查看开关与前置条件，`./gradlew buildModulesCheck` 只校验已启用的模块；也可用 `-Phpa.modules.<模块>.enabled=true` 临时覆盖。完整矩阵见 [docs/build-modules.md](docs/build-modules.md)。

</details>

## 常见问题

<details>
<summary><b>需要 Root 吗？要不要单独装 Shizuku？</b></summary>

都不需要。Provider 里内嵌了 Shizuku server，由 `app_process` 以 shell uid 拉起，因此免装官方 App；没有 Shizuku 的环境会退回无线 ADB 引导会话，再不行还有 Termux 这条普通应用权限的通道。

</details>

<details>
<summary><b>它会不会乱点、误付款？</b></summary>

四道闸：动作模式限制 AI 能提哪些请求（默认均衡档，支付/删除类属于自由档专属）；不可逆动作执行前必问——`needsUserConfirmation` 标了的、目标控件文字命中危险词表的、以及幂等判据拿不准的，都走同一张确认卡，网页里的点击按真实元素文字判（只读档直接拒绝，其它档改确认）；同一页面上同一动作 60 秒内不重复问，换页面（例如「点结算」再「点确认支付」）会各问一次；敏感页（支付 / 密码 / 验证码）只读，连续 5 次接管仍敏感即收尾。本任务内已下发过同一动作、且页面仍显示完成确认句时，才会跳过重复副作用。

</details>

<details>
<summary><b>能用哪些模型？必须联网吗？</b></summary>

任何 OpenAI 兼容端点。规划与决策需要云端模型，但视觉可以完全走端侧 3B + ML Kit OCR；端侧 3B 只影响「看不看得懂页面」，不替代决策模型。

</details>

<details>
<summary><b>为什么是两个 APK？</b></summary>

权限收敛。无障碍、Shizuku、Termux 都需要高权限能力，把它们关进独立进程后，主应用即便被审计也看不到一行权限代码；编码环境（`:env`）单独拆出则是因为它必须 targetSdk 28 才能 `execve` 私有目录里的程序。

</details>

<details>
<summary><b>为什么 README 里的数字能信？</b></summary>

因为它们是脚本从代码里数出来的（文件数、`@Test` 数、意图数、detekt 基线分布），改动代码后 CI 的基线守卫与 `CapabilityRegistryTest` 会先变红，文档跟着改。

</details>

## 文档

仓库内 `docs/` 是**权威源**，[Wiki](https://github.com/xkx121029/Phtomt/wiki) 是对外门户、内容从这里提炼。索引见 [docs/README.md](docs/README.md)。

| 想了解 | 读这里 |
|---|---|
| 顶层目录、模块依赖、版本号流向 | [docs/project-structure.md](docs/project-structure.md) |
| 模块职责与依赖关系 | [docs/build-modules.md](docs/build-modules.md) |
| CI 触发、产物、补挂与排查 | [docs/release-pipeline.md](docs/release-pipeline.md) |
| 助理角色边界 | [docs/assistant-role-contract.md](docs/assistant-role-contract.md) |
| 任务降级提示的出口与文案 | [docs/task-notice-contract.md](docs/task-notice-contract.md) |
| 虚拟副屏方案与限制 | [docs/virtual-display-design.md](docs/virtual-display-design.md) |
| 品牌 VI / 界面改版 / 主题交接 | [docs/brand-vi.md](docs/brand-vi.md) · [docs/ui-refresh-plan.md](docs/ui-refresh-plan.md) · [docs/ui-theme-handoff.md](docs/ui-theme-handoff.md) |

<details>
<summary><b>设计与复盘长文（<code>杂项/</code>）</b></summary>

| 文档 | 内容 |
|---|---|
| [项目完整流程说明.md](杂项/项目完整流程说明.md) | 全局架构总览：感知 / 决策 / 执行 / 视觉 / 持久化 / 展示六层 |
| [HPA动作执行逻辑优化文档.md](杂项/HPA动作执行逻辑优化文档.md) | 意图 DSL（intent / target{by,value}）与执行层转译规范 |
| [IntentTranslator转译层原理.md](杂项/IntentTranslator转译层原理.md) | 意图 → 动作矩阵转译、通道选择 |
| [IntentTranslator_Bug分析.md](杂项/IntentTranslator_Bug分析.md) | 转译层历史 Bug 复盘与根因分析 |
| [HPA中长线任务优化及agent逻辑优化文档.md](杂项/HPA中长线任务优化及agent逻辑优化文档.md) | 长线任务进度记忆、检查点、防死循环、模板机制 |
| [HPA项目AI提示词全集.md](杂项/HPA项目AI提示词全集.md) | 全部提示词汇总（中文 / 英文双版本） |
| [HPA项目ai温度文档.md](杂项/HPA项目ai温度文档.md) | 各提示词 temperature 取值依据 |
| [HPA系统级集成可发展项目清单.md](杂项/HPA系统级集成可发展项目清单.md) | 系统级集成点的调研与落地状态 |
| [HPS ai标准化测试.md](杂项/HPS%20ai标准化测试.md) | 提示词标准化测试方案与实测结果 |

</details>

## 版本与更新

完整变更记录见 [CHANGELOG.md](CHANGELOG.md)（遵循 Keep a Changelog + 语义化版本）。自动更新走官网 `GET {baseUrl}/api/update/check?channel=<stable|beta|dev|nightly>`，默认站点 `https://hpa.linshuxu.us.kg`；安装优先经内置 Shizuku 静默完成，不可用时退回系统安装器。发版链路见 [docs/release-pipeline.md](docs/release-pipeline.md)。

## 贡献

1. Fork 本仓库，从 `main` 切特性分支（`git checkout -b feature/xxx`）。
2. 提交信息遵循 Conventional Commits。
3. 推送并发起 Pull Request——CI 会把上面那条质量闸门完整跑一遍。

代码约定：

- 遵循 [Kotlin 官方编码规范](https://developer.android.com/kotlin/style-guide)，4 空格缩进。
- 分层依赖单向：`core` / `domain` 在最底层，不得反向依赖 `engine` / `device` / `ui`；`engine` 内部按子包拆分，主类只留主循环骨架。
- **新增能力只改两处**：`CapabilityRegistry` 加一条 `CapabilitySpec`；若产生设备动作，再在通道阶梯表加一行目标。名称、分类、风险档、技能目录与提示词一致性全部派生，`CapabilityRegistryTest` 与 `ActionMode.missingTiers()` 会拦住漏登。
- 新增提示词区块只在 `PromptCatalog` 登记，正文放 `PromptBodies`。
- UI 变更遵循 Material 3 Expressive，配色与形状取值以 [docs/brand-vi.md](docs/brand-vi.md) 为准。
- 不留死代码：README 或注释里提到、代码中已不存在的类名，视为 bug。

## 许可

本项目基于 [GNU Affero General Public License v3.0](LICENSE)（AGPL-3.0）开源。

这意味着：

- 你可以自由使用、修改、分发本项目，但**分发修改版时必须同样以 AGPL-3.0 开放源码**；
- 如果你把修改版**作为网络服务提供给他人使用**（AGPL 第 13 条），也必须向使用者提供完整源码；
- 分发时必须保留本项目的版权声明与许可证文本，以及 `LICENSE` 末尾列出的第三方声明。

早期版本（含已发布的历史 Release）在发布时按 MIT 许可分发，那些副本仍适用 MIT；自本许可证变更后的版本适用 AGPL-3.0。如需商业授权或豁免，可联系仓库维护者。

第三方组件（Shizuku、Node.js 运行时、ICU 等）仍适用各自许可证，详见 [`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md) 与 [`ACKNOWLEDGEMENTS.md`](ACKNOWLEDGEMENTS.md)。

## 致谢

- Material Design 团队、Jetpack Compose 社区、Google ML Kit
- [Shizuku](https://github.com/RikkaApps/Shizuku) — 权限通道的底层实现（vendor 至 `third_party/shizuku`）
- [Coda](https://github.com/happy-everyday-everyweek/coda) — 安卓端 Agent 工具，工程组织与运行时方案提供了参考（AGPL-3.0）
- [MobileGym](https://github.com/Purewhiter/mobilegym) — 可验证、高并行的移动 GUI Agent 研究平台，任务设计与验证思路参考（Apache-2.0）
- [Aether（扶摇）](https://github.com/Zhou-Shilin/Aether) — 进行中状态回显（过程弱化、结果成卡、微光扫过文字）借鉴其层次处理手法（GPL-3.0）
- 以及所有开源贡献者

---

<div align="center">

<sub>把重复操作交出去，把注意力收回来。</sub>

<br><br>

<a href="https://github.com/xkx121029/Phtomt/stargazers"><img src="https://img.shields.io/badge/⭐%20点个%20Star-063A2E?style=for-the-badge" alt="Star"></a>
<a href="https://github.com/xkx121029/Phtomt/issues/new/choose"><img src="https://img.shields.io/badge/🐞%20反馈问题-0E7C66?style=for-the-badge" alt="Issue"></a>
<a href="https://xkx121029.github.io/Phtomt/"><img src="https://img.shields.io/badge/🌐%20在线官网-5FD9B4?style=for-the-badge" alt="Site"></a>

<br><br>

<sub>墨 · 纸 · 萤 · 格 ——「亮格」</sub><br>
<a href="https://github.com/xkx121029/Phtomt#readme">回到顶部 ↑</a>

</div>
