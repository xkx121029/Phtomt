# vision_bridge.cpp 静态分析：3B 视觉决策通路

日期：2026-12-21　范围：`app/src/main/cpp/vision_bridge.cpp`（603 行）+ Kotlin 侧 `NativeVisionEngine.kt` / `OnDeviceVision.kt` / `OnDeviceIntentClassifier.kt`

## 1. 现状：3B 视觉当前只做「控件枚举」，不做「决策」

`nativeDetect`（364–485 行）的 ChatML 提示词是**写死的**：

```
system: You are a UI automation assistant. Analyze the screenshot.
        List the interactive UI controls. For each, return it as JSON array of objects with fields:
        {role, purpose, x, y, w, h, text}
        Only output the JSON array, no explanation.
user:   请分析这张屏幕截图：<__media__>\n{user_text}
```

- `user_text` 来自 Kotlin 的 `userPrompt` 参数，但 `NativeVisionEngine.nativeDetectSignal`（142–149 行）调用时传的是 `""`（空串）。
- 因此 3B 每次只输出「页面上有哪些控件 + 归一化坐标」，**不知道任务是什么，也不输出“该点哪个”**。
- 输出经 `parseControls`（152–177 行）解析为 `DetectedControl(label/role/purpose/bounds/cx/cy)`，交给 `ControlFormat.describe()` 或视觉定位消费。

## 2. 已有可复用的通路：`nativeClassify`（纯文本 + GBNF）

- `nativeClassify`（491–603 行）已实现：清 KV 缓存 → 分批预填充（每批 ≤256 token）→ **GBNF grammar 约束采样** → greedy 解码（零温度）→ 最多 64 token → 15s 看门狗。
- 对应 Kotlin：`NativeVisionEngine.classifyIntent`（221–233 行）→ `OnDeviceIntentClassifier.classify`（GBNF 枚举 65 类意图 id）。
- **限制**：该通路是纯文本，不带图；且分类器只输出意图 id，**无 target 定位**，只能做 back/home/滚动等无参动作。`OnDeviceIntentClassifier.enabled` 默认 false 且无赋值点（死代码）。

## 3. 改成「看图输出带 target 的意图」的改动量与风险

### 改动点
1. **提示词**：`nativeDetect` 的 system 段增加「结合任务与控件清单，选出推进任务的一个动作」要求；输出 JSON 形如
   `{"intent":"tap|back|wait|finish","target":{"by":"text|id|coordinate","value":"..."},"reasoning":"...","confidence":0.0~1.0}`。
   - 或者新增一个 `nativeDetectDecision(handle, rgb, w, h, taskText, grammar, maxTokens)` 变体，保留原 `nativeDetect` 不动（更安全，回滚成本低）。
2. **GBNF 约束**：给视觉通路加 grammar 参数（`llama_sampler_init_grammar` 符号已解析，`nativeClassify` 已验证可用），约束输出为固定意图枚举，避免模型输出散文导致解析失败。
3. **KV 缓存清理**：`nativeDetect` 目前**没有** `llama_memory_clear`（`nativeClassify` 有）。连续多次 detect 是否残留 KV 取决于 `mtmd_helper_eval_chunk_single` 内部行为，存在风险，改造时应一并加上清缓存。
4. **Kotlin 侧**：`NativeVisionEngine` 加 JNI 声明与解析；`OnDeviceVision` 暴露 `decide(task, bitmap, controlsText)`；`DecisionPhase` 在端侧规则未命中且视觉路由命中时调用，输出 `AgentIntent(fromLocal=true)`。

### 风险评估
- **准确率未知**：3B VLM 做「看图选控件推进任务」的能力远弱于云端模型，必须真机小样本评测（≥20 例，参考分类器 85% 门槛思路，可放宽到“带控件证据的视觉决策”单独门槛）。
- **耗时**：端侧 CPU 3B 单次视觉推理为秒级到数十秒（960px 缩放 + Q4 量化已是提速结果），只适合作为「云端不可用/慢时的兜底」或「低风险场景」，不应替代云端语义决策。
- **解析鲁棒性**：模型可能输出带解释文字的 JSON，需沿用 `extractJsonObject` 容错；GBNF 可消除大部分风险。
- **坐标口径**：detect 输出归一化中心 x/y 与 w/h（0~1），转 target 时沿用 `by=coordinate` 的 `"x,y"` 比例坐标约定即可。

## 4. 结论

- 现有 3B 视觉的定位是「感知」（列控件），不是「决策」；要让它做决策，**不需要换模型**，只需：
  (a) 在 prompt 里带上任务上下文 + 控件清单；
  (b) 用 GBNF 约束输出为意图 JSON；
  (c) 加 KV 清缓存；
  (d) Kotlin 侧新增调用点与评测。
- 风险集中在准确率与耗时，建议先做真机小样本评测再决定是否启用；改动本身约 3–4 文件、200 行以内（C++ + Kotlin）。
- 本次不实施该改动（优先级低于端侧决策节流/周转优化，且需真机评测），先完成端侧决策执行链路的确定性改进。
