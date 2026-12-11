package com.fabiavfv.cobbletrainer

import com.cobblemon.mod.common.api.moves.MoveTemplate
import com.cobblemon.mod.common.api.moves.Moves
import com.cobblemon.mod.common.api.moves.categories.DamageCategories
import com.cobblemon.mod.common.api.pokemon.stats.Stat
import com.cobblemon.mod.common.api.pokemon.stats.Stats
import com.cobblemon.mod.common.api.types.ElementalType
import com.cobblemon.mod.common.api.types.ElementalTypes
import com.cobblemon.mod.common.battles.InBattleMove
import com.cobblemon.mod.common.battles.MoveActionResponse
import com.cobblemon.mod.common.battles.PassActionResponse
import com.cobblemon.mod.common.battles.ShowdownActionResponse
import com.cobblemon.mod.common.battles.SwitchActionResponse
import com.cobblemon.mod.common.client.battle.ClientBattle
import com.cobblemon.mod.common.client.battle.ClientBattlePokemon
import com.cobblemon.mod.common.client.battle.SingleActionRequest
import com.cobblemon.mod.common.pokemon.Pokemon
import net.minecraft.core.registries.BuiltInRegistries
import java.util.UUID
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * "Modo Genio": decide cada turno como un jugador competitivo.
 * Estima el daño real (fórmula de Showdown) con tus estadísticas exactas y una estimación de las
 * del rival, mira quién es más rápido, usa movimientos de estado cuando tiene sentido,
 * megaevoluciona y cambia de Pokémon cuando el rival te va a debilitar.
 */
object BattleBrain {

    data class Decision(val response: ShowdownActionResponse, val reason: String)

    // Memoria de la batalla actual
    private var battleId: UUID? = null
    private var toxicSpikesLayers = 0
    private val tauntedOpponents = mutableSetOf<UUID>()
    private var lastWasSwitch = false
    private var turnsOnField = 0
    private var lastActiveUuid: UUID? = null

    // ------------------------------------------------------------------ datos del rival

    private class Foe(
        val bp: ClientBattlePokemon?,
        val types: List<ElementalType>,
        val level: Int,
        val hp: Double, val atk: Double, val def: Double, val spa: Double, val spd: Double, val spe: Double,
        val hpRatio: Double,
        val physical: Boolean,
        val bulky: Boolean,
        val statusName: String?,
        val weightKg: Double
    )

    private fun foeOf(bp: ClientBattlePokemon?, fallbackTypes: List<ElementalType>): Foe {
        if (bp == null) {
            return Foe(null, fallbackTypes, 50, 160.0, 110.0, 100.0, 110.0, 100.0, 110.0, 1.0, true, false, null, 50.0)
        }
        val form = try { bp.species.getForm(bp.state.currentAspects) } catch (e: Exception) { bp.species.standardForm }
        val base = form.baseStats
        val lvl = max(1, bp.level)
        fun b(s: Stat) = (base[s] ?: 80).toDouble()
        // Supone un rival bien entrenado: IV 31, EVs altos en ataque/velocidad, medios en defensas
        fun stat(s: Stat, ev: Int, nature: Double) = floor((floor((2 * b(s) + 31 + ev / 4) * lvl / 100.0) + 5) * nature)
        val hp = floor((2 * b(Stats.HP) + 31 + 21) * lvl / 100.0) + lvl + 10
        val stages = bp.statChanges
        fun staged(v: Double, s: Stat) = v * stageMult(stages[s] ?: 0)
        val ratio = (if (bp.isHpFlat) bp.hpValue / max(1f, bp.maxHp) else bp.hpValue).toDouble().coerceIn(0.0, 1.0)
        val physical = b(Stats.ATTACK) >= b(Stats.SPECIAL_ATTACK)
        val bulky = b(Stats.HP) + b(Stats.DEFENCE) + b(Stats.SPECIAL_DEFENCE) > 1.3 * (b(Stats.ATTACK) + b(Stats.SPECIAL_ATTACK))
        return Foe(
            bp, form.types.toList(), lvl, hp,
            staged(stat(Stats.ATTACK, if (physical) 252 else 84, if (physical) 1.1 else 1.0), Stats.ATTACK),
            staged(stat(Stats.DEFENCE, 84, 1.0), Stats.DEFENCE),
            staged(stat(Stats.SPECIAL_ATTACK, if (!physical) 252 else 84, if (!physical) 1.1 else 1.0), Stats.SPECIAL_ATTACK),
            staged(stat(Stats.SPECIAL_DEFENCE, 84, 1.0), Stats.SPECIAL_DEFENCE),
            staged(stat(Stats.SPEED, 252, 1.0), Stats.SPEED),
            ratio, physical, bulky,
            bp.status?.name?.path,
            form.weight / 10.0
        )
    }

    private fun stageMult(stage: Int): Double =
        if (stage >= 0) (2.0 + stage) / 2.0 else 2.0 / (2.0 - stage)

    // ------------------------------------------------------------------ nuestros Pokémon

    private fun itemId(p: Pokemon): String = BuiltInRegistries.ITEM.getKey(p.heldItem().item).path
    private fun abilityId(p: Pokemon): String = p.ability.name.lowercase()
    private fun isMega(p: Pokemon): Boolean = p.aspects.any { it.contains("mega") }
    private fun hpRatio(p: Pokemon): Double = p.currentHealth.toDouble() / max(1, p.maxHealth)

    private fun mySpeed(p: Pokemon, bp: ClientBattlePokemon?): Double {
        var s = p.speed.toDouble() * stageMult(bp?.statChanges?.get(Stats.SPEED) ?: 0)
        if (bp?.status?.name?.path == "paralysis" || p.status?.status?.name?.path == "paralysis") s *= 0.5
        return s
    }

    // ------------------------------------------------------------------ daño

    private fun baseDamage(level: Int, power: Double, atk: Double, def: Double): Double =
        floor(floor(floor(2.0 * level / 5.0 + 2.0) * power * atk / max(1.0, def)) / 50.0) + 2.0

    /** Potencia efectiva de nuestros movimientos con sus casos especiales. */
    private fun movePower(id: String, t: MoveTemplate, me: Pokemon, foe: Foe, foeFaster: Boolean): Double = when (id) {
        "grassknot" -> when {
            foe.weightKg < 10 -> 20.0; foe.weightKg < 25 -> 40.0; foe.weightKg < 50 -> 60.0
            foe.weightKg < 100 -> 80.0; foe.weightKg < 200 -> 100.0; else -> 120.0
        }
        "avalanche" -> if (foeFaster) 120.0 else 60.0
        "tripleaxel" -> 94.0              // 20+40+60 con la precisión de cada golpe
        "knockoff" -> 97.5                // 65 × 1.5 si el rival lleva objeto
        else -> t.power
    }

    /** Daño esperado, como fracción de la vida máxima del rival. */
    private fun ourDamage(me: Pokemon, myBp: ClientBattlePokemon?, moveId: String, foe: Foe, foeFaster: Boolean, willMega: Boolean): Double {
        val t = Moves.getByNameOrDummy(moveId)
        if (t.damageCategory == DamageCategories.STATUS) return 0.0
        var power = movePower(moveId, t, me, foe, foeFaster)
        if (power <= 0.0) return 0.0
        var type = t.elementalType
        val ability = abilityId(me)
        val mega = willMega || isMega(me)
        val species = me.species.name.lowercase()

        // Aerilate de Mega-Salamence: los ataques Normal pasan a Volador y pegan ×1.2
        if (mega && species == "salamence" && type == ElementalTypes.NORMAL) { type = ElementalTypes.FLYING; power *= 1.2 }
        if (ability == "technician" && power <= 60.0) power *= 1.5

        val physical = t.damageCategory == DamageCategories.PHYSICAL
        val stages = myBp?.statChanges ?: mutableMapOf()
        var atk = if (physical) me.attack * stageMult(stages[Stats.ATTACK] ?: 0) else me.specialAttack * stageMult(stages[Stats.SPECIAL_ATTACK] ?: 0)
        if (mega) atk *= 1.25   // las megas suben bastante sus ataques
        val burned = myBp?.status?.name?.path == "burn"
        if (burned && physical) atk *= 0.5
        val def = if (physical) foe.def else foe.spd

        var eff = TypeChart.multiplier(type, foe.types)
        // Scrappy de Mega-Lopunny: Normal y Lucha golpean a los Fantasma
        if (eff == 0.0 && mega && species == "lopunny" && (type == ElementalTypes.NORMAL || type == ElementalTypes.FIGHTING)) {
            eff = TypeChart.multiplier(type, foe.types.filter { it != ElementalTypes.GHOST })
        }
        val stab = when {
            ability == "protean" || ability == "libero" -> 1.5
            me.types.any { it == type } -> if (ability == "adaptability") 2.0 else 1.5
            mega && species == "salamence" && type == ElementalTypes.FLYING -> 1.5
            else -> 1.0
        }
        val item = itemId(me)
        val itemMod = when {
            item == "life_orb" -> 1.3
            item == "expert_belt" && eff > 1.0 -> 1.2
            else -> 1.0
        }
        val acc = if (t.accuracy <= 0.0) 1.0 else (t.accuracy / 100.0).coerceIn(0.3, 1.0)
        val dmg = baseDamage(me.level, power, atk, def) * stab * eff * itemMod * 0.925
        return dmg / foe.hp * acc
    }

    /** Lo que el rival probablemente nos quita con su mejor ataque (fracción de NUESTRA vida máxima). */
    private fun threatTo(me: Pokemon, myBp: ClientBattlePokemon?, foe: Foe): Double {
        val stages = myBp?.statChanges ?: mutableMapOf()
        val def = me.defence * stageMult(stages[Stats.DEFENCE] ?: 0)
        val spd = me.specialDefence * stageMult(stages[Stats.SPECIAL_DEFENCE] ?: 0)
        val foeBurned = foe.statusName == "burn"
        var best = 0.0
        // Ataques que suponemos: STAB de sus tipos (90) y una cobertura neutra (80)
        val options = foe.types.map { it to 90.0 } + listOf<Pair<ElementalType?, Double>>(null to 80.0)
        for ((type, power) in options) {
            for (physical in listOf(true, false)) {
                // sólo su lado ofensivo bueno, y el otro a medias
                val a = if (physical) foe.atk * (if (foeBurned) 0.5 else 1.0) else foe.spa
                val weight = if (physical == foe.physical) 1.0 else 0.75
                val d = if (physical) def else spd
                val eff = if (type == null) 1.0 else TypeChart.multiplier(type, me.types)
                if (abilityId(me) == "levitate" && type == ElementalTypes.GROUND) continue
                val stab = if (type != null) 1.5 else 1.0
                val dmg = baseDamage(foe.level, power, a, d) * stab * eff * 0.925 * weight
                best = max(best, dmg / max(1, me.maxHealth))
            }
        }
        return best
    }

    // ------------------------------------------------------------------ decisión

    fun decide(myId: UUID, battle: ClientBattle, request: SingleActionRequest, party: List<Pokemon>, fallbackTypes: List<ElementalType>): Decision {
        val ref = battle.battleId
        if (battleId != ref) {
            battleId = ref; toxicSpikesLayers = 0; tauntedOpponents.clear(); lastWasSwitch = false; turnsOnField = 0; lastActiveUuid = null
        }
        val actors = battle.sides.flatMap { it.actors }
        val myPokemon = actors.find { it.uuid == myId }?.pokemon ?: party
        val foeBp = actors.filter { it.uuid != myId }.flatMap { it.activePokemon }.mapNotNull { it.battlePokemon }.firstOrNull()
        val foe = foeOf(foeBp, fallbackTypes)

        val myBp = request.activePokemon.battlePokemon
        val me = myPokemon.find { it.uuid == myBp?.uuid }
        if (myBp?.uuid != lastActiveUuid) { lastActiveUuid = myBp?.uuid; turnsOnField = 0 }

        if (request.forceSwitch || me == null) {
            val pick = bestSwitch(request, myPokemon, foe, myBp?.uuid, forced = true)
            lastWasSwitch = true
            return pick ?: Decision(PassActionResponse, "Sin opciones")
        }
        val moveset = request.moveSet ?: return Decision(PassActionResponse, "Esperando")
        val usable = moveset.moves.filter { !it.disabled && it.pp > 0 }.ifEmpty { moveset.moves.filter { !it.disabled } }
        if (usable.isEmpty()) return Decision(PassActionResponse, "Sin movimientos")

        val willMega = moveset.canMegaEvo
        val gimmick = if (willMega) "mega" else null
        val mySpe = mySpeed(me, myBp) * (if (willMega) 1.1 else 1.0)
        val foeFaster = foe.spe > mySpe
        val myHp = hpRatio(me)
        val threat = threatTo(me, myBp, foe)
        val sashUp = itemId(me) == "focus_sash" && myHp >= 0.999
        val willBeKO = threat >= myHp && !sashUp
        val firstTurn = turnsOnField == 0
        val foeGhost = foe.types.any { it == ElementalTypes.GHOST }

        fun respond(move: InBattleMove, why: String): Decision {
            turnsOnField++
            lastWasSwitch = false
            return Decision(MoveActionResponse(move.id, targetPnx(move, request), gimmick), why)
        }
        fun dmg(m: InBattleMove) = ourDamage(me, myBp, m.id, foe, foeFaster, willMega)
        fun prio(m: InBattleMove) = Moves.getByNameOrDummy(m.id).priority
        val name = me.getDisplayName().string

        val attacks = usable.filter { Moves.getByNameOrDummy(it.id).damageCategory != DamageCategories.STATUS }
        val bestAttack = attacks.maxByOrNull { dmg(it) }
        val bestDmg = bestAttack?.let { dmg(it) } ?: 0.0

        // 1) Golpe Bajo/Sorpresa (Fake Out) en el primer turno: daño gratis y retrocede
        usable.firstOrNull { it.id == "fakeout" }?.let {
            if (firstTurn && (!foeGhost || willMega || isMega(me)) && dmg(it) < foe.hpRatio) {
                return respond(it, "$name usa Sorpresa: daño gratis y el rival retrocede")
            }
        }

        // 2) Rematar: si un ataque lo debilita y golpeamos primero (o con prioridad)
        val kills = attacks.filter { dmg(it) >= foe.hpRatio * 1.05 }
        val safeKill = kills.filter { !foeFaster || prio(it) > 0 }.maxByOrNull { Moves.getByNameOrDummy(it.id).accuracy.let { a -> if (a <= 0) 101.0 else a } }
        if (safeKill != null) return respond(safeKill, "$name remata con ${safeKill.id}: lo debilita antes de que actúe")
        // Prioridad para rematar aunque sea más rápido
        attacks.filter { prio(it) > 0 && dmg(it) >= foe.hpRatio * 1.05 }.firstOrNull()?.let {
            return respond(it, "$name remata con prioridad")
        }

        // 3) Peligro: el rival nos debilita antes de que hagamos algo útil → cambiar si hay alguien que aguante
        if (willBeKO && (foeFaster || bestDmg < foe.hpRatio) && !moveset.trapped && !lastWasSwitch) {
            bestSwitch(request, myPokemon, foe, myBp?.uuid, forced = false)?.let { return it }
        }
        // Inmune o casi sin daño y hay alguien mucho mejor
        if (bestDmg < 0.12 && !moveset.trapped && !lastWasSwitch && usable.none { isUsefulStatus(it.id, me, foe, threat, myHp, mySpe) }) {
            bestSwitch(request, myPokemon, foe, myBp?.uuid, forced = false, minOffense = 0.3)?.let { return it }
        }

        // 4) Movimientos de estado y de potenciar cuando es seguro
        val safe = threat < 0.45 * myHp + (if (sashUp) 0.5 else 0.0)
        val atkStage = myBp?.statChanges?.get(Stats.ATTACK) ?: 0
        usable.firstOrNull { it.id == "dragondance" || it.id == "swordsdance" }?.let {
            if (safe && myHp >= 0.6 && atkStage < 2 && bestDmg < foe.hpRatio) return respond(it, "$name se potencia: el rival no le hace mucho daño")
        }
        usable.firstOrNull { it.id == "willowisp" }?.let {
            if (foe.statusName == null && foe.physical && foe.types.none { t -> t == ElementalTypes.FIRE } && threat < myHp && bestDmg < foe.hpRatio)
                return respond(it, "$name quema al rival: es atacante físico (pierde la mitad de su ataque)")
        }
        usable.firstOrNull { it.id == "thunderwave" }?.let {
            if (foe.statusName == null && foeFaster && foe.types.none { t -> t == ElementalTypes.ELECTRIC || t == ElementalTypes.GROUND } && threat < myHp && bestDmg < foe.hpRatio)
                return respond(it, "$name paraliza al rival: es más rápido que tu equipo")
        }
        usable.firstOrNull { it.id == "taunt" }?.let {
            val id = foeBp?.uuid
            if (foe.bulky && id != null && id !in tauntedOpponents && threat < 0.5 * myHp && bestDmg < 0.45) {
                tauntedOpponents.add(id)
                return respond(it, "$name usa Mofa: el rival es defensivo y querrá curarse o potenciarse")
            }
        }
        usable.firstOrNull { it.id == "toxicspikes" }?.let {
            if (toxicSpikesLayers < 1 && (safe || sashUp) && bestDmg < foe.hpRatio) {
                toxicSpikesLayers++
                return respond(it, "$name pone Púas Tóxicas: envenenará a los que entren")
            }
        }

        // 5) Atacar con lo que más daño hace (y curarse con Puño Drenaje si hace casi lo mismo)
        if (bestAttack == null) return respond(usable.first(), "$name no tiene ataques útiles")
        val drain = attacks.firstOrNull { it.id == "drainpunch" }
        if (drain != null && myHp < 0.6 && dmg(drain) >= bestDmg * 0.8) return respond(drain, "$name usa Puño Drenaje: pega casi igual y se cura")
        return respond(bestAttack, "$name ataca con ${bestAttack.id} (~${(bestDmg * 100).toInt()}% de daño)")
    }

    private fun isUsefulStatus(id: String, me: Pokemon, foe: Foe, threat: Double, myHp: Double, mySpe: Double): Boolean = when (id) {
        "willowisp" -> foe.statusName == null && foe.physical && foe.types.none { it == ElementalTypes.FIRE }
        "thunderwave" -> foe.statusName == null && foe.spe > mySpe && foe.types.none { it == ElementalTypes.ELECTRIC || it == ElementalTypes.GROUND }
        "dragondance", "swordsdance" -> threat < 0.45 * myHp
        else -> false
    }

    /** Elige a quién sacar: que aguante bien al rival y le pegue fuerte. */
    private fun bestSwitch(
        request: SingleActionRequest, myPokemon: List<Pokemon>, foe: Foe, activeUuid: UUID?,
        forced: Boolean, minOffense: Double = 0.0
    ): Decision? {
        val side = request.side ?: return null
        val candidates = side.pokemon.filter { "fnt" !in it.condition && !it.active }
            .mapNotNull { sp -> myPokemon.find { it.uuid == sp.uuid }?.takeIf { it.uuid != activeUuid } }
            .filter { it.currentHealth > 0 }
        if (candidates.isEmpty()) return null

        data class Option(val mon: Pokemon, val score: Double, val take: Double, val offense: Double, val faster: Boolean)
        val options = candidates.map { mon ->
            val hp = hpRatio(mon)
            val take = threatTo(mon, null, foe)
            val faster = mySpeed(mon, null) > foe.spe
            val offense = mon.moveSet.getMoves().filter { it.currentPp > 0 }.maxOfOrNull { mv ->
                ourDamage(mon, null, mv.name.lowercase(), foe, !faster, false)
            } ?: 0.0
            // Si entra por cambio recibe un golpe gratis (no forzado): pesa más lo que aguanta
            val entryHit = if (forced) 0.0 else take
            val survives = hp - entryHit > 0.15
            val kos = offense >= foe.hpRatio && (faster || take < hp - entryHit)
            var score = offense * 1.2 - take * (if (forced) 1.0 else 1.6) + hp * 0.4
            if (kos) score += 1.0
            if (faster) score += 0.25
            if (!survives) score -= 3.0
            Option(mon, score, take, offense, faster)
        }
        val best = options.maxByOrNull { it.score } ?: return null
        if (!forced) {
            // Sólo cambiar si de verdad aguanta y aporta
            if (best.take >= hpRatio(best.mon) * 0.6 || best.offense < minOffense || best.score < 0) return null
        }
        lastWasSwitch = true
        turnsOnField = 0
        val why = if (forced) "Sale ${best.mon.getDisplayName().string}: el que mejor encaja contra el rival"
        else "Cambio a ${best.mon.getDisplayName().string}: el rival iba a debilitar al actual y este aguanta mejor"
        return Decision(SwitchActionResponse(best.mon.uuid), why)
    }

    private fun targetPnx(move: InBattleMove, request: SingleActionRequest): String? {
        val targets = move.target.targetList(request.activePokemon) ?: return null
        if (targets.isEmpty()) return null
        val enemy = targets.firstOrNull { !it.isAllied(request.activePokemon) } ?: targets.first()
        return enemy.getPNX()
    }

    @Suppress("unused")
    private fun clamp(v: Double) = min(1.0, max(0.0, v))
}
