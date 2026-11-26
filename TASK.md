# Vibe Translate — 全景进度追踪与 Final Goal 路线图（TASK.md）

> **定位说明**：Phase 3（MVP 游戏内最小可玩闭环）是**本次初始化任务的终点**，但不是 **Vibe Translate 最终愿景（Final Goal）** 的终点。本文档按**玩家在游戏内真实能感知到的功能维度**如实记录完成度、前置依赖、当前尚不成熟的初代实现以及后续迭代计划。

---

## 1. 阶段总览仪表盘

| 阶段 | 定位 | 状态 | 说明 |
| :--- | :--- | :---: | :--- |
| **Phase 0** | 架构铁律、协议规范与 Git 初始化 | 已完成 | `AGENTS.md`、`docs/ARCHITECTURE.md`、`README.md`、`LICENSE` |
| **Phase 1** | 6 版本 × 3 加载器构建脚手架 | 已完成 | Gradle 9.7 + Stonecutter 0.10（`26.3`/`26.2`/`1.21.11`/`1.21.4`/`1.21.1`/`1.20.1`） |
| **Phase 2** | 纯 Kotlin `:core` 三层认知内核 | 已完成 | System 0/1/2、界限状态机、L1/L2 WAL 缓存、PKCE 环回授权（21/21 单测全绿） |
| **Phase 3 (MVP)** | **第一版进游戏可玩的核心闭环（本次任务终点）** | 已完成 | 聊天入站/出站、悬浮胶囊、三击 `Space`、Tooltip + `Alt` 透视、`ClientLanguage` 懒加载已全矩阵编译通过 |
| **Phase 4** | 世界与 HUD 全场景语义覆盖 | 待启动 | 告示牌、成书/书与笔、计分板、BossBar、ActionBar、Title、实体名/`TextDisplay` |
| **Phase 5** | 第三方大型整合包生态深度兼容 | 待启动 | FTB Quests 任务书、Patchouli 手册、JEI/EMI/REI 拼音与译文检索联动 |
| **Phase 6** | System 0/1/2 精度与吞吐深水区打磨 | 待启动 | 压缩 N-gram 语种识别、Bilibili 批量吞吐优化、TokenDance 线上 PKCE 实装 |
| **Phase 7** | 多端真机 E2E 基准压测与公开发布 | 待启动 | `e2e-env/` 真实客户端/服务端联调、帧生成时间压测、Modrinth/CurseForge 发布流水线 |

---

## 2. 按「游戏内玩家可感知功能」统计的真实完成度

> **关于“MVP 是否只有一个功能能用”的说明**：
> 不是单一功能。Phase 2 结束时我们造好了完整的「脱离 MC 的纯大脑内核（`:core`）」，但尚未挂载 Mixin 神经末梢；**Phase 3 MVP 的目标是让玩家进游戏后最核心的 4 大高频场景（公屏收消息、自己发消息、看物品属性、玩未汉化整合包）全部真实跑通闭环**。

### 2.1 本轮 Phase 3 MVP 落地并可在游戏内感知的功能

- [x] **底层大脑内核（`:core`）**：防误翻门卫、动态数值抽离、AST 样式索引协议、界限状态机、L1/L2 WAL 持久化、离线启发式 + Jev 双决策引擎、四级免费瀑布流（Bilibili/Edge/Google/MyMemory）+ Tier 2 升舱路由。
- [x] **游戏内环境界限自动感知与切换**：
  - 进入多人服自动绑定 `server:<hash>`，进入单人存档绑定 `world:<hash>`，整合包静态词条绑定 `pack:<hash>`。
  - 自动采集前 15–30 条文本判定母语服休眠（`DORMANT`）或外语环境激活（`ACTIVE`）。
  - 实时同步服务器在线玩家名列表（防止把队友 ID 翻译成字面意思），退服/切档自动递增 `sessionEpoch` 丢弃旧回调并刷盘 L2 WAL。
- [x] **入站公屏聊天无损翻译与原位热刷新**：
  - 拦截玩家聊天与服务端广播 `Component`，保留原本颜色、字体、`HoverEvent`、`ClickEvent`。
  - L1 未命中时先原样上屏（零卡顿），后台译文返回后无感替换 `ChatComponent` 对应消息行并重排显示。
- [x] **出站聊天冲突检测与「零界面」微交互三件套**：
  - **首次冲突 / 模糊区间悬浮胶囊条**：在外语服首次用母语回车发送时拦截，在输入框正上方绘制半透明胶囊条：`等等，你需不需要翻译？ [1] 这个服都翻译 · [2] 看情况翻译 · [3] 都不翻译`（支持按键 `1`/`2`/`3` 或鼠标点击热区，选定后自动继续处理刚才拦截的草稿）。
  - **450ms 连续三击 `Space` 快捷重调**：在 `ChatScreen` 非输入法选词态下三击空格，自动回删输入框末尾误敲入的 3 个空格并重新唤起策略胶囊条。
  - **反引号 `` ` `` 逃生舱**：草稿以 `` ` `` 开头时剥离前缀并单次免翻直发。
- [x] **物品悬停 Tooltip 翻译 + 按住 `Alt` 瞬时透视原文**：
  - 语义拦截物品名称与 Lore 行翻译（动态耐久/伤害数值走 `{0}` 槽位复用）；按住 `Alt` 键时 0ms 瞬时切换回未翻译原文（横跨 `1.20.1`–`1.21.11` GLFW 与 `26.2`–`26.3` SDL 输入层）。
- [x] **整合包 `ClientLanguage` 缺失汉化键“看到哪译到哪”**：
  - 仅当当前客户端选定语言（如 `zh_cn`）缺失某本地化键、发生英文回退时按需异步入队翻译，译文热写回内存语言表与 `pack:<hash>` L2 缓存，零启动阻塞。

---

### 2.2 尚未接入、留待后续阶段（Post-MVP）的游戏内感知场景

- [ ] **世界方块与空间文本**：
  - [ ] 普通告示牌与悬挂式告示牌（`Sign` / `HangingSign`，含正反面独立缓存与 `1.21.10+` `SignRenderState` 适配）。
  - [ ] 成书阅读界面与书与笔翻页阅读（`BookViewScreen`，长文本按高价值 Lore 走 System 1 落盘前质检）。
  - [ ] 实体头顶名称标签（`Entity CustomName`）与地图悬浮字展示实体（`Display.TextDisplay`）。
- [ ] **HUD 与界面动态信息**：
  - [ ] 右侧计分板（`Scoreboard` 标题与分数行，小游戏服高频场景，强依赖 `{0}` 模板抽离）。
  - [ ] 顶部 Boss 血条标题（`BossHealthOverlay`）。
  - [ ] 物品栏上方状态提示栏（`OverlayMessage` / `ActionBar`，RPG 服技能冷却与法力值高频场景）。
  - [ ] 屏幕中央主副标题（`Title` / `Subtitle`）与进度达成弹窗（`AdvancementToast` / `AdvancementsScreen`）。
- [ ] **大型整合包专属模组 UI 深度适配**：
  - [ ] **FTB Quests**：其任务面板使用自有富文本解析与绘制组件，未完全走原版 `ClientLanguage`，需专用兼容 Mixin（`require = 0`）。
  - [ ] **Patchouli 指导书**：自定义标记语言解析后的文本段落语义切入。
  - [ ] **JEI / EMI / REI 搜索框兼容**：让玩家搜译文关键词也能检索到动态懒汉化后的模组物品。
- [ ] **游戏内极简 PKCE 登录触发微入口**：
  - [ ] 在不破坏 Zero-GUI 铁律的前提下，在聊天胶囊条折叠态或特定口令（如聊天框输入自用快捷动作）提供一键拉起浏览器完成 TokenDance / OpenRouter PKCE 升舱的原位入口与连接状态轻提示。

---

## 3. 需要外部前置条件才能完整解锁的事项

1. **TokenDance 开发者后台 OAuth 应用注册**（解锁 `JevDecisionEngine` `bocha-jev-v1` + TokenDance Tier 2 沉浸润色）：
   * **现状**：代码协议层与本地 PKCE 环回服务已 100% 就绪，[AuthEndpoints.kt](./core/src/main/kotlin/dev/vibetranslate/core/auth/AuthEndpoints.kt) 中保留了 `TODO_TOKENDANCE_*` 占位并自带未配置安全拦截，当前自动由离线 `LocalHeuristicDecisionEngine` 与 Tier 1 免登录源顶替。
   * **前置动作**：待在电脑旁登录 TokenDance 后台创建 Public PKCE 应用后，填入 `clientId`、`authorizationUrl`、`tokenUrl` 即可实网联调。
2. **本地多版本客户端/服务端真机 E2E 环境（`e2e-env/`）**：
   * **前置动作**：编译通过不等同于真机体验完美，后续阶段需在 `e2e-env/` 拉起无正版验证的本地测试服务端与客户端，实测公网 Bilibili / Edge / Google 接口延迟、中英混排换行美观度与极端刷屏帧率。

---

## 4. 当前已做但仍属「简单/初代不成熟」的技术点（诚实复盘）

1. **本地语种检测器（`FastLanguageDetector`）对短拉丁词组精度较初级**：
   * **现状**：依赖 Unicode 字符块（中日韩俄区分极准）+ 精选高频词/后缀表。对于无重音符号的 1–2 词拉丁短语（如区分英文自造词 vs 德/法/西短名词、罗马音、拼音缩写如 `xswl` / `yyds`）目前容易混判为英文或低置信度。
   * **演进方向**：引入 ~30KB 紧凑型字符 3-gram 对数似然表 + 中文网络拼音黑话白名单，将短文本离线准确率从初代启发式提升至工业级。
2. **`ClientLanguage` 懒加载的「首帧缓存滞后」现象**：
   * **现状**：部分原版或模组界面在 `Screen.init()` 时一次性调用 `Component.translatable(key).getString()` 固化为 `String` 字段；若该键首次遇到尚未进 L1/L2，首次打开看到的仍是英文，需等后台 200ms 译回后下次刷新/重开界面才变中文。
   * **演进方向**：在异步批次落库后针对当前打开的常见静态 Screen 触发轻量组件文本重绑，尽量缩短“看到英文一闪而过”的窗口。
3. **Bilibili `Index-Translate` 的批量吞吐效率**：
   * **现状**：为绝对保证 `BilibiliOutputSanitizer` 对每条短句防复读与槽位校验的可靠性，目前 `BilibiliIndexTranslateProvider` 在批次内逐条请求；当刚进大型整合包一瞬间触发几十个缺失键时，耗时高于原生数组批处理的 Edge 或 Tier 2 JSON Array。
   * **演进方向**：实测 Bilibili 线上模型对编号行/JSON 数组的遵循稳定性后，升级为带单条降级重试的批量并发请求。
4. **出站 `ALWAYS` / `CONTEXTUAL` 自动翻译期间的输入交互细节**：
   * **现状**：出站草稿需等远程接口返回译文（约 200–800ms）后再通过客户端正常聊天通道发出（以保证 `1.19.1+` 服务端聊天加密签名合法，绝不在底层网络包篡改签名消息）。若玩家回车后网络抖动或连发多句，需在后续迭代持续打磨超时提示与排队顺序。
5. **复杂嵌套 `Component` 的跨语种语序重排边界**：
   * **现状**：`ComponentAstProjector` 已支持 `⟦0⟧` / `⟦1⟧` 调换顺序并保留各自 `Style`，但若遇到高度碎片的逐字彩虹渐变色（如一个单词 10 个字母拆成 10 个不同 RGB 的 `Component`），拆成 `⟦0⟧S⟦1⟧w⟦2⟧o...` 会导致机器翻译无法理解完整单词！
   * **演进方向（重点优化项）**：在 Phase 6 增加「逐字符渐变色合并投影器（Gradient Span Coalescer）」—— 识别无独立点击/悬浮事件的连续纯颜色渐变单字母节点，合并为完整单词送翻，译回后再按原渐变色插值重新赋色！
