package dev.vibetranslate.common.ux

import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.hook.InboundChatHook
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.diag.DiagnosticsEventCategory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
//? if >=26.2 {
import net.minecraft.client.gui.GuiGraphicsExtractor
//?}
//? if <26.2 {
/*import net.minecraft.client.gui.GuiGraphics
*///?}
//? if >=1.21.11 {
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
//?}

/**
 * Dedicated Developer Diagnostics Console (`Screen`) unlocked explicitly via Developer Mode (`dev`).
 *
 * Pure vanilla Minecraft `Screen` with zero external GUI library dependencies (no ModMenu/ClothConfig/YACL),
 * fully compatible across all 12 release targets (`1.20.1`..`26.3`).
 */
class DeveloperDiagnosticsScreen : Screen(Component.literal("Vibe Translate · 开发者诊断控制台")) {

    private enum class LogTab(val label: String) {
        EVENTS("链路事件"),
        ERRORS("Hook 异常"),
        PROBES("连通探测"),
    }

    private data class ClickRegion(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val onClick: () -> Unit,
    )

    private interface UiPainter {
        fun fill(x1: Int, y1: Int, x2: Int, y2: Int, argb: Int)
        fun text(font: Font, comp: Component, x: Int, y: Int, argb: Int)
    }

    private var activeTab: LogTab = LogTab.EVENTS
    private var scrollOffset: Int = 0
    private var maxScrollOffset: Int = 0
    private var toastText: String? = null
    private var toastColor: Int = 0xFF38BDF8.toInt()
    private var toastUntilMs: Long = 0L

    private val clickRegions = ArrayList<ClickRegion>()

    override fun isPauseScreen(): Boolean = false

    fun showToast(message: String, color: Int = 0xFF38BDF8.toInt(), durationMs: Long = 4_500L) {
        toastText = message
        toastColor = color
        toastUntilMs = System.currentTimeMillis() + durationMs
    }

    //? if >=26.2 {
    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick)
        renderConsole(
            mouseX = mouseX,
            mouseY = mouseY,
            p = object : UiPainter {
                override fun fill(x1: Int, y1: Int, x2: Int, y2: Int, argb: Int) {
                    graphics.fill(x1, y1, x2, y2, argb)
                }

                override fun text(font: Font, comp: Component, x: Int, y: Int, argb: Int) {
                    graphics.text(font, comp, x, y, argb)
                }
            },
        )
    }
    //?}

    //? if <26.2 {
    /*override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        super.render(graphics, mouseX, mouseY, partialTick)
        renderConsole(
            mouseX = mouseX,
            mouseY = mouseY,
            p = object : UiPainter {
                override fun fill(x1: Int, y1: Int, x2: Int, y2: Int, argb: Int) {
                    graphics.fill(x1, y1, x2, y2, argb)
                }

                override fun text(font: Font, comp: Component, x: Int, y: Int, argb: Int) {
                    graphics.drawString(font, comp, x, y, argb)
                }
            },
        )
    }
    *///?}

    //? if >=1.21.11 {
    override fun keyPressed(event: KeyEvent): Boolean {
        if (handleKeyCode(event.key())) return true
        return super.keyPressed(event)
    }

    override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean {
        if (handleMouseClick(event.x(), event.y(), event.button())) return true
        return super.mouseClicked(event, doubleClick)
    }
    //?}

    //? if <=1.21.4 {
    /*override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        if (handleKeyCode(keyCode)) return true
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (handleMouseClick(mouseX, mouseY, button)) return true
        return super.mouseClicked(mouseX, mouseY, button)
    }
    *///?}

    //? if >=1.21.1 {
    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        handleScroll(scrollY)
        return true
    }
    //?}

    //? if <=1.20.1 {
    /*override fun mouseScrolled(mouseX: Double, mouseY: Double, delta: Double): Boolean {
        handleScroll(delta)
        return true
    }
    *///?}

    private fun handleKeyCode(keyCode: Int): Boolean {
        return when (keyCode) {
            PlatformInputBridge.KEY_ESCAPE -> {
                closeSelf()
                true
            }
            PlatformInputBridge.KEY_UP -> {
                scrollOffset = (scrollOffset - 1).coerceAtLeast(0)
                true
            }
            PlatformInputBridge.KEY_DOWN -> {
                scrollOffset = (scrollOffset + 1).coerceAtMost(maxScrollOffset)
                true
            }
            else -> false
        }
    }

    private fun handleMouseClick(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button != 0) return false
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        val hit = clickRegions.lastOrNull { mx in it.x1..it.x2 && my in it.y1..it.y2 } ?: return false
        hit.onClick()
        return true
    }

    private fun handleScroll(deltaY: Double) {
        if (deltaY > 0.0) {
            scrollOffset = (scrollOffset - 2).coerceAtLeast(0)
        } else if (deltaY < 0.0) {
            scrollOffset = (scrollOffset + 2).coerceAtMost(maxScrollOffset)
        }
    }

    private fun renderConsole(mouseX: Int, mouseY: Int, p: UiPainter) {
        clickRegions.clear()
        val font = Minecraft.getInstance().font ?: return

        // Dimmed backdrop
        p.fill(0, 0, this.width, this.height, 0xB8060910.toInt())

        val marginX = (this.width * 0.04).toInt().coerceIn(8, 28)
        val marginY = (this.height * 0.03).toInt().coerceIn(6, 16)
        val panelX1 = marginX
        val panelY1 = marginY
        val panelX2 = this.width - marginX
        val panelY2 = this.height - marginY
        val panelW = (panelX2 - panelX1).coerceAtLeast(300)

        // Main card + border + cyan top accent
        p.fill(panelX1 - 1, panelY1 - 1, panelX2 + 1, panelY2 + 1, 0xFF1E293B.toInt())
        p.fill(panelX1, panelY1, panelX2, panelY2, 0xF20B111C.toInt())
        p.fill(panelX1, panelY1, panelX2, panelY1 + 2, 0xFF38BDF8.toInt())

        val env = ClientSessionRuntime.buildEnvironmentSnapshot()
        val providers = ClientSessionRuntime.diagnostics.snapshotProviders(ClientSessionRuntime.waterfallRouter.orderedSlots)
        val jev = ClientSessionRuntime.diagnostics.snapshotJev()
        val hookErrors = ClientSessionRuntime.diagnostics.snapshotHookErrors()
        val events = ClientSessionRuntime.diagnostics.snapshotEvents(80)
        val probes = ClientSessionRuntime.diagnostics.latestProbeResults()

        // 1. Header Bar
        val headerH = 22
        p.fill(panelX1, panelY1 + 2, panelX2, panelY1 + headerH, 0xFF111827.toInt())
        p.text(
            font,
            Component.literal("✦ Vibe Translate · 开发者诊断控制台"),
            panelX1 + 10,
            panelY1 + 7,
            0xFFF8FAFC.toInt(),
        )
        val metaBadge = "${env.platformName} · MC ${env.mcVersion} · Java ${System.getProperty("java.specification.version")}"
        val closeW = 46
        val closeX1 = panelX2 - closeW - 6
        val closeY1 = panelY1 + 4
        val closeY2 = panelY1 + headerH - 3
        drawButton(p, font, closeX1, closeY1, panelX2 - 6, closeY2, "✕ 关闭", mouseX, mouseY, accent = false) {
            closeSelf()
        }
        val metaW = font.width(metaBadge)
        if (closeX1 - metaW - 14 > panelX1 + 180) {
            p.text(font, Component.literal(metaBadge), closeX1 - metaW - 10, panelY1 + 7, 0xFF94A3B8.toInt())
        }

        // 2. Top Two Summary Cards
        val contentX1 = panelX1 + 8
        val contentX2 = panelX2 - 8
        val contentW = contentX2 - contentX1
        var cursorY = panelY1 + headerH + 6
        val cardGap = 6
        val leftCardW = (contentW - cardGap) / 2
        val cardH = 54

        // Left Card: Active Boundary & Cache
        drawCard(p, contentX1, cursorY, contentX1 + leftCardW, cursorY + cardH)
        val b = env.activeBoundary
        val stateColor = when (b.state) {
            "ACTIVE" -> 0xFF4ADE80.toInt()
            "DORMANT" -> 0xFF94A3B8.toInt()
            else -> 0xFFFBBF24.toInt()
        }
        p.text(font, Component.literal("当前界限: ${b.boundaryId}"), contentX1 + 6, cursorY + 5, 0xFF7DD3FC.toInt())
        p.text(
            font,
            Component.literal("状态: ${b.state} | 主导: ${b.dominantLanguage} | 策略: ${b.outboundPolicy}"),
            contentX1 + 6,
            cursorY + 17,
            stateColor,
        )
        val totalLookups = env.l1Hits + env.l1Misses
        val hitPct = if (totalLookups > 0) "${(env.l1Hits * 100 / totalLookups)}%" else "N/A"
        p.text(
            font,
            Component.literal("L1: ${env.l1Entries}条 (命中率 $hitPct) | L2命中: ${env.l2Hits} | 跳过: ${env.bypassedCount}"),
            contentX1 + 6,
            cursorY + 29,
            0xFFCBD5E1.toInt(),
        )
        p.text(
            font,
            Component.literal("用户画像: ${env.preferredLanguage} (MC=${env.mcLocale}) | 整合包: ${env.packBoundary.state}"),
            contentX1 + 6,
            cursorY + 41,
            0xFF94A3B8.toInt(),
        )

        // Right Card: Proxy, Auth & System 1 (Jev)
        val rightCardX1 = contentX1 + leftCardW + cardGap
        drawCard(p, rightCardX1, cursorY, contentX2, cursorY + cardH)
        val tdBadge = if (env.tokenDanceConnected) "已连接" else "未连接"
        val orBadge = if (env.openRouterConnected) "已连接" else "未连接"
        p.text(font, Component.literal("网络代理: ${env.detectedProxy}"), rightCardX1 + 6, cursorY + 5, 0xFF7DD3FC.toInt())
        p.text(
            font,
            Component.literal("授权: 词元跳动Jev[$tdBadge] · OpenRouter免费[$orBadge]"),
            rightCardX1 + 6,
            cursorY + 17,
            if (env.tokenDanceConnected) 0xFF4ADE80.toInt() else 0xFFCBD5E1.toInt(),
        )
        p.text(
            font,
            Component.literal("System 1: 调用=${jev.calls} 成功=${jev.successes} 回退=${jev.fallbacks} 均耗=${jev.avgLatencyMs}ms"),
            rightCardX1 + 6,
            cursorY + 29,
            0xFFCBD5E1.toInt(),
        )
        val jevDetail = jev.lastRecoveryAction?.let { "恢复提示: $it" }
            ?: jev.lastModelUsed?.let { "最近模型: $it" }
            ?: "引擎: LocalHeuristic 离线决策"
        p.text(
            font,
            Component.literal(trimToWidth(font, jevDetail, contentX2 - rightCardX1 - 12)),
            rightCardX1 + 6,
            cursorY + 41,
            0xFF94A3B8.toInt(),
        )

        cursorY += cardH + 6

        // 3. System 2 Provider Health Table
        val tableHeaderH = 14
        val rowH = 11
        val maxProviderRows = providers.size.coerceAtMost(6)
        val tableH = tableHeaderH + maxProviderRows * rowH + 4
        drawCard(p, contentX1, cursorY, contentX2, cursorY + tableH)
        p.fill(contentX1 + 1, cursorY + 1, contentX2 - 1, cursorY + tableHeaderH, 0xFF162032.toInt())
        p.text(font, Component.literal("翻译源 (System 2)"), contentX1 + 6, cursorY + 3, 0xFF93C5FD.toInt())
        val colCircuit = contentX1 + (contentW * 0.34).toInt()
        val colStats = contentX1 + (contentW * 0.50).toInt()
        val colLatency = contentX1 + (contentW * 0.67).toInt()
        val colErr = contentX1 + (contentW * 0.78).toInt()
        p.text(font, Component.literal("熔断状态"), colCircuit, cursorY + 3, 0xFF93C5FD.toInt())
        p.text(font, Component.literal("成功/失败"), colStats, cursorY + 3, 0xFF93C5FD.toInt())
        p.text(font, Component.literal("均耗时"), colLatency, cursorY + 3, 0xFF93C5FD.toInt())
        p.text(font, Component.literal("最近错误"), colErr, cursorY + 3, 0xFF93C5FD.toInt())

        for (i in 0 until maxProviderRows) {
            val pr = providers[i]
            val ry = cursorY + tableHeaderH + 2 + i * rowH
            if (i % 2 == 1) {
                p.fill(contentX1 + 2, ry - 1, contentX2 - 2, ry + rowH - 1, 0x331E293B)
            }
            val availTag = if (pr.available) "" else " (未启用)"
            p.text(
                font,
                Component.literal(trimToWidth(font, "${pr.providerId}$availTag", colCircuit - contentX1 - 10)),
                contentX1 + 6,
                ry,
                if (pr.available) 0xFFE2E8F0.toInt() else 0xFF64748B.toInt(),
            )
            val cbColor = when (pr.circuitState) {
                "CLOSED" -> 0xFF4ADE80.toInt()
                "HALF_OPEN" -> 0xFFFBBF24.toInt()
                else -> 0xFFF87171.toInt()
            }
            p.text(font, Component.literal(pr.circuitState), colCircuit, ry, cbColor)
            p.text(
                font,
                Component.literal("${pr.successes}/${pr.failures} (${pr.calls})"),
                colStats,
                ry,
                0xFFCBD5E1.toInt(),
            )
            p.text(font, Component.literal("${pr.avgLatencyMs}ms"), colLatency, ry, 0xFFCBD5E1.toInt())
            val errStr = pr.lastError ?: "-"
            p.text(
                font,
                Component.literal(trimToWidth(font, errStr, contentX2 - colErr - 6)),
                colErr,
                ry,
                if (pr.lastError != null) 0xFFFCA5A5.toInt() else 0xFF64748B.toInt(),
            )
        }

        cursorY += tableH + 6

        // 4. Bottom Action Bar Geometry (supports 1 or 2 auto-wrapped rows so buttons never clip at any GUI scale!)
        val traceLabel = if (ClientSessionRuntime.diagnostics.liveTraceEnabled) "◉ Trace:ON" else "○ Trace:OFF"
        val probeLabel = if (ClientSessionRuntime.probeInProgress) "⚡ 探测中..." else "⚡ 连通探测"
        val needWake = env.activeBoundary.state != "ACTIVE"
        val actions: List<Triple<String, Boolean, () -> Unit>> = listOf(
            Triple("📄 导出诊断并定位", true) { triggerExportDiag() },
            Triple("⚡ 强制激活ACTIVE", needWake) {
                val desc = ClientSessionRuntime.forceActivateCurrentBoundary()
                showToast("已强制激活 $desc — 现在悬停物品或接收新消息将立即翻译！", 0xFF4ADE80.toInt(), 5_500L)
            },
            Triple(probeLabel, false) { triggerProbe() },
            Triple(traceLabel, ClientSessionRuntime.diagnostics.liveTraceEnabled) { toggleTrace() },
            Triple("↺ 清L1缓存", false) {
                ClientSessionRuntime.clearAllVolatileCaches()
                showToast("已清空 L1 缓存与资源包动态覆盖，悬停或刷新界面将重新翻译。", 0xFF4ADE80.toInt())
            },
            Triple("⚙ 重置采样", false) {
                val id = ClientSessionRuntime.resetActiveBoundaryToProbing()
                showToast("已将当前界限 $id 重置为 PROBING 静默采样态。", 0xFFFBBF24.toInt())
            },
            Triple("✕ 退出Dev", false) {
                ClientSessionRuntime.developerModeEnabled = false
                InboundChatHook.postInternalSystemNotice(
                    Component.literal("[Vibe] 已退出开发者模式，聊天栏开发者快捷按钮已隐藏。").withStyle(ChatFormatting.GRAY),
                )
                closeSelf()
            },
        )

        val btnGap = 4
        val btnH = 16
        val btnRows = ArrayList<MutableList<Triple<String, Boolean, () -> Unit>>>()
        var currentRow = ArrayList<Triple<String, Boolean, () -> Unit>>()
        var rowW = 0
        for (act in actions) {
            val bw = font.width(act.first) + 10
            if (currentRow.isNotEmpty() && rowW + btnGap + bw > contentW) {
                btnRows.add(currentRow)
                currentRow = ArrayList()
                rowW = 0
            }
            currentRow.add(act)
            rowW += (if (rowW > 0) btnGap else 0) + bw
        }
        if (currentRow.isNotEmpty()) btnRows.add(currentRow)

        val footerH = btnRows.size * (btnH + 3) + 4
        val footerY1 = panelY2 - footerH - 3
        val toastActive = toastText != null && System.currentTimeMillis() < toastUntilMs
        val logBoxY2 = if (toastActive) footerY1 - 15 else footerY1 - 3

        // 5. Scrollable Tab Panel (Recent Events / Hook Errors / Connectivity Probes)
        val tabBarH = 15
        if (logBoxY2 - cursorY > 30) {
            drawCard(p, contentX1, cursorY, contentX2, logBoxY2)

            var tabX = contentX1 + 4
            val tabs = listOf(
                LogTab.EVENTS to "${LogTab.EVENTS.label} (${events.size})",
                LogTab.ERRORS to "${LogTab.ERRORS.label} (${hookErrors.size})",
                LogTab.PROBES to "${LogTab.PROBES.label} (${probes.size})",
            )
            for ((tab, title) in tabs) {
                val tw = font.width(title) + 12
                val selected = activeTab == tab
                val hovered = mouseX in tabX..(tabX + tw) && mouseY in (cursorY + 2)..(cursorY + tabBarH)
                val bg = when {
                    selected -> 0xFF1D4ED8.toInt()
                    hovered -> 0xFF1E293B.toInt()
                    else -> 0xFF0F172A.toInt()
                }
                p.fill(tabX, cursorY + 2, tabX + tw, cursorY + tabBarH, bg)
                p.text(
                    font,
                    Component.literal(title),
                    tabX + 6,
                    cursorY + 4,
                    if (selected) 0xFFFFFFFF.toInt() else 0xFF94A3B8.toInt(),
                )
                clickRegions.add(ClickRegion(tabX, cursorY + 2, tabX + tw, cursorY + tabBarH) {
                    activeTab = tab
                    scrollOffset = 0
                })
                tabX += tw + 4
            }

            val listTop = cursorY + tabBarH + 3
            val listBottom = logBoxY2 - 3
            val lineH = 10
            val visibleLines = ((listBottom - listTop) / lineH).coerceAtLeast(1)
            val lines: List<Pair<String, Int>> = buildTabLines(events, hookErrors, probes)

            maxScrollOffset = (lines.size - visibleLines).coerceAtLeast(0)
            scrollOffset = scrollOffset.coerceIn(0, maxScrollOffset)

            val maxTextW = contentW - 18
            for (idx in 0 until visibleLines) {
                val lineIdx = scrollOffset + idx
                if (lineIdx >= lines.size) break
                val (text, color) = lines[lineIdx]
                p.text(
                    font,
                    Component.literal(trimToWidth(font, text, maxTextW)),
                    contentX1 + 6,
                    listTop + idx * lineH,
                    color,
                )
            }

            // Scrollbar indicator
            if (maxScrollOffset > 0) {
                val trackX = contentX2 - 5
                val trackH = (listBottom - listTop).coerceAtLeast(12)
                p.fill(trackX, listTop, trackX + 3, listBottom, 0x44334155)
                val thumbH = ((visibleLines.toFloat() / lines.size.toFloat()) * trackH).toInt().coerceIn(10, trackH)
                val thumbY = listTop + ((scrollOffset.toFloat() / maxScrollOffset.toFloat()) * (trackH - thumbH)).toInt()
                p.fill(trackX, thumbY, trackX + 3, thumbY + thumbH, 0xFF38BDF8.toInt())
            }
        }

        // Optional toast line
        if (toastActive && toastText != null) {
            val ty = footerY1 - 13
            p.fill(contentX1, ty, contentX2, ty + 12, 0xCC0F1D2E.toInt())
            p.text(
                font,
                Component.literal(trimToWidth(font, toastText!!, contentW - 10)),
                contentX1 + 5,
                ty + 2,
                toastColor,
            )
        }

        // 6. Render Action Button Rows
        var by = footerY1 + 2
        for (row in btnRows) {
            var bx = contentX1
            for ((label, accent, action) in row) {
                val bw = font.width(label) + 10
                drawButton(p, font, bx, by, bx + bw, by + btnH, label, mouseX, mouseY, accent = accent, onClick = action)
                bx += bw + btnGap
            }
            by += btnH + 3
        }
    }

    private fun buildTabLines(
        events: List<dev.vibetranslate.core.diag.DiagnosticsEvent>,
        errors: List<dev.vibetranslate.core.diag.HookErrorRecord>,
        probes: List<dev.vibetranslate.core.diag.ProbeResult>,
    ): List<Pair<String, Int>> {
        val out = ArrayList<Pair<String, Int>>()
        when (activeTab) {
            LogTab.EVENTS -> {
                if (events.isEmpty()) {
                    out.add("暂无运行事件。进入世界、触发翻译或点击「连通探测」后将在此实时显示。" to 0xFF64748B.toInt())
                } else {
                    for (ev in events) {
                        val ts = SHORT_FMT.format(Instant.ofEpochMilli(ev.timestampMs).atZone(ZoneId.systemDefault()))
                        val line = if (ev.detail.isNotEmpty()) {
                            "[$ts][${ev.category.name}] ${ev.summary} · ${ev.detail}"
                        } else {
                            "[$ts][${ev.category.name}] ${ev.summary}"
                        }
                        val color = when {
                            ev.level == "ERROR" -> 0xFFF87171.toInt()
                            ev.level == "WARN" -> 0xFFFBBF24.toInt()
                            ev.category == DiagnosticsEventCategory.BOUNDARY -> 0xFF38BDF8.toInt()
                            ev.category == DiagnosticsEventCategory.JEV -> 0xFFC084FC.toInt()
                            else -> 0xFFCBD5E1.toInt()
                        }
                        out.add(line to color)
                    }
                }
            }
            LogTab.ERRORS -> {
                if (errors.isEmpty()) {
                    out.add("✓ 当前会话零 Hook 异常！" to 0xFF4ADE80.toInt())
                } else {
                    for (err in errors) {
                        val ts = SHORT_FMT.format(Instant.ofEpochMilli(err.lastTimestampMs).atZone(ZoneId.systemDefault()))
                        out.add("[$ts] ${err.surface} (x${err.count}) -> ${err.errorClass}: ${err.message}" to 0xFFF87171.toInt())
                        for (frame in err.stackPreview.lines().filter { it.isNotBlank() }) {
                            out.add("  $frame" to 0xFF94A3B8.toInt())
                        }
                    }
                }
            }
            LogTab.PROBES -> {
                if (probes.isEmpty()) {
                    out.add("尚未执行探测。请点击下方「⚡ 连通探测」实测代理与各翻译源延迟。" to 0xFF64748B.toInt())
                } else {
                    for (pr in probes) {
                        val icon = if (pr.ok) "✓" else "✕"
                        val col = if (pr.ok) 0xFF4ADE80.toInt() else 0xFFF87171.toInt()
                        out.add("$icon [${pr.target}] (${pr.latencyMs}ms) — ${pr.detail}" to col)
                    }
                }
            }
        }
        return out
    }

    private fun triggerExportDiag() {
        showToast("正在生成脱敏诊断报告...", 0xFF38BDF8.toInt())
        ClientSessionRuntime.exportDiagnosticsReportAsync(revealInOs = true) { path, revealed, err ->
            val mc = Minecraft.getInstance()
            mc.execute {
                if (path != null) {
                    val suffix = if (revealed) "（已在系统文件夹中高亮）" else "（请手动打开该路径）"
                    showToast("已导出: ${path.fileName} $suffix", 0xFF4ADE80.toInt(), 6_000L)
                    InboundChatHook.postInternalSystemNotice(
                        Component.literal("[Vibe] 诊断报告已导出：$path $suffix").withStyle(ChatFormatting.GREEN),
                    )
                } else {
                    showToast("导出失败: ${err ?: "未知错误"}", 0xFFF87171.toInt(), 5_000L)
                }
            }
        }
    }

    private fun triggerProbe() {
        if (ClientSessionRuntime.probeInProgress) return
        activeTab = LogTab.PROBES
        scrollOffset = 0
        showToast("正在异步探测代理、Bilibili 9B、Edge、Google 与词元跳动...", 0xFF38BDF8.toInt())
        ClientSessionRuntime.runConnectivityProbeAsync { results ->
            val ok = results.count { it.ok }
            Minecraft.getInstance().execute {
                showToast("连通性探测完成：$ok/${results.size} 项正常", if (ok == results.size) 0xFF4ADE80.toInt() else 0xFFFBBF24.toInt())
            }
        }
    }

    private fun toggleTrace() {
        val next = !ClientSessionRuntime.diagnostics.liveTraceEnabled
        ClientSessionRuntime.diagnostics.liveTraceEnabled = next
        ClientSessionRuntime.diagnostics.recordEvent(
            category = DiagnosticsEventCategory.UX,
            level = "INFO",
            summary = "Live trace ${if (next) "ENABLED" else "DISABLED"}",
        )
        showToast(
            if (next) "已开启实时链路 Trace（输出至 logs/latest.log）" else "已关闭实时链路 Trace",
            if (next) 0xFF4ADE80.toInt() else 0xFF94A3B8.toInt(),
        )
    }

    private fun drawCard(p: UiPainter, x1: Int, y1: Int, x2: Int, y2: Int) {
        p.fill(x1, y1, x2, y2, 0xFF101827.toInt())
        p.fill(x1, y1, x2, y1 + 1, 0xFF1F2D42.toInt())
        p.fill(x1, y2 - 1, x2, y2, 0xFF1F2D42.toInt())
        p.fill(x1, y1, x1 + 1, y2, 0xFF1F2D42.toInt())
        p.fill(x2 - 1, y1, x2, y2, 0xFF1F2D42.toInt())
    }

    private fun drawButton(
        p: UiPainter,
        font: Font,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        label: String,
        mouseX: Int,
        mouseY: Int,
        accent: Boolean,
        onClick: () -> Unit,
    ) {
        val hovered = mouseX in x1..x2 && mouseY in y1..y2
        val bg = when {
            hovered && accent -> 0xFF0284C7.toInt()
            accent -> 0xFF0369A1.toInt()
            hovered -> 0xFF283548.toInt()
            else -> 0xFF162032.toInt()
        }
        val border = if (hovered || accent) 0xFF38BDF8.toInt() else 0xFF283548.toInt()
        p.fill(x1, y1, x2, y2, border)
        p.fill(x1 + 1, y1 + 1, x2 - 1, y2 - 1, bg)
        val tw = font.width(label)
        val tx = x1 + ((x2 - x1 - tw) / 2).coerceAtLeast(3)
        val ty = y1 + ((y2 - y1 - 8) / 2).coerceAtLeast(2)
        p.text(font, Component.literal(label), tx, ty, if (hovered || accent) 0xFFFFFFFF.toInt() else 0xFFE2E8F0.toInt())
        clickRegions.add(ClickRegion(x1, y1, x2, y2, onClick))
    }

    private fun trimToWidth(font: Font, text: String, maxWidth: Int): String {
        if (maxWidth <= 12) return ""
        if (font.width(text) <= maxWidth) return text
        val ellipsis = "..."
        val targetW = (maxWidth - font.width(ellipsis)).coerceAtLeast(8)
        return font.plainSubstrByWidth(text, targetW) + ellipsis
    }

    private fun closeSelf() {
        val mc = Minecraft.getInstance()
        //? if >=26.2 {
        mc.gui.setScreen(null)
        //?}
        //? if <26.2 {
        /*mc.setScreen(null)
        *///?}
    }

    companion object {
        private val SHORT_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")

        fun openOnMainThread() {
            val mc = Minecraft.getInstance() ?: return
            mc.execute {
                //? if >=26.2 {
                mc.gui.setScreen(DeveloperDiagnosticsScreen())
                //?}
                //? if <26.2 {
                /*mc.setScreen(DeveloperDiagnosticsScreen())
                *///?}
            }
        }
    }
}
