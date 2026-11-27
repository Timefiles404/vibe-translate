# Vibe Translate 架构规格说明书（Architecture Specification）

* **包名空间**：`dev.vibetranslate`
* **Mod ID**：`vibetranslate`
* **开源协议**：`LGPL-3.0-only`
* **目标矩阵**：Minecraft `26.3`、`26.2`、`1.21.11`、`1.21.4`、`1.21.1`（Fabric & NeoForge）+ `1.20.1`（Fabric & Forge 47.x）

---

## 1. 架构公理与设计边界

**Vibe Translate** 旨在解决传统 Minecraft 实时翻译模组的三大顽疾：**配置地狱（满屏参数与 API Key 门槛）**、**样式毁灭（破坏渐变色、图标字体与悬浮点击事件）** 以及 **跨服串台（母语服空转消耗、不同整合包术语污染）**。

全系统建立在五条不可妥协的架构公理之上：
1. **Zero-GUI**：无配置界面，所有决策由本地画像与氛围模型自动驱动，仅保留原位微交互。
2. **Lossless AST**：严禁拦截 `Font.draw` 等底层绘制方法，一切文本变换在 `Component` 语法树与 `ClientLanguage` 语义层完成，100% 保留 `Style` 引用。
3. **Boundary Isolation**：以 `BoundaryKey` 为最小隔离单元划分状态机、L2 持久化、术语表与出口策略；母语环境自动休眠（`DORMANT`）。
4. **Zero-Secret**：代码仓库零硬编码密钥；Tier 1 走免登录公共源，Tier 2 与 Jev 决策走客户端本地 `OAuth 2.0 + S256 PKCE` 环回授权。
5. **Zero-Blocking**：主线程与渲染线程只访问内存级 System 0 与 L1 LRU（预算 `< 0.05ms`），未命中立即原样返回并异步调度。

---

## 2. 多版本 × 多加载器工程拓扑

### 2.1 Stonecutter + 官方双加载器插件 + `:core` 解耦架构

为同时横跨 `1.20.1` 至 `26.3` 共 6 个核心版本而不陷入分支复制地狱，工程在物理上切分为两个层级：

1. **纯 Kotlin 内核层（`:core` 子工程）**：
   * **零 Minecraft 依赖**，仅依赖 JDK 标准库（`java.net.http.HttpClient`、`com.sun.net.httpserver.HttpServer`、`java.nio.file`）、`kotlinx-coroutines-core` 与 `kotlinx-serialization-json`（精确对齐 `1.11.0` 运行时 ABI）。
   * 统一使用 `-Xjdk-release=17` 编译为 **Java 17 字节码**，使其单次编译即可直接运行在 `1.20.1`（Java 17）、`1.21.x`（Java 21）与 `26.x`（Java 25）之上，且可在毫秒内独立执行 JUnit 5 全量单测。
2. **Minecraft 平台适配层（Stonecutter 0.10 + 官方一等公民构建脚本）**：
   * 由 **Stonecutter 0.10** 管理 12 个 `{mcVersion}-{loader}` 节点，按世代直连官方 `Fabric Loom 1.18.4`（`26.x` 非重映射 `fabric-loom` / `1.20.1`–`1.21.11` 重映射 `fabric-loom-remap`）与 `ModDevGradle 2.0.148`（NeoForge + `legacyforge` 47.x）。
   * 运行时 Kotlin 标准库与协程库直接复用加载器生态的 `Fabric Language Kotlin (FLK)` 与 `Kotlin for Forge (KFF)`，最终 Jar 仅内嵌 `:core` 编译产物，保持 ~560 KB 轻量体积。

### 2.2 三代 Minecraft 底层演进适配矩阵

| 世代 | 目标版本 | 加载器 | Java Toolchain | 核心差异与桥接策略 |
| :--- | :--- | :--- | :--- | :--- |
| **Era A** | `26.3`, `26.2` | Fabric, NeoForge | JDK 25 | 官方去混淆发布；**底层窗口输入由 GLFW 切换至 SDL**，`26.3` 重构了屏幕输入与 IME `preeditCallback`。输入监听统一收口至 MC `InputConstants` / `Screen` 事件层，禁用原生 GLFW 调用。 |
| **Era B** | `1.21.11`, `1.21.4`, `1.21.1` | Fabric, NeoForge | JDK 21 | 全面采用 `DataComponents`；`1.21.5+`（含 `1.21.11`）将 `HoverEvent` / `ClickEvent` 重构为密封接口。通过 AST 旁路直接持有原 `Style` 实例，天然规避事件构造器版本差异。 |
| **Era C** | `1.20.1` | Fabric, Forge 47.x | JDK 17 | 经典整合包主力版本，物品基于 NBT，`Component` 基于 `MutableComponent` 早期构造器，通过 Stonecutter `//? if 1.20.1` 局部条件分支抹平。 |

---

## 3. 三层认知架构与全局数据流

### 3.1 入站与出站全链路拓扑图

```mermaid
flowchart TD
    subgraph MC["Minecraft 客户端语义层 (Main / Render Thread, <0.05ms)"]
        StaticHook["ClientLanguage 缺失键按需拦截"]
        DynamicHook["入站 Component 拦截<br/>(Chat / Tooltip / Sign / Book / HUD / Title)"]
        OutboundHook["ChatScreen 出站草稿拦截<br/>(含反引号逃生舱 & 三击 Space)"]
        AltPeek["Tooltip Alt 键按住检测"]
    end

    subgraph Sys0["System 0: 确定性反射层 (Local Kotlin, <1ms)"]
        Profiler["UserLanguageProfiler<br/>(OS + MC Locale + 聊天输入衰减窗)"]
        LangDetect["FastLanguageDetector<br/>(Unicode 分布 + N-gram)"]
        Guard["DoNotTranslateGuard<br/>(指令/URL/坐标/数字 + §Pi§ 玩家名保护)"]
        Template["TemplateNormalizer<br/>(HP: 1420/2000 -> HP: {0}/{1})"]
        AstSplit["ComponentAstProjector<br/>(拆解 ⟦0⟧...⟦1⟧ + 旁路 StyleTable)"]
    end

    subgraph Boundary["TranslationBoundary 界限隔离层"]
        StateMach["界限状态机<br/>PROBING -> DORMANT | ACTIVE"]
        L1["L1 内存并发 LRU 缓存"]
        L2["L2 按 BoundaryKey 隔离 NIO 存储<br/>(Snapshot + Append-Only WAL)"]
        Glossary["界限专属术语表 & Vibe 档案"]
    end

    subgraph Sys1["System 1: VibeDecisionEngine (异步直觉决策)"]
        Heuristic["LocalHeuristicDecisionEngine<br/>(离线零配置兜底)"]
        Jev["JevDecisionEngine<br/>(TokenDance bocha-jev-v1)"]
    end

    subgraph Sys2["System 2: TranslationProvider Waterfall (异步微批翻译)"]
        Batcher["MicroBatchScheduler (80-150ms)<br/>+ sessionEpoch 会话防护"]
        Tier1["Tier 1 免登录链:<br/>Bilibili(+Sanitizer) -> Edge -> Google -> MyMemory"]
        Tier2["Tier 2 PKCE 升舱链:<br/>TokenDance / OpenRouter (:free)"]
    end

    AltPeek -->|"按住 Alt"| DynamicHook
    StaticHook --> StateMach
    DynamicHook --> StateMach
    StateMach -->|"DORMANT"| MC
    StateMach -->|"PROBING (仅采样统计)"| LangDetect
    StateMach -->|"ACTIVE"| Guard
    Guard --> Template --> AstSplit --> L1
    L1 -->|"Hit: 按槽位回填数值与 Style"| MC
    L1 -->|"Miss: 立即返回原文并入队"| Batcher
    Batcher --> L2
    L2 -->|"Hit"| L1
    L2 -->|"Miss"| Sys1
    Sys1 -->|"自然句/可译词条"| Tier2
    Tier2 -.->|"未登录或降级"| Tier1
    Tier1 -->|"高价值文本质检"| Sys1
    Tier1 --> L2 --> L1

    OutboundHook --> Profiler
    OutboundHook -->|"策略冲突 / CONTEXTUAL"| Sys1
    Sys1 -->|"0.25..0.85 模糊区间"| Capsule["悬浮策略胶囊条<br/>[1] ALWAYS · [2] CONTEXTUAL · [3] NEVER"]
```

---

## 4. `TranslationBoundary` 界限状态机规格

### 4.1 `BoundaryKey` 确定性推导规则

为防止不同服务器或不同整合包之间的缓存与专有名词互相污染，所有状态按 `BoundaryKey` 隔离：

* **多人服务器动态界限**：`server:<hex16>`，输入为标准化后的服务器地址（域名转小写去末尾点 + 显式端口，排除局域网临时随机端口抖动）经 SHA-256 截取前 16 位十六进制。
* **整合包静态资源界限**：`pack:<hex16>`，输入为当前已加载模组的有序列表 `sorted("{modId}@{version}")` + 资源包签名经 SHA-256 截取前 16 位。`ClientLanguage` 缺失键翻译固定绑定至 `pack:<hex16>`，使同一整合包跨单人存档与多人服共享静态词条缓存。
* **单人世界动态界限**：`world:<hex16>`，输入为单人存档目录名与世界创建标识哈希，用于隔离单人 RPG 地图内的书本、告示牌、命令方块聊天与计分板文本。

### 4.2 状态流转图与阈值定义

```mermaid
stateDiagram-v2
    [*] --> PROBING : 进入新服务器 / 存档 / 加载整合包
    PROBING --> PROBING : 采集有效文本样本 (N < 20, 过滤纯数字/指令/玩家名)
    PROBING --> DORMANT : 采样完成 (15 <= N <= 30) 且用户母语占比 >= 75%
    PROBING --> ACTIVE : 采样完成 (15 <= N <= 30) 且用户母语占比 < 75%
    DORMANT --> ACTIVE : 玩家主动触发三击 Space 强制设定 ALWAYS / CONTEXTUAL
    ACTIVE --> DORMANT : 玩家设定策略并确认休眠 / 切换游戏语言后重探测一致
    ACTIVE --> [*] : 退出世界 / 断开连接 (递增 sessionEpoch, 刷盘 WAL)
    DORMANT --> [*] : 退出世界 / 断开连接
```

* **`PROBING` 阶段**：完全静默，仅在本地运行 System 0 的 `DoNotTranslateGuard` 与 `FastLanguageDetector`，**不发起任何远程翻译请求**。当有效非噪声样本达到 `20` 条（或在进入后 12 秒内已满至少 `15` 条）时立即结算。
* **`DORMANT` 阶段**：标记原子布尔位 `isDormant = true`，所有入站 Hook 在首行 `if (boundary.isDormant) return original` 直接短路返回，实现真正的零分配零开销。
* **`ACTIVE` 阶段**：挂载 `config/vibetranslate/cache/<boundary_type>_<hash>/` 分片目录；若已登录 TokenDance，异步触发一次 System 1 **界限氛围建档（Boundary Vibe Profiling）**，写入 `profile.json`。

---

## 5. System 0：确定性反射层协议规范

### 5.1 用户语言画像（`UserLanguageProfiler`）

通过三源加权实时计算玩家最偏好的阅读与输入语种 $L^*$，无需玩家手动选择“目标语言”：

$$W(L) = 0.15 \cdot I_{\text{os}}(L) + 0.30 \cdot I_{\text{mc}}(L) + 0.55 \cdot \frac{\sum_{i=1}^{K} e^{-\lambda (t_{\text{now}} - t_i)} \cdot p_i(L)}{\sum_{i=1}^{K} e^{-\lambda (t_{\text{now}} - t_i)}}$$

* $I_{\text{os}}(L)$：JVM `Locale.getDefault()` 匹配的语种指示量（权重 `0.15`）。
* $I_{\text{mc}}(L)$：Minecraft 客户端当前选定的语言包（如 `zh_cn`、`en_us`、`ja_jp`；注意许多中文玩家习惯将游戏语言设为 `en_us` 练英语或看原名，因此权重设为中等 `0.30`）。
* 滑动窗口近期聊天输入（最高权重 `0.55`）：维护最近 $K = 25$ 条有效非指令聊天输入的语种概率 $p_i(L)$，半衰期衰减系数 $\lambda$ 取 15 分钟尺度；当窗口为空时，自动按比例归一化回退至 `OS + MC Locale`（例如系统为中文而 MC 为英文但尚未发言时，联合画像仍能感知双语背景）。

### 5.2 防误翻门卫与在线玩家名占位保护（`DoNotTranslateGuard`）

1. **整句直接短路放行规则（Skip Rules）**：
   * 以 `/` 开头（MC 指令）或仅含空白、标点、Emoji、私有区图标字符（Unicode PUA `\uE000..\uF8FF`，常见于服务器自定义贴图字库如 ItemsAdder / Oraxen）。
   * 纯 URL / 域名 / IP:Port、纯坐标格式（如 `-124, 64, 892` 或 `X: 120 Y: 65 Z: -30`）、纯数字/百分比/运算符、纯罗马数字（`I`..`XX` 附魔等级）、纯资源定位符（`namespace:path_name`）、单字符按键提示（如 `[F]`、`[Shift]` 单字母或纯按键名）。
2. **在线玩家 ID 不可变占位符替换（Player Name Shielding）**：
   * 从客户端 `ClientPacketListener.getOnlinePlayers()` 同步维护大小写不敏感字典树（长度 `>= 3` 的玩家名与展示昵称）。
   * 送入模板抽离与远程翻译前，将匹配到的玩家名替换为不可变锚点 `§P0§`、`§P1§`……（例如 `"Watch out, Dreamweaver is behind you!"` -> `"Watch out, §P0§ is behind you!"`），翻译完成后精确还原回原玩家名字符串，彻底杜绝把玩家 ID 当普通单词翻译的尴尬。

### 5.3 动态数值模板抽离（`TemplateNormalizer`）

针对计分板、ActionBar、BossBar、RPG 武器属性中每帧跳动的数值，在保护好 `§Pi§` 玩家占位符与既有格式标记后，按顺序抽离数值字面量（带千分位/小数的数字、`1420/2000`、带正负号的数值如 `+15.5%`、倒计时 `02:45`）：

* **原文**：`Mana: 340 / 500 (+12.5/s)`
* **规范化模板键**：`Mana: {0} / {1} (+{2}/s)`，旁路参数表 `args = ["340", "500", "12.5"]`
* **缓存收益**：L1 / L2 缓存只存储模板键对应的译文 `法力值: {0} / {1} (+{2}/秒)`；后续数值变为 `352 / 500` 时，100% 命中 L1 缓存并在 `< 0.01ms` 内本地回填参数，实现高频动态 HUD 的零 API 消耗。

### 5.4 AST 样式保真拆装协议（Lossless Component AST Protocol）

Minecraft 的 `Component` 是由 `ComponentContents`（字面量 `PlainTextContents`、翻译键 `TranslatableContents`、按键绑定 `KeybindContents` 等）+ `Style` + `siblings: List<Component>` 组成的有向树。

#### 拆解阶段（Disassembly & Gradient Span Coalescer）
1. 深度优先遍历目标 `Component` 树，将有效可见节点展平为有序片段序列 `List<AstSegment>`，并记录父子继承后的**完整有效 `Style` 对象引用**至旁路表 `styleTable: List<Style>`。
2. **逐字符 RGB 彩虹渐变合并（`GradientAdapter`）**：若连续多个短文本叶子节点共享相同的非颜色属性（字体、粗斜体、`HoverEvent`、`ClickEvent`）但具有不同的 RGB 颜色（如将 `"Dragon"` 拆为 6 个渐变字母节点），自动合并为单一语义槽位 `⟦0⟧Dragon` 送翻，并在旁路记录原 RGB 色标列表；译文返回后对中文字符按归一化位置线性插值还原彩虹渐变，同时避免在 CJK 字符间注入多余西文空格。
3. 对不可翻译原子节点（如 `KeybindContents`、纯 PUA 自定义图标字体节点、空白分隔符）标记为不可变透传槽位；对可翻译文本片段分配递增索引标记 `⟦0⟧`、`⟦1⟧`、`⟦2⟧`：

```text
原始 Component 树:
Root (Style: empty)
 ├── Literal("✦ ", Style(color=#FFD700, font=custom:icons))      -> 纯符号/图标节点，原样保留为前缀/独立锚点
 ├── Literal("Slayer Sword ", Style(color=#FF5555, bold=true, hoverEvent=ShowItem(...)))
 └── Literal("+15 DMG", Style(color=#55FF55, italic=true))

抽离后的合成串（送入 Guard -> Template -> 翻译器）:
"⟦0⟧Slayer Sword ⟦1⟧+15 DMG"

经 TemplateNormalizer 处理后:
模板串: "⟦0⟧Slayer Sword ⟦1⟧+{0} DMG"   |  数值槽: ["15"]
旁路表:
  slot 0 -> prefix="✦ "(Style#icon), textStyle=Style(color=#FF5555, bold=true, hoverEvent=ShowItem(...))
  slot 1 -> textStyle=Style(color=#55FF55, italic=true)
```

#### 重建阶段（Reassembly & Fault Tolerance）
1. 译文返回（例如 `"⟦0⟧屠戮之剑 ⟦1⟧+{0} 伤害"`，甚至跨语种语序重排为 `"⟦1⟧+{0} 伤害 ⟦0⟧屠戮之剑"`）。
2. 正则扫描所有 `⟦(\d+)⟧` 标记及其跟随文本段：
   * 先将 `{0}`、`§P0§` 本地还原。
   * 为每个匹配到的槽位 `k` 创建新的 `Component.literal(translatedChunk).withStyle(styleTable[k])`（直接挂载原内存中的 `Style` 实例，不重新构造 `HoverEvent` / `ClickEvent`）。
3. **异常兜底**：
   * 若模型译文丢失了全部 `⟦k⟧` 标记（例如单槽位短句被清洗掉了 `⟦0⟧`），若总可译槽位数为 `1`，自动将整段译文挂载至 `styleTable[0]`；
   * 若多槽位组件发生部分槽位遗漏或重复，保留已解析槽位样式并将首段未标记前缀挂载至首槽 `Style`；若结构完全损坏（如残留乱码或占位符 `{0}` 丢失且无法安全恢复），直接回退返回原 `Component` 并且**拒绝写入 L2 缓存**。

---

## 6. System 1：`VibeDecisionEngine` 与 Jev JSON 协议规格

### 6.1 双引擎无感切换契约

```kotlin
interface VibeDecisionEngine {
    suspend fun evaluateOutbound(ctx: OutboundContext): OutboundDecision
    suspend fun classifyTerm(ctx: TermContext): TermCategoryDecision
    suspend fun profileBoundary(ctx: BoundarySampleContext): BoundaryVibeProfile
    suspend fun inspectQuality(ctx: QualityCheckContext): QualityDecision
}
```

* **`LocalHeuristicDecisionEngine`**：未登录 TokenDance、凭证过期或 Jev 请求超时（硬超时 `1200ms`）时自动接管，基于 System 0 语种差值、大小写驼峰形态、前后文语种一致率给出确定性启发式结果。
* **`JevDecisionEngine`**：已持有有效 TokenDance 凭证时启用，调用 TypeSafe System One 网关。

### 6.2 `bocha-jev-v1` HTTP 请求与响应 JSON Schema

* **Endpoint**：`POST https://tokendance.space/gateway/typesafe/v1/systemone`
* **Headers**：
  * `Authorization: Bearer <user_tokendance_token>`
  * `Content-Type: application/json`
* **Prompt 铁律**：`state` 保持原始多语言上下文对象；`questions` 中所有 `instructions` 与 `criteria` 值**必须为清晰、无歧义的英文原子陈述句**。

#### 场景一：出口翻译与 `CONTEXTUAL` 判断（单次请求并行回答 3 题）

**Request Payload**:
```json
{
  "model": "bocha-jev-v1",
  "state": {
    "draft": "有人一起去打末影龙吗",
    "recent_chat": [
      "[Alice] anyone gearing up for the end?",
      "[Bob] yeah need 2 more ppl at spawn",
      "[Charlie] i have beds and pearls"
    ],
    "boundary_dominant_lang": "en",
    "boundary_vibe": "vanilla_survival",
    "user_primary_lang": "zh-CN"
  },
  "questions": {
    "should_translate": {
      "type": "noul",
      "instructions": "Should the player's outgoing chat draft be translated into the server's dominant language so current participants can understand it?"
    },
    "target_lang": {
      "type": "choice",
      "instructions": "Which target language should the outgoing chat draft be translated into?",
      "criteria": {
        "en": "The active conversation participants are communicating in English.",
        "ja": "The active conversation participants are communicating in Japanese.",
        "zh-CN": "The active conversation participants are communicating in Simplified Chinese.",
        "zh-TW": "The active conversation participants are communicating in Traditional Chinese.",
        "ko": "The active conversation participants are communicating in Korean.",
        "ru": "The active conversation participants are communicating in Russian.",
        "es": "The active conversation participants are communicating in Spanish."
      }
    },
    "vibe_tone": {
      "type": "choice",
      "instructions": "Which conversational tone best matches the current Minecraft chat atmosphere?",
      "criteria": {
        "casual_gamer": "Informal multiplayer gamer slang, concise abbreviations, and natural chat flow.",
        "roleplay_lore": "Immersive fantasy or medieval roleplay speech matching an RPG server.",
        "polite_neutral": "Clear, polite, and neutral phrasing suitable for general public lobbies."
      }
    }
  }
}
```

**Response Payload**:
```json
{
  "model": "bocha-jev-v1",
  "answers": {
    "should_translate": {
      "type": "noul",
      "noul": 0.96
    },
    "target_lang": {
      "type": "choice",
      "choice": "en",
      "probabilities": {
        "en": 0.97,
        "ja": 0.01,
        "zh-CN": 0.01,
        "zh-TW": 0.00,
        "ko": 0.00,
        "ru": 0.00,
        "es": 0.01
      },
      "confidence": 0.95
    },
    "vibe_tone": {
      "type": "choice",
      "choice": "casual_gamer",
      "probabilities": {
        "casual_gamer": 0.89,
        "roleplay_lore": 0.03,
        "polite_neutral": 0.08
      },
      "confidence": 0.86
    }
  },
  "usage": {
    "input_tokens": 218,
    "output_tokens": 0
  }
}
```

> **分支路由规则**：读取 `p = should_translate.noul`（反序列化器同时兼容网关别名字段 `probability`，`choice` 同时兼容 `selected`）：
> * `p > 0.85`：静默自动翻译为 `target_lang`（附带 `vibe_tone`）后发包。
> * `p < 0.25`：例如公屏刚有国人用中文聊天或草稿是 `gg` / `lol` / 颜文字，直接原样发包。
> * `0.25 <= p <= 0.85`：模糊区间，拦截本次发送并在输入框正上方弹出极简确认胶囊条。

#### 场景二：语义防误翻（`classifyTerm`）
```json
{
  "questions": {
    "term_category": {
      "type": "choice",
      "instructions": "Classify how this short Minecraft UI or item text should be handled by a localization system.",
      "criteria": {
        "natural_sentence": "A complete phrase, description, dialogue line, or quest sentence that should be translated naturally.",
        "translatable_game_term": "A descriptive item, skill, block, or mob name that should be translated as a concise game term.",
        "proper_noun_keep": "A unique player nickname, guild tag, server brand name, or coined proper noun that must remain untranslated.",
        "ui_noise_or_code": "An internal identifier, formatting artifact, keystroke hint, or corrupted token that must not be translated."
      }
    }
  }
}
```
判定结果按当前界限缓存，同一词条整个生命周期只判一次。

#### 场景三：界限氛围建档（`profileBoundary`）
```json
{
  "questions": {
    "translation_necessity": {
      "type": "score",
      "instructions": "Rate how strongly the player needs automatic translation in this Minecraft environment based on the sampled texts and user language profile.",
      "criteria": {
        "0": "No translation needed because texts already match the player's preferred language.",
        "1": "Minimal translation needed with only occasional foreign proper nouns.",
        "2": "Moderate translation needed for mixed-language UI or multilingual chat.",
        "3": "Essential full translation needed because almost all content is in a foreign language."
      }
    },
    "boundary_vibe": {
      "type": "choice",
      "instructions": "Which Minecraft gameplay archetype best describes the sampled texts from this environment?",
      "criteria": {
        "vanilla_survival": "Standard survival gameplay, casual player chat, and vanilla item or advancements text.",
        "tech_modpack": "Industrial machinery, energy units, fluid logistics, automation, and engineering terminology.",
        "magic_rpg_lore": "Fantasy quests, arcane spells, dungeon bosses, NPC dialogues, and narrative lore.",
        "minigame_lobby": "Competitive PvP/BedWars/SkyBlock scoreboards, countdown timers, kits, and lobby announcements."
      }
    }
  }
}
```

#### 场景四：高价值文本 L2 落盘前质检（`inspectQuality`）
针对书本、任务长文本、物品 Lore 等会长期驻留 L2 的高价值译文执行单题 `noul` 校验：
```json
{
  "questions": {
    "is_clean_and_faithful": {
      "type": "noul",
      "instructions": "Is the translated text faithful to the source meaning, free of hallucinated explanations or repetition loops, and preserving all ⟦index⟧ and {slot} placeholders?"
    }
  }
}
```
若 `noul < 0.70`，拒绝写入 L2 持久层并触发下一级 Provider 重译。

---

## 7. System 2：多源翻译瀑布流与 L1/L2 缓存设计

### 7.1 Provider 瀑布流与清洗防线

1. **Tier 2（已通过 PKCE 登录时优先调度）**：
   * **TokenDance LLM Gateway**（国内低延迟直连） / **OpenRouter**（海外 `:free` 模型池）：System Prompt 自动携带当前界限的 `boundary_vibe` 风格指令与 `Glossary` 固定词表，严格要求仅输出保留 `⟦i⟧`、`{i}`、`§Pi§` 的译文。
2. **Tier 1（零配置免登录默认瀑布流）**：
   * **Priority 1 — Bilibili `Index-Translate`**（`https://index-translate.bilibili.com/v1/chat/completions`）：
     * 强制经过 **`BilibiliOutputSanitizer`**：
       1. 正则剥离 `<think>[\s\S]*?</think>` 及未闭合 `<think>...` 思维溢出块。
       2. 剥离包裹译文的 ` ```...``` ` 代码块围栏及常见废话前缀（如 `"译文："`、`"Translation:"`）。
       3. **防复读与膨胀熔断**：检测连续 `>= 4` 次重复子串（N-gram repetition loop）以及异常长度比（当源长度 `>= 8` 且译文长度 `> source.length * 3.5 + 32`）；一旦命中，判定本次调用失败并计入熔断器错误计数。
       4. **锚点完整性校验**：校验输入中出现的所有 `{0}`、`§P0§` 是否 100% 存在于清洗后译文中。
   * **Priority 2 — Microsoft Edge Translate**：通过 Edge 匿名鉴权端点获取短期 Bearer JWT 并缓存在内存（有效期内复用，到期前 60 秒自动静默续期），原生支持数组批量翻译。
   * **Priority 3 — Google Translate GTX**：轻量匿名单句/换行聚批兜底。
   * **Priority 4 — MyMemory Public API**：末级兜底，严格受独立低速令牌桶保护。

### 7.2 弹性韧性机制

* **微批聚合器（`MicroBatchScheduler`）**：按 `(BoundaryKey, sourceLang, targetLang)` 分桶，首个请求到达开启 `100ms`（可调范围 `80–150ms`）收集窗口或满 `16` 条立即发车，大幅降低整合包打开创造模式物品栏时的瞬时并发请求数。
* **半开熔断器（`CircuitBreaker`）**：每个 Provider 独立统计最近窗口失败率；连续 `3` 次超时/5xx/清洗异常后进入 `OPEN` 状态熔断 `45s`，期间零延迟跳过直达下一级 Provider，`45s` 后进入 `HALF_OPEN` 放行单次探测请求恢复。
* **`sessionEpoch` 防串台令牌**：全局 `AtomicLong` 会话纪元。每次 `ClientPlayConnectionEvents` 连接断开或世界卸载时 `epoch.incrementAndGet()`；异步回调返回时若 `taskEpoch != currentEpoch` 且非 `pack:` 级静态翻译，直接丢弃 UI 刷新回调。

### 7.3 L1 + L2 零依赖持久化存储布局

```text
<gameDir>/config/vibetranslate/
├── auth/
│   └── credentials.json             # PKCE 换取的本地凭证（不入版本库，仅本机读写权限）
└── boundaries/
    ├── pack_9f82c104a7b3e112/
    │   ├── profile.json             # 界限状态、主导语言、Vibe 档案
    │   ├── glossary.json            # 专有名词免翻标记与已锁定词条译名
    │   ├── snapshot.ndjson          # 压缩去重后的基线翻译快照
    │   └── wal.ndjson               # 运行期顺序追加日志（Append-Only WAL）
    └── server_3d41e882b901ca4f/
        ├── profile.json             # 含出口策略: ALWAYS | CONTEXTUAL | NEVER
        ├── glossary.json
        ├── snapshot.ndjson
        └── wal.ndjson
```

* **读取路径**：渲染/主线程**只读 L1 `ConcurrentLruCache`**；界限首次激活为 `ACTIVE` 时，后台单协程异步读取 `snapshot.ndjson` 并重放 `wal.ndjson` 预热进内存索引。
* **写入路径**：新译文产生后立即写入内存索引并向 `wal.ndjson` 异步顺序追加一行 JSON（`O(1)` 磁盘开销，崩溃安全）；当 `wal.ndjson` 超过 `2000` 条或界限卸载时，后台原子合并重写为新的 `snapshot.ndjson`（通过 `Files.move(..., ATOMIC_MOVE)` 替换）并清空 WAL。

---

## 8. OAuth 2.0 + S256 PKCE 本地回环授权时序

为恪守开源零密钥原则，客户端内置基于 RFC 7636（S256 PKCE）与 RFC 8252（Loopback Interface Redirection）的轻量授权器：

```mermaid
sequenceDiagram
    autonumber
    actor Player as 玩家 (MC 客户端 + 系统浏览器)
    participant Mod as Vibe Translate (:core/auth)
    participant Loopback as 本地临时 HttpServer<br/>127.0.0.1:{randomPort}/callback
    participant AuthSrv as TokenDance / OpenRouter<br/>OAuth 授权与令牌端点

    Player->>Mod: 触发升舱登录动作
    Mod->>Mod: 生成 64B 随机 code_verifier<br/>计算 S256 code_challenge & 随机 state
    Mod->>Loopback: 绑定 127.0.0.1:0 获取空闲端口，启动 180s TTL 监听
    Mod->>Player: 调用系统浏览器打开授权 URL<br/>(?response_type=code&client_id=...&redirect_uri=http://127.0.0.1:{port}/callback&code_challenge=...&code_challenge_method=S256&state=...)
    Player->>AuthSrv: 在浏览器完成手机号/微信或账号确认授权
    AuthSrv-->>Loopback: 302 重定向携带 ?code=...&state=...
    Loopback->>Mod: 校验 state 一致，提取 authorization_code
    Loopback-->>Player: 返回极简成功 HTML 页（提示可关闭标签页返回游戏）
    Loopback->>Loopback: 立即优雅关闭本地监听端口
    Mod->>AuthSrv: POST Token Endpoint<br/>(grant_type=authorization_code, code, redirect_uri, code_verifier)
    AuthSrv-->>Mod: 返回用户专属 API Key / Access Token
    Mod->>Mod: 写入 <gameDir>/config/vibetranslate/auth/credentials.json<br/>自动激活 JevDecisionEngine 与 Tier 2 Provider
    Mod-->>Player: 聊天栏轻提示「已连接沉浸式加速引擎」
```

* **端点与防误扣费规范**：
  * 词元跳动与 OpenRouter 均采用无 `client_id` 客户端 S256 PKCE 授权（词元跳动授权页 `https://tokendance.space/auth`，交换端点 `POST https://tokendance.space/portal/api/v1/auth/keys`，统一携带应用归因 `app_url=app://vibetranslate` 与请求头 `X-App-URL: app://vibetranslate`，并监听 `TokenDance-Recovery-Action` 响应头优雅降级）。
  * 为避免玩家在游戏内不知情地消耗付费额度，词元跳动凭证默认**仅驱动 System 1 结构化决策（主模型 `ateve-jev-v1`，降级备选 `bocha-jev-v1`）**，正文批量翻译默认只调度免费通道（OpenRouter `:free` 池与 Tier 1 免登录瀑布流）。

---

## 9. 零界面微交互（Zero-GUI Micro-UX）跨版本细节

### 9.1 聊天出口策略胶囊与 450ms 三击 `Space`

1. **首次冲突拦截**：
   * 玩家在 `ChatScreen` 按下回车提交草稿 `text`（非 `/` 指令，且未以反引号 `` ` `` 开头）。
   * 若 `text` 以 `` ` `` 开头：剥离首字符 `` ` `` 后直接发送原文，单次免翻。
   * 若当前界限处于 `ACTIVE`，且 System 0 判定 `lang(text)` 与界限主导语言不一致：
     * 策略为 `NEVER`：直接发送原文。
     * 策略为 `ALWAYS`：挂起本次发送，走高速单句通道（3s 硬超时）翻译后发出，输入框展示微弱呼吸态提示防重复回车。
     * 策略为 `UNSET`（首次冲突）或 `CONTEXTUAL` 且处于 `0.25..0.85` 模糊区间：拦截本次发送，在输入框正上方 `Y - 18px` 处渲染半透明圆角胶囊条：
       `等等，你需不需要翻译？  [1] 这个服都翻译  ·  [2] 看情况翻译  ·  [3] 都不翻译`
     * 玩家按下数字键 `1` / `2` / `3` 或鼠标点击对应热区后，立即持久化策略至当前界限 `profile.json` 并自动接续处理刚才拦截的草稿。
2. **三击 `Space` 滑动窗口检测器（`TripleSpaceDetector`）**：
   * 维护长度为 3 的单调时钟（`System.nanoTime()`）环形时间戳队列。
   * **输入法（IME）防误触保护**：在中文/日文输入法处于组合态（IME Pre-edit / Composing 非空，特别是在 `26.3` 新版 `preeditCallback` 活跃期间）时敲击的选词上屏空格，不计入三击计数。
   * 当非组合态下连续 3 次 `Space` 按下且 `t[2] - t[0] <= 450ms` 时：
     1. 立即检查输入框光标前末尾字符，精准回删刚刚误输入进文本框的最多 3 个尾部空格。
     2. 清空计数队列，弹出上方策略选择胶囊条供玩家随时切换当前服务器策略。

### 9.2 Tooltip 按住 `Alt` 瞬时透视原文

* 在物品 Tooltip 渲染切面（`ItemStack.getTooltipLines` / 平台 Tooltip 事件）中，首先检查跨版本修饰键桥接 `PlatformInput.isAltDown()`（底层委托给 MC `Screen.hasAltDown()`，兼容 `1.20.1`–`1.21.11` GLFW 与 `26.2`–`26.3` SDL，绝不直接绑定原生库）。
* 若 `isAltDown() == true`，直接绕过翻译替换返回原始未翻译 `List<Component>`，松开 `Alt` 后下一帧即刻命中 L1 缓存恢复译文展示，切换耗时 0ms。
