package dev.vibetranslate.common.ux

import com.mojang.blaze3d.platform.InputConstants
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.hook.InboundChatHook
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook
import kotlin.math.tan
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.world.entity.player.Player
import net.minecraft.world.scores.PlayerTeam
import org.joml.Quaternionf
import org.joml.Vector3f
//? if >=1.21.1 {
import net.minecraft.world.scores.DisplaySlot
//?}
//? if >=26.2 {
import net.minecraft.client.gui.GuiGraphicsExtractor
//?}
//? if <26.2 {
/*import net.minecraft.client.gui.GuiGraphics
*///?}
//? if >=1.21.11 {
import net.minecraft.client.input.CharacterEvent
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
//?}

/**
 * Crosshair / In-World Double-Tap `Alt` (Hold 2nd) Client-Only Screen-Freeze Controller.
 *
 * - Single-hold `Alt`: pure 0ms original-text peek without interrupting movement or camera!
 * - Double-Tap `Alt` (tap `Alt` once, then press & hold `Alt` a second time within 420ms):
 *   opens the 100% transparent, non-pausing [HudAltInspectScreen] (client-only cursor/overlay freeze,
 *   never pauses/freezes player or server ticks). Releasing `Alt` (when not typing in a popover),
 *   pressing `Esc`, or right-clicking empty space snaps back to normal crosshair view immediately!
 */
object HudAltInspectController {

    private const val DOUBLE_TAP_WINDOW_MS = 420L
    private const val FIRST_TAP_MAX_DURATION_MS = 320L
    private const val SECOND_HOLD_MIN_MS = 80L

    private var prevAltDown: Boolean = false
    private var pressStartMs: Long = 0L
    private var lastShortTapReleaseMs: Long = 0L
    private var secondPressActive: Boolean = false
    private var suppressUntilAltRelease: Boolean = false

    fun onClientTick() {
        val mc = Minecraft.getInstance() ?: return
        if (mc.level == null) {
            resetState()
            return
        }

        val altDown = PlatformInputBridge.isAltDown()
        val now = System.currentTimeMillis()

        if (!mc.isWindowActive) {
            prevAltDown = altDown
            secondPressActive = false
            return
        }

        if (altDown && !prevAltDown) {
            pressStartMs = now
            secondPressActive = (now - lastShortTapReleaseMs) in 1L..DOUBLE_TAP_WINDOW_MS
        } else if (!altDown && prevAltDown) {
            val heldDuration = now - pressStartMs
            if (!secondPressActive && heldDuration in 1L..FIRST_TAP_MAX_DURATION_MS) {
                lastShortTapReleaseMs = now
            } else {
                lastShortTapReleaseMs = 0L
            }
            secondPressActive = false
            suppressUntilAltRelease = false
        }
        prevAltDown = altDown

        if (!altDown || !secondPressActive || suppressUntilAltRelease) {
            return
        }
        if (currentScreen(mc) != null) {
            return
        }

        if (now - pressStartMs >= SECOND_HOLD_MIN_MS) {
            lastShortTapReleaseMs = 0L
            InboundChatHook.syncChatAltPeek()
            setCurrentScreen(mc, HudAltInspectScreen())
        }
    }

    internal fun currentScreen(mc: Minecraft): Screen? {
        //? if >=26.2 {
        return mc.gui?.screen()
        //?}
        //? if <26.2 {
        /*return mc.screen
        *///?}
    }

    internal fun setCurrentScreen(mc: Minecraft, screen: Screen?) {
        //? if >=26.2 {
        mc.gui?.setScreen(screen)
        //?}
        //? if <26.2 {
        /*mc.setScreen(screen)
        *///?}
    }

    internal fun markDismissedManually() {
        suppressUntilAltRelease = true
        secondPressActive = false
        lastShortTapReleaseMs = 0L
    }

    private fun resetState() {
        prevAltDown = false
        pressStartMs = 0L
        lastShortTapReleaseMs = 0L
        secondPressActive = false
        suppressUntilAltRelease = false
    }
}

/**
 * 100% transparent, non-pausing Crosshair Alt-Freeze Inspection Screen.
 * Snapshots all visible HUD & 3D world text elements at the moment `Alt` is held, freezes them
 * in place with exact screen coordinates, and lets the player drag-select or click any term to annotate/vote.
 */
class HudAltInspectScreen : Screen(Component.literal("Vibe Translate · Alt 自由划词")) {

    private var frozenSpecs: List<InlineAnnotationOverlay.FrozenHudLineSpec> = emptyList()
    private var snapshotCaptured: Boolean = false

    override fun isPauseScreen(): Boolean = false

    override fun init() {
        super.init()
        if (!snapshotCaptured) {
            snapshotCaptured = true
            frozenSpecs = captureFrozenFrameSpecs()
        }
    }

    override fun removed() {
        super.removed()
        InlineAnnotationOverlay.onScreenClosed()
    }

    // 100% transparent — never darken or blur the live frozen game world!
    //? if >=26.2 {
    override fun extractBackground(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
        // intentionally transparent
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
        if (checkAutoExit()) return
        renderInspectOverlay(
            mouseX = mouseX,
            mouseY = mouseY,
            painter = object : InlineAnnotationOverlay.OverlayPainter {
                override fun fillRect(x1: Int, y1: Int, x2: Int, y2: Int, argb: Int) {
                    graphics.fill(x1, y1, x2, y2, argb)
                }

                override fun drawText(font: Font, text: Component, x: Int, y: Int, argb: Int) {
                    graphics.text(font, text, x, y, argb)
                }
            },
        )
    }
    //?}

    //? if >=1.21.1 && <26.2 {
    /*override fun renderBackground(graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        // intentionally transparent
    }
    *///?}

    //? if <=1.20.1 {
    /*override fun renderBackground(graphics: GuiGraphics) {
        // intentionally transparent
    }
    *///?}

    //? if <26.2 {
    /*override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        if (checkAutoExit()) return
        renderInspectOverlay(
            mouseX = mouseX,
            mouseY = mouseY,
            painter = object : InlineAnnotationOverlay.OverlayPainter {
                override fun fillRect(x1: Int, y1: Int, x2: Int, y2: Int, argb: Int) {
                    graphics.fill(x1, y1, x2, y2, argb)
                }

                override fun drawText(font: Font, text: Component, x: Int, y: Int, argb: Int) {
                    graphics.drawString(font, text, x, y, argb)
                }
            },
        )
    }
    *///?}

    //? if >=1.21.11 {
    override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean {
        if (InlineAnnotationOverlay.onMouseClicked(event.x(), event.y(), event.button())) return true
        if (event.button() == 1 && !InlineAnnotationOverlay.isKeepOriginalPeekActive()) {
            dismissImmediately()
            return true
        }
        return super.mouseClicked(event, doubleClick)
    }

    override fun mouseDragged(event: MouseButtonEvent, dragX: Double, dragY: Double): Boolean {
        if (InlineAnnotationOverlay.onMouseDragged(event.x(), event.y(), event.button())) return true
        return super.mouseDragged(event, dragX, dragY)
    }

    override fun mouseReleased(event: MouseButtonEvent): Boolean {
        if (InlineAnnotationOverlay.onMouseReleased(event.x(), event.y(), event.button())) return true
        return super.mouseReleased(event)
    }

    override fun keyPressed(event: KeyEvent): Boolean {
        if (handleKeyCode(event.key())) return true
        return super.keyPressed(event)
    }

    override fun charTyped(event: CharacterEvent): Boolean {
        val cp = event.codepoint()
        if (cp in 0..Character.MAX_VALUE.code && InlineAnnotationOverlay.onCharTyped(cp.toChar())) return true
        return super.charTyped(event)
    }
    //?}

    //? if <=1.21.4 {
    /*override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (InlineAnnotationOverlay.onMouseClicked(mouseX, mouseY, button)) return true
        if (button == 1 && !InlineAnnotationOverlay.isKeepOriginalPeekActive()) {
            dismissImmediately()
            return true
        }
        return super.mouseClicked(mouseX, mouseY, button)
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dragX: Double, dragY: Double): Boolean {
        if (InlineAnnotationOverlay.onMouseDragged(mouseX, mouseY, button)) return true
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY)
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (InlineAnnotationOverlay.onMouseReleased(mouseX, mouseY, button)) return true
        return super.mouseReleased(mouseX, mouseY, button)
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        if (handleKeyCode(keyCode)) return true
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun charTyped(codePoint: Char, modifiers: Int): Boolean {
        if (InlineAnnotationOverlay.onCharTyped(codePoint)) return true
        return super.charTyped(codePoint, modifiers)
    }
    *///?}

    private fun handleKeyCode(keyCode: Int): Boolean {
        if (InlineAnnotationOverlay.onKeyPressed(keyCode)) return true
        if (keyCode == InputConstants.KEY_ESCAPE) {
            dismissImmediately()
            return true
        }
        return false
    }

    private fun dismissImmediately() {
        HudAltInspectController.markDismissedManually()
        Minecraft.getInstance()?.let { HudAltInspectController.setCurrentScreen(it, null) }
    }

    private fun checkAutoExit(): Boolean {
        val mc = Minecraft.getInstance() ?: return true
        if (!mc.isWindowActive) {
            HudAltInspectController.markDismissedManually()
            HudAltInspectController.setCurrentScreen(mc, null)
            return true
        }
        val keepOpen = PlatformInputBridge.isAltDown() || InlineAnnotationOverlay.isKeepOriginalPeekActive()
        if (!keepOpen) {
            HudAltInspectController.setCurrentScreen(mc, null)
            return true
        }
        return false
    }

    private fun renderInspectOverlay(
        mouseX: Int,
        mouseY: Int,
        painter: InlineAnnotationOverlay.OverlayPainter,
    ) {
        val font = Minecraft.getInstance()?.font ?: return

        // Subtle 1px cyan frame around viewport indicating frozen crosshair inspect mode
        val frameColor = 0x7738E8C6
        painter.fillRect(0, 0, this.width, 1, frameColor)
        painter.fillRect(0, this.height - 1, this.width, this.height, frameColor)
        painter.fillRect(0, 0, 1, this.height, frameColor)
        painter.fillRect(this.width - 1, 0, this.width, this.height, frameColor)

        // Compact top status pill
        val countHint = if (frozenSpecs.isEmpty()) "当前画面无捕获文本" else "已冻结 ${frozenSpecs.size} 条 HUD/全息文本"
        val banner = Component.literal("✦ 双击 ALT 自由划词 · $countHint · 拖拽标注 / 点击高亮词查看 · 松开 Alt 或 Esc/右键秒回")
            .withStyle(ChatFormatting.AQUA)
        val bw = font.width(banner) + 14
        val bx = ((this.width - bw) / 2).coerceAtLeast(4)
        painter.fillRect(bx, 4, bx + bw, 17, 0xDF0F172A.toInt())
        painter.fillRect(bx, 4, bx + bw, 5, 0xCC38E8C6.toInt())
        painter.drawText(font, banner, bx + 7, 7, 0xFF7CE8FF.toInt())

        InlineAnnotationOverlay.renderFrozenHudOverlay(
            specs = frozenSpecs,
            screenWidth = this.width,
            screenHeight = this.height,
            mouseX = mouseX,
            mouseY = mouseY,
            painter = painter,
        )
    }

    private fun captureFrozenFrameSpecs(): List<InlineAnnotationOverlay.FrozenHudLineSpec> {
        val mc = Minecraft.getInstance() ?: return emptyList()
        val font = mc.font ?: return emptyList()
        val specs = ArrayList<InlineAnnotationOverlay.FrozenHudLineSpec>()

        // 1. Visible HUD Chat lines (bottom-left, exact vanilla coordinates)
        InboundChatHook.resolveChatBridge(mc)?.let { chatBridge ->
            val trimmed = chatBridge.`vibetranslate$getTrimmedMessages`()
            val scrollPos = chatBridge.`vibetranslate$getChatScrollbarPos`().coerceAtLeast(0)
            val scale = chatBridge.`vibetranslate$getChatScale`().coerceIn(0.1, 1.0)
            val lineH = chatBridge.`vibetranslate$getChatLineHeight`().coerceAtLeast(8)
            val linesPerPage = chatBridge.`vibetranslate$getChatLinesPerPage`().coerceIn(1, 12)
            val baseY = this.height - 40
            val visibleCount = minOf(linesPerPage, (trimmed.size - scrollPos).coerceAtLeast(0))
            for (i in 0 until visibleCount) {
                val msgLine = trimmed[i + scrollPos]
                val yTop = (baseY - (i + 1) * lineH * scale).toInt()
                val yBot = (baseY - i * lineH * scale).toInt()
                specs.add(
                    InlineAnnotationOverlay.FrozenHudLineSpec(
                        component = null,
                        formattedSeq = msgLine.content(),
                        x = 4,
                        y = yTop,
                        height = (yBot - yTop).coerceAtLeast(8),
                        scale = scale,
                        drawPillBackdrop = false, // vanilla HUD chat already draws under our transparent screen
                        drawText = false,
                    ),
                )
            }
        }

        // 2. Sidebar Scoreboard (right edge, exact vanilla MC layout, raw untranslated components)
        captureSidebarScoreboard(mc, font, specs)

        // 3. BossBars, ActionBar, Held-Item Name, Title & Subtitle
        val liveHud = WorldAndHudTranslationHook.snapshotRecentRawHud()
        var bossY = 22
        for (boss in liveHud.bossBars.take(4)) {
            val w = font.width(boss)
            specs.add(
                InlineAnnotationOverlay.FrozenHudLineSpec(
                    component = boss,
                    formattedSeq = null,
                    x = ((this.width - w) / 2).coerceAtLeast(6),
                    y = bossY,
                    height = 10,
                ),
            )
            bossY += 14
        }

        liveHud.title?.let { t ->
            val w = font.width(t)
            specs.add(
                InlineAnnotationOverlay.FrozenHudLineSpec(
                    component = t,
                    formattedSeq = null,
                    x = ((this.width - w) / 2).coerceAtLeast(6),
                    y = (this.height / 2) - 24,
                    height = 10,
                ),
            )
        }
        liveHud.subtitle?.let { sub ->
            val w = font.width(sub)
            specs.add(
                InlineAnnotationOverlay.FrozenHudLineSpec(
                    component = sub,
                    formattedSeq = null,
                    x = ((this.width - w) / 2).coerceAtLeast(6),
                    y = (this.height / 2) - 10,
                    height = 10,
                ),
            )
        }
        liveHud.actionBar?.let { ab ->
            val w = font.width(ab)
            specs.add(
                InlineAnnotationOverlay.FrozenHudLineSpec(
                    component = ab,
                    formattedSeq = null,
                    x = ((this.width - w) / 2).coerceAtLeast(6),
                    y = (this.height - 68).coerceAtLeast(24),
                    height = 10,
                ),
            )
        }
        liveHud.heldItem?.let { held ->
            val w = font.width(held)
            specs.add(
                InlineAnnotationOverlay.FrozenHudLineSpec(
                    component = held,
                    formattedSeq = null,
                    x = ((this.width - w) / 2).coerceAtLeast(6),
                    y = (this.height - 54).coerceAtLeast(36),
                    height = 10,
                ),
            )
        }

        // 4. 3D World Holograms / ArmorStand Nametags / Display.TextDisplay projected onto screen!
        captureProjected3dLabels(mc, font, liveHud.textDisplaysByEntityId, specs)

        return specs
    }

    private fun captureSidebarScoreboard(
        mc: Minecraft,
        font: Font,
        out: MutableList<InlineAnnotationOverlay.FrozenHudLineSpec>,
    ) {
        val level = mc.level ?: return
        val scoreboard = level.scoreboard

        //? if >=1.21.1 {
        val objective = scoreboard.getDisplayObjective(DisplaySlot.SIDEBAR) ?: return
        val titleComp = objective.displayName
        val ordered = scoreboard.listPlayerScores(objective)
            .filter { !it.isHidden }
            .sortedWith(compareByDescending<net.minecraft.world.scores.PlayerScoreEntry> { it.value }.thenBy { it.owner.lowercase() })
            .take(15)
        val rows = ordered.map { entry ->
            val team = scoreboard.getPlayersTeam(entry.owner)
            PlayerTeam.formatNameForTeam(team, entry.ownerName())
        }
        //?}
        //? if <=1.20.1 {
        /*val objective = scoreboard.getDisplayObjective(1) ?: return
        val titleComp = objective.displayName
        val ordered = scoreboard.getPlayerScores(objective)
            .filter { it.owner != null && !it.owner.startsWith("#") }
            .sortedWith(compareByDescending<net.minecraft.world.scores.Score> { it.score }.thenBy { it.owner.lowercase() })
            .take(15)
        val rows = ordered.map { score ->
            val team = scoreboard.getPlayersTeam(score.owner)
            PlayerTeam.formatNameForTeam(team, Component.literal(score.owner))
        }
        *///?}

        val allLines = ArrayList<Component>(rows.size + 1)
        allLines.add(titleComp)
        allLines.addAll(rows)
        val maxW = allLines.maxOfOrNull { font.width(it) }?.coerceAtLeast(40) ?: return
        val totalH = allLines.size * 10
        val startX = (this.width - maxW - 8).coerceAtLeast(6)
        val startY = ((this.height - totalH) / 2).coerceIn(22, (this.height - totalH - 12).coerceAtLeast(22))

        allLines.forEachIndexed { idx, comp ->
            if (comp.string.isNotBlank()) {
                out.add(
                    InlineAnnotationOverlay.FrozenHudLineSpec(
                        component = comp,
                        formattedSeq = null,
                        x = startX,
                        y = startY + idx * 10,
                        height = 10,
                        drawPillBackdrop = true,
                        drawText = true,
                    ),
                )
            }
        }
    }

    private fun captureProjected3dLabels(
        mc: Minecraft,
        font: Font,
        textDisplaysByEntityId: Map<Int, Component>,
        out: MutableList<InlineAnnotationOverlay.FrozenHudLineSpec>,
    ) {
        val level = mc.level ?: return
        //? if >=26.2 {
        val camera = mc.gameRenderer?.mainCamera() ?: return
        //?}
        //? if <26.2 {
        /*val camera = mc.gameRenderer?.mainCamera ?: return
        *///?}
        //? if >=1.21.11 {
        val camPos = camera.position()
        //?}
        //? if <=1.21.4 {
        /*val camPos = camera.position
        *///?}
        val invRot = Quaternionf(camera.rotation()).conjugate()
        val fovDeg = (mc.options?.fov()?.get() ?: 70).toDouble().coerceIn(30.0, 120.0)
        val halfTanY = tan(Math.toRadians(fovDeg * 0.5))
        val aspect = this.width.toDouble() / this.height.coerceAtLeast(1).toDouble()
        val halfTanX = halfTanY * aspect

        data class ProjectedLabel(val comp: Component, val sx: Int, val sy: Int, val distSq: Double)
        val projected = ArrayList<ProjectedLabel>()

        for (entity in level.entitiesForRendering()) {
            if (entity is Player) continue
            val rawLabel: Component? = textDisplaysByEntityId[entity.id]
                ?: entity.customName?.takeIf { it.string.isNotBlank() }
            if (rawLabel == null || rawLabel.string.isBlank()) continue

            val dx = entity.x - camPos.x
            val dy = (entity.y + entity.bbHeight + 0.35) - camPos.y
            val dz = entity.z - camPos.z
            val distSq = dx * dx + dy * dy + dz * dz
            if (distSq > 26.0 * 26.0 || distSq < 0.25) continue

            val v = Vector3f(dx.toFloat(), dy.toFloat(), dz.toFloat())
            invRot.transform(v)
            // In Minecraft camera space, forward is -Z, right is +X, up is +Y
            val depth = -v.z.toDouble()
            if (depth <= 0.2) continue

            val ndcX = (v.x.toDouble() / (depth * halfTanX))
            val ndcY = (v.y.toDouble() / (depth * halfTanY))
            if (ndcX < -0.95 || ndcX > 0.95 || ndcY < -0.92 || ndcY > 0.92) continue

            val screenX = ((ndcX + 1.0) * 0.5 * this.width).toInt()
            val screenY = ((1.0 - ndcY) * 0.5 * this.height).toInt()

            // Split multi-line TextDisplay components cleanly into selectable rows
            val plainLines = rawLabel.string.split('\n')
            if (plainLines.size <= 1) {
                projected.add(ProjectedLabel(rawLabel, screenX, screenY, distSq))
            } else {
                plainLines.forEachIndexed { lineIdx, txt ->
                    if (txt.isNotBlank()) {
                        projected.add(
                            ProjectedLabel(
                                Component.literal(txt).withStyle(rawLabel.style),
                                screenX,
                                screenY + lineIdx * 10,
                                distSq,
                            ),
                        )
                    }
                }
            }
        }

        // Keep up to 18 closest projected 3D labels & gently de-overlap vertically
        val placedRects = ArrayList<IntArray>()
        for (item in projected.sortedBy { it.distSq }.take(18)) {
            val w = font.width(item.comp)
            val x = (item.sx - w / 2).coerceIn(6, (this.width - w - 6).coerceAtLeast(6))
            var y = item.sy.coerceIn(22, (this.height - 20).coerceAtLeast(22))
            for (attempt in 0 until 6) {
                val collides = placedRects.any { r ->
                    x < r[2] + 4 && x + w + 4 > r[0] && y < r[3] + 2 && y + 11 > r[1]
                }
                if (!collides) break
                y = (y + 12).coerceAtMost((this.height - 16).coerceAtLeast(22))
            }
            placedRects.add(intArrayOf(x, y, x + w, y + 10))
            out.add(
                InlineAnnotationOverlay.FrozenHudLineSpec(
                    component = item.comp,
                    formattedSeq = null,
                    x = x,
                    y = y,
                    height = 10,
                    drawPillBackdrop = true,
                    drawText = true,
                ),
            )
        }
    }
}
