# AGENTS.md — Vibe Translate 协作者与 AI 架构红线规范

本文档是 **Vibe Translate**（`dev.vibetranslate` / Mod ID: `vibetranslate`）的最高工程准则。任何人类开发者或 AI Agent 在阅读、修改、扩展本仓库代码前，必须严格遵守以下所有架构约束与编码铁律。

---

## 1. 五大核心设计铁律（绝对红线，严禁违背）

### 铁律一：零设置界面（Zero-GUI）
* **严禁引入** `ModMenu`、`Cloth Config`、`YACL` 或任何手搓的 `ConfigScreen` 设置页。
* 语言偏好识别、是否开启翻译、术语风格适配均由 **System 0（用户画像 + 语种检测）** 与 **System 1（氛围直觉决策）** 自动完成。
* 唯一允许的玩家交互形态是**原位极简微交互**：
  1. 聊天发送冲突时输入框正上方的半透明三选一胶囊条（`ALWAYS` / `CONTEXTUAL` / `NEVER`）。
  2. `ChatScreen` 内 **450ms 滑动窗口连续三击 `Space`** 重新唤起策略胶囊条，并自动回删输入框末尾误敲入的 3 个空格。
  3. 物品 Tooltip 悬停时按住 **`Alt`** 键瞬时透视未翻译原文。
  4. 聊天草稿以反引号 **`` ` ``** 开头时单次跳过出口翻译并剥离前缀直发。

### 铁律二：结构绝对无损（Lossless Component AST）
* **严禁通过 Mixin 拦截底层渲染方法**（如 `Font.draw`、`Font.drawInBatch`、`GuiGraphics.drawString`、`StringDecomposer`）对扁平字符串强行替换翻译。
* 必须在**语义层**（`Component` / `MutableComponent` / `ClientLanguage`）切入。
* 所有 `Component` 翻译必须走 **AST 索引槽位拆装协议**：递归遍历 `Component` 树，仅提取可翻译文本段并编码为 `⟦0⟧...⟦1⟧...`，同时在内存旁路 `List<Style>` 中**直接保留原 `Style` 实例引用**（完整保留 RGB/Legacy 颜色、自定义资源包字体、粗斜体/下划线/删除线/随机字符、阴影颜色、`HoverEvent`、`ClickEvent`、`Insertion`），译文返回后严格按索引槽位回填重建，缺失或错序槽位必须具备无损安全降级。

### 铁律三：翻译界限严格隔离（`TranslationBoundary`）
* 游戏运行期的每一个上下文必须映射到确定性的 `BoundaryKey`：
  * 多人服务器：`server:<sha256_16(normalized_host_port)>`
  * 整合包静态资源：`pack:<sha256_16(sorted_mod_ids_and_versions)>`
  * 单人存档地图：`world:<sha256_16(level_folder_or_seed)>`
* 每个界限独立走状态机：`PROBING`（静默采样前 15–30 条有效文本，零远程翻译请求） -> 若 `>= 75%` 有效文本与用户画像主导语言一致则进入 `DORMANT`（休眠态，热路径立即短路放行，零额外内存/CPU/网络开销）；否则进入 `ACTIVE`（挂载该界限专属的 L2 分片目录、术语库、氛围档案与出口翻译策略）。
* **严禁跨界限混用 L2 持久缓存、术语表或聊天出口策略**。

### 铁律四：安全与零凭证泄露（Zero-Secret Leak）
* 本项目以 `LGPL-3.0-only` 协议开源，**严禁在任何源码、测试资源、Gradle 配置或提交历史中硬编码任何真实 API Key、Bearer Token、Client Secret 或私有签名密钥**。
* Tier 1 默认翻译链仅允许使用免 Key 公共接口；Tier 2 进阶能力与 Jev 决策通过客户端本地 `OAuth 2.0 + S256 PKCE Loopback` 获取用户自有凭证。
* 尚未在公开文档确认精确路径或 `client_id` 的第三方 OAuth 端点，**必须集中定义在 `core/src/main/kotlin/dev/vibetranslate/core/auth/AuthEndpoints.kt` 中并显式标注 `TODO`**，严禁编造虚假凭据。
* 运行期获取的 Token 仅允许存储在游戏运行配置目录（如 `<gameDir>/config/vibetranslate/auth/`）并确保被 `.gitignore` 拦截。

### 铁律五：渲染与主线程零阻塞（Zero-Blocking Main/Render Thread）
* 客户端主线程与渲染线程在任何 Hook 点**只允许执行同步内存级操作**（System 0 快速判定 + `L1` LRU 缓存读取，单次调用耗时预算 `< 0.05ms`）。
* 缓存未命中时**必须立即原样返回原文 `Component` / 原字符串**，同时将翻译任务非阻塞投递至后台协程调度器；严禁在主线程/渲染线程调用 `runBlocking`、`CompletableFuture.join()` 或同步文件/网络 I/O。
* 所有异步任务必须携带递增的 `sessionEpoch`；玩家切服、退服或切换单人存档时立即递增 `sessionEpoch` 并取消在途协程，彻底杜绝旧会话回调串台污染新界限。

---

## 2. 多版本 × 多加载器工程规范

### 2.1 首发支持版本矩阵与三代运行时差异
本项目采用 **Stonecutter 0.10 + Modstitch 0.8 + 独立纯 Kotlin `:core` 模块** 构建，首发覆盖以下 6 个核心 Minecraft 版本：

| 世代划分 | MC 版本 | 加载器支持 | 运行时 Java | 关键底层特性与兼容红线 |
| :--- | :--- | :--- | :--- | :--- |
| **Era A（去混淆现代线）** | `26.3`, `26.2` | Fabric + NeoForge | **Java 25** | 官方去混淆（使用非重映射 `fabric-loom` + NeoForge 26.x）；**底层窗口与输入由 GLFW 迁移至 SDL**，且 `26.3` 调整了屏幕输入与 IME `preeditCallback` |
| **Era B（数据组件混淆线）** | `1.21.11`, `1.21.4`, `1.21.1` | Fabric + NeoForge | **Java 21** | 数据组件（`DataComponents`）体系；注意 `1.21.5+`（含 `1.21.11`）起 `HoverEvent` / `ClickEvent` 改为密封接口 |
| **Era C（经典整合包线）** | `1.20.1` | Fabric + Forge (47.x) | **Java 17** | 默认启动器自带 Java 17，物品仍基于旧版 NBT，加载器为 LexForge 47.x |

### 2.2 跨版本平台兼容硬性守则
1. **`:core` 字节码向下兼容基准**：`:core` 模块统一编译为 **`jvmTarget = 17`** 字节码（使用本机 JDK 21/25 Toolchain 编译并启用 `-Xjdk-release=17`）。由于 `java.net.http.HttpClient`、`com.sun.net.httpserver.HttpServer` 与 `java.nio.file` 均自 JDK 11 起内置，同一份 `:core` 产物可零修改通吃 Java 17（`1.20.1`）、Java 21（`1.21.x`）与 Java 25（`26.x`）。
2. **禁止直接耦合 GLFW 原生按键常量**：由于 `26.2` / `26.3` 已切换至 **LWJGL SDL** 后端，键盘扫描码与底层句柄均已改变。编写「三击 `Space`」与「按住 `Alt` 透视原文」时，**必须通过 Minecraft 自身的 `InputConstants`、`Screen.hasAltDown()` 或跨版本输入桥接接口实现**，严禁直接调用 `org.lwjgl.glfw.GLFW.*`。
3. **Mod ID 命名规范**：统一固定为纯小写无连字符 `vibetranslate`（满足 NeoForge 26.x 对 `modId` 严禁连字符的校验要求），Maven Group 与根包名固定为 `dev.vibetranslate`。
4. **极简依赖红线**：
   * **禁止引入** Ktor、OkHttp、Gson、Jackson（MC 侧仅在需要与原版 Codec 互操作时调用原版自带 Gson/DFU，`:core` 统一使用 `kotlinx.serialization`）。
   * **禁止引入** `org.xerial:sqlite-jdbc`（避免向模组 Jar 注入 13MB+ 跨平台原生动态库）；L2 缓存统一采用纯 JDK NIO 实现的按界限目录分片 + 内存快照 + Append-Only WAL 日志。
   * Fabric 端 `modImplementation` 声明依赖 `fabric-language-kotlin`；NeoForge/Forge 端声明依赖 `Kotlin for Forge`，**严禁将 Kotlin 标准库或协程库重复胖打包（Shadow）进最终模组 Jar**（仅将本项目自身的 `:core` 编译产物打入模组 Jar）。

---

## 3. 三层认知架构实现约束

### System 0（纯本地确定性反射层，`< 1ms`）
* 位于 `:core` 模块，**零 Minecraft 类引用**，输入输出均为纯 Kotlin 值对象或通用 AST 接口。
* 翻译前必须依次经过：`DoNotTranslateGuard`（指令/URL/坐标/纯数字/罗马数字/资源路径/按键单字符拦截 + 在线玩家名不可变占位符 `§P0§` 保护） -> `TemplateNormalizer`（动态数值抽离为 `{0}`, `{1}` 槽位） -> `AstProjector`（抽离 `⟦0⟧` 样式索引）。

### System 1（`VibeDecisionEngine` 氛围直觉层）
* 必须同时维护 `LocalHeuristicDecisionEngine`（默认零配置离线可用）与 `JevDecisionEngine`（TokenDance PKCE 登录后激活，调用 `https://tokendance.space/gateway/typesafe/v1/systemone`，模型 `bocha-jev-v1`）。
* **Jev Prompt 编写铁律**：
  * `state` 字段传入原始多语言上下文（聊天草稿、最近 5 条公屏消息、界限采样样本、用户语言画像）。
  * `questions` 中的所有 `instructions` 与 `criteria` 描述**必须使用语法严谨、无歧义的英文原子句（Clear, unambiguous atomic English sentences）**。
  * 仅使用 `noul`（二元伯努利概率 `0..1`）、`choice`（离散分类 + `probabilities` + `confidence`）、`score`（有序量表 + `probabilities` + `confidence`）三类原语；任何网络超时或异常必须在限定超时内无感回退至 `LocalHeuristicDecisionEngine`。

### System 2（多源 `TranslationProvider` 瀑布流）
* Tier 1 免登录默认链路顺序：
  1. **Bilibili `Index-Translate`**（`https://index-translate.bilibili.com/v1`）—— **必须强制挂载 `BilibiliOutputSanitizer`**：剥离 `<think>...</think>` 思维链残留、Markdown 代码块围栏、多余解释前缀，校验 `⟦i⟧` / `{i}` / `§Pi§` 占位符完整性，并对输出长度异常膨胀（如原文长度 >8 字符且译文长度超过原文 `3.5x + 32` 或出现连续 N-gram 复读死循环）立即判败触发熔断降级。
  2. **Microsoft Edge Translate**（匿名换取并内存缓存短期 JWT，提前刷新）。
  3. **Google Translate GTX**（匿名轻量接口兜底）。
  4. **MyMemory Public API**（末级兜底）。
* Tier 2 登录升舱链路：**TokenDance** / **OpenRouter (`:free` 池)**，自动注入当前界限 `Glossary` 术语约束与 System 1 判定的 `vibe_tone`。
* 必须内置：**微批聚合器（80–150ms 滑动时间窗合并同语种短句）** + **令牌桶限流器** + **连续失败半开熔断器（Circuit Breaker）**。

---

## 4. 目录职责、测试要求与 Git 规范

* `:core`（`core/`）：纯 Kotlin 内核，零 MC 依赖。**新增或修改 `:core` 任何组件都必须同步编写或更新 `core/src/test/kotlin` 下的 JUnit 5 单元测试，且保证 `./gradlew :core:test` 100% 通过**。
* 主模组源码（`src/main/kotlin/dev/vibetranslate/...`）：配合 Stonecutter 条件注释（`//? if fabric`、`//? if >=26.2` 等）组织跨平台 `common/hook`、`common/ux`、`mixin` 与加载器入口（`platform/fabric`、`platform/neoforge`、`platform/forge`）。
* Git 提交规范：在 `main` 分支使用清晰的语义化提交前缀（`docs:`, `build:`, `feat(core):`, `feat(mc):`, `fix:`, `test:`），每次提交前确认 `git status` 与 `git diff` 不含任何临时运行产物或敏感文件。
