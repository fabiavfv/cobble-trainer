package com.fabiavfv.cobbletrainer

import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.player.LocalPlayer
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.world.inventory.ClickType
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items

/** Come automáticamente cuando el hambre baja. Devuelve true mientras está comiendo. */
object AutoEat {
    private const val HUNGRY_AT = 14          // de 20
    private val BAD_FOOD = setOf(
        Items.ROTTEN_FLESH, Items.SPIDER_EYE, Items.POISONOUS_POTATO, Items.PUFFERFISH,
        Items.SUSPICIOUS_STEW, Items.CHORUS_FRUIT, Items.CHICKEN
    )

    private var eating = false
    private var startedAt = 0L
    private var startFood = 0
    private var previousSlot = -1
    private var ticks = 0L

    fun tick(mc: Minecraft, player: LocalPlayer): Boolean {
        ticks++
        val food = player.foodData.foodLevel

        if (eating) {
            val done = player.foodData.foodLevel > startFood && !player.isUsingItem
            val timeout = ticks - startedAt > 80
            if (done || timeout || mc.screen != null || !isFood(player.mainHandItem)) {
                finish(mc, player)
                return false
            }
            player.xRot = -70f                    // mirar al cielo para no usar bloques ni Pokémon
            mc.options.keyUp.setDown(false)
            mc.options.keySprint.setDown(false)
            mc.options.keyUse.setDown(true)
            return true
        }

        if (food > HUNGRY_AT || mc.screen != null || player.isCreative) return false
        if (!holdFood(mc, player)) return false

        eating = true
        startedAt = ticks
        startFood = food
        player.displayClientMessage(Component.literal("🍖 Comiendo…").withStyle(ChatFormatting.GOLD), true)
        return true
    }

    private fun finish(mc: Minecraft, player: LocalPlayer) {
        mc.options.keyUse.setDown(false)
        eating = false
        if (previousSlot in 0..8) player.inventory.selected = previousSlot
        previousSlot = -1
    }

    private fun isFood(stack: ItemStack): Boolean =
        !stack.isEmpty && stack.item !in BAD_FOOD && stack.get(DataComponents.FOOD) != null

    private fun holdFood(mc: Minecraft, player: LocalPlayer): Boolean {
        val inv = player.inventory
        previousSlot = inv.selected
        if (isFood(inv.getItem(inv.selected))) return true
        // la comida que más llena, primero en la barra
        val hotbar = (0..8).filter { isFood(inv.getItem(it)) }
            .maxByOrNull { inv.getItem(it).get(DataComponents.FOOD)!!.nutrition() }
        if (hotbar != null) { inv.selected = hotbar; return true }
        val bag = (9..35).filter { isFood(inv.getItem(it)) }
            .maxByOrNull { inv.getItem(it).get(DataComponents.FOOD)!!.nutrition() }
            ?: return false
        mc.gameMode?.handleInventoryMouseClick(player.inventoryMenu.containerId, bag, inv.selected, ClickType.SWAP, player)
        return true
    }
}
