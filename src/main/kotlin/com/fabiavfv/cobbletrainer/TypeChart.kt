package com.fabiavfv.cobbletrainer

import com.cobblemon.mod.common.api.types.ElementalType

/** Tabla de efectividad de tipos (Gen 6+). */
object TypeChart {
    private val superEffective = mapOf(
        "normal" to setOf(),
        "fire" to setOf("grass", "ice", "bug", "steel"),
        "water" to setOf("fire", "ground", "rock"),
        "grass" to setOf("water", "ground", "rock"),
        "electric" to setOf("water", "flying"),
        "ice" to setOf("grass", "ground", "flying", "dragon"),
        "fighting" to setOf("normal", "ice", "rock", "dark", "steel"),
        "poison" to setOf("grass", "fairy"),
        "ground" to setOf("fire", "electric", "poison", "rock", "steel"),
        "flying" to setOf("grass", "fighting", "bug"),
        "psychic" to setOf("fighting", "poison"),
        "bug" to setOf("grass", "psychic", "dark"),
        "rock" to setOf("fire", "ice", "flying", "bug"),
        "ghost" to setOf("psychic", "ghost"),
        "dragon" to setOf("dragon"),
        "dark" to setOf("psychic", "ghost"),
        "steel" to setOf("ice", "rock", "fairy"),
        "fairy" to setOf("fighting", "dragon", "dark")
    )

    private val notVeryEffective = mapOf(
        "normal" to setOf("rock", "steel"),
        "fire" to setOf("fire", "water", "rock", "dragon"),
        "water" to setOf("water", "grass", "dragon"),
        "grass" to setOf("fire", "grass", "poison", "flying", "bug", "dragon", "steel"),
        "electric" to setOf("electric", "grass", "dragon"),
        "ice" to setOf("fire", "water", "ice", "steel"),
        "fighting" to setOf("poison", "flying", "psychic", "bug", "fairy"),
        "poison" to setOf("poison", "ground", "rock", "ghost"),
        "ground" to setOf("grass", "bug"),
        "flying" to setOf("electric", "rock", "steel"),
        "psychic" to setOf("psychic", "steel"),
        "bug" to setOf("fire", "fighting", "poison", "flying", "ghost", "steel", "fairy"),
        "rock" to setOf("fighting", "ground", "steel"),
        "ghost" to setOf("dark"),
        "dragon" to setOf("steel"),
        "dark" to setOf("fighting", "dark", "fairy"),
        "steel" to setOf("fire", "water", "electric", "steel"),
        "fairy" to setOf("fire", "poison", "steel")
    )

    private val immune = mapOf(
        "normal" to setOf("ghost"),
        "electric" to setOf("ground"),
        "fighting" to setOf("ghost"),
        "poison" to setOf("steel"),
        "ground" to setOf("flying"),
        "psychic" to setOf("dark"),
        "ghost" to setOf("normal"),
        "dragon" to setOf("fairy")
    )

    fun single(attack: String, defend: String): Double {
        val a = attack.lowercase()
        val d = defend.lowercase()
        return when {
            immune[a]?.contains(d) == true -> 0.0
            superEffective[a]?.contains(d) == true -> 2.0
            notVeryEffective[a]?.contains(d) == true -> 0.5
            else -> 1.0
        }
    }

    fun multiplier(attack: ElementalType, defenders: Iterable<ElementalType>): Double =
        defenders.fold(1.0) { acc, t -> acc * single(attack.name, t.name) }
}
