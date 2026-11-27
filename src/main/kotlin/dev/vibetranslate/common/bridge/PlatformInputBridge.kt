package dev.vibetranslate.common.bridge

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.EditBox
//? if <=1.21.4 {
/*import net.minecraft.client.gui.screens.Screen
*///?}

/**
 * Cross-version input abstraction compatible with both LWJGL SDL (`26.2`/`26.3`) and GLFW (`1.20.1`..`1.21.11`).
 * Strictly avoids direct `org.lwjgl.glfw.GLFW` constants per AGENTS.md Section 2.2.
 */
object PlatformInputBridge {
    const val KEY_SPACE: Int = InputConstants.KEY_SPACE
    const val KEY_RETURN: Int = InputConstants.KEY_RETURN
    const val KEY_NUMPAD_ENTER: Int = InputConstants.KEY_NUMPADENTER
    const val KEY_ESCAPE: Int = InputConstants.KEY_ESCAPE
    const val KEY_BACKSPACE: Int = InputConstants.KEY_BACKSPACE
    const val KEY_TAB: Int = InputConstants.KEY_TAB
    const val KEY_UP: Int = InputConstants.KEY_UP
    const val KEY_DOWN: Int = InputConstants.KEY_DOWN
    const val KEY_1: Int = InputConstants.KEY_1
    const val KEY_2: Int = InputConstants.KEY_2
    const val KEY_3: Int = InputConstants.KEY_3
    const val KEY_4: Int = InputConstants.KEY_4

    fun isAltDown(): Boolean {
        val mc = Minecraft.getInstance() ?: return false
        if (mc.window == null) return false
        //? if >=1.21.11 {
        return mc.hasAltDown()
        //?}
        //? if <=1.21.4 {
        /*return Screen.hasAltDown()
        *///?}
    }

    fun isControlDown(): Boolean {
        val mc = Minecraft.getInstance() ?: return false
        if (mc.window == null) return false
        //? if >=1.21.11 {
        return mc.hasControlDown()
        //?}
        //? if <=1.21.4 {
        /*return Screen.hasControlDown()
        *///?}
    }

    fun isEnterKey(keyCode: Int): Boolean {
        return keyCode == KEY_RETURN || keyCode == KEY_NUMPAD_ENTER
    }

    fun isImeComposing(editBox: EditBox?): Boolean {
        if (editBox == null) return false
        return (editBox as? EditBoxImeAccess)?.`vibetranslate$isImePreeditActive`() == true
    }
}

/**
 * Duck-typed interface implemented on `EditBox` in 26.2+ where `IMEPreeditOverlay` is tracked natively.
 */
interface EditBoxImeAccess {
    fun `vibetranslate$isImePreeditActive`(): Boolean
}
