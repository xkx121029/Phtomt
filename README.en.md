<div align="center">

<img src="docs/assets/banner-light.svg#gh-light-mode-only" width="860" alt="Happy Phone Agent">
<img src="docs/assets/banner-dark.svg#gh-dark-mode-only" width="860" alt="Happy Phone Agent">

<p><b>Hand your phone one sentence — it finishes the job itself.</b></p>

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
  <a href="https://xkx121029.github.io/Phtomt/">Website</a> ·
  <a href="promo/app.html">Offline UI replica</a> ·
  <a href="https://github.com/xkx121029/Phtomt/wiki">Wiki</a> ·
  <a href="CHANGELOG.md">Changelog</a>
</p>

<p>
  <a href="README.md">简体中文</a> · <b>English</b>
</p>

</div>

---

**Happy Phone Agent** is an AI agent that runs on Android. Say "mark all my WeChat messages as read" or "order me some takeout", and it observes the current screen, plans the steps, decides where to tap and what to type, and gets the job done within the permissions you granted.

Two hard boundaries separate it from the usual "remote-controlled AI" approach:

| | |
|---|---|
| **System-permission code does not live in the main app** | Accessibility, the embedded Shizuku server, and Termux — all three capability channels live in a separate Provider APK, driven from the main app over AIDL. Permissions collapse into one process you can audit on its own. |
| **The AI writes no commands, computes no coordinates, and picks no channel** | It emits one of 65 semantic intents; coordinate math, command assembly, and channel selection all happen end-side in the translation layer, so the model can be swapped freely. |

> **What one real task looks like**
> You say "mark all my WeChat messages as read" → the cloud router decides this is "operate", not small talk → it reads the current element tree → decides to tap "More" → "Mark as read" → after execution it compares page fingerprints to confirm the list is actually cleared → hands you a completion card. You can stop it from the floating window at any point.

## At a glance

<p align="center">
  <img src="docs/assets/stats-light.svg#gh-light-mode-only" width="900" alt="Happy Phone Agent at a glance">
  <img src="docs/assets/stats-dark.svg#gh-dark-mode-only" width="900" alt="Happy Phone Agent at a glance">
</p>

| | |
|---|---|
| **Form** | Native Android app (Kotlin + Compose), 21 Gradle modules |
| **Capabilities** | 65 semantic intents (4 risk tiers) → 24 action types, 3 execution channels |
| **Models** | Any OpenAI-compatible endpoint; defaults to `glm-4.7-flash`, no mandatory cloud dependency |
| **System** | Android 8.0+ (API 26), no Root, no separate Shizuku install |
| **License** | AGPL-3.0 (early versions were MIT) |

## What makes it different

| Capability | In one line |
|---|---|
| 🧭 **Two-shape routing** | Decides "does this need hands?" first, so a "hello" never spins up the full perception loop |
| 🎯 **The AI only names intents** | 65 intents → 24 action types; coordinates, commands, and channels are all decided end-side |
| 🔐 **Three authorization tiers** | Action mode governs "may the AI ask for this", channel mode governs "does the device have permission" — orthogonal |
| ⚡ **On-device-first decisions** | Popups, loading screens, and ads are handled locally, sparing cloud quota |
| 👁 **Multi-source vision** | On-device 3B, cloud vision, and ML Kit Chinese OCR routed automatically by page complexity |
| ✅ **Verified execution** | Page fingerprints compared before/after; results are "confirmed effective", "delivered but unconfirmed", or "delivered but ineffective" |
| 🧠 **Long tasks stay on track** | Task memory, checkpoints, circuit-breaker counts, template reuse, plus mid-task disconnect detection and read-only sensitive pages |

## Screens

<table>
  <tr>
    <td align="center"><img src="docs/ui-shots/01-home-agent.png" width="180"><br><sub>Home · Agent</sub></td>
    <td align="center"><img src="docs/ui-shots/09-task-card.png" width="180"><br><sub>Task card in progress</sub></td>
    <td align="center"><img src="docs/ui-shots/10-done-card.png" width="180"><br><sub>Completion card</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/ui-shots/14-workbench-agent-light.png" width="180"><br><sub>Agent workbench · light</sub></td>
    <td align="center"><img src="docs/ui-shots/19-settings-landing-dark.png" width="180"><br><sub>Settings · dark</sub></td>
    <td align="center"><img src="docs/ui-shots/21-appearance-effects.png" width="180"><br><sub>Appearance & effects</sub></td>
  </tr>
</table>

Don't want to install anything yet? Open [promo/app.html](promo/app.html) — a **zero-dependency single-file** interactive replica. Double-click it in any browser; every icon and illustration is inline SVG, no network, no CDN. It covers home, chat, operate (plan approval / execution / completion), the memory graph and page-memory drill-down, the full settings tree, skills and MCP, the built-in browser, document reading, the test workbench, the debug page, plus onboarding, the assist overlay, the irreversible-action confirmation card, and the voice input overlay. It follows system light/dark and switches between four palettes (Xuanqing / Zheshi / Dailan / Jiangzi) live under Settings → Theme.

## Quick start

### 1. Install

Download the APK from [Releases](https://github.com/xkx121029/Phtomt/releases). On first launch, follow the prompt to install the **Provider** service component — it carries the accessibility service and the embedded Shizuku server, and is the vehicle for every execution channel.

### 2. Grant permissions

| Permission | Required | Purpose |
|---|---|---|
| Accessibility service | **Yes** | Read the element tree, tap, type |
| Floating window | Optional | Plan approval, clarification, stop task |
| Notification access | Optional | Read and clear notifications |
| Screen recording | Optional | Screenshots and the vision pipeline |
| Battery optimization allowlist | Optional | Keep long tasks alive |

### 3. Connect a model

```text
Settings → AI access → Cloud model: enter endpoint and key, tap "Test connection"
Settings → Device access → Permissions & channels: run "Channel self-check"
```

> [!TIP]
> The self-check breaks "installed → enabled → bound → can read the tree → can capture the screen → Termux in three steps" into observable steps, each reporting real numbers (version / byte count / element count). Get it all green before running a task — far faster than debugging after something breaks.

If the model config is incomplete, the task **will not start**; you get a "go configure" entry instead of a runtime failure deep in the pipeline.

### Build from source

```bash
git clone https://github.com/xkx121029/Phtomt.git
cd Phtomt

./gradlew :app:syncProviderDebug :app:assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```

Requirements: JDK 17, Android SDK 36, Android Studio Hedgehog or newer.

> [!IMPORTANT]
> Provider is a separate APK and `*.apk` files are not committed. On a fresh clone `assets/` only contains `version.txt`, so you must run `:app:syncProviderDebug` first (it also builds `:provider`); otherwise every channel is dead once installed.
>
> `:app:syncProviderAssets` is the combined debug + release entry. Its release branch requires `app/upload-signing.properties` and fails closed without an upload key — for a local debug build, use `:app:syncProviderDebug`.

The only source of truth for the version is [version.properties](version.properties): `versionCode = buildNumber`, `versionName = "0.2.$buildNumber-$channel"`. Priority is `-PbuildNumber=NN` (CI injects `github.run_number`) > `max(recorded value, highest versionCode among published tags)`. Only tasks that actually produce an APK (`assemble` / `bundle` / `build`) bump it, and the write-back happens after packaging succeeds; detekt and unit tests don't consume a version number.

## What it can do

| Category | Intents |
|---|---|
| Screen operations | `tap` `long_press` `input` `swipe` `press` `scroll_to` `back` `home` `refresh` `search` `send` `confirm` `close` `share` `collect` `copy` `delete` `download` `add` `switch` `clear_input` |
| Apps & pages | `open_app` `open` `wait` `wait_for` `write_doc` `say` `show_agent` `assistant` `finish` `give_up` |
| System direct | `device_info` `device_control` `settings_op` `clipboard` `set_alarm` `set_timer` `alarm_manage` `calendar_op` `app_manage` |
| Files & personal data | `file_read` `file_write` `personal_read` `notif_read` `notif_clear` |
| Memory | `remember` `memory_get` `memory_write` |
| Built-in browser | `browse_open` `browse_read` `browse_click` `browse_input` `browse_scroll` `browse_back` `browse_info` `browse_reload` `browse_wait` `web_search` |
| Vision & retrieval | `see` `fetch` `device_query` |
| Free mode only | `shell` `a11y` `terminal_op` `virtual_display` |

Three authorization tiers decide what the AI may ask for:

| Tier | What is allowed |
|---|---|
| 🛡 CONSERVATIVE | 35 executable actions (read-only / navigation / scrolling / local read-write / read-only browsing) |
| ⚖️ BALANCED (default) | 61 executable actions (35 low + 21 mid + 5 high risk) |
| 🔓 FREE | All 65, of which `terminal_op` / `shell` (AI-written commands) / `virtual_display` / `a11y` are free-tier-only (18 accessibility endpoints called directly, coordinate endpoints use 0–1 ratios, confirmation required before first use) |

## Configuration & entry points

<details>
<summary><b>Model configuration</b></summary>

| Role | Purpose | Default | Required |
|---|---|---|---|
| Main model | Per-step decisions, intent understanding, direct chat answers | `glm-4.7-flash` | ✅ |
| Vision model | Screenshot description, coordinate grounding | `glm-4.6v-flash` | Optional |
| Reasoning model | Planning, ambiguity detection, replanning | `glm-4.7-flash` | Optional |

Endpoints (Base URL + key) and models are managed separately; capability badges come from real request probing. "Role assignment" binds models to the main / vision / reasoning slots. Chain aggregation is off by default; when enabled, the reasoning model joins complex planning. Any OpenAI-compatible endpoint works; the default points at Zhipu's open platform.

</details>

<details>
<summary><b>Key switches</b></summary>

| Setting | Default | Description |
|---|---|---|
| `executionChannel` | AUTO | AUTO / SHIZUKU / TERMUX; legacy `ADB` values normalize to AUTO on read |
| `actionMode` | BALANCED | CONSERVATIVE / BALANCED / FREE |
| `attachScreenshot` | on | Attach a screenshot to every step |
| `enableExternalVision` | on | Enable the on-device 3B |
| `smartVisionRoute` | on | Hybrid routing: simple tasks on-device, complex tasks in the cloud |
| `pageMemoryEnabled` | on | Page memory + on-screen hotspot markers |
| `floatingWindowEnabled` | on | Floating window (turning it off doesn't affect task execution) |
| `enableReview` | on | An independent reviewer AI checks whether each action is grounded in page evidence |
| `virtualDisplayEnabled` | off | Secondary-display mode: tasks run on a virtual display without stealing the foreground (needs Shizuku) |
| `promptLanguage` | CN | Prompt language (Chinese / English) |

</details>

<details>
<summary><b>Where to launch it from</b></summary>

| Entry point | Implementation |
|---|---|
| Main UI | Configurable tabs: Home / Chat / Operate / Memory / Settings. In the default "unified" shape, Chat merges into the Agent page and the cloud-decided intent picks direct answer vs. operate; in "split" shape, Chat gets its own tab |
| Desktop floating window | `FloatingWindowService` — plan approval, clarification, manual guidance, stop task |
| System notifications | `TaskProgressNotifier` for progress + `ActiveNotifier` for proactive feedback (stalls / loops / stale templates) |
| Desktop widget | `AgentStatusWidgetProvider` — task name + state + step count |
| Quick Settings tile | `AgentTileService` — one-tap show/hide of the floating window and task |
| App Shortcuts | Static shortcuts (new task / resume last / open memory) + App Actions `GET_THING` voice entry |
| Share targets | `ACTION_SEND` / `ACTION_SEND_MULTIPLE` / `ACTION_PROCESS_TEXT` / `ACTION_VIEW` |
| System digital assistant | `HpaVoiceInteractionService` — long-press power / edge gesture, returns to the Agent page with screen and battery context |
| Voice input | System `SpeechRecognizer` or a configured OpenAI-compatible transcription endpoint |
| External broadcast | `TaskControlReceiver` — lets Tasker / MacroDroid dispatch tasks (off by default, requires a passphrase) |

</details>

## How it works

<details>
<summary><b>Routing: decide "does this need hands?" first</b></summary>

Before any input enters the executor, a cloud router classifies it as "operate" or "answer". When unsure it falls back to operate — the operate path has the fullest capability set, so a wrong guess can still recover; classifying as answer would reduce a hands-on task to a single sentence.

The end-side word list ([TaskKindDetector](app/src/main/java/com/phoneagent/engine/TaskKindDetector.kt)) no longer routes anything; it only trims prompt blocks: web tasks drop irrelevant large blocks, and coding / chat / voice-assistant guidance is injected only on an explicit hit.

</details>

<details>
<summary><b>The ReAct loop: observe → decide → execute → verify</b></summary>

```mermaid
flowchart LR
    A["Observe"] --> B["Ad filter"] --> C["Sensitive page"] --> D["Page memory"] --> E["Macro relay"]
    E --> F["On-device / cloud decision"] --> G["Skill normalization"] --> H["Action-mode gate"]
    H --> I["Browser branch"] --> J["Intent translation"] --> K["Verified execution"] --> L["Trace"]
    L -.->|next step| A
```

- **On-device first**: popups, loading screens, and ads are handled locally; after 5 consecutive on-device decisions it forces one cloud review.
- **Decision errors don't consume steps**: on cloud flakiness it does `step--` and retries; only 5 consecutive errors end the task.
- **Early-completion guard**: with a plan the threshold is 60% of planned steps, without one it's 3 steps; but explicit completion evidence on the page passes immediately.
- **No "finish when unsure"**: the system prompt requires `give_up` when stuck instead of a vague wrap-up.
- **Mid-task disconnect detection**: if the accessibility service disappears mid-task (vendor security killing the permission), it pauses and re-prompts for authorization instead of looping blind.

</details>

<details>
<summary><b>Execution channels: Shizuku → ADB → Termux</b></summary>

| Channel | Privilege level | What it can do |
|---|---|---|
| Embedded Shizuku | shell (adb) | `am` / `pm` / `settings` / `input` and other system commands |
| ADB bootstrap session | shell (adb) | **Cannot** execute anything: only used to start the embedded Shizuku server; at best "degraded" in the capability snapshot, always presented to users as Shizuku |
| Termux | **Normal app permission** | curl / python / jq / text processing, **cannot** run system commands |

The only channel-selection rule is [ShellRules.pickChannel](app/src/main/java/com/phoneagent/engine/execution/ShellRules.kt). Four hard rules on the Provider side:

- **Only clear the proxy when the channel is truly dead**: `DeadObjectException` / `RemoteException` invalidate it; `TransactionTooLargeException` is a business failure (oversized reply) and keeps the connection.
- **Invalidate means actually unbind**: clearing only the reference leaves the system thinking the connection is alive, so the next `bindService` never calls back — exactly the cause of "shows connected but every command fails".
- **Chunk large payloads**: screenshots and element trees go through `beginPayload` / `readPayload` / `endPayload`, 128 KB per chunk, avoiding Binder's ~1 MB transaction limit.
- **Channel self-check**: breaks "installed → enabled → bound → can read tree → can capture screen → Termux in three steps" into observable steps with real numbers.

</details>

<details>
<summary><b>Vision: three sources routed by page complexity</b></summary>

| Source | Trigger | Output |
|---|---|---|
| On-device 3B (GGUF + JNI) | Downloaded, loaded, and (hybrid routing off or simple page) | Control type + purpose + normalized coordinates |
| Cloud vision model | Hybrid routing says complex page, or on-device unavailable | Screenshot text description |
| ML Kit Chinese OCR | Neither of the above produced anything | Text regions clustered into controls |

"Page complexity" is measured by **element-tree sparsity**: `elements.size ≤ 3` counts as complex (accessibility can't see controls, needs strong semantic understanding) and goes to the cloud; otherwise the on-device 3B handles it. Related constraints: whether the main model can read images directly is a tri-state (`AUTO` from real model probing / `ON` / `OFF` forced); the on-device 3B has a 120-second native inference watchdog that returns `__ERR_TIMEOUT__` for the Kotlin side to fall back to OCR; the whole vision pipeline has a 25-second outer watchdog; when page fingerprint + screenshot size + task ID match, the previous vision result is reused and all three calls are skipped.

</details>

<details>
<summary><b>Memory: six kinds, effective across tasks</b></summary>

| Type | Storage | Purpose |
|---|---|---|
| User profile | `MemoryStore` | Preferences and habits, effective across tasks |
| AI memory | `MemoryStore` (deduped) | Long-term facts distilled by the model at task end |
| Experience rules | `EvolvedRule` | Scoped rules; scope inferred from foreground-app counts |
| Anomaly experience | Anomaly memory engine | Historical handling of similar page anomalies, reused on a hit |
| Task memory | `MemoryStore` (`task_memory` key) | Goal / requirements / verified methods / state / steps, capacity 30 |
| Page memory | `MemoryStore` | Page control spatial tree + hotspots, drawn as a wireframe virtual phone screen |

Page memory marks remembered controls with faint rings on screen (without blocking touch) and injects "where this page can go from here" into the decision prompt.

</details>

<details>
<summary><b>Safety: seven gates every action passes</b></summary>

| Mechanism | Implementation |
|---|---|
| Sensitive pages are read-only | `SensitivePageDetector` recognizes payment / password / verification-code keywords; 5 consecutive takeovers while still sensitive ends the task |
| Data masking | 18-digit ID → 16–19-digit bank card → 11-digit phone number, masked longest-first; fewer than 11 digits takes a fast path and returns immediately |
| Irreversible-action confirmation | Actions marked `needsUserConfirmation`, actions whose target control hits the dangerous-word list (including web clicks judged by real element text, and asked when the control can't be resolved), and actions the idempotency rule wants re-asked — all ask once before execution; a 120-second timeout counts as cancel; the same action on the same page isn't re-asked within 60 seconds, but a new page always asks again |
| Free-mode command confirmation | AI-written commands (including `terminal_op op=exec`) are confirmed once before first execution in a task; after a refusal it injects "don't retry this" |
| External-entry confirmation | Tasks arriving via extras / deep links / shared text are confirmed once; only provably self-originated tasks skip it (`EntryTrust`; if the caller uid can't be obtained, it's treated as external) |
| Idempotency guard | Only trusts this task's execution history: skips a repeated side effect (submit / send / order / pay / delete) only when the same action was already dispatched and the page still shows the completion sentence |
| Secret storage | `SecretCodec` encrypts before writing to DataStore |

</details>

## Architecture

### 21 modules, split by "who may touch system permissions"

```mermaid
flowchart TB
    subgraph APP[":app · main app"]
        direction LR
        UI["ui<br/>Compose UI"]
        ENG["engine<br/>ReAct orchestration"]
        DEV["device<br/>capability access"]
        DOM["domain / core / data"]
    end

    subgraph BOUNDARY["AIDL process boundary"]
        PA[":provider-api<br/>IDeviceProvider"]
        EA[":env-api<br/>IEnvProvider"]
    end

    subgraph SVC["Separate APKs"]
        P[":provider<br/>accessibility · Shizuku · ADB · Termux"]
        E[":env<br/>PRoot + Alpine + toolchain"]
    end

    SZ[":shizuku-* ×9<br/>vendored from RikkaApps/Shizuku"]

    UI --> ENG --> DEV
    DEV --> PA --> P
    DEV --> EA --> E
    P --> SZ
    E --> SZ
    DOM -.-> ENG
```

| Module | Responsibility |
|---|---|
| `:app` | Main app: UI, engine orchestration, AI client, data storage (no system-permission code) |
| `:provider` | Separate privileged service APK: accessibility bridge + embedded Shizuku server + wireless ADB bootstrap + Termux |
| `:provider-api` | Cross-process contract: AIDL `IDeviceProvider` + Parcelable, shared by both sides |
| `:env` / `:env-api` | On-device coding environment (PRoot + Alpine + toolchain) and its AIDL `IEnvProvider` |
| `:feature:coding` | Coding agent host / workspace / editor / preview (standalone module, not wired into the main app yet) |
| `:core:*` / `:domain` / `:data` | Pure logic and persistence: text conversion, logging, security, perf tracing, domain models, DataStore |
| `:shizuku-*` ×9 | Client quartet + embedded server/starter, so users never install the official Shizuku app |

### Main-app layering

Dependencies point one way; `core` / `domain` sit at the bottom:

| Layer | Contents |
|---|---|
| `core` | Cross-layer infrastructure: AiClient / ModelCatalog / VisionRouting / logging / masking / notifications |
| `domain` | Pure models and rules: AgentIntent / AgentAction / CapabilityRegistry / EngineRules |
| `data` | DataStore config, MemoryStore / TaskStore / DebugRecordsStore, log export |
| `device` | Device access: Provider forwarding, shell, vision, screen capture, device ops (FileOps / AlarmOps …) |
| `engine` | ReAct orchestration: `loop` / `runtime` / `planning` / `decision` / `execution` / `perception` / `prompt` |
| `feature` | Feature domains: browser / mcp / skill / adskip / document / assistant / notify / update |
| `ui` | Compose UI (page = entry + single-responsibility split files) |

`engine/AgentEngine.kt` keeps only the main-loop skeleton and state exposure; responsibilities are split into `loop/` (observe·decide·execute), `runtime/` (lifecycle, gating, telemetry, finalization), `execution/` (translation, channel ladder, verified execution), and other subpackages.

## Engineering quality

<details>
<summary><b>Quality gates</b></summary>

```bash
./gradlew :app:detekt                       # static analysis (rules in config/detekt/detekt.yml)
./gradlew :app:checkDetektBaseline          # baseline may only shrink, wired into check
./gradlew :app:checkDetektBaselineBreakdown # per-rule totals must equal the baseline count
./gradlew :app:testDebugUnitTest
./gradlew :app:checkPureLogicCoverage       # pure-logic coverage floor
./gradlew :app:lintDebug
```

- **The baseline is more than a total.** Clearing 100 long lines and fixing one giant class look identical in the total, so [baseline-breakdown.txt](config/detekt/baseline-breakdown.txt) records the per-rule distribution. Of the current 1301 entries, `MaxLineLength` (383) + `MagicNumber` (322) account for 54%, while the structural rules `LongMethod` / `CyclomaticComplexMethod` / `LargeClass` total about 14%.
- **Coverage thresholds apply only to pure-logic packages.** Core logic depends on accessibility, Shizuku, and the floating window and can only run on a real device; a global threshold would only force meaningless tests. Thresholds are the current measured values, used as a floor rather than a goal: `domain/rules` 85%, `core/text` 87% (HumanTranslator 74%), `engine/execution` 45%, `device/ops` 17%, `domain/model` 21%.
- **The `detekt` task is still `continue-on-error` in CI.** Beyond the baseline there is a set of new, uncleared findings (count varies by commit); once cleared it can become blocking. The baseline guard itself is deterministically blocking.

CI ([android-ci.yml](.github/workflows/android-ci.yml)) runs the full gate on PR / push to main: detekt + lint (non-blocking) → baseline guards → unit tests + coverage gates → release variant gates (R8 + lintVital) → sync assets + `assembleDebug`.

</details>

<details>
<summary><b>Tech stack</b></summary>

| Category | Technology | Version |
|---|---|---|
| Language | Kotlin | 2.4.20 |
| Build | AGP / Gradle Wrapper | 8.13.2 / 8.14.4 |
| UI | Jetpack Compose (BOM) | 2026.06.01 |
| Design | Material 3 Expressive | 1.4.0 |
| Icons / blur | Lucide Compose / Haze | 1.1.0 / 1.4.0 |
| Architecture | MVVM + state flow | StateFlow / Coroutines |
| DI | Koin | 4.0.0 |
| Network | OkHttp | 4.12.0 |
| Serialization | kotlinx-serialization | 1.7.3 |
| Storage | DataStore Preferences | 1.1.1 |
| On-device vision | Qwen2.5-VL-3B (GGUF + JNI `visionbridge`) | dual path |
| Local OCR | ML Kit Chinese text recognition | 16.0.1 |
| Static analysis | detekt (baseline may only shrink) | 1.23.8 |
| Java / SDK | JDK 17 · minSdk 26 · compileSdk 36 · targetSdk 36 | — |

> [!NOTE]
> `:env` pins **targetSdk 28**: on Android 10+ W^X only lets apps with targetSdk < 29 `execve` binaries in private storage. That is the sole reason it must be a separate APK.

</details>

<details>
<summary><b>Code scale</b></summary>

| Scope | Source files | Lines |
|---|---|---|
| `app/src/main` production code | **342** | **77,435** |
| Unit tests (`app/src/test`) | **153** | **19,490**, including 1,412 `@Test` |
| All `.kt` in the repo (incl. `env` / `third_party`) | **746** | **127,629** |

> Measured from `git ls-files` `.kt` files, summing lines per file, excluding `cpp`. Numbers grow with the code; they reflect the commit at generation time.

</details>

<details>
<summary><b>Optional build modules</b></summary>

Beyond the default Android build there are four optional module groups, controlled by switches in [config/build-modules.properties](config/build-modules.properties). Their tasks are not attached to `build` / `check` / `assemble`, so enabling or disabling them doesn't change the default task graph or build time.

| Module | Switch | Default | Main tasks |
|---|---|---|---|
| Android platform build | `hpa.modules.android.enabled` | on | `androidCheck`, `androidPackage` |
| Vue dev server | `hpa.modules.vue.enabled` | off | `vueCheck`, `vueInstall`, `vueDev`, `vueBuild` |
| Git toolchain | `hpa.modules.git.enabled` | off | `gitCheck`, `gitStatus`, `gitInfo` |
| GitHub link & sync | `hpa.modules.github.enabled` | off | `githubCheck`, `githubLink`, `githubSync` |

`./gradlew buildModules` prints switches and prerequisites; `./gradlew buildModulesCheck` validates only enabled modules. Override temporarily with `-Phpa.modules.<module>.enabled=true`. Full matrix in [docs/build-modules.md](docs/build-modules.md).

</details>

## FAQ

<details>
<summary><b>Do I need Root? Do I need to install Shizuku separately?</b></summary>

Neither. Provider embeds the Shizuku server and starts it via `app_process` under the shell uid, so the official app isn't needed. Without Shizuku it falls back to a wireless ADB bootstrap session, and failing that, Termux — a normal-app-permission channel.

</details>

<details>
<summary><b>Will it tap randomly or pay by mistake?</b></summary>

Four gates: the action mode limits what the AI may ask for (default balanced; payment/delete are free-tier only); irreversible actions always ask first — those marked `needsUserConfirmation`, those whose target control text hits the dangerous-word list, and those the idempotency rule is unsure about all go through the same confirmation card, with web clicks judged by real element text (read-only tier rejects outright, other tiers switch to confirmation); the same action on the same page isn't re-asked within 60 seconds, but a new page (e.g. "tap checkout" then "tap confirm payment") asks each time; sensitive pages (payment / password / verification code) are read-only, and 5 consecutive takeovers while still sensitive ends the task. A repeated side effect is skipped only when the same action was already dispatched in this task and the page still shows the completion sentence.

</details>

<details>
<summary><b>Which models can I use? Is the network required?</b></summary>

Any OpenAI-compatible endpoint. Planning and decision-making need a cloud model, but vision can run entirely on the on-device 3B + ML Kit OCR; the on-device 3B only affects "can it understand the page", not decision-making.

</details>

<details>
<summary><b>Why two APKs?</b></summary>

Permission containment. Accessibility, Shizuku, and Termux all need high-privilege capabilities; putting them in a separate process means the main app contains not a single line of permission code even under audit. The coding environment (`:env`) is separate because it must target SDK 28 to `execve` binaries in private storage.

</details>

<details>
<summary><b>Why should I trust the numbers in this README?</b></summary>

Because they are counted from the code by scripts (file counts, `@Test` counts, intent counts, detekt baseline distribution). After a code change, CI's baseline guard and `CapabilityRegistryTest` go red first, and the docs follow.

</details>

## Documentation

`docs/` in this repo is the **authoritative source**; the [Wiki](https://github.com/xkx121029/Phtomt/wiki) is the public portal distilled from it. See [docs/README.md](docs/README.md) for the index.

| To learn about | Read |
|---|---|
| Top-level layout, module dependencies, version flow | [docs/project-structure.md](docs/project-structure.md) |
| Module responsibilities and dependencies | [docs/build-modules.md](docs/build-modules.md) |
| CI triggers, artifacts, backfill, troubleshooting | [docs/release-pipeline.md](docs/release-pipeline.md) |
| Assistant role boundaries | [docs/assistant-role-contract.md](docs/assistant-role-contract.md) |
| Task-degradation notice outlets and wording | [docs/task-notice-contract.md](docs/task-notice-contract.md) |
| Virtual secondary display design and limits | [docs/virtual-display-design.md](docs/virtual-display-design.md) |
| Brand VI / UI refresh / theme handoff | [docs/brand-vi.md](docs/brand-vi.md) · [docs/ui-refresh-plan.md](docs/ui-refresh-plan.md) · [docs/ui-theme-handoff.md](docs/ui-theme-handoff.md) |

<details>
<summary><b>Long-form design and post-mortems (<code>杂项/</code>)</b></summary>

| Document | Contents |
|---|---|
| [项目完整流程说明.md](杂项/项目完整流程说明.md) | Global architecture: perception / decision / execution / vision / persistence / presentation |
| [HPA动作执行逻辑优化文档.md](杂项/HPA动作执行逻辑优化文档.md) | Intent DSL (intent / target{by,value}) and execution-layer translation spec |
| [IntentTranslator转译层原理.md](杂项/IntentTranslator转译层原理.md) | Intent → action matrix translation, channel selection |
| [IntentTranslator_Bug分析.md](杂项/IntentTranslator_Bug分析.md) | Historical translation-layer bugs and root-cause analysis |
| [HPA中长线任务优化及agent逻辑优化文档.md](杂项/HPA中长线任务优化及agent逻辑优化文档.md) | Long-task progress memory, checkpoints, anti-loop, templates |
| [HPA项目AI提示词全集.md](杂项/HPA项目AI提示词全集.md) | All prompts (Chinese / English) |
| [HPA项目ai温度文档.md](杂项/HPA项目ai温度文档.md) | Rationale for each prompt's temperature |
| [HPA系统级集成可发展项目清单.md](杂项/HPA系统级集成可发展项目清单.md) | System-integration research and status |
| [HPS ai标准化测试.md](杂项/HPS%20ai标准化测试.md) | Prompt standardization test plan and results |

</details>

## Versioning & updates

The full changelog is in [CHANGELOG.md](CHANGELOG.md) (Keep a Changelog + semantic versioning). Auto-update goes through the website's `GET {baseUrl}/api/update/check?channel=<stable|beta|dev|nightly>`, default site `https://hpa.linshuxu.us.kg`; installation prefers silent install via embedded Shizuku and falls back to the system installer. See [docs/release-pipeline.md](docs/release-pipeline.md) for the release pipeline.

## Contributing

1. Fork the repo and branch from `main` (`git checkout -b feature/xxx`).
2. Follow Conventional Commits for commit messages.
3. Push and open a Pull Request — CI runs the full quality gate above.

Code conventions:

- Follow the [Kotlin style guide](https://developer.android.com/kotlin/style-guide), 4-space indent.
- Layered dependencies point one way: `core` / `domain` at the bottom, never depending back on `engine` / `device` / `ui`; `engine` is split into subpackages, with the main class keeping only the loop skeleton.
- **Adding a capability touches two places**: add a `CapabilitySpec` to `CapabilityRegistry`; if it produces a device action, add a target row to the channel ladder. Names, categories, risk tiers, the skill catalog, and prompt consistency are all derived; `CapabilityRegistryTest` and `ActionMode.missingTiers()` catch omissions.
- New prompt blocks are registered only in `PromptCatalog`, with bodies in `PromptBodies`.
- UI changes follow Material 3 Expressive; colors and shapes come from [docs/brand-vi.md](docs/brand-vi.md).
- No dead code: a class name mentioned in the README or comments but absent from the code is a bug.

## License

This project is open source under the [GNU Affero General Public License v3.0](LICENSE) (AGPL-3.0).

That means:

- You may freely use, modify, and distribute the project, but **distributing a modified version requires releasing it under AGPL-3.0 as well**;
- If you **offer a modified version as a network service** (AGPL section 13), you must also provide the complete source to its users;
- Distribution must retain this project's copyright notice and license text, plus the third-party notices listed at the end of `LICENSE`.

Early versions (including published historical Releases) were distributed under MIT at release time; those copies remain MIT. Versions after the license change are AGPL-3.0. For commercial licensing or an exemption, contact the maintainer.

Third-party components (Shizuku, the Node.js runtime, ICU, etc.) remain under their own licenses; see [`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md) and [`ACKNOWLEDGEMENTS.md`](ACKNOWLEDGEMENTS.md).

## Acknowledgements

- The Material Design team, the Jetpack Compose community, Google ML Kit
- [Shizuku](https://github.com/RikkaApps/Shizuku) — the underlying implementation of the permission channel (vendored into `third_party/shizuku`)
- [Coda](https://github.com/happy-everyday-everyweek/coda) — an Android agent tool that informed the engineering organization and runtime approach (AGPL-3.0)
- [MobileGym](https://github.com/Purewhiter/mobilegym) — a verifiable, highly parallel mobile GUI agent research platform; informed task design and verification (Apache-2.0)
- [Aether](https://github.com/Zhou-Shilin/Aether) — the in-progress state treatment (de-emphasized process, result cards, light sweeping across text) borrowed its layering approach (GPL-3.0)
- And all open-source contributors

---

<div align="center">

<sub>Hand off the repetitive work; take your attention back.</sub>

<br><br>

<a href="https://github.com/xkx121029/Phtomt/stargazers"><img src="https://img.shields.io/badge/⭐%20Star-063A2E?style=for-the-badge" alt="Star"></a>
<a href="https://github.com/xkx121029/Phtomt/issues/new/choose"><img src="https://img.shields.io/badge/🐞%20Report%20an%20issue-0E7C66?style=for-the-badge" alt="Issue"></a>
<a href="https://xkx121029.github.io/Phtomt/"><img src="https://img.shields.io/badge/🌐%20Website-5FD9B4?style=for-the-badge" alt="Site"></a>

<br><br>

<sub>Ink · Paper · Firefly · Grid — "Liangge"</sub><br>
<a href="https://github.com/xkx121029/Phtomt#readme">Back to top ↑</a>

</div>
