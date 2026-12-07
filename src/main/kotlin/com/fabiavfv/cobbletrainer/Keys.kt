package com.fabiavfv.cobbletrainer

import com.mojang.blaze3d.platform.InputConstants
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft

/**
 * Detecta la pulsación leyendo el teclado directamente, para que funcione
 * aunque otro mod tenga asignada la misma tecla.
 */
object Keys {
    private val wasDown = mutableMapOf<KeyMapping, Boolean>()

    fun pressed(mc: Minecraft, mapping: KeyMapping): Boolean {
        while (mapping.consumeClick()) { /* vaciar: usamos la lectura directa */ }
        val key = KeyBindingHelper.getBoundKeyOf(mapping)
        val down = mc.screen == null &&
            key.type == InputConstants.Type.KEYSYM &&
            key.value != InputConstants.UNKNOWN.value &&
            InputConstants.isKeyDown(mc.window.window, key.value)
        val before = wasDown.put(mapping, down) ?: false
        return down && !before
    }
}
