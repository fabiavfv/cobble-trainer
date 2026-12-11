package com.fabiavfv.cobbletrainer

import com.cobblemon.mod.common.CobblemonBlocks
import com.cobblemon.mod.common.CobblemonNetwork
import com.cobblemon.mod.common.api.moves.MoveTemplate
import com.cobblemon.mod.common.api.moves.Moves
import com.cobblemon.mod.common.api.moves.categories.DamageCategories
import com.cobblemon.mod.common.api.types.ElementalType
import com.cobblemon.mod.common.battles.BattleFormat
import com.cobblemon.mod.common.battles.InBattleMove
import com.cobblemon.mod.common.battles.MoveActionResponse
import com.cobblemon.mod.common.battles.PassActionResponse
import com.cobblemon.mod.common.battles.ShowdownActionResponse
import com.cobblemon.mod.common.battles.ForfeitActionResponse
import com.cobblemon.mod.common.item.PokeBallItem
import net.minecraft.world.inventory.ClickType
import com.cobblemon.mod.common.battles.SwitchActionResponse
import com.cobblemon.mod.common.client.CobblemonClient
import com.cobblemon.mod.common.client.battle.ClientBattle
import com.cobblemon.mod.common.client.battle.SingleActionRequest
import com.cobblemon.mod.common.client.gui.battle.BattleGUI
import com.cobblemon.mod.common.entity.pokemon.PokemonEntity
import com.cobblemon.mod.common.net.messages.server.BattleChallengePacket
import com.cobblemon.mod.common.pokemon.Pokemon
import com.mojang.blaze3d.platform.InputConstants
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper
import net.minecraft.ChatFormatting
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.player.LocalPlayer
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.InteractionHand
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.network.chat.Component
import net.minecraft.tags.FluidTags
import net.minecraft.util.Mth
import net.minecraft.world.phys.Vec3
import org.lwjgl.glfw.GLFW
import java.util.UUID
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

object CobbleTrainer : ClientModInitializer {
    private lateinit var toggleKey: KeyMapping
    private lateinit var geniusKey: KeyMapping
    private var genius = false

    private var enabled = false
    private var ticks = 0L
    private var greetAt = 0L
    private var lastHealth = -1f
    private var aggressor: PokemonEntity? = null
    private var aggressorUntil = 0L
    private var attempts = 0
    private var attemptsTargetId = -1

    // Captura de shinies
    private var captureMode = false
    private var wasInBattle = false
    private var captureEntityId = -1
    private var throwWaitUntil = 0L
    private var lastThrowRequest: SingleActionRequest? = null
    private var failedThrows = 0

    // Curación
    private var healPos: BlockPos? = null
    private var healWaiting = false
    private var healPhaseAt = 0L
    private var healClicks = 0

    // Búsqueda
    private var target: PokemonEntity? = null
    private val blacklist = mutableMapOf<Int, Long>()      // entityId -> hasta qué tick ignorarlo
    private var challengeSentAt = 0L
    private var cooldown = 0
    private var wanderYaw = 0f
    private var nextWanderTurn = 0L
    private var stuckCheckPos: Vec3? = null
    private var stuckCheckAt = 0L
    private var stuckStrikes = 0

    // Batalla
    private var chooseDelay = 0
    private var lastTargetSpecies: String? = null
    private var lastTargetTypes: List<ElementalType> = emptyList()

    private const val SEARCH_RADIUS = 48.0
    private const val CHALLENGE_DISTANCE = 5.0
    private const val LEVEL_MARGIN = 5

    override fun onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(
            KeyMapping("key.cobbletrainer.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, "category.cobbletrainer")
        )
        geniusKey = KeyBindingHelper.registerKeyBinding(
            KeyMapping("key.cobbletrainer.genius", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_G, "category.cobbletrainer")
        )
        SkyBuilder.register()
        ClientTickEvents.END_CLIENT_TICK.register { mc ->
            try {
                SkyBuilder.tick(mc)
            } catch (e: Exception) {
                SkyBuilder.stop("Error inesperado, me detengo.")
            }
            try {
                tick(mc)
            } catch (e: Exception) {
                // Nunca romper el juego por un error del entrenador
                releaseKeys(mc)
                target = null
            }
        }
    }

    // ---------------------------------------------------------------- tick

    private fun tick(mc: Minecraft) {
        ticks++
        val player = mc.player ?: run { greetAt = 0L; return }
        if (greetAt == 0L) greetAt = ticks + 60
        if (ticks == greetAt) {
            say(player, "Cargado ✔  K = entrenador automático · J = rellenar plataforma", ChatFormatting.GREEN)
        }
        if (Keys.pressed(mc, toggleKey)) toggle(mc, player)
        if (Keys.pressed(mc, geniusKey)) {
            genius = !genius
            if (genius) say(player, "🧠 Modo Genio ENCENDIDO: jugaré tus batallas (G para apagar)", ChatFormatting.LIGHT_PURPLE)
            else say(player, "🧠 Modo Genio APAGADO", ChatFormatting.GRAY)
        }
        if (!enabled && genius && mc.level != null) {
            val b = CobblemonClient.battle
            if (b != null) handleBattle(mc, player, b) else chooseDelay = 0
            return
        }
        if (!enabled || mc.level == null) { lastHealth = -1f; return }

        val battle = CobblemonClient.battle
        if (battle == null) detectAttacker(mc, player)
        if (battle != null) {
            releaseKeys(mc)
            target = null
            aggressor = null
            challengeSentAt = 0
            cooldown = 40
            wasInBattle = true
            handleBattle(mc, player, battle)
            return
        }
        chooseDelay = 0
        if (wasInBattle) { wasInBattle = false; captureMode = false; throwWaitUntil = 0 }

        if (mc.screen != null) { releaseKeys(mc); return }
        if (AutoEat.tick(mc, player)) return
        if (cooldown > 0 && aggressor == null) { cooldown--; releaseKeys(mc); return }

        val party = CobblemonClient.storage.party.filterNotNull()
        if (party.isEmpty()) {
            say(player, "No tienes Pokémon en el equipo. Entrenador apagado.", ChatFormatting.RED)
            setEnabled(mc, player, false, announce = false)
            return
        }

        // Sólo ir a curar cuando ya no quedan PP de ataque (o todos están debilitados)
        if (healPos != null || needsHealing(party)) {
            challengeSentAt = 0
            target = null
            heal(mc, player, party)
            return
        }

        // Esperando a que el servidor empiece la batalla
        if (challengeSentAt > 0) {
            releaseKeys(mc)
            target?.let { face(player, it.x, it.y + it.bbHeight * 0.5, it.z) }
            if (ticks - challengeSentAt > 50) {
                challengeSentAt = 0
                val t = target
                // El Pokémon se movió y no empezó la batalla: acercarse más y reintentar (hasta 4 veces)
                if (t != null && attempts >= 4) {
                    ignore(t, 400)
                    target = null
                    if (aggressor == t) aggressor = null
                }
            }
            return
        }

        val angry = aggressor?.takeIf { it.isAlive && !it.isRemoved && ticks < aggressorUntil && it.distanceToSqr(player) < 20 * 20 }
        if (angry == null) aggressor = null else target = angry
        val t = angry ?: currentTarget(mc, player, party) ?: run { wander(mc, player); return }
        if (t.id != attemptsTargetId) { attemptsTargetId = t.id; attempts = 0 }
        approach(mc, player, t, party)
    }

    // ---------------------------------------------------------------- curación

    private fun canAttack(mon: Pokemon): Boolean =
        mon.currentHealth > 0 && mon.moveSet.getMoves().any {
            it.currentPp > 0 && it.template.damageCategory != DamageCategories.STATUS
        }

    private fun needsHealing(party: List<Pokemon>): Boolean = party.none { canAttack(it) }

    private fun heal(mc: Minecraft, player: LocalPlayer, party: List<Pokemon>) {
        val level = mc.level ?: return
        if (healPos == null) {
            val found = findHealingMachine(mc, player)
            if (found == null) {
                say(player, "Se acabaron los PP y no encuentro una máquina de curación a menos de 48 bloques. Entrenador apagado.", ChatFormatting.RED)
                setEnabled(mc, player, false, announce = false)
                return
            }
            healPos = found
            healWaiting = false
            healClicks = 0
            healPhaseAt = ticks
            say(player, "Se acabaron los PP. Voy a la máquina de curación.", ChatFormatting.YELLOW)
        }
        val pos = healPos!!
        if (!level.getBlockState(pos).`is`(CobblemonBlocks.HEALING_MACHINE)) { healPos = null; return }
        val center = Vec3.atCenterOf(pos)

        if (healWaiting) {
            releaseKeys(mc)
            if (party.all { it.currentHealth >= it.maxHealth } && !needsHealing(party)) {
                say(player, "¡Equipo curado! Sigo entrenando.", ChatFormatting.GREEN)
                healPos = null
                healWaiting = false
                stuckCheckPos = null
                return
            }
            if (ticks - healPhaseAt > 200) {
                if (++healClicks >= 3) {
                    say(player, "La máquina no me curó (quizá le falta carga). Entrenador apagado.", ChatFormatting.RED)
                    healPos = null
                    setEnabled(mc, player, false, announce = false)
                } else {
                    healWaiting = false
                }
            }
            return
        }

        face(player, center.x, center.y, center.z)
        if (player.eyePosition.distanceTo(center) <= 3.5) {
            releaseKeys(mc)
            mc.options.keyShift.setDown(false)
            val hit = BlockHitResult(center.add(0.0, 0.5, 0.0), Direction.UP, pos, false)
            mc.gameMode?.useItemOn(player, InteractionHand.MAIN_HAND, hit)
            player.swing(InteractionHand.MAIN_HAND)
            healWaiting = true
            healPhaseAt = ticks
            status(player, "Curando a tu equipo…")
            return
        }
        if (ticks - healPhaseAt > 1200 || hazardAhead(mc, player, player.yRot) || isStuck(player)) {
            say(player, "No puedo llegar a la máquina de curación. Entrenador apagado.", ChatFormatting.RED)
            healPos = null
            setEnabled(mc, player, false, announce = false)
            return
        }
        walk(mc, player, sprint = player.position().distanceTo(center) > 8)
        status(player, "Yendo a la máquina de curación…")
    }

    private fun findHealingMachine(mc: Minecraft, player: LocalPlayer): BlockPos? {
        val level = mc.level ?: return null
        val origin = player.blockPosition()
        var best: BlockPos? = null
        var bestDist = Double.MAX_VALUE
        val cursor = BlockPos.MutableBlockPos()
        for (dx in -48..48) for (dz in -48..48) for (dy in -12..12) {
            cursor.set(origin.x + dx, origin.y + dy, origin.z + dz)
            if (level.getBlockState(cursor).`is`(CobblemonBlocks.HEALING_MACHINE)) {
                val d = cursor.distSqr(origin)
                if (d < bestDist) { bestDist = d; best = cursor.immutable() }
            }
        }
        return best
    }

    /** Si te bajó la vida y hay un Pokémon salvaje pegado a ti, ese es el agresor. */
    private fun detectAttacker(mc: Minecraft, player: LocalPlayer) {
        val hp = player.health
        val hurt = lastHealth >= 0f && hp < lastHealth && player.hurtTime > 0
        lastHealth = hp
        if (!hurt) return
        val level = mc.level ?: return
        val attacker = level.entitiesForRendering()
            .filterIsInstance<PokemonEntity>()
            .filter { it.ownerUUID == null && it.isAlive && it.distanceToSqr(player) < 7.0 * 7.0 && it.canBattle(player) }
            .minByOrNull { it.distanceToSqr(player) } ?: return
        if (aggressor != attacker) {
            aggressor = attacker
            blacklist.remove(attacker.id)
            say(player, "¡${attacker.pokemon.species.translatedName.string} te está atacando! Entro en combate.", ChatFormatting.RED)
        }
        aggressorUntil = ticks + 400
        challengeSentAt = 0
        cooldown = 0
    }

    private fun toggle(mc: Minecraft, player: LocalPlayer) {
        if (!enabled) SkyBuilder.stop("Plataforma detenida para entrenar.")
        setEnabled(mc, player, !enabled, announce = true)
    }

    /** El constructor de plataformas apaga al entrenador para que no se peleen por el control. */
    fun disableFromBuilder(mc: Minecraft, player: LocalPlayer) {
        if (enabled) setEnabled(mc, player, false, announce = true)
    }

    private fun setEnabled(mc: Minecraft, player: LocalPlayer, value: Boolean, announce: Boolean) {
        enabled = value
        healPos = null
        healWaiting = false
        target = null
        challengeSentAt = 0
        blacklist.clear()
        releaseKeys(mc)
        if (announce) {
            if (value) say(player, "Entrenador automático ENCENDIDO (K para apagar)", ChatFormatting.GREEN)
            else say(player, "Entrenador automático APAGADO", ChatFormatting.GRAY)
        }
    }

    // ---------------------------------------------------------------- búsqueda y movimiento

    private fun currentTarget(mc: Minecraft, player: LocalPlayer, party: List<Pokemon>): PokemonEntity? {
        val current = target
        if (current != null && isValidTarget(player, current, party)) return current
        target = findTarget(mc, player, party)
        stuckStrikes = 0
        stuckCheckPos = null
        return target
    }

    private fun findTarget(mc: Minecraft, player: LocalPlayer, party: List<Pokemon>): PokemonEntity? {
        val level = mc.level ?: return null
        blacklist.entries.removeIf { it.value < ticks }
        return level.entitiesForRendering()
            .filterIsInstance<PokemonEntity>()
            .filter { isValidTarget(player, it, party) }
            .minByOrNull { it.distanceToSqr(player) - if (it.pokemon.shiny) 1_000_000.0 else 0.0 }  // shinies primero
    }

    private fun isValidTarget(player: LocalPlayer, e: PokemonEntity, party: List<Pokemon>): Boolean {
        if (!e.isAlive || e.isRemoved) return false
        if (e.ownerUUID != null) return false
        if ((blacklist[e.id] ?: 0L) > ticks) return false
        if (e.distanceToSqr(player) > SEARCH_RADIUS * SEARCH_RADIUS) return false
        val p = e.pokemon
        // Nunca pelear contra legendarios. Shinies sólo si hay Poké Balls para atraparlos.
        if (p.isLegendary() || p.isMythical() || p.isUltraBeast()) return false
        if (p.shiny && !hasBalls(player)) return false
        val maxLevel = party.maxOfOrNull { it.level } ?: 1
        if (p.level > maxLevel + if (p.shiny) 10 else LEVEL_MARGIN) return false
        return e.canBattle(player)
    }

    private fun approach(mc: Minecraft, player: LocalPlayer, t: PokemonEntity, party: List<Pokemon>) {
        val dist = sqrt(t.distanceToSqr(player))
        face(player, t.x, t.y + t.bbHeight * 0.5, t.z)

        val reach = if (attempts == 0) CHALLENGE_DISTANCE else 2.5
        if (dist <= reach && player.hasLineOfSight(t)) {
            releaseKeys(mc)
            attempts++
            sendChallenge(player, t, party)
            return
        }

        if (hazardAhead(mc, player, player.yRot)) {
            if (t == aggressor) { releaseKeys(mc); return }   // no seguirlo al vacío; esperar a que se acerque
            ignore(t, 1200)
            target = null
            releaseKeys(mc)
            return
        }

        walk(mc, player, sprint = dist > 8)
        if (isStuck(player)) {
            ignore(t, 1200)
            target = null
        }
        status(player, "Yendo hacia ${t.pokemon.species.translatedName.string} (Nv. ${t.pokemon.level})")
    }

    private fun wander(mc: Minecraft, player: LocalPlayer) {
        if (ticks >= nextWanderTurn || isStuck(player)) {
            wanderYaw = player.yRot + (if (Math.random() < 0.5) -1 else 1) * (60f + (Math.random() * 90).toFloat())
            nextWanderTurn = ticks + 200
        }
        var tries = 0
        while (hazardAhead(mc, player, wanderYaw) && tries < 8) {
            wanderYaw += 45f
            tries++
        }
        if (tries >= 8) { releaseKeys(mc); return }
        player.yRot = approachAngle(player.yRot, wanderYaw, 20f)
        player.yHeadRot = player.yRot
        player.xRot = approachAngle(player.xRot, 0f, 10f)
        walk(mc, player, sprint = false)
        status(player, "Buscando Pokémon salvajes…")
    }

    private fun sendChallenge(player: LocalPlayer, t: PokemonEntity, party: List<Pokemon>) {
        val oppTypes = t.pokemon.types.toList()
        val lead = party.filter { it.currentHealth > 0 }
            .maxByOrNull { leadScore(it, oppTypes, it.currentHealth.toDouble() / max(1, it.maxHealth)) }
            ?: return
        lastTargetSpecies = t.pokemon.species.name
        lastTargetTypes = oppTypes
        captureMode = t.pokemon.shiny && hasBalls(player)
        captureEntityId = t.id
        failedThrows = 0
        lastThrowRequest = null
        if (captureMode) say(player, "✨ ¡${t.pokemon.species.translatedName.string} SHINY! Voy a atraparlo.", ChatFormatting.LIGHT_PURPLE)
        CobblemonNetwork.sendToServer(BattleChallengePacket(t.id, lead.uuid, BattleFormat.GEN_9_SINGLES))
        challengeSentAt = ticks
        status(player, "¡A pelear! Sale ${lead.getDisplayName().string}")
    }

    private fun walk(mc: Minecraft, player: LocalPlayer, sprint: Boolean) {
        val o = mc.options
        o.keyUp.setDown(true)
        o.keySprint.setDown(sprint)
        val jump = (player.horizontalCollision && player.onGround()) || player.isInWater
        o.keyJump.setDown(jump)
    }

    private fun releaseKeys(mc: Minecraft) {
        val o = mc.options
        o.keyUp.setDown(false)
        o.keySprint.setDown(false)
        o.keyJump.setDown(false)
        mc.options.keyUse.setDown(false)
    }

    private fun isStuck(player: LocalPlayer): Boolean {
        val last = stuckCheckPos
        if (last == null || ticks - stuckCheckAt >= 40) {
            val moved = last?.let { player.position().distanceTo(it) } ?: 10.0
            stuckCheckPos = player.position()
            stuckCheckAt = ticks
            if (moved < 0.6) stuckStrikes++ else stuckStrikes = 0
            if (stuckStrikes >= 2) { stuckStrikes = 0; return true }
        }
        return false
    }

    /** Lava, agua o un barranco de más de 3 bloques justo delante. */
    private fun hazardAhead(mc: Minecraft, player: LocalPlayer, yaw: Float): Boolean {
        val level = mc.level ?: return false
        val rad = Math.toRadians(yaw.toDouble())
        val ahead = BlockPos.containing(player.x - sin(rad) * 1.2, player.y, player.z + cos(rad) * 1.2)
        for (dy in -1..1) {
            val f = level.getFluidState(ahead.offset(0, dy, 0))
            if (f.`is`(FluidTags.LAVA)) return true
            if (dy <= 0 && f.`is`(FluidTags.WATER) && !player.isInWater) return true
        }
        val fire = level.getBlockState(ahead)
        if (fire.`is`(net.minecraft.world.level.block.Blocks.FIRE) || fire.`is`(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK)) return true
        var airBelow = 0
        for (dy in 1..4) {
            val pos = ahead.below(dy)
            if (level.getBlockState(pos).getCollisionShape(level, pos).isEmpty) airBelow++ else break
        }
        return airBelow >= 4
    }

    private fun face(player: LocalPlayer, x: Double, y: Double, z: Double) {
        val dx = x - player.x
        val dz = z - player.z
        val dy = y - player.eyeY
        val yaw = (Math.toDegrees(atan2(dz, dx)) - 90.0).toFloat()
        val pitch = (-Math.toDegrees(atan2(dy, sqrt(dx * dx + dz * dz)))).toFloat()
        player.yRot = approachAngle(player.yRot, yaw, 25f)
        player.yHeadRot = player.yRot
        player.xRot = approachAngle(player.xRot, pitch.coerceIn(-60f, 60f), 15f)
    }

    private fun approachAngle(current: Float, wanted: Float, maxStep: Float): Float =
        current + Mth.wrapDegrees(wanted - current).coerceIn(-maxStep, maxStep)

    private fun ignore(e: PokemonEntity, forTicks: Int) {
        blacklist[e.id] = ticks + forTicks
    }

    // ---------------------------------------------------------------- batalla

    private fun handleBattle(mc: Minecraft, player: LocalPlayer, battle: ClientBattle) {
        if (battle.spectating || !battle.mustChoose) { chooseDelay = 0; return }
        val request = battle.getFirstUnansweredRequest() ?: return
        if (++chooseDelay < 15) return   // pequeña pausa para que se vea natural
        chooseDelay = 0

        if (ticks < throwWaitUntil) return
        if (captureMode) {
            // Si la última Poké Ball no contó (no era nuestro turno), lo cuenta como fallo
            if (lastThrowRequest === request) failedThrows++
            lastThrowRequest = null
            val capture = decideCapture(mc, player, battle, request)
            if (capture == null) return          // se lanzó una Poké Ball: el servidor elige por nosotros
            submit(mc, battle, request, capture)
            return
        }
        val response = try {
            val party = CobblemonClient.storage.party.filterNotNull()
            val d = BattleBrain.decide(player.uuid, battle, request, party, lastTargetTypes)
            if (genius) player.displayClientMessage(
                Component.literal("🧠 ").withStyle(ChatFormatting.LIGHT_PURPLE).append(Component.literal(d.reason).withStyle(ChatFormatting.WHITE)), false)
            d.response
        } catch (e: Exception) {
            decide(player, battle, request)
        }
        submit(mc, battle, request, response)
    }

    private fun submit(mc: Minecraft, battle: ClientBattle, request: SingleActionRequest, response: ShowdownActionResponse) {
        val screen = mc.screen
        if (screen is BattleGUI) {
            screen.selectAction(request, response)
        } else if (request.response == null) {
            request.response = response
            battle.checkForFinishedChoosing()
        }
    }

    // ---------------------------------------------------------------- captura

    private fun isBall(stack: net.minecraft.world.item.ItemStack): Boolean {
        val item = stack.item
        return item is PokeBallItem && item.pokeBall.name.path != "master_ball"
    }

    private fun hasBalls(player: LocalPlayer): Boolean = (0..35).any { isBall(player.inventory.getItem(it)) }

    private fun ballRank(stack: net.minecraft.world.item.ItemStack): Int =
        when ((stack.item as? PokeBallItem)?.pokeBall?.name?.path) {
            "ultra_ball" -> 3
            "great_ball" -> 2
            "poke_ball" -> 1
            else -> 0
        }

    private fun holdBall(mc: Minecraft, player: LocalPlayer): Boolean {
        val inv = player.inventory
        val hot = (0..8).filter { isBall(inv.getItem(it)) }.maxByOrNull { ballRank(inv.getItem(it)) }
        if (hot != null) { inv.selected = hot; return true }
        val bag = (9..35).filter { isBall(inv.getItem(it)) }.maxByOrNull { ballRank(inv.getItem(it)) } ?: return false
        mc.gameMode?.handleInventoryMouseClick(player.inventoryMenu.containerId, bag, inv.selected, ClickType.SWAP, player)
        return true
    }

    /**
     * Contra un shiny: debilitarlo con el ataque más suave (Falso Tortazo si lo tiene) y, con la vida
     * a la mitad o menos, lanzar Poké Balls. Devuelve null cuando lanzó una Poké Ball.
     */
    private fun decideCapture(mc: Minecraft, player: LocalPlayer, battle: ClientBattle, request: SingleActionRequest): ShowdownActionResponse? {
        if (request.forceSwitch) return decide(player, battle, request)
        val opponent = battle.sides.flatMap { it.actors }.filter { it.uuid != player.uuid }
            .flatMap { it.activePokemon }.mapNotNull { it.battlePokemon }.firstOrNull()
        val ratio = opponent?.let { if (it.isHpFlat) it.hpValue / max(1f, it.maxHp) else it.hpValue }?.toDouble() ?: 1.0

        val moveset = request.moveSet
        val usable = moveset?.moves?.filter { !it.disabled && it.pp > 0 }.orEmpty()
        val actives = battle.sides.flatMap { it.actors }.find { it.uuid == player.uuid }?.pokemon
        val me = actives?.find { it.uuid == request.activePokemon.battlePokemon?.uuid }
        val types = if (lastTargetTypes.isNotEmpty()) lastTargetTypes else opponent?.species?.types?.toList().orEmpty()
        val falseSwipe = usable.firstOrNull { it.id == "falseswipe" }
        val gentle = usable.map { it to moveScore(me, Moves.getByNameOrDummy(it.id), types) }
            .filter { it.second > 0.0 }.minByOrNull { it.second }?.first

        val wantThrow = ratio <= 0.5 || (falseSwipe == null && gentle == null) || (falseSwipe != null && ratio <= 0.1)
        if (wantThrow && failedThrows < 3 && hasBalls(player) && throwBall(mc, player)) {
            lastThrowRequest = request
            throwWaitUntil = ticks + 100
            status(player, "¡Lanzando Poké Ball!")
            return null
        }
        if (!hasBalls(player)) {
            say(player, "Me quedé sin Poké Balls: huyo para no debilitar al shiny.", ChatFormatting.YELLOW)
            return ForfeitActionResponse()
        }
        val move = falseSwipe ?: gentle ?: return decide(player, battle, request)
        return MoveActionResponse(move.id, targetPnx(move, request))
    }

    private fun throwBall(mc: Minecraft, player: LocalPlayer): Boolean {
        val level = mc.level ?: return false
        val entity = (level.getEntity(captureEntityId) as? PokemonEntity)
            ?: level.entitiesForRendering().filterIsInstance<PokemonEntity>()
                .filter { it.ownerUUID == null && it.pokemon.shiny && it.distanceToSqr(player) < 24.0 * 24.0 }
                .minByOrNull { it.distanceToSqr(player) }
            ?: return false
        if (!holdBall(mc, player)) return false
        val dist = sqrt(entity.distanceToSqr(player))
        val aimY = entity.y + entity.bbHeight * 0.5 + dist * 0.06   // compensar la caída de la bola
        val dx = entity.x - player.x
        val dz = entity.z - player.z
        val dy = aimY - player.eyeY
        player.yRot = (Math.toDegrees(atan2(dz, dx)) - 90.0).toFloat()
        player.xRot = (-Math.toDegrees(atan2(dy, sqrt(dx * dx + dz * dz)))).toFloat()
        player.yHeadRot = player.yRot
        mc.gameMode?.useItem(player, InteractionHand.MAIN_HAND)
        player.swing(InteractionHand.MAIN_HAND)
        return true
    }

    private fun decide(player: LocalPlayer, battle: ClientBattle, request: SingleActionRequest): ShowdownActionResponse {
        val actors = battle.sides.flatMap { it.actors }
        val myActor = actors.find { it.uuid == player.uuid }
        val myPokemon: List<Pokemon> = myActor?.pokemon ?: CobblemonClient.storage.party.filterNotNull()

        val opponent = actors.filter { it.uuid != player.uuid }
            .flatMap { it.activePokemon }
            .mapNotNull { it.battlePokemon }
            .firstOrNull()
        val oppTypes: List<ElementalType> = when {
            opponent == null -> lastTargetTypes
            opponent.species.name == lastTargetSpecies && lastTargetTypes.isNotEmpty() -> lastTargetTypes
            else -> opponent.species.types.toList()
        }

        val activeUuid = request.activePokemon.battlePokemon?.uuid
        val active = myPokemon.find { it.uuid == activeUuid }

        if (request.forceSwitch) {
            return bestSwitch(battle, request, myPokemon, oppTypes, activeUuid) ?: PassActionResponse
        }

        val moveset = request.moveSet ?: return PassActionResponse
        val usable = moveset.moves.filter { !it.disabled && it.pp > 0 }.ifEmpty { moveset.moves.filter { !it.disabled } }
        if (usable.isEmpty()) return PassActionResponse

        val scored = usable.map { it to moveScore(active, Moves.getByNameOrDummy(it.id), oppTypes) }
        val best = scored.maxBy { it.second }

        // Si ningún ataque le hace daño (inmune), cambiar a uno que sí pueda
        if (best.second <= 0.0 && !moveset.trapped) {
            bestSwitch(battle, request, myPokemon, oppTypes, activeUuid, requireOffense = true)?.let { return it }
        }
        return MoveActionResponse(best.first.id, targetPnx(best.first, request))
    }

    private fun targetPnx(move: InBattleMove, request: SingleActionRequest): String? {
        val targets = move.target.targetList(request.activePokemon) ?: return null
        if (targets.isEmpty()) return null
        val enemy = targets.firstOrNull { !it.isAllied(request.activePokemon) } ?: targets.first()
        return enemy.getPNX()
    }

    private fun bestSwitch(
        battle: ClientBattle,
        request: SingleActionRequest,
        myPokemon: List<Pokemon>,
        oppTypes: List<ElementalType>,
        activeUuid: UUID?,
        requireOffense: Boolean = false
    ): ShowdownActionResponse? {
        val side = request.side ?: return null
        val alreadyChosen = battle.pendingActionRequests.mapNotNull { it.response }
            .filterIsInstance<SwitchActionResponse>().map { it.newPokemonId }.toSet()
        val candidates = side.pokemon
            .filter { "fnt" !in it.condition && !it.active }
            .mapNotNull { sp ->
                val mon = myPokemon.find { it.uuid == sp.uuid } ?: return@mapNotNull null
                if (mon.uuid == activeUuid || mon.uuid in alreadyChosen) return@mapNotNull null
                mon to hpRatio(sp.condition, mon)
            }
            .filter { it.second > 0.0 }
        val best = candidates.maxByOrNull { leadScore(it.first, oppTypes, it.second) } ?: return null
        if (requireOffense && bestOffense(best.first, oppTypes) <= 0.0) return null
        return SwitchActionResponse(best.first.uuid)
    }

    private fun hpRatio(condition: String, mon: Pokemon): Double {
        val hp = condition.substringBefore(" ").split("/")
        val cur = hp.getOrNull(0)?.toDoubleOrNull()
        val maxHp = hp.getOrNull(1)?.toDoubleOrNull()
        return if (cur != null && maxHp != null && maxHp > 0) cur / maxHp
        else mon.currentHealth.toDouble() / max(1, mon.maxHealth)
    }

    // ---------------------------------------------------------------- puntuaciones

    /** Daño esperado aproximado de un ataque contra los tipos del rival. */
    private fun moveScore(user: Pokemon?, move: MoveTemplate, defTypes: List<ElementalType>): Double {
        if (move.damageCategory == DamageCategories.STATUS || move.power <= 0.0) return 0.0
        val type = move.elementalType
        val effectiveness = if (defTypes.isEmpty()) 1.0 else TypeChart.multiplier(type, defTypes)
        val stab = if (user != null && user.types.any { it == type }) 1.5 else 1.0
        val accuracy = if (move.accuracy <= 0.0) 1.0 else (move.accuracy / 100.0).coerceIn(0.3, 1.0)
        val stat = when {
            user == null -> 100.0
            move.damageCategory == DamageCategories.PHYSICAL -> user.attack.toDouble()
            else -> user.specialAttack.toDouble()
        }
        return move.power * effectiveness * stab * accuracy * stat
    }

    private fun bestOffense(mon: Pokemon, oppTypes: List<ElementalType>): Double =
        mon.moveSet.getMoves()
            .filter { it.currentPp > 0 }
            .maxOfOrNull { moveScore(mon, it.template, oppTypes) } ?: 0.0

    /** Qué tan buena idea es sacar a este Pokémon contra el rival. */
    private fun leadScore(mon: Pokemon, oppTypes: List<ElementalType>, hpRatio: Double): Double {
        val offense = bestOffense(mon, oppTypes) + 1.0
        val worstHit = oppTypes.maxOfOrNull { TypeChart.multiplier(it, mon.types) } ?: 1.0
        val defense = when {
            worstHit >= 4.0 -> 0.35
            worstHit >= 2.0 -> 0.6
            worstHit <= 0.0 -> 1.4
            worstHit < 1.0 -> 1.2
            else -> 1.0
        }
        val health = 0.25 + 0.75 * hpRatio.coerceIn(0.0, 1.0)
        return offense * defense * health * (1.0 + mon.level / 50.0)
    }

    // ---------------------------------------------------------------- mensajes

    private var lastStatus = ""
    private var lastStatusAt = 0L

    private fun status(player: LocalPlayer, text: String) {
        if (text == lastStatus && ticks - lastStatusAt < 40) return
        lastStatus = text
        lastStatusAt = ticks
        player.displayClientMessage(Component.literal("⚔ $text").withStyle(ChatFormatting.AQUA), true)
    }

    private fun say(player: LocalPlayer, text: String, color: ChatFormatting) {
        player.displayClientMessage(
            Component.literal("[Cobble Trainer] ").withStyle(ChatFormatting.GOLD)
                .append(Component.literal(text).withStyle(color)),
            false
        )
    }
}
