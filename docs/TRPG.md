# 用 MyAgent 跑团（TRPG）

手机上跑团缺的从来不是「会讲故事的模型」，而是三件模型自己保证不了的事：**骰子不能编、状态不能忘、模组不能吃书**。
这份文档记录 MyAgent 为此做的改造，以及怎么用。

> 现状（2026-12-24）：APK 已不再内置 `trpg` 插件（`aebcccb7f` 移除了全部内置插件，插件改为纯用户导入；当前唯一随包插件是 `breakrestrictions`）。本文第二节起的 `trpg` 插件章节保留为设计与协议参考——需要的用户请自行导入 `trpg` 插件包后在插件页启用，状态注入开关与工具面语义仍按下文说明工作。

## 一、现有能力盘点（改造前就有）

| 能力 | 位置 | 对跑团的意义 |
|---|---|---|
| 助手人设（systemPrompt） | `data/model/Assistant.kt:39` | KP 的规则与口径 |
| 世界书 Lorebook（关键词触发注入） | `Assistant.kt:367`（`PromptInjection.RegexInjection`） | 模组设定、NPC 卡、规则速查，提到才注入 |
| 正则注射/替换（前后处理） | `Assistant.kt:238`（`AssistantRegex`） | 统一骰子与台词的渲染格式 |
| 记忆引擎四层 + L1 常驻 | `data/memory/` | 跨会话记住「上次团灭在哪」 |
| 冷记忆（工作区 Markdown + 三工具） | `data/ai/tools/ColdMemoryTools.kt` | 塞整本规则书/模组，按需检索 |
| 上下文压缩（手动/工具/自动） | `ContextCompactionPlanner` | 长局不炸上下文 |
| 插件内核（QuickJS，可写工具） | `plugin/`（manifest + main.js） | 跑团运行时真正的落地处 |
| 角色卡导入（SillyTavern v2/v3、PNG 卡） | `ui/pages/assistant/detail/AssistantImporter.kt` | 直接吃现成角色卡 |
| 子代理 | `subagent/` | 可选：让独立 agent 扮演某个 NPC |

**改造前的缺口**：没有骰子工具（模型会自己编点数）、没有跨轮角色卡、没有场景/线索/时钟，也没有「多角色群聊」（源码里确实不存在 group chat，`Conversation` 只有一个 `assistantId`）。

## 二、本轮交付（已随 APK 内置）

### 1. `trpg` 插件（`app/src/main/assets/plugins/trpg/`）

四个工具，全部 `needs_approval=false`（本地纯计算，跑团时不该每次点确认）：

| 工具 | 作用 |
|---|---|
| `trpg_dice` | 设备 PRNG 掷骰。CoC 7e：目标值 + 奖励/惩罚骰 + 成功等级（大成功/极难/困难/普通/失败/大失败，含 96–100 与 100 的失败带差异）；DnD 5e：d20 + 修正 vs DC、优势/劣势、自然 20/1；通用：`NdM±K`、`NdMkhX`、`N#1d6` |
| `trpg_sheet` | 角色卡就地读写。`delta` 做数值增减并 clamp 到 `[0,max]`（`{"hp":-3}` 是 `hp.cur` 的简写），`patch` 做深合并 |
| `trpg_scene` | campaign/act/location/time、在场 NPC、事实、线索、钟（进度/威胁）。事实保留最近 200 条 |
| `trpg_save` | 命名存档 = 角色卡 + 场景快照；`load` 一次性恢复两者 |

状态落在 `files/plugins/.kv/trpg.json`（插件自带的 `storage` 权限），每个工具调用都是全新 QuickJS 上下文，所以**所有状态都只在 KV 里**，不靠 JS 全局变量。

随机数是自带的 sfc32，播种混入 `ctx.now()` 与持久化的 `rng.counter`（`Math.random()` 在每个新上下文会重新播种，同毫秒内可能相关），取模用拒绝采样消除偏置。

插件自带一段 prompt（`manifest.json` 的 `prompt.text`），写明五条纪律：随机性只能来自工具、状态改动必须落地、场景用 `trpg_scene` 维护、长局用 `trpg_save`、主持不替玩家做决定。它只在跑团语境生效，日常对话不受影响。

### 2. 内置插件补齐机制（`plugin/PluginSamples.kt`）

旧规则是「插件目录为空时才 seed」，意味着**以后往 APK 里加的任何插件都永远装不到已装机的设备上**（目录早被 sample-clock 占住了）。现在改成按插件判断：目录存在就是用户/模型的状态，绝不覆盖；缺失的内置插件视为未安装的应用能力，启动时补上。

副作用要知道：删除内置插件会在下次启动时被装回来。不想用就**禁用**（插件页有开关，`PluginStore.setEnabled` 持久化）。

### 3. 每轮状态快照注入（原生）

`data/ai/transformers/TrpgStateReminderTransformer.kt` + `Assistant.trpgStateInjection` + 助手设置页开关（高级/实验卡片）。

开启后，每轮请求在**最后一条用户消息之前**插一条合成消息：

```
<trpg_state>
场景: 暗夜之门 · 第2幕 · @地下室 · 🕒 03:20 | 在场: 管家莫里斯 | 线索: … | 最近事实: …
钟: 仪式进度 3/6
凯尔: HP 9/12 SAN 42/60 | 状态: 轻伤 | 物品: 手电筒、左轮
最近掷骰: 侦查 目标 55 → 37 困难成功
</trpg_state>
以上是设备侧的只读状态快照……不要在回复里复述本块。
```

- 进的是**易变段**（`injectContextReminder`），stable 前缀照旧可缓存。
- 插件没写过状态就**一个字都不注入**，没开团的会话零成本。
- 同一个开关也决定**工具面**（`data/ai/tools/PluginToolVisibility.kt`）：关闭时 `trpg_*`
  四个工具不进入请求，日常对话不为跑团付费；打开才提供。插件页里禁用插件仍然是最高优先级，
  这里不会把注册表没产出的工具塞回去。
- 之所以需要它：状态只有模型主动调 `trpg_sheet` 才看得见，而长局里它经常忘记调，然后按满血描述一个 3/12 的角色。

## 三、怎么用（四步，顺序别反）

1. **新建一个助手**（比如叫「KP」），助手设置 → 高级/实验 → 打开 **跑团状态快照**（`trpgStateInjection`）。
2. 同一个助手的提示词框，粘贴 `docs/trpg-kp-prompt.md` 里「提示词正文」整段。
3. 插件页确认 `trpg` 是启用状态（默认随包；禁用后工具面和这段插件协议一起消失）。
4. 开聊：「我要跑《暗夜之门》，角色叫凯尔，恐怖为主，别太硬核」。
   模型应该先 `trpg_scene begin` + `trpg_sheet new`，然后开场。要检定时会调 `trpg_dice` 并给出引用行 `> 🎲 侦查 55 → 63 · 失败`。

**第 1 步不能省**：这个开关同时决定状态快照注入**和** `trpg_*` 工具面（见 `PluginToolVisibility`）。
只粘提示词不开开关，模型看不到骰子工具，就会自己编点数——这是跑团体验最常见的塌法，且从聊天记录里
看起来「一切正常」，只有点数对不上。

其余按需：

- 长团（70+ 轮）把助手的**上下文消息条数上限**改成 `0` 或 ≥300，默认 120 条会从中间截断。
- 界面入口：顶栏右侧「更多」菜单里的骰子项打开只读状态面板（该项只在开关打开时出现）；同一菜单的
  「参与者」也打开同桌发言人（**长按标题**仍保留为老手势）。
- 换规则系统改提示词第一行的规则行；加模组设定在世界书里建条目（关键词触发），或者让助手自己用
  `upsert_lorebook` 建。
- 参数建议与失败模式清单见 `docs/trpg-kp-prompt.md` 末尾两节。

### 每个助手一份状态（多开不串台）

跑团状态（角色卡/场景/钟/掷骰日志）按**助手**分区，不是全 app 一份；也不需要所有助手都开跑团：

- 键格式：`assistant:<assistantId>\u0001trpg.scene`（`plugin/PluginKvScope.kt`）。插件的 `ctx.kv` 与
  宿主读取方（每轮快照注入、状态面板）用同一个分区名，写进去的和读出来的是同一份。
- **没开「跑团状态快照」的助手**：工具面里没有 `trpg_*`、快照不注入、面板入口不出现，也读不到任何
  跑团数据（未分区视图对分区键不可见）。主助手照常做日常工作。
- **两个跑团助手之间互不可见**：没有「读不到分区就退回全局」的 fallback——那正是串台的来源。
- 升级迁移：第一次由某个跑团助手发起请求时，旧的未分区状态会被这个助手**认领**（一次性、幂等）。
  旧数据只有一份，复制给每个助手等于保留串台，所以规则是「先来的拿走」。

### 开关与提示词不一致时会发生什么

`TrpgStateReminderTransformer` 在 `trpgStateInjection` 关着时，会扫一遍 `assistant.systemPrompt`：
只要里面出现 `trpg_dice` / `trpg_sheet` / `trpg_scene` / `trpg_save` 四个工具名之一，就在最后一条
用户消息前插一条合成提醒 `<trpg_setup>`，明确告诉模型「工具本轮不可用，别编点数，让玩家去开开关」。
判据只认这四个精确工具名（`trpg_notes` 之类不触发），提示词为空或是日常助手时不注入。

这条兜底解决的是**静默失效**：只粘提示词不开开关时，工具面里没有这四个工具，模型只能编点数，
而聊天记录看起来完全正常——只有点数对不上。

## 四、界面层（已实现）

四项都落在客户端，不改插件输出格式——那段文本是给模型读的，格式化它等于同时改提示词约定
与 40 条掷骰日志的兼容性。

### 1. 骰子卡片
`trpg_dice` 的结果不再折进「思考过程」，而是正文流里的一张卡：系统/检定名、目标或 DC、
点数（DnD/generic 带总计）、成功等级（大成功/极难/困难用第三色、成功用主色、失败中性、
大失败错误色）、骰面细节。

- 解析：`data/trpg/TrpgRollParser.kt` —— 认 CoC 奖励/惩罚骰的「取值」行、DnD 的 `→` 链、
  generic 的 `=` 与 `×N 合计`；认不出就返回 null。
- 渲染：`ui/components/message/tools/TrpgDiceToolUI.kt`，注册进 `ToolUIRegistry`，并加入
  `INLINE_BODY_TOOL_NAMES`（与 `canvas_render` 同一条通道）。
- 插件报错或格式变化 → 卡片位置退回原始文本，不吞内容。

### 2. 跑团状态面板
聊天页顶栏右侧「更多」菜单里出现骰子项（**仅当助手开了「跑团状态快照」**），点开是只读面板：场景/在场/线索/
事实、钟（满格标红）、每张角色卡的 HP/SAN/MP 条与幸运/状态/物品/技能、最近 6 次掷骰。面板首帧只画标题，
快照在 IO 线程读盘后填入（不在组合期同步读文件）。

- 读取：`data/trpg/TrpgStateReader.kt` —— 二次解析 KV 里的字符串化 JSON；坏数据静默为空。
  兼容 `facts` 的两种历史形状（对象数组 / 字符串数组）。
- UI：`ui/pages/chat/TrpgStateSheet.kt`。
- 只读：写路径仍然只有 `trpg_sheet` / `trpg_scene`，面板不做第二个作者。

### 3. 多条 NPC 台词
助手开着跑团模式时，`**名字**：台词` 被拆成「旁白 + 带名字的小气泡」，一条消息里的多个 NPC
视觉分开；空行结束一段台词。

- 拆分：`data/trpg/TrpgDialogue.kt`（名字 ≤16 字，全角/半角冒号都认）。
- 渲染：`ui/components/message/TrpgDialogue.kt`。
- 只在跑团助手上启用，所以普通回复里的 `**粗体**：说明` 不受影响。

### 4. 同桌（多助手群聊）
会话可以挂多个助手，每轮只让一位发言。

- 数据：`Conversation.participantIds`（`participant_ids` 列，DB v35）+ 每条 assistant 消息的
  `UIMessage.authorAssistantId`（默认 null，老数据行为不变）。
- 编排：`service/GroupChatCoordinator.kt` —— `@名字` 指定 > 从主助手开始轮转 > 主助手；
  名字按长到短匹配（`@凯尔森` 不会被当成 `@凯尔`）。
- 提示：系统提示追加 `<group_chat>`，写明本轮扮演谁、其他人设的一句话摘要、不要替别人说话。
- 渲染：`ChatList` 按消息作者取助手，头像/名字/气泡色自动区分；作者已从参与者移除时回退主助手。
- 入口：顶栏右侧「更多」菜单 →「参与者」，或聊天页抽屉底部同一图标；**长按标题**也仍可打开。空集 = 单助手。
- 迁移：`AppDatabase` v34→v35 自动迁移；`ImportedDatabaseReconciler` 为「直接 stamp 到当前
  版本」的导入路径补列（否则第一次读会话就报 `no such column: participant_ids`）。

刻意留的边界：
- 重跑/编辑历史消息仍按主助手解析，不回到原作者；
- Web API / Telegram 通道只认单助手；
- 不做多模型自主对话（会无限自问自答），发言权在用户与轮转规则手里。

### 5. 骰值审计
叙述里出现 `d100=63` / `掷出 63，失败` / `55 → 63 · 失败`，而**这条消息里没有执行过的
`trpg_dice`**，就在消息底部挂一行小字说明。

- 判定：`data/trpg/TrpgRollAudit.kt` —— 三种句式都要求紧邻成功等级词或 `· 等级`，
  `20 → 30 分钟` 这类不误报。
- 不改写、不重跑：重写一次的成本是每轮一次完整请求，直接改数字又等于替玩家作弊。

## 五、验证

插件逻辑（在开发机上用 Node + 假宿主跑同一份 `main.js`，一次性脚本，未入库）：

- 工具注册齐全；`1d6` 400 次全在 1..6 且六面分布均衡；`3d6+2` 算术自洽；`2d20kh1` 200 次都取较大值；`4#1d6` 分行合计正确；非法表达式（`abc`、`0d6`）返回 error 而非抛异常。
- CoC：600 次 d100 覆盖 1..100，`p(≤10)≈0.093`（期望 0.10）；目标 55 时阈值逐点命中（1 大成功 / 2 极难 / 12 困难 / 28 普通 / 56 失败 / 96 失败 / 100 大失败）；目标 40 时 96 变「大失败」（失败带随目标值移动）；奖励骰与惩罚骰的十位候选数与取值方向正确。
- DnD：`d20+4` 总数恒等；优势输出两骰。
- 角色卡：delta 双向 clamp（`hp -99` → 0，`san +999` → max）、patch 深合并、重名/不存在/坏 JSON 各自报错。
- 场景：begin 写入、NPC/事实/线索/钟；钟加到 max 后标记「已满」；事实超 200 条被截到 200。
- 存档：save → 改卡改场景 → load 后两者都回到存档时刻；list 含备注；delete 生效。
- 跨上下文：把同一份 KV 交给全新上下文，角色卡与场景仍可读（证明状态只依赖 KV）；每次掷骰 `rng.counter` 递增。

原生注入：`app/src/test/java/me/rerere/myagent/data/ai/transformers/TrpgStateReminderTransformerTest.kt`（9 项：无文件/空状态不注入、坏 JSON 静默失败、满钟标记、超长截断仍闭合、开关关闭但提示词点名 trpg 工具时给出 `<trpg_setup>` 提醒、近似名 `trpg_notes` 与空提示词不误触发）。`./gradlew.bat :app:testPureUnitTest --tests "*TrpgStateReminderTransformerTest"` 全绿。

真机：装机后插件页出现 `trpg`，聊天里触发掷骰能看到工具结果。

界面层（JVM 单测，`:app:testPureUnitTest` 全绿）：

- `TrpgRollParserTest`（8）：CoC 普通/奖励骰/大失败、DnD 的 DC+修正、generic 单骰与 `×N` 合计、非骰输出与近似标记不解析。
- `TrpgStateReaderTest`（5）：场景/钟/角色卡/掷骰全解码、`facts` 两种历史形状、空 KV 为空快照、坏内层 JSON 只丢该字段、缺文件为 null。
- `TrpgDialogueTest`（6）：台词与旁白保序、空行收束多行台词、普通 Markdown 不拆、名字长度上限、半角冒号。
- `GroupChatCoordinatorTest`（10）：单助手退化、主助手优先、轮转与回绕、`@` 指定与长名优先、参与者被删、匿名助手不吞 `@`、打标只动最后一条。
- `TrpgRollAuditTest`（5）：有工具结果静默、三种句式为可疑、时间区间与伤害点数不误报。
- `ImportedDatabaseReconcilerTest`（7）：`EXPECTED_VERSION` / `IDENTITY_HASH` 与 schema 35 导出同步。

构建：`:app:assemblePure` 成功，产出 `app-arm64-v8a-pure.apk` / `app-universal-pure.apk`。
本次改动没有连接真机（`adb devices` 为空），装机与真机交互未验证。
