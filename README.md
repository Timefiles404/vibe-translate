# Vibe Translate

> **零配置 · 无设置界面 · 氛围驱动（Vibe-Driven）· 全场景结构无损** 的开源 Minecraft 客户端沉浸式翻译模组。

[![License: LGPL v3](https://img.shields.io/badge/License-LGPL_v3_only-blue.svg)](./LICENSE)
![Minecraft](https://img.shields.io/badge/Minecraft-26.3_%7C_26.2_%7C_1.21.11_%7C_1.21.4_%7C_1.21.1_%7C_1.20.1-success)
![Loaders](https://img.shields.io/badge/Loaders-Fabric_%7C_NeoForge_%7C_Forge-orange)

---

## 核心特性

* **真正的 Zero-GUI（零设置页）**：告别繁琐的 ModMenu / ClothConfig 参数表单与 API Key 粘贴框。装入即用，自动结合系统语言、游戏设置与你的实际打字习惯建立语言画像。
* **翻译界限自动感知（`TranslationBoundary`）**：按**多人服务器**、**整合包**、**单人地图**自动隔离。进入母语服务器自动休眠（`DORMANT`，零性能开销）；进入外语服或未汉化整合包自动激活（`ACTIVE`），缓存、术语表与聊天策略互不串台。
* **AST 级样式绝对无损**：绝不在底层 `Font.draw` 暴力改字。基于 `Component` 语法树索引拆装，100% 保留渐变 RGB 颜色、自定义资源包图标字体、粗斜体、`HoverEvent` 悬浮框与 `ClickEvent` 点击指令。
* **整合包「看到哪译到哪」**：按需懒加载拦截缺失汉化回退至 `en_us` 的本地化键，搭配动态数值模板抽离（如 `HP: 1420 / 2000` 只翻一次模板），零启动卡顿。
* **极简原位微交互与三空格命令面板（Splash Command Panel）**：
  * **智能出口翻译胶囊**：在外语服首次用母语发消息时，输入框上方轻巧浮现 `[1] 这个服都翻译` · `[2] 看情况翻译` · `[3] 都不翻译`。
  * **450ms 三击空格唤起悬浮命令面板**：聊天框内连续敲击 3 次 `Space` 自动回删多余空格并浮现高颜值 **Splash Command Panel**——继续打字则静默隐藏不打扰聊天；停顿或再按空格/方向键锁定面板，支持实时打字筛选、`↑↓`/滚轮选择、`Enter` 执行、`Esc` 取消；支持先打关键词再三空格直达（如输入 `diag` 后连按三次空格直接定位到「导出诊断报告」，按 `Enter` 立即执行并自动在系统资源管理器/访达中高亮文件）。
  * **隐形逃生舱**：悬停物品/告示牌/容器/书本时按住 `Alt` 瞬间透视原文；聊天草稿以单反引号 `` ` `` 开头单次免翻直发。
  * **开发者排障模式（`dev`）**：在三空格命令面板选择 `dev` 即可打开专属 **开发者诊断控制台 GUI**（实时界限/缓存/代理/各翻译源熔断与延迟表/链路事件/Hook 异常栈/一键导出脱敏报告并定位文件/异步连通探测），并在聊天框上方挂载可点击的开发者快捷操作条。
* **全场景语义覆盖**：入站/出站公屏聊天（支持逐字符 RGB 彩虹渐变合并插值）、物品 Tooltip、告示牌/悬挂告示牌、成书/书与笔、计分板、Boss 血条、Title/Subtitle、动态 ActionBar、容器标题、实体名称、`TextDisplay` 悬浮字，并内置 **FTB Quests** 与 **Patchouli 手册** 零依赖语义兼容。
* **三层认知架构（System 0 / 1 / 2）**：
  * **System 0（<1ms 本地反射）**：防误翻门卫（指令/坐标/在线玩家 ID 保护）、动态数值槽位抽离、N-gram + Unicode 毫秒级语种识别。
  * **System 1（氛围直觉决策）**：内置离线启发式引擎，并支持一键 PKCE 登录词元跳动免费启用 TypeSafe System One 决策模型 **`ateve-jev-v1`**（主）→ **`bocha-jev-v1`**（备），并行完成双语混聊意图判断、专有名词防误翻与界限风格建档。
  * **System 2（高可用免费多源瀑布流）**：开箱内置 Bilibili `Index-Translate-9B`/`2B`（含防复读/去标签清洗器）→ Edge → Google → MyMemory 自动熔断降级，并可选 PKCE 接入 OpenRouter `:free` 免费模型池（默认正文翻译全程免费，绝不偷扣付费额度）。

---

## 首发支持矩阵

| Minecraft 版本 | 加载器支持 | 运行时 Java | 备注 |
| :--- | :--- | :--- | :--- |
| **`26.3` / `26.2`** | Fabric, NeoForge | Java 25 | 原生适配官方去混淆体系与 SDL 输入层 |
| **`1.21.11` / `1.21.4` / `1.21.1`** | Fabric, NeoForge | Java 21 | 完整兼容 `DataComponents` 与新版 `Component` 事件接口 |
| **`1.20.1`** | Fabric, Forge (47.x) | Java 17+ | 面向大型经典整合包生态深度优化 |

> **运行时前置**：Fabric 端需安装 [Fabric Language Kotlin](https://modrinth.com/mod/fabric-language-kotlin)；NeoForge / Forge 端需安装 [Kotlin for Forge](https://modrinth.com/mod/kotlin-for-forge)。模组本体零第三方重型依赖打包。

---

## 仓库目录结构

```text
vibe-translate/
├── docs/
│   └── ARCHITECTURE.md          # 完整架构规格、三层数据流、协议与状态机文档
├── AGENTS.md                    # 协作者与 AI Agent 核心铁律与研发约束
├── settings.gradle.kts          # Stonecutter 多版本矩阵与 :core 子模块编排
├── stonecutter.gradle.kts       # 跨版本任务与 chiseledBuild 全矩阵控制器
├── build.fabric-unobf.gradle.kts # Era A (26.2 / 26.3) 官方去混淆 Fabric 构建脚本
├── build.fabric-remap.gradle.kts # Era B/C (1.20.1 - 1.21.11) 重映射 Fabric 构建脚本
├── build.neoforge.gradle.kts    # NeoForge (1.21.1 - 26.3) 构建脚本
├── build.forge.gradle.kts       # LexForge 47.x (1.20.1) 构建脚本
├── core/                        # 纯 Kotlin 内核模块（零 MC 依赖，JUnit 5 全覆盖）
│   └── src/main/kotlin/dev/vibetranslate/core/
│       ├── boundary/            # BoundaryKey、PROBING/DORMANT/ACTIVE 状态机、术语库
│       ├── vibe/                # 用户画像、本地语种检测、VibeDecisionEngine、Jev 客户端与题库
│       ├── pipeline/            # AST 标记协议、防误翻 Guard、模板抽离、微批调度、Epoch 防护
│       ├── provider/            # Bilibili(含清洗器)/Edge/Google/MyMemory/TokenDance/OpenRouter + Waterfall
│       ├── auth/                # 通用 OAuth 2.0 + S256 PKCE Loopback 本地回环授权器
│       └── cache/               # L1 内存 LRU + L2 按界限隔离 NIO 快照/WAL 持久化
└── src/main/kotlin/dev/vibetranslate/
    ├── common/                  # 跨版本跨加载器 MC 语义桥接层（Stonecutter 条件编译）
    │   ├── hook/                # ClientLanguage 懒加载、Chat/Tooltip/Sign/Book/HUD 语义拦截
    │   └── ux/                  # 出口翻译悬浮胶囊条、三击 Space 检测、Alt 透视原文
    ├── mixin/                   # 最小化语义级 Mixin
    └── platform/                # Fabric / NeoForge / Forge 平台入口与事件绑定
```

---

## 开发与构建指南

```bash
# 仅运行纯 Kotlin 核心模块单元测试（毫秒级启动，无需启动游戏环境）
./gradlew :core:test

# 构建当前激活的 Stonecutter 目标版本
./gradlew build

# 全量构建所有支持版本与加载器产物
./gradlew chiseledBuild
```

详细架构设计、Jev `bocha-jev-v1` 请求/响应协议、AST 无损拆装算法及 PKCE 授权时序请参阅 **[docs/ARCHITECTURE.md](./docs/ARCHITECTURE.md)**。

---

## 开源许可

本项目基于 **[GNU Lesser General Public License v3.0 only (LGPL-3.0-only)](./LICENSE)** 开源发布，允许自由纳入任何开源或闭源第三方 Minecraft 整合包分发。
