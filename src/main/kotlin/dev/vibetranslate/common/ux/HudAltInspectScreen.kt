package dev.vibetranslate.common.ux

import com.mojang.blaze3d.platform.InputConstants
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.hook.InboundChatHook
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook
import dev.vibetranslate.core.pipeline.FancyFontNormalizer
import kotlin.math.tan
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.block.entity.SignBlockEntity
import org.joml.Quaternionf
import org.joml.Vector3f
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
 * Crosshair / In-World Double-Tap `Alt` (Hold 2nd) Client-Only 3D Text Inspect Controller.
 *
 * - Single-hold `Alt`: pure 0ms original-text peek without interrupting movement or camera!
 * - Double-Tap `Alt` (tap `Alt` once, then press & hold `Alt` a second time within 420ms):
 *   opens the 100% transparent, non-pausing [HudAltInspectScreen] dedicated exclusively to
 *   **3D in-world text** (Holograms, ArmorStand Nametags, `Display.TextDisplay`, and 3D Signs).
 *   Never duplicates or obstructs 2D HUD elements (BossBar, ActionBar, Hotbar, Title, Chat).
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
 * 100% transparent, non-pausing Crosshair Double-Tap `Alt` 3D Text Inspection Screen.
 *
 * Exclusively projects and freezes **in-world 3D text** (3D Signs / Hanging Signs, ArmorStand Holograms,
 * Named Non-Player Entities, and `Display.TextDisplay` entities) onto their exact 2D screen coordinates
 * so players can drag-select or click words to annotate/vote — leaving 2D HUD bars (BossBar, ActionBar,
 * Hotbar, Title) completely untouched and unobstructed!
 */
class HudAltInspectScreen : Screen(Component.literal("Vibe Translate · 3D 自由划词")) {

    private var frozenSpecs: List<InlineAnnotationOverlay.FrozenHudLineSpec> = emptyList()
    private var capturedObjectCount: Int = 0
    private var snapshotCaptured: Boolean = false

    override fun isPauseScreen(): Boolean = false

    override fun init() {
        super.init()
        if (!snapshotCaptured) {
            snapshotCaptured = true
            frozenSpecs = captureProjected3dWorldSpecs()
        }
    }

    override fun removed() {
        super.removed()
        InlineAnnotationOverlay.onScreenClosed()
    }

    // 100% transparent — never darken or blur the live game world!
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

        // Minimal unobtrusive top pill (zero border clutter, zero 2D HUD obstruction)
        val countHint = if (capturedObjectCount == 0) {
            "当前视野内未发现 3D 悬浮字或告示牌"
        } else {
            "捕获 $capturedObjectCount 处 3D 悬浮字/告示牌"
        }
        val banner = Component.literal("✦ 3D 划词标注 · $countHint · 拖选标注 / 点击高亮词 · 松开 Alt 或 Esc 返回")
            .withStyle(ChatFormatting.AQUA)
        val bw = font.width(banner) + 14
        val bx = ((this.width - bw) / 2).coerceAtLeast(4)
        painter.fillRect(bx, 4, bx + bw, 16, 0xD80F172A.toInt())
        painter.fillRect(bx, 4, bx + bw, 5, 0xCC38E8C6.toInt())
        painter.drawText(font, banner, bx + 7, 6, 0xFF7CE8FF.toInt())

        InlineAnnotationOverlay.renderFrozenHudOverlay(
            specs = frozenSpecs,
            screenWidth = this.width,
            screenHeight = this.height,
            mouseX = mouseX,
            mouseY = mouseY,
            painter = painter,
        )
    }

    private data class Projected3dBlock(
        val lines: List<Component>,
        val anchorX: Int,
        val anchorY: Int,
        val distSq: Double,
    )

    private fun captureProjected3dWorldSpecs(): List<InlineAnnotationOverlay.FrozenHudLineSpec> {
        val mc = Minecraft.getInstance() ?: return emptyList()
        val font = mc.font ?: return emptyList()
        val level = mc.level ?: return emptyList()
        val player = mc.player ?: return emptyList()
        //? if >=26.2 {
        val camera = mc.gameRenderer?.mainCamera() ?: return emptyList()
        //?}
        //? if <26.2 {
        /*val camera = mc.gameRenderer?.mainCamera ?: return emptyList()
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

        fun projectWorldPoint(wx: Double, wy: Double, wz: Double, maxDistSq: Double): Triple<Int, Int, Double>? {
            val dx = wx - camPos.x
            val dy = wy - camPos.y
            val dz = wz - camPos.z
            val distSq = dx * dx + dy * dy + dz * dz
            if (distSq > maxDistSq || distSq < 0.25) return null

            val v = Vector3f(dx.toFloat(), dy.toFloat(), dz.toFloat())
            invRot.transform(v)
            val depth = -v.z.toDouble()
            if (depth <= 0.2) return null

            val ndcX = v.x.toDouble() / (depth * halfTanX)
            val ndcY = v.y.toDouble() / (depth * halfTanY)
            if (ndcX < -0.96 || ndcX > 0.96 || ndcY < -0.92 || ndcY > 0.92) return null

            val sx = ((ndcX + 1.0) * 0.5 * this.width).toInt()
            val sy = ((1.0 - ndcY) * 0.5 * this.height).toInt()
            return Triple(sx, sy, distSq)
        }

        val blocks = ArrayList<Projected3dBlock>()
        val textDisplaysByEntityId = WorldAndHudTranslationHook.snapshotRecentRawHud().textDisplaysByEntityId

        // 1. 3D Holograms / ArmorStand Nametags / Named Non-Player Entities / Display.TextDisplay
        for (entity in level.entitiesForRendering()) {
            if (entity is Player) continue
            val rawLabel: Component? = textDisplaysByEntityId[entity.id]
                ?: entity.customName?.takeIf { it.string.isNotBlank() }
            if (rawLabel == null) continue

            val splitLines = extractReadableLines(rawLabel)
            if (splitLines.isEmpty()) continue

            val proj = projectWorldPoint(entity.x, entity.y + entity.bbHeight + 0.35, entity.z, 26.0 * 26.0)
                ?: continue
            blocks.add(Projected3dBlock(splitLines, proj.first, proj.second, proj.third))
        }

        // 2. 3D Signs & Hanging Signs in loaded chunks around player (within 20 blocks)
        val centerChunkX = player.blockPosition().x shr 4
        val centerChunkZ = player.blockPosition().z shr 4
        val chunkSource = level.chunkSource
        for (cx in (centerChunkX - 2)..(centerChunkX + 2)) {
            for (cz in (centerChunkZ - 2)..(centerChunkZ + 2)) {
                val chunk = chunkSource.getChunk(cx, cz, false) ?: continue
                for (be in chunk.blockEntities.values) {
                    if (be !is SignBlockEntity) continue
                    val pos = be.blockPos
                    val proj = projectWorldPoint(pos.x + 0.5, pos.y + 0.65, pos.z + 0.5, 20.0 * 20.0)
                        ?: continue

                    //? if >=26.3 {
                    val signText = be.getText(be.getSlotPlayerIsFacing(player))
                    //?}
                    //? if <=26.2 {
                    /*val signText = if (be.isFacingFrontText(player)) be.frontText else be.backText
                    *///?}
                    val readableSignLines = signText.getMessages(false)
                        .filter { FancyFontNormalizer.containsTranslatableLetter(it.string) }
                    if (readableSignLines.isEmpty()) continue

                    blocks.add(Projected3dBlock(readableSignLines, proj.first, proj.second, proj.third))
                }
            }
        }

        // Place up to 16 closest 3D text blocks cleanly on screen (strictly avoiding bottom hotbar & top banner)
        val out = ArrayList<InlineAnnotationOverlay.FrozenHudLineSpec>()
        val placedRects = ArrayList<IntArray>()
        val safeTopY = 22
        val safeBottomY = (this.height - 54).coerceAtLeast(safeTopY + 20)

        var placedObjects = 0
        for (block in blocks.sortedBy { it.distSq }.take(16)) {
            val blockW = block.lines.maxOfOrNull { font.width(it) }?.coerceAtLeast(24) ?: continue
            val blockH = block.lines.size * 10
            val x = (block.anchorX - blockW / 2).coerceIn(6, (this.width - blockW - 6).coerceAtLeast(6))
            var y = (block.anchorY - blockH / 2).coerceIn(safeTopY, (safeBottomY - blockH).coerceAtLeast(safeTopY))

            for (attempt in 0 until 8) {
                val collides = placedRects.any { r ->
                    x < r[2] + 6 && x + blockW + 6 > r[0] && y < r[3] + 4 && y + blockH + 4 > r[1]
                }
                if (!collides) break
                val nextY = y + blockH + 6
                y = if (nextY + blockH <= safeBottomY) nextY else (y - blockH - 6).coerceAtLeast(safeTopY)
            }
            placedRects.add(intArrayOf(x, y, x + blockW, y + blockH))
            placedObjects++

            block.lines.forEachIndexed { idx, lineComp ->
                val lineW = font.width(lineComp)
                val centeredX = x + ((blockW - lineW) / 2).coerceAtLeast(0)
                out.add(
                    InlineAnnotationOverlay.FrozenHudLineSpec(
                        component = lineComp,
                        formattedSeq = null,
                        x = centeredX,
                        y = y + idx * 10,
                        height = 10,
                        drawPillBackdrop = true,
                        drawText = true,
                    ),
                )
            }
        }
        capturedObjectCount = placedObjects
        return out
    }

    private fun extractReadableLines(comp: Component): List<Component> {
        val raw = comp.string
        if (!FancyFontNormalizer.containsTranslatableLetter(raw)) return emptyList()
        if (!raw.contains('\n')) return listOf(comp)
        return raw.split('\n')
            .filter { FancyFontNormalizer.containsTranslatableLetter(it) }
            .map { Component.literal(it).withStyle(comp.style) }
    }
}
