# Vibe Translate — 全景进度追踪与 Final Goal 路线图（TASK.md）

> **当前里程碑**：不仅已完成 Phase 3 MVP，且已超前推进完成 **Phase 4（世界与 HUD 全场景）**、**Phase 5（FTB Quests / Patchouli 语义兼容 + PKCE 微入口）**、**Phase 6（逐字符彩虹 RGB 渐变合并、3-gram 语种识别、Clash Fake-IP 智能代理、并发去重广播）** 以及 **Phase 7（全 12 目标矩阵 `chiseledBuild` + `e2e-env/` 真实 Minecraft `26.3` 服务端/客户端实网联调闭环）**。

---

## 1. 阶段总览仪表盘

| 阶段 | 定位 | 状态 | 验证结果 |
| :--- | :--- | :---: | :--- |
| **Phase 0** | 架构铁律、协议规范与 Git 初始化 | 已完成 | `AGENTS.md`、`docs/ARCHITECTURE.md`、`README.md`、`LICENSE` |
| **Phase 1** | 6 版本 × 3 加载器构建脚手架 | 已完成 | Gradle 9.7 + Stonecutter 0.10（`26.3`/`26.2`/`1.21.11`/`1.21.4`/`1.21.1`/`1.20.1` 共 12 个目标） |
| **Phase 2** | 纯 Kotlin `:core` 三层认知内核 | 已完成 | System 0/1/2、界限状态机、L1/L2 WAL 缓存、PKCE 环回授权 |
| **Phase 3 (MVP)** | 第一版进游戏可玩核心闭环 | 已完成 | 入站/出站聊天、悬浮胶囊、三击 `Space`、Tooltip + `Alt` 透视、`ClientLanguage` 懒加载 |
| **Phase 4** | 世界、容器与 HUD 全场景语义覆盖 | 已完成 | 告示牌、成书/书与笔、计分板、BossBar、ActionBar、Title/Subtitle、容器/界面标题、实体名、`TextDisplay` |
| **Phase 5** | 大型整合包生态兼容与 PKCE 微入口 | 已完成 | FTB Quests & Patchouli `@Pseudo` 零依赖兼容（含 `$(...)` 宏保护）、胶囊 `[4] ⚡ 升舱` 与 `` ``status `` / `` ``login `` 微口令 |
| **Phase 6** | System 0/1/2 精度、渐变与代理深水区 | 已完成 | 逐字彩虹 RGB 渐变合并插值、CJK 槽位间距优化、3-gram + 拼音黑话识别、Clash Fake-IP 智能代理、26/26 单测全绿 |
| **Phase 7** | 12 目标全矩阵构建与真机 E2E 实网联调 | 已完成 | `chiseledBuild` 12/12 全绿（单包 ~560 KB）；`e2e-env/` 真机 `26.3` 服务端 + 客户端联调通过 |

---

## 2. 按「游戏内玩家可感知功能」统计的真实完成度

### 2.1 已完整落地并通过编译 / 真机验证的游戏内功能

- [x] **环境界限自动感知与零配置休眠（`TranslationBoundary`）**：
  - 自动区分多人服 `server:<hash>`、整合包静态资源 `pack:<hash>` 与单人世界 `world:<hash>`。
  - **真机实测通过**：中文客户端进入原版语言包环境时，`pack:` 界限自动采样进入 `DORMANT`（零开销休眠）；连入英文测试服后，`server:` 界限在 20 条英文样本后自动进入 `ACTIVE`（`necessityScore = 2.85`）。
  - 实时同步服务器在线玩家名列表保护（如真机实测 `Player734` 不被误翻），退服自动递增 `sessionEpoch` 并落盘 `profile.json` / `wal.ndjson`。
- [x] **入站公屏聊天无损翻译、逐字彩虹渐变合并与并发去重热刷新**：
  - 支持普通聊天、系统广播、悬停 `HoverEvent`、点击 `ClickEvent` 以及**逐字符 RGB 彩虹渐变标题**（自动将逐字母渐变 `D`+`r`+`a`+`g`+`o`+`n` 合并为单槽位 `⟦0⟧Dragon` 送翻，译回中文后按原 RGB 色标线性插值赋色，并消除中文槽位多余空格）。
  - 同模板并发消息（如连续 22 条 `Floor 1..22` 广播）自动去重仅发 1 次远程请求，返回后同步原位替换全部 22 行 `GuiMessage`。
- [x] **出站聊天冲突检测、三空格 Splash Command Panel 与开发者排障台**：
  - **首次冲突策略胶囊条**：`等等，你需不需要翻译？ [1] 这个服都翻译 · [2] 看情况翻译 · [3] 都不翻译`。
  - **450ms 连续三击 `Space` 悬浮命令面板（Splash Command Panel）**：取代双反引号微口令，兼容 `26.3` SDL 与输入法 `preedit` 防误触；支持**继续打字自动隐藏**、**停顿/继续按空格/方向键锁定筛选**、**`Esc` 取消**、**预输入关键词直达**（如输入 `diag` 后连按三次空格直接聚焦导出诊断报告，`Enter` 立即执行并调用系统文件资源管理器 / Finder 高亮定位报告文件）。
  - **开发者诊断控制台（`DeveloperDiagnosticsScreen`）与聊天栏快捷按钮**：通过三空格面板触发 `dev` 开启开发者模式，展示实时界限/L1/L2/代理/各翻译源健康表/System 1 Jev 指标/可滚动链路事件与 Hook 异常栈，支持一键脱敏导出 Markdown 报告（严格剥离 Bearer/API Key/JWT）、异步连通探测 (`probe`)、实时链路 Trace 开关 (`trace`)、清 L1 缓存与重置界限探测。
  - **单反引号逃生舱**：草稿以 `` ` `` 开头单次免翻直发。
- [x] **物品 Tooltip 翻译 + 按住 `Alt` 0ms 瞬时透视原文**：
  - 语义拦截 `ItemStack#getTooltipLines`，按住 `Alt` 瞬时显示未翻译原文，松开即刻命中 L1 恢复译文。
- [x] **世界空间文本、容器与 HUD 全家桶（全部支持按住 `Alt` 透视原文）**：
  - **告示牌与悬挂式告示牌**（`SignTextMixin`，译文就绪自动失效重绘 `renderMessages`）。
  - **成书阅读界面**（`BookViewScreenMixin`，高价值长文本走 System 1 落盘前质检）。
  - **3D 悬浮字展示实体**（`TextDisplayMixin`，自动失效 `clientDisplayCache`）与 **NPC/生物自定义名称**（`EntityCustomNameMixin`）。
  - **右侧计分板**（`ScoreboardObjectiveMixin` + `PlayerTeamMixin`）与 **顶部 Boss 血条**（`BossEventMixin`）。
  - **中央主副标题与动态 ActionBar**（`HudOverlayMixin`，真机实测 `Mana: 380 -> 395 -> 410 -> 425 / 500` 首帧建档后后续跳数 100% 走本地 `{0}` L1 0ms 命中，零重复请求且不刷爆磁盘 WAL）。
  - **服务端自定义箱子菜单 / 容器标题**（`ScreenTitleMixin` + `AbstractContainerScreenMixin`）。
- [x] **整合包「看到哪译到哪」与第三方模组兼容**：
  - `ClientLanguageMixin` 按需懒加载缺失汉化键。
  - `VibeTranslateMixinPlugin` 运行期探测按需挂载 **FTB Quests**（章节/任务标题、副标题、逐行描述并保护 `{@pagebreak}` / `{image:...}`）与 **Patchouli 手册**（通过 `ModpackMarkupShield` 保护 `$(l:...)` 超链接与格式宏后在排版前翻译）。

---

## 3. 后续可选打磨项（Post-v0.1 Roadmap）

1. **词元跳动 PKCE 已零门槛开箱就绪（免后台注册，防误扣费设计）**：
   * [AuthEndpoints.kt](./core/src/main/kotlin/dev/vibetranslate/core/auth/AuthEndpoints.kt) 已按官方文档完整对接无 `client_id` 的 S256 PKCE 授权端点（`https://tokendance.space/auth` + `https://tokendance.space/portal/api/v1/auth/keys`，应用归因 `app_url = app://vibetranslate`，请求头 `X-App-URL` + 响应头 `TokenDance-Recovery-Action` 恢复联动）。
   * **防偷扣费红线**：词元跳动 PKCE 仅用于激活 System 1 免费决策链（优先调用长期免费模型 **`ateve-jev-v1`**，临时异常时自动降级 **`bocha-jev-v1`** → 本地启发式），默认翻译瀑布流已移除付费 LLM 通道，确保所有大批量文本翻译始终停留在免费源（OpenRouter `:free` 池 + Bilibili `Index-Translate-9B`/`2B` → Edge → Google → MyMemory）。
2. **更多第三方模组专属搜索与自定义 GUI 扩展**：
   * **JEI / EMI / REI 译文反查联动**：注入搜索索引构建切面，支持在英文客户端或动态懒汉化尚未遍历到的词条上用中文/拼音检索物品。
   * **FTB Quests / Patchouli 真机整合包回归压测**：在安装有真实大型任务整合包（如 ATM9 / Prominence II）的 `1.20.1` / `1.21.1` 实例中进一步微调复杂富文本段落折行细节。
3. **CI/CD 与 Modrinth / CurseForge 自动发布流水线**：
   * 接入 GitHub Actions 运行 `./gradlew chiseledBuild` 并使用 `mod-publish-plugin` 一键分发 12 个构件包。
