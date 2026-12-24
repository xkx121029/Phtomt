# 端侧 3B 视觉决策：实现与启用说明

日期：2026-12-23　承接 `docs/vision-bridge-static-analysis.md`

## 1. 做了什么

把端侧 Qwen2.5-VL-3B 从「只列控件（感知）」升级为「看图 + 任务 + 控件清单 → 直接输出带 target 的意图 JSON（决策）」，**不换模型**，复用现有 `Qwen2.5-VL-3B-Instruct-Q4_K_M.gguf` + `mmproj-model-f16.gguf`（llama.cpp / mtmd / CPU）。

### 通路

```
StepSession.screenshot + semanticSnapshot
  → DecisionPhase（规则 LocalDecisionEngine 与纯文本分类器均未命中、且未触发强制云端复核）
  → visionDecide 钩子（AgentEngine 接线）
  → OnDeviceVisionDecider.decide(task, bitmap, controlsText)
  → NativeVisionEngine.detectDecision(prompt, grammar)
  → nativeDetectDecision（清 KV + mtmd 图像编码 + GBNF 约束 + greedy + 30s 看门狗）
  → parseDecision（意图白名单 / 置信度 / target 校验）→ AgentIntent(fromLocal=true)
  → 照常走技能归一化跳过 / ActionPolicy 门控 / LoopGuard / 转译层
```

关键：**不改安全链路**。端侧视觉决策产出的 `AgentIntent` 与规则引擎产出完全同构，仍经过动作模式门控、死循环护栏、转译层全链路，不绕过任何机制。

### 意图白名单（低风险）

只输出 `tap / back / home / wait / close / finish`，不碰支付、删除、发送验证码等不可逆动作；prompt 明确要求涉及时给低置信度。tap 的 target 支持 `text / id / coordinate（0~1 归一化中心 "x,y"）/ hint`，与 `IntentResolver` 口径一致。

### 输出契约（GBNF 约束）

```
{"intent":"tap","target":{"by":"text","value":"允许"},"reasoning":"点击允许","confidence":0.9}
```

`nativeDetectDecision` 用 `llama_sampler_init_grammar` 把输出锁死在该 JSON 结构（intent 枚举 + target 结构 + confidence 数字），greedy 零温度确定性采样；Kotlin 侧 `parseDecision` 再做置信度阈值（≥0.55）、坐标 0~1、意图白名单与容错提取（允许前后带解释文字）。

## 2. 改动文件

| 文件 | 改动 |
|---|---|
| `app/src/main/cpp/vision_bridge.cpp` | 新增 `nativeDetectDecision` JNI 函数（原 `nativeDetect` 不动；清 KV + GBNF + greedy + 30s 看门狗） |
| `device/vision/NativeVisionEngine.kt` | 新增 `detectDecision` 封装与 JNI 声明，复用 `detectLock` 串行化 + 960 缩放 |
| `device/vision/OnDeviceVisionDecider.kt`（新增） | prompt / GBNF / 解析 / 守卫 / 离线评测，默认 `enabled=false` |
| `engine/loop/DecisionPhase.kt` | 新增 `visionDecide` 钩子（规则与分类器均未命中时尝试） |
| `engine/AgentEngine.kt` | 接线 `visionDecide`，任务启动时同步 `settings.enableOnDeviceVisionDecision` |
| `data/prefs/AppSettings.kt` | 新增 `enableOnDeviceVisionDecision`（默认 false）及偏好读写 |
| `ui/settings/SettingsScreen.kt` / `SettingsOnDevice.kt` | 设置页「端侧视觉决策」开关 |
| `app/src/test/.../OnDeviceVisionDeciderTest.kt`（新增） | 16 例纯逻辑单测 |
| `app/src/test/.../DecisionPhaseTest.kt` | 新增 4 例视觉决策接入/回退用例 |

## 3. 启用与评测（默认关闭）

默认 `enabled=false`，因为端侧 3B 做「看图选控件推进任务」的准确率未经真机验证，直接启用可能污染主链路。上线门槛延续 `OnDeviceIntentClassifier`：

1. 真机准备：在设置页下载 Qwen2.5-VL-3B 并加载成功。
2. 离线评测：用 `OnDeviceVisionDecider.evaluate(cases, predict)`，至少 `MIN_OFFLINE_CASES=20` 条样本、准确率 ≥ `MIN_OFFLINE_ACCURACY=0.80` 才建议打开。
3. 打开设置页「端侧视觉决策」开关；仅在本地规则未命中、有截图时作为云端决策前的补充，**失败/超时/非法输出一律静默回退云端**。

## 4. 定位与风险边界

- **定位**：适合「云端不可用/慢、或元素树可读的简单点击」的提速兜底，不替代云端语义决策（3B 的理解与泛化能力结构性弱于云端大模型）。
- **耗时**：端侧 CPU 3B 单次视觉推理为秒级到数十秒；原生看门狗 30s、Kotlin 侧等待上限 8s，超时退回云端。
- **并发**：与 `detect` / `classifyIntent` 共用 `detectLock`，串行访问 `llama_context`；`inFlight` 防止超时后旧请求堆积占满 CPU。
- **回滚**：关闭设置开关即完全回到原路径；C++ 侧为独立新函数，原 `nativeDetect` 一字未改。
