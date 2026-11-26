plugins {
    id("dev.kikugie.stonecutter")
    kotlin("jvm") apply false
    kotlin("plugin.serialization") apply false
    id("net.fabricmc.fabric-loom") apply false
    id("net.fabricmc.fabric-loom-remap") apply false
    id("net.neoforged.moddev") apply false
    id("net.neoforged.moddev.legacyforge") apply false
}

stonecutter active "26.3-fabric"

stonecutter parameters {
    val loader = current.project.substringAfterLast('-')
    constants.match(loader, "fabric", "neoforge", "forge")
}

stonecutter tasks {
    order("publishMods")
}

tasks.register("chiseledBuild") {
    group = "project"
    description = "Builds :core tests and all 12 Minecraft version/loader targets."
    dependsOn(":core:check")
    stonecutter.versions.forEach { target ->
        dependsOn(":${target.project}:build")
    }
}
