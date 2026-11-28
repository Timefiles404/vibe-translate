package dev.vibetranslate.common.ux

import com.mojang.blaze3d.platform.InputConstants
import dev.vibetranslate.common.bridge.PlatformInputBridge
import dev.vibetranslate.common.hook.InboundChatHook
import dev.vibetranslate.common.hook.WorldAndHudTranslationHook
import dev.vibetranslate.common.runtime.ClientSessionRuntime
import dev.vibetranslate.core.pipeline.FancyFontNormalizer
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.util.FormattedCharSequence
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.block.entity.HangingSignBlockEntity
import net.minecraft.world.level.block.entity.SignBlockEntity
import net.minecraft.world.level.block.state.properties.BlockStateProperties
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
 * Crosshair / In-World Double-Tap `Alt` (Hold 2nd) Client-Only 3D Perspective Text Inspect Controller.
 *
 * - Single-hold `Alt`: pure 0ms original-text peek without interrupting movement or camera!
 * - Double-Tap `Alt` (tap `Alt` once, then press & hold `Alt` a second time within 420ms):
 *   opens the 100% transparent, non-pausing [HudAltInspectScreen] which projects true 3D perspective
 *   word-selection quads directly onto live in-world 3D Signs and 3D Holograms — with ZERO flat
 *   duplicate text boxes and ZERO 2D HUD obstruction!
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
        ClientSessionRuntime.onClientTickSync()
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

    internal fun isInspectScreenOpen(): Boolean {
        val mc = Minecraft.getInstance() ?: return false
        return currentScreen(mc) is HudAltInspectScreen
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
 * 100% transparent, non-pausing Crosshair Double-Tap `Alt` 3D Perspective Inspection Screen.
 *
 * Computes the exact 3D world-space plane corners for every visible 3D Sign (wall/standing/hanging,
 * front & back face aware) and 3D Hologram / ArmorStand Nametag / `Display.TextDisplay` billboard,
 * projecting true perspective quadrilaterals directly over the live 3D text with zero flat duplication!
 */
class HudAltInspectScreen : Screen(Component.literal("Vibe Translate · 3D 立体划词")) {

    private var perspectiveSpecs: List<InlineAnnotationOverlay.Perspective3dLineSpec> = emptyList()
    private var capturedObjectCount: Int = 0
    private var snapshotCaptured: Boolean = false

    override fun isPauseScreen(): Boolean = false

    override fun init() {
        super.init()
        if (!snapshotCaptured) {
            snapshotCaptured = true
            perspectiveSpecs = captureProjected3dQuads()
        }
    }

    override fun removed() {
        super.removed()
        InlineAnnotationOverlay.onScreenClosed()
        HudCompanionOverlay.onFreezeScreenClosed()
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
            companionPainter = object : HudCompanionOverlay.CompanionPainter {
                override fun fillRect(x1: Int, y1: Int, x2: Int, y2: Int, argb: Int) {
                    graphics.fill(x1, y1, x2, y2, argb)
                }

                override fun drawText(font: Font, text: Component, x: Int, y: Int, argb: Int) {
                    graphics.text(font, text, x, y, argb)
                }

                override fun drawSequence(font: Font, seq: FormattedCharSequence, x: Int, y: Int, argb: Int) {
                    graphics.text(font, seq, x, y, argb)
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
            companionPainter = object : HudCompanionOverlay.CompanionPainter {
                override fun fillRect(x1: Int, y1: Int, x2: Int, y2: Int, argb: Int) {
                    graphics.fill(x1, y1, x2, y2, argb)
                }

                override fun drawText(font: Font, text: Component, x: Int, y: Int, argb: Int) {
                    graphics.drawString(font, text, x, y, argb)
                }

                override fun drawSequence(font: Font, seq: FormattedCharSequence, x: Int, y: Int, argb: Int) {
                    graphics.drawString(font, seq, x, y, argb)
                }
            },
        )
    }
    *///?}

    //? if >=1.21.11 {
    override fun mouseClicked(event: MouseButtonEvent, doubleClick: Boolean): Boolean {
        if (HudCompanionOverlay.onFreezeMouseClicked(event.x(), event.y(), event.button())) return true
        if (InlineAnnotationOverlay.onMouseClicked(event.x(), event.y(), event.button())) return true
        if (event.button() == 1 && !InlineAnnotationOverlay.isKeepOriginalPeekActive() && !HudCompanionOverlay.isInteractingInFreeze()) {
            dismissImmediately()
            return true
        }
        return super.mouseClicked(event, doubleClick)
    }

    override fun mouseDragged(event: MouseButtonEvent, dragX: Double, dragY: Double): Boolean {
        if (HudCompanionOverlay.onFreezeMouseDragged(event.x(), event.y(), event.button(), this.width, this.height)) return true
        if (InlineAnnotationOverlay.onMouseDragged(event.x(), event.y(), event.button())) return true
        return super.mouseDragged(event, dragX, dragY)
    }

    override fun mouseReleased(event: MouseButtonEvent): Boolean {
        if (HudCompanionOverlay.onFreezeMouseReleased(event.x(), event.y(), event.button(), this.width, this.height)) return true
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
        if (HudCompanionOverlay.onFreezeMouseClicked(mouseX, mouseY, button)) return true
        if (InlineAnnotationOverlay.onMouseClicked(mouseX, mouseY, button)) return true
        if (button == 1 && !InlineAnnotationOverlay.isKeepOriginalPeekActive() && !HudCompanionOverlay.isInteractingInFreeze()) {
            dismissImmediately()
            return true
        }
        return super.mouseClicked(mouseX, mouseY, button)
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dragX: Double, dragY: Double): Boolean {
        if (HudCompanionOverlay.onFreezeMouseDragged(mouseX, mouseY, button, this.width, this.height)) return true
        if (InlineAnnotationOverlay.onMouseDragged(mouseX, mouseY, button)) return true
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY)
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (HudCompanionOverlay.onFreezeMouseReleased(mouseX, mouseY, button, this.width, this.height)) return true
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
            if (HudCompanionOverlay.isTweakPopoverOpen()) {
                HudCompanionOverlay.onFreezeScreenClosed()
                return true
            }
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
        val keepOpen = PlatformInputBridge.isAltDown() ||
            InlineAnnotationOverlay.isKeepOriginalPeekActive() ||
            HudCompanionOverlay.isInteractingInFreeze()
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
        companionPainter: HudCompanionOverlay.CompanionPainter,
    ) {
        val font = Minecraft.getInstance()?.font ?: return

        val countHint = if (capturedObjectCount == 0) {
            "无 3D 文本"
        } else {
            "$capturedObjectCount 处 3D 文本"
        }
        val banner = Component.literal("✦ 定格划词 · $countHint · 松开 Alt/Esc 返回")
            .withStyle(ChatFormatting.AQUA)
        val rightReserve = HudCompanionOverlay.settingsPillReservedWidthPx(font)
        val bw = font.width(banner) + 12
        val maxRight = (this.width - rightReserve - 4).coerceAtLeast(bw + 4)
        val bx = ((this.width - bw) / 2).coerceAtMost(maxRight - bw).coerceAtLeast(4)
        painter.fillRect(bx, 4, bx + bw, 16, 0xD80F172A.toInt())
        painter.fillRect(bx, 4, bx + bw, 5, 0xCC38E8C6.toInt())
        painter.drawText(font, banner, bx + 6, 6, 0xFF7CE8FF.toInt())

        InlineAnnotationOverlay.renderPerspective3dOverlay(
            specs = perspectiveSpecs,
            screenWidth = this.width,
            screenHeight = this.height,
            mouseX = mouseX,
            mouseY = mouseY,
            painter = painter,
        )

        HudCompanionOverlay.renderInFreezeInspect(
            painter = companionPainter,
            screenWidth = this.width,
            screenHeight = this.height,
            mouseX = mouseX,
            mouseY = mouseY,
        )
    }

    private fun captureProjected3dQuads(): List<InlineAnnotationOverlay.Perspective3dLineSpec> {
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
        val camRot = Quaternionf(camera.rotation())
        val invRot = Quaternionf(camRot).conjugate()
        val fovDeg = (mc.options?.fov()?.get() ?: 70).toDouble().coerceIn(30.0, 120.0)
        val halfTanY = tan(Math.toRadians(fovDeg * 0.5))
        val aspect = this.width.toDouble() / this.height.coerceAtLeast(1).toDouble()
        val halfTanX = halfTanY * aspect

        fun projectPoint(p: Vector3f): Pair<Float, Float>? {
            val v = Vector3f(
                (p.x - camPos.x).toFloat(),
                (p.y - camPos.y).toFloat(),
                (p.z - camPos.z).toFloat(),
            )
            invRot.transform(v)
            val depth = -v.z.toDouble()
            if (depth <= 0.12) return null
            val ndcX = v.x.toDouble() / (depth * halfTanX)
            val ndcY = v.y.toDouble() / (depth * halfTanY)
            if (ndcX < -1.25 || ndcX > 1.25 || ndcY < -1.25 || ndcY > 1.25) return null
            val sx = ((ndcX + 1.0) * 0.5 * this.width).toFloat()
            val sy = ((1.0 - ndcY) * 0.5 * this.height).toFloat()
            return sx to sy
        }

        fun projectWorldQuad(
            center: Vector3f,
            rightAxis: Vector3f,
            upAxis: Vector3f,
            leftB: Float,
            rightB: Float,
            topB: Float,
            botB: Float,
        ): InlineAnnotationOverlay.Quad2D? {
            fun corner(r: Float, u: Float): Vector3f = Vector3f(
                center.x + rightAxis.x * r + upAxis.x * u,
                center.y + rightAxis.y * r + upAxis.y * u,
                center.z + rightAxis.z * r + upAxis.z * u,
            )
            val tl = projectPoint(corner(leftB, topB)) ?: return null
            val tr = projectPoint(corner(rightB, topB)) ?: return null
            val br = projectPoint(corner(rightB, botB)) ?: return null
            val bl = projectPoint(corner(leftB, botB)) ?: return null
            val q = InlineAnnotationOverlay.Quad2D(tl.first, tl.second, tr.first, tr.second, br.first, br.second, bl.first, bl.second)
            val bbox = q.boundingBox()
            // Ignore quads completely off-screen or smaller than 6x3 pixels
            if (bbox[2] < 0 || bbox[0] > this.width || bbox[3] < 16 || bbox[1] > this.height) return null
            if (bbox[2] - bbox[0] < 6 || bbox[3] - bbox[1] < 3) return null
            return q
        }

        val out = ArrayList<InlineAnnotationOverlay.Perspective3dLineSpec>()
        var objectsFound = 0

        // 1. 3D Holograms / ArmorStand Nametags / Named Non-Player Entities / Display.TextDisplay (Billboard plane)
        val billboardRight = Vector3f(1f, 0f, 0f).rotate(camRot)
        val billboardUp = Vector3f(0f, 1f, 0f).rotate(camRot)
        val textDisplaysByEntityId = WorldAndHudTranslationHook.snapshotRecentRawHud().textDisplaysByEntityId
        val nametagPixelScale = 0.025f // Minecraft standard 1/40 block per font pixel for entity nametags

        for (entity in level.entitiesForRendering()) {
            if (entity is Player) continue
            val rawLabel: Component? = textDisplaysByEntityId[entity.id]
                ?: entity.customName?.takeIf { it.string.isNotBlank() }
            if (rawLabel == null) continue

            val splitLines = extractReadableLines(rawLabel)
            if (splitLines.isEmpty()) continue

            val dx = entity.x - camPos.x
            val dy = (entity.y + entity.bbHeight + 0.35) - camPos.y
            val dz = entity.z - camPos.z
            if (dx * dx + dy * dy + dz * dz > 26.0 * 26.0) continue

            val baseCenter = Vector3f(entity.x.toFloat(), (entity.y + entity.bbHeight + 0.35).toFloat(), entity.z.toFloat())
            var anyAdded = false
            val totalLines = splitLines.size
            splitLines.forEachIndexed { lineIdx, lineComp ->
                val lineW = font.width(lineComp).coerceAtLeast(6).toFloat()
                val halfW = (lineW * 0.5f + 1.5f) * nametagPixelScale
                val lineCenterYOffset = ((totalLines - 1) * 0.5f - lineIdx) * 10.0f * nametagPixelScale
                val halfH = 4.8f * nametagPixelScale
                val quad = projectWorldQuad(
                    center = baseCenter,
                    rightAxis = billboardRight,
                    upAxis = billboardUp,
                    leftB = -halfW,
                    rightB = halfW,
                    topB = lineCenterYOffset + halfH,
                    botB = lineCenterYOffset - halfH,
                )
                if (quad != null) {
                    out.add(InlineAnnotationOverlay.Perspective3dLineSpec(lineComp, quad))
                    anyAdded = true
                }
            }
            if (anyAdded) objectsFound++
        }

        // 2. 3D Signs & Hanging Signs (exact vanilla SignRenderer / HangingSignRenderer plane!)
        val centerChunkX = player.blockPosition().x shr 4
        val centerChunkZ = player.blockPosition().z shr 4
        val chunkSource = level.chunkSource

        for (cx in (centerChunkX - 2)..(centerChunkX + 2)) {
            for (cz in (centerChunkZ - 2)..(centerChunkZ + 2)) {
                val chunk = chunkSource.getChunk(cx, cz, false) ?: continue
                for (be in chunk.blockEntities.values) {
                    if (be !is SignBlockEntity) continue
                    val pos = be.blockPos
                    val dx = pos.x + 0.5 - camPos.x
                    val dy = pos.y + 0.65 - camPos.y
                    val dz = pos.z + 0.5 - camPos.z
                    if (dx * dx + dy * dy + dz * dz > 18.0 * 18.0) continue

                    //? if >=26.3 {
                    val slot = be.getSlotPlayerIsFacing(player)
                    val signText = be.getText(slot)
                    val isFront = slot.name.equals("FRONT", ignoreCase = true)
                    //?}
                    //? if <=26.2 {
                    /*val isFront = be.isFacingFrontText(player)
                    val signText = if (isFront) be.frontText else be.backText
                    *///?}
                    val rawMessages = signText.getMessages(false)
                    if (rawMessages.none { FancyFontNormalizer.containsTranslatableLetter(it.string) }) continue

                    val plane = computeSignPlane(be, isFront) ?: continue
                    val signPixelScale = plane.pixelScale
                    val lineHeight = be.textLineHeight.toFloat()
                    // Vanilla AbstractSignRenderer: y_font = lineIdx * lineHeight - (4 * lineHeight / 2)
                    // Glyphs occupy [y_font, y_font + 8]; world +up is -y_font.
                    val halfTotalH = 2.0f * lineHeight
                    var anyAdded = false
                    rawMessages.forEachIndexed { lineIdx, lineComp ->
                        if (!FancyFontNormalizer.containsTranslatableLetter(lineComp.string)) return@forEachIndexed
                        val lineW = font.width(lineComp).coerceAtLeast(6).toFloat()
                        val halfW = (lineW * 0.5f + 1.5f) * signPixelScale
                        val fontTop = lineIdx * lineHeight - halfTotalH
                        val topB = (-fontTop + 0.5f) * signPixelScale
                        val botB = (-(fontTop + 8.5f)) * signPixelScale
                        val quad = projectWorldQuad(
                            center = plane.center,
                            rightAxis = plane.right,
                            upAxis = plane.up,
                            leftB = -halfW,
                            rightB = halfW,
                            topB = topB,
                            botB = botB,
                        )
                        if (quad != null) {
                            out.add(InlineAnnotationOverlay.Perspective3dLineSpec(lineComp, quad))
                            anyAdded = true
                        }
                    }
                    if (anyAdded) objectsFound++
                }
            }
        }

        capturedObjectCount = objectsFound
        return out
    }

    private data class SignPlaneGeometry(
        val center: Vector3f,
        val right: Vector3f,
        val up: Vector3f,
        val pixelScale: Float,
    )

    /**
     * Computes exact vanilla `SignRenderer` / `HangingSignRenderer` world-space text origin,
     * basis axes, and pixel-to-block scale lying flush on the sign's visible face.
     *
     * Vanilla constants verified from Minecraft bytecode:
     * - Standing Sign: translate(0.5, 0.5, 0.5) + TEXT_OFFSET(0, +0.33333334, +0.046666667), scale = 0.015625 * 0.6666667
     * - Wall Sign:     translate(0.5, 0.5, 0.5) + wall(0, -0.3125, -0.4375) + TEXT_OFFSET(0, +0.33333334, +0.046666667)
     * - Hanging Sign:  translate(0.5, 0.9375, 0.5) + (0, -0.3125, 0) + TEXT_OFFSET(0, -0.32, +0.073), scale = 0.015625 * 0.9
     */
    private fun computeSignPlane(be: SignBlockEntity, isFront: Boolean): SignPlaneGeometry? {
        val pos = be.blockPos
        val state = be.blockState
        val up = Vector3f(0f, 1f, 0f)
        val isHanging = be is HangingSignBlockEntity

        if (isHanging) {
            val frontNormal = when {
                state.hasProperty(BlockStateProperties.HORIZONTAL_FACING) -> {
                    val facing = state.getValue(BlockStateProperties.HORIZONTAL_FACING)
                    Vector3f(facing.stepX.toFloat(), 0f, facing.stepZ.toFloat())
                }
                state.hasProperty(BlockStateProperties.ROTATION_16) -> {
                    val rot16 = state.getValue(BlockStateProperties.ROTATION_16)
                    val angleRad = rot16 * (Math.PI * 2.0 / 16.0)
                    Vector3f((-sin(angleRad)).toFloat(), 0f, cos(angleRad).toFloat())
                }
                else -> return null
            }
            val faceNormal = if (isFront) Vector3f(frontNormal) else Vector3f(frontNormal).negate()
            val right = Vector3f(up).cross(faceNormal)
            val center = Vector3f(
                pos.x + 0.5f + faceNormal.x * 0.073f,
                pos.y + 0.305f, // 0.9375 - 0.3125 - 0.32
                pos.z + 0.5f + faceNormal.z * 0.073f,
            )
            return SignPlaneGeometry(center, right, up, 0.015625f * 0.9f)
        }

        val regularScale = 0.015625f * (2.0f / 3.0f) // exact 1/96 block per font pixel
        return when {
            state.hasProperty(BlockStateProperties.HORIZONTAL_FACING) -> {
                val facing = state.getValue(BlockStateProperties.HORIZONTAL_FACING)
                val frontNormal = Vector3f(facing.stepX.toFloat(), 0f, facing.stepZ.toFloat())
                val faceNormal = if (isFront) Vector3f(frontNormal) else Vector3f(frontNormal).negate()
                val right = Vector3f(up).cross(faceNormal)
                val center = Vector3f(
                    pos.x + 0.5f - frontNormal.x * 0.4375f + faceNormal.x * 0.046666667f,
                    pos.y + 0.52083334f, // 0.5 - 0.3125 + 0.33333334
                    pos.z + 0.5f - frontNormal.z * 0.4375f + faceNormal.z * 0.046666667f,
                )
                SignPlaneGeometry(center, right, up, regularScale)
            }
            state.hasProperty(BlockStateProperties.ROTATION_16) -> {
                val rot16 = state.getValue(BlockStateProperties.ROTATION_16)
                val angleRad = rot16 * (Math.PI * 2.0 / 16.0)
                val frontNormal = Vector3f((-sin(angleRad)).toFloat(), 0f, cos(angleRad).toFloat())
                val faceNormal = if (isFront) Vector3f(frontNormal) else Vector3f(frontNormal).negate()
                val right = Vector3f(up).cross(faceNormal)
                val center = Vector3f(
                    pos.x + 0.5f + faceNormal.x * 0.046666667f,
                    pos.y + 0.83333334f, // 0.5 + 0.33333334
                    pos.z + 0.5f + faceNormal.z * 0.046666667f,
                )
                SignPlaneGeometry(center, right, up, regularScale)
            }
            else -> null
        }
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
