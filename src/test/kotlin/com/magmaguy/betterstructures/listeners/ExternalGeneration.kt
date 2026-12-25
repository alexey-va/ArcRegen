package com.magmaguy.betterstructures.listeners

import org.bukkit.World
import org.bukkit.generator.BlockPopulator

// Binary name and constructor of the observer in BetterStructures 2.7.17-local.3.
internal class ExternalGeneration {
    class GenerationWitness(@Suppress("UNUSED_PARAMETER") world: World) : BlockPopulator()
}
