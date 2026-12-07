package com.fabiavfv.cobbletrainer

import com.mojang.blaze3d.platform.InputConstants
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper
import net.minecraft.client.KeyMapping
import org.lwjgl.glfw.GLFW
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.player.LocalPlayer
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.network.chat.Component
import net.minecraft.util.Mth
import net.minecraft.world.InteractionHand
import net.minecraft.world.inventory.ClickType
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Rellena un rectángulo con tierra a la altura del suelo donde estás parado,
 * caminando siempre agachado para no caerse del borde.
 */
object SkyBuilder {
    private val BLOCKS: Set<Item> = setOf(Items.DIRT, Items.GRASS_BLOCK, Items.COARSE_DIRT, Items.ROOTED_DIRT)
    private const val REACH = 4.0
    private const val PLACE_EVERY = 3
    private const val MAX_SIZE = 160

    private enum class Mode { IDLE, MARKING, RUNNING }
    private var mode = Mode.IDLE
    private lateinit var key: KeyMapping

    private var minX = 0; private var maxX = 0
    private var minZ = 0; private var maxZ = 0
    private var floorY = 0
    private var cornerX = 0; private var cornerZ = 0
    private var ticks = 0L
    private var lastPlace = 0L
    private var placed = 0
    private val skip = mutableMapOf<Long, Long>()   // posiciones a ignorar un rato

    private var goal: BlockPos? = null
    private var goalSince = 0L
    private var lastDist = Double.MAX_VALUE

    val isRunning get() = mode == Mode.RUNNING

    fun register() {
        key = KeyBindingHelper.registerKeyBinding(
            KeyMapping("key.cobbletrainer.platform", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J, "category.cobbletrainer")
        )
    }

    private fun onKey(mc: Minecraft, player: LocalPlayer) {
        when (mode) {
            Mode.IDLE -> {
                val floor = player.blockPosition().below()
                if (mc.level?.getBlockState(floor)?.canBeReplaced() != false) {
                    say(player, "Párate sobre el suelo de tu base para marcar la esquina.", ChatFormatting.YELLOW)
                    return
                }
                floorY = floor.y
                cornerX = floor.x; cornerZ = floor.z
                minX = cornerX; maxX = cornerX; minZ = cornerZ; maxZ = cornerZ
                mode = Mode.MARKING
                say(player, "Esquina 1 marcada. Mira hacia la esquina opuesta y pulsa J otra vez (mira al cielo y pulsa J para cancelar).", ChatFormatting.GREEN)
            }
            Mode.MARKING -> {
                val aim = aimPoint(player)
                if (aim == null) {
                    mode = Mode.IDLE
                    say(player, "Cancelado.", ChatFormatting.GRAY)
                    return
                }
                setSecondCorner(aim)
                val todo = countTodo(mc)
                if (todo == 0) { mode = Mode.IDLE; say(player, "No hay nada que rellenar ahí.", ChatFormatting.YELLOW); return }
                val have = countBlocks(player)
                CobbleTrainer.disableFromBuilder(mc, player)
                mode = Mode.RUNNING
                placed = 0
                skip.clear()
                goal = null
                say(player, "Rellenando ${maxX - minX + 1}×${maxZ - minZ + 1}: faltan $todo bloques (tienes $have). Pulsa J para parar.", ChatFormatting.GREEN)
                if (have < todo) say(player, "Te faltan ${todo - have} bloques de tierra; rellenaré hasta donde alcance.", ChatFormatting.YELLOW)
            }
            Mode.RUNNING -> stop("Detenido.")
        }
    }

    /** Punto del suelo (a la altura de la plataforma) al que estás mirando. */
    private fun aimPoint(player: LocalPlayer): BlockPos? {
        val eye = player.eyePosition
        val look = player.lookAngle
        val planeY = floorY + 1.0
        if (look.y >= -0.005) return null
        val t = (planeY - eye.y) / look.y
        if (t <= 0 || t > 200) return null
        val hit = eye.add(look.scale(t))
        return BlockPos(Mth.floor(hit.x), floorY, Mth.floor(hit.z))
    }

    private fun setSecondCorner(p: BlockPos) {
        val x2 = p.x.coerceIn(cornerX - MAX_SIZE, cornerX + MAX_SIZE)
        val z2 = p.z.coerceIn(cornerZ - MAX_SIZE, cornerZ + MAX_SIZE)
        minX = min(cornerX, x2); maxX = max(cornerX, x2)
        minZ = min(cornerZ, z2); maxZ = max(cornerZ, z2)
    }

    fun stop(reason: String, color: ChatFormatting = ChatFormatting.GRAY) {
        val mc = Minecraft.getInstance()
        if (mode == Mode.RUNNING) {
            release(mc)
            mc.player?.let { say(it, "$reason Bloques puestos: $placed", color) }
        }
        mode = Mode.IDLE
    }

    // ------------------------------------------------------------------ tick

    fun tick(mc: Minecraft) {
        ticks++
        val player = mc.player ?: return
        mc.level ?: return
        if (Keys.pressed(mc, key)) onKey(mc, player)

        if (mode == Mode.MARKING) {
            aimPoint(player)?.let { setSecondCorner(it) }
            if (ticks % 4 == 0L) drawPreview(mc)
            if (ticks % 10 == 0L) player.displayClientMessage(
                Component.literal("▦ ${maxX - minX + 1} × ${maxZ - minZ + 1} bloques · J para empezar").withStyle(ChatFormatting.GREEN), true)
            return
        }
        if (mode != Mode.RUNNING) return
        if (ticks % 20 == 0L) drawPreview(mc)

        if (mc.screen != null) { release(mc); return }
        if (AutoEat.tick(mc, player)) { mc.options.keyShift.setDown(true); return }
        if (player.y < floorY - 0.5) { stop("¡Te caíste! Me detengo.", ChatFormatting.RED); return }

        mc.options.keyShift.setDown(true)   // siempre agachado: no se cae del borde

        if (!selectBlock(mc, player)) { stop("Se acabó la tierra.", ChatFormatting.YELLOW); return }

        skip.entries.removeIf { it.value < ticks }
        val eye = player.eyePosition

        // 1) ¿Hay algún hueco al alcance para colocar ya?
        if (ticks - lastPlace >= PLACE_EVERY) {
            val reachable = candidates(mc)
                .filter { Vec3.atCenterOf(it).distanceTo(eye) <= REACH }
                .minByOrNull { Vec3.atCenterOf(it).distanceToSqr(eye) }
            if (reachable != null && place(mc, player, reachable)) {
                lastPlace = ticks
                return
            }
        }

        // 2) Si no, caminar hacia el hueco pendiente más cercano
        val target = candidates(mc).minByOrNull { Vec3.atCenterOf(it).distanceToSqr(eye) }
        if (target == null) {
            if (countTodo(mc) == 0) stop("¡Plataforma terminada!", ChatFormatting.GREEN)
            else { release(mc); mc.options.keyShift.setDown(true) }
            return
        }
        walkTowards(mc, player, target)
    }

    /** Huecos de aire dentro del rectángulo que tocan un bloque sólido a su lado. */
    private fun candidates(mc: Minecraft): Sequence<BlockPos> = sequence {
        val level = mc.level ?: return@sequence
        val player = mc.player ?: return@sequence
        val cx = Mth.floor(player.x); val cz = Mth.floor(player.z)
        // Buscar sólo cerca del jugador primero (rápido); si no hay, todo el rectángulo
        for (radius in listOf(12, 10_000)) {
            var found = false
            for (x in max(minX, cx - radius)..min(maxX, cx + radius)) {
                for (z in max(minZ, cz - radius)..min(maxZ, cz + radius)) {
                    val pos = BlockPos(x, floorY, z)
                    if ((skip[pos.asLong()] ?: 0L) > ticks) continue
                    if (!level.getBlockState(pos).canBeReplaced()) continue
                    if (supportOf(mc, pos) == null) continue
                    found = true
                    yield(pos)
                }
            }
            if (found) return@sequence
        }
    }

    private fun supportOf(mc: Minecraft, pos: BlockPos): Direction? {
        val level = mc.level ?: return null
        for (dir in Direction.Plane.HORIZONTAL) {
            val n = pos.relative(dir)
            val st = level.getBlockState(n)
            if (!st.canBeReplaced() && st.isFaceSturdy(level, n, dir.opposite)) return dir
        }
        val below = pos.below()
        val st = level.getBlockState(below)
        if (!st.canBeReplaced() && st.isFaceSturdy(level, below, Direction.UP)) return Direction.DOWN
        return null
    }

    private fun place(mc: Minecraft, player: LocalPlayer, pos: BlockPos): Boolean {
        val gm = mc.gameMode ?: return false
        val dir = supportOf(mc, pos) ?: return false
        val support = pos.relative(dir)
        val face = dir.opposite                               // cara del bloque de apoyo que mira al hueco
        val hit = Vec3.atCenterOf(support).add(Vec3.atLowerCornerOf(face.normal).scale(0.5))
        lookAt(player, hit)
        val result = gm.useItemOn(player, InteractionHand.MAIN_HAND, BlockHitResult(hit, face, support, false))
        player.swing(InteractionHand.MAIN_HAND)
        if (!result.consumesAction()) {
            skip[pos.asLong()] = ticks + 200
            return false
        }
        placed++
        return true
    }

    private fun walkTowards(mc: Minecraft, player: LocalPlayer, target: BlockPos) {
        if (goal != target) { goal = target; goalSince = ticks; lastDist = Double.MAX_VALUE }
        val dx = target.x + 0.5 - player.x
        val dz = target.z + 0.5 - player.z
        val dist = sqrt(dx * dx + dz * dz)
        val yaw = (Math.toDegrees(atan2(dz, dx)) - 90.0).toFloat()
        player.yRot = player.yRot + Mth.wrapDegrees(yaw - player.yRot).coerceIn(-30f, 30f)
        player.yHeadRot = player.yRot
        player.xRot = player.xRot + (55f - player.xRot).coerceIn(-10f, 10f)
        mc.options.keyUp.setDown(abs(Mth.wrapDegrees(yaw - player.yRot)) < 45f)
        mc.options.keyShift.setDown(true)

        // Atascado: si en 3 s no se acercó, ignorar ese hueco un rato
        if (ticks - goalSince > 60) {
            if (dist > lastDist - 0.5) skip[target.asLong()] = ticks + 400
            lastDist = dist
            goalSince = ticks
        }
    }

    private fun lookAt(player: LocalPlayer, v: Vec3) {
        val d = v.subtract(player.eyePosition)
        player.yRot = (Math.toDegrees(atan2(d.z, d.x)) - 90.0).toFloat()
        player.xRot = (-Math.toDegrees(atan2(d.y, sqrt(d.x * d.x + d.z * d.z)))).toFloat()
        player.yHeadRot = player.yRot
    }

    private fun release(mc: Minecraft) {
        mc.options.keyUp.setDown(false)
        mc.options.keyShift.setDown(false)
        mc.options.keyUse.setDown(false)
    }

    // ------------------------------------------------------------------ inventario

    /** Pone tierra en la mano. Si no hay en la barra, la trae del inventario. */
    private fun selectBlock(mc: Minecraft, player: LocalPlayer): Boolean {
        val inv = player.inventory
        if (inv.getItem(inv.selected).item in BLOCKS) return true
        for (i in 0..8) if (inv.getItem(i).item in BLOCKS) { inv.selected = i; return true }
        for (i in 9..35) {
            if (inv.getItem(i).item in BLOCKS) {
                // Cambia el stack del inventario (slot i del menú) con la casilla seleccionada de la barra
                mc.gameMode?.handleInventoryMouseClick(player.inventoryMenu.containerId, i, inv.selected, ClickType.SWAP, player)
                return true
            }
        }
        return false
    }

    private fun countBlocks(player: LocalPlayer): Int =
        (0..35).sumOf { val s = player.inventory.getItem(it); if (s.item in BLOCKS) s.count else 0 }

    private fun countTodo(mc: Minecraft): Int {
        val level = mc.level ?: return 0
        var n = 0
        for (x in minX..maxX) for (z in minZ..maxZ) if (level.getBlockState(BlockPos(x, floorY, z)).canBeReplaced()) n++
        return n
    }

    private fun drawPreview(mc: Minecraft) {
        val level = mc.level ?: return
        val y = floorY + 1.2
        fun p(x: Int, z: Int) = level.addParticle(ParticleTypes.HAPPY_VILLAGER, x + 0.5, y, z + 0.5, 0.0, 0.0, 0.0)
        val step = max(1, max(maxX - minX, maxZ - minZ) / 60)
        var x = minX
        while (x <= maxX) { p(x, minZ); p(x, maxZ); x += step }
        var z = minZ
        while (z <= maxZ) { p(minX, z); p(maxX, z); z += step }
    }

    private fun say(player: LocalPlayer, text: String, color: ChatFormatting) =
        player.displayClientMessage(
            Component.literal("[Plataforma] ").withStyle(ChatFormatting.GOLD).append(Component.literal(text).withStyle(color)), false)
}
