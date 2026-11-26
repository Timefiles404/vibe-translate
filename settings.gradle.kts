pluginManagement {
    repositories {
        mavenCentral()
        maven("https://maven.kikugie.dev/releases") {
            name = "KikuGie"
            content { includeGroupByRegex("dev\\.kikugie.*") }
        }
        maven("https://maven.fabricmc.net/") {
            name = "FabricMC"
            content {
                includeGroupByRegex("net\\.fabricmc.*")
                includeGroup("fabric-loom")
            }
        }
        maven("https://maven.neoforged.net/releases/") {
            name = "NeoForged"
            content { includeGroupByRegex("net\\.neoforged.*") }
        }
        maven("https://maven.minecraftforge.net/") {
            name = "MinecraftForge"
            content { includeGroupByRegex("net\\.minecraftforge.*") }
        }
        maven("https://thedarkcolour.github.io/KotlinForForge/") {
            name = "KotlinForForge"
            content { includeGroup("thedarkcolour") }
        }
        gradlePluginPortal()
    }
    plugins {
        val kotlinVersion = providers.gradleProperty("kotlin.version").get()
        val loomVersion = providers.gradleProperty("loom.version").get()
        val moddevVersion = providers.gradleProperty("moddev.version").get()

        kotlin("jvm") version kotlinVersion
        kotlin("plugin.serialization") version kotlinVersion
        id("net.fabricmc.fabric-loom") version loomVersion
        id("net.fabricmc.fabric-loom-remap") version loomVersion
        id("net.neoforged.moddev") version moddevVersion
        id("net.neoforged.moddev.legacyforge") version moddevVersion
    }
}

plugins {
    id("dev.kikugie.stonecutter") version "0.10"
}

rootProject.name = "vibe-translate"

include(":core")

stonecutter {
    kotlinController = true

    create(rootProject) {
        // Era A: Unobfuscated Modern Line (Java 25, SDL input)
        version("26.3-fabric", "26.3").buildscript("build.fabric-unobf.gradle.kts")
        version("26.3-neoforge", "26.3").buildscript("build.neoforge.gradle.kts")
        version("26.2-fabric", "26.2").buildscript("build.fabric-unobf.gradle.kts")
        version("26.2-neoforge", "26.2").buildscript("build.neoforge.gradle.kts")

        // Era B: Data-Component Obfuscated Line (Java 21)
        version("1.21.11-fabric", "1.21.11").buildscript("build.fabric-remap.gradle.kts")
        version("1.21.11-neoforge", "1.21.11").buildscript("build.neoforge.gradle.kts")
        version("1.21.4-fabric", "1.21.4").buildscript("build.fabric-remap.gradle.kts")
        version("1.21.4-neoforge", "1.21.4").buildscript("build.neoforge.gradle.kts")
        version("1.21.1-fabric", "1.21.1").buildscript("build.fabric-remap.gradle.kts")
        version("1.21.1-neoforge", "1.21.1").buildscript("build.neoforge.gradle.kts")

        // Era C: Classic Modpack Line (Java 17)
        version("1.20.1-fabric", "1.20.1").buildscript("build.fabric-remap.gradle.kts")
        version("1.20.1-forge", "1.20.1").buildscript("build.forge.gradle.kts")

        vcsVersion = "26.3-fabric"
    }
}
