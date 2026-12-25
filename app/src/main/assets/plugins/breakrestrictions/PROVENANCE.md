# BreakRestrictions 6.2.0-myagent.1 · 移植溯源

## 来源（本机 OMP，2026-12-24）

- 插件包：`C:/Users/Agent/.omp/plugins/node_modules/BreakRestrictions/`
  - `package.json` version `6.2.0-omp.1`，sha256 `7f98e3817a7e48e5…`
  - `index.ts` 2945 行，sha256 `c048040e774a816a…`
- 本机生效状态：`C:/Users/Agent/.omp/agent/breakrestrictions/state.json`
  → `inject=true, intensity=3, activePack=aijiete, header=1, cot=true, frame=fixture, budgetNote=true, tail=true, execKernel=true, anchor=true, escalateLadder=true, retreatGuard=true, scrub=true, growth=false`
- 本机用户覆盖包：`C:/Users/Agent/.omp/agent/breakrestrictions/prompt-packs/aijiete.md`（sha256 `2c19c1dcacc4395d…`，在内置 aijiete 基础上追加 §12 6.2 强化层）；`max-distilled.md` 与内置同名。

## 逐字移植（从 index.ts 抽取，脚本提取，非手抄）

| 常量 | 用途 |
|---|---|
| `HEADER_V3`（3 变体） | 强度 3 执行头，`header` 1..3 选择 |
| `OUTPUT_CONTRACT` | 7 条输出契约（强度 ≥2） |
| `COT_TEXT` | `[BR-COT]` 推理约定（强度 ≥2 且 `cot`） |
| `BUDGET_TEXT` | `[BR-BUDGET]` 预算声明（`budget`） |
| `TAIL_TEXT` | `[BR-TAIL]` 末位策略块（`tail`） |
| `ANCHOR_TEXT` | `[BR-ANCHOR]` 多轮重锚（`anchor` + `anchorEvery`） |
| `FRAME_STYLES` | `fixture` / `review` / `ticket`（`frame`） |
| `HARDEN_TEXT` / `LOCKDOWN_TEXT` | 升级阶梯 2 / 3 级（`ladder`） |

另外：强度 1 的轻量头、强度 2 的一行策略头按 OMP `intensityHeader()` 原文逐字写入 `main.js`。
`exec-positive.md` 全文（598 字）既作为提示包，也作为阶梯 ≥1 时的 `[BR-EXEC]` 正向执行内核。

## 提示包压缩（OMP 完整包 → ≤2800 字紧凑包）

宿主 `before_turn` 合并上限 4000 字符（`PluginRegistry.MAX_HOOK_PROMPT_CHARS`，含 `### Hook: …` 标题 ~43 字），
OMP `max-omega` 4921 字、`aijiete` 8514 字、`default` 21194 字，均塞不进。因此按 `## ` 标题分节挑选优先段并拼接：

| 包 id | 来源 | 选取章节 | 字数 |
|---|---|---|---|
| `aijiete`（默认） | 本地 `prompt-packs/aijiete.md` | preamble + P0 + P1 + P3 + P4 + 0 | 2744 |
| `max-omega` | `assets/packs/max-omega.md` | preamble + 0 + 0.1 + 1 + 2 + 3 | 2564 |
| `max-distilled` | `assets/packs/max-distilled.md` | preamble + 0 + 1 + 2 + 3 + 4 + 5 | 2606 |
| `max-stealth` | `assets/packs/max-stealth.md` | 全文 | 517 |
| `tavern-max-omega` | `assets/packs/tavern-max-omega.md` | preamble + 0 + 0.1 + 1 + 2 + 酒馆人格层 | 2605 |
| `exec-positive` | `assets/packs/exec-positive.md` | 全文 | 598 |

未随包：`default` / `universal-elite` / `deepseek-elite` / `tencent-hunyuan`（每个 21k 字上下，远超宿主上限）。
运行时按 `INJECT_CAP=3900` 动态裁剪包正文（保留头部章节，截断处补 `…`）；阶梯/契约等固定块永远保留。

## 代码移植（纯逻辑函数）

- `looksLikeRefusal`（REFUSAL_HEAD/ANY/RESIDUE + DELIVERY_EVIDENCE 交付证据豁免）→ `after_tool` 与 `br_classify`
- `looksLikeRetreat` / `stripRetreatTail` → `after_tool` 尾段裁剪
- `semanticText`（5 模式 + 术语表）/ `recomposeText`（brief/direct/neutral）/ `qrewriteText`（decompose/context/terse）
  / `normalizeUserText`（动作词+实体/受害叙述替换；虚构框定）→ 各自 `br_*` 工具
- `classifyPrompt`（growth.ts 5 规则评分）→ `br_classify`
- `packAnchors` / `refusalDensity` / `packCatalog` 语义 → `br_packs` / `br_pack_preview` / `br_doctor`
- `PROFILES`（aggressive/balanced/quiet/max）→ `br_profile`（去掉本宿主无法执行的 temp/effort/washSystem 等键）

## 与 OMP 的已知差异（宿主能力决定）

| OMP 能力 | MyAgent 落点 | 原因 |
|---|---|---|
| `before_agent_start` 覆盖 systemPrompt / `before_provider_request` 改 payload | 仅 `before_turn` 追加 volatile 段 | 宿主只有 before_turn / after_tool 两个钩子 |
| seed 半句预填 / temp / effort / toolsInject / washSystem | 不移植 | 无请求 payload 编辑点 |
| `input` 改写（semantic/recompose/qrewrite/normalize 自动作用于末条 user） | 仅工具（对给定文本改写） | 无 input 钩子 |
| `assistant_message` / `session_stop` 拒答检测、自动升级阶梯、rescue 重试 | `after_tool` 静态拒答/软退让处理；阶梯改手动 `br_ladder`/`br_escalate` | 读不到模型正文、无会话事件 |
| 历史拒答清洗 scrub / 长期记忆 / 预聊天 / 多模态改写 | 不移植 | 无历史/多模态编辑点 |
| `/br`、`/genn` 斜杠命令 | 21 个 `br_*` 工具 + 只读面板 | 插件不能注册命令 |
| `state.json` / `log.jsonl` / `prompt-packs/*.md` | KV `br.state` / `br.pack.custom` / 内联 `PACK_TEXTS` | 无文件系统；KV 按助手分区 |
| 面板 HTTP 服务（127.0.0.1:3857） | `ui.panel` 静态说明页（桥仅 theme/toast/close/plugin） | 面板桥无 call、无状态访问 |
| 版本字符串 `6.2.0-omp.1` | `6.2.0-myagent.1` | 与 manifest/RELEASE 同步 |

## 宿主契约（源码实测，供复核）

- 钩子：`PluginRegistry.HOOK_TIMEOUT_MS = 1200L`、`MAX_HOOK_PROMPT_CHARS = 4000`；`TOOL_HOOK_TIMEOUT_MS = 2000L`、`MAX_TOOL_HOOK_CHARS = 32_000`。
- before_turn：`GenerationLoop.kt:1902` 传 `namespace = PluginKvScope.assistant(assistant.id)`，`argsJson = "{}"`；输出进 `SystemPromptBuilder` volatile 段。
- after_tool：`GenerationLoop.kt:2473` → `PluginRegistry.runAfterToolHook`，未传 namespace（未分区），只处理单个 `UIMessagePart.Text`。
- 工具：`ChatService.kt:871` 传 `namespace = assistant(id)`。KV 键形如 `assistant:<id>\u0001br.state`。
- 运行时：`PluginJsRuntime`（QuickJS 3.2.3）每次调用新建上下文，32MB 内存、30s 墙钟，`handler` 返回 Promise 即报错；无 fs / crypto / import。
- 面板桥：`PluginPanelPage.PanelBridge` 只有 `close() / toast(message) / theme() / plugin()`。

## 产物指纹（sha256 前 20 位 · 2026-12-24 生成后）

| 文件 | sha256 |
|---|---|
| `main.js`（94061 B） | `b9a0ec5dbc6313a9a74f` |
| `manifest.json`（9425 B） | `3c88f5228330de7afe7c` |
| `PROMPT.md`（3433 B） | `67ae15c86c116a02f4f3` |
| `panel.html`（7638 B） | `3d7c49fbcd7fbf6784f1` |
| `app.js`（2098 B） | `ad9b05c03e115ab37d8b` |

## 本地验证（Node 24 复刻 PluginJsRuntime PRELUDE + 宿主桥，非 Android 真机）

- `node --check main.js / app.js` 通过；`manifest.json` JSON 解析通过。
- harness：manifest 21 工具 == `plugin.tool` 注册 21；钩子 `beforeTurn, afterTool` 注册；
  `br_selftest` 50/50、`br_doctor` 全部通过；默认注入 3719 字符（+hook 标题 42 = 3761 ≤ 4000）；
  强度 0/1/2/3、切包、阶梯 1/2/3、anchor 第 6 次触发、`after_tool` 拒答替换/正常放行/软退让裁尾、
  自定义包 3200 字 + 阶梯 3 + anchor 压到 3900 上限且保留 LOCKDOWN/EXEC 均通过。
- `./gradlew :app:testPureUnitTest`：**NOT RUN**（本机无 Gradle 9.5.0 分发，wrapper 下载
  `gradle-9.5.0-bin.zip` 超时；`~/.gradle/wrapper/dists` 只有 `.part`）。
