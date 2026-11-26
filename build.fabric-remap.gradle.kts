import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("net.fabricmc.fabric-loom-remap")
    `maven-publish`
}

val modId = property("mod.id").toString()
val modName = property("mod.name").toString()
val modVersion = property("mod.version").toString()
val modGroup = property("mod.group").toString()
val modLicense = property("mod.license").toString()
val modAuthors = property("mod.authors").toString()
val modDescription = property("mod.description").toString()

val mcVersion = property("deps.minecraft").toString()
val mcDep = property("deps.mc_dep").toString()
val loaderVersion = property("deps.fabric_loader").toString()
val fabricApiVersion = property("deps.fabric_api").toString()
val flkVersion = property("deps.flk").toString()
val targetJava = property("build.java").toString().toInt()
val mixinJavaLevel = if (targetJava >= 21) "JAVA_21" else "JAVA_17"

group = modGroup
version = "$modVersion+mc$mcVersion-fabric"

base {
    archivesName.set("$modId-fabric-$mcVersion")
}

repositories {
    mavenCentral()
    maven("https://maven.fabricmc.net/") { name = "FabricMC" }
}

val coreEmbed = configurations.create("coreEmbed") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    minecraft("com.mojang:minecraft:$mcVersion")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:$loaderVersion")
    modImplementation("net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
    modImplementation("net.fabricmc:fabric-language-kotlin:$flkVersion")

    implementation(project(":core")) {
        isTransitive = false
    }
    coreEmbed(project(":core"))
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(targetJava))
    }
    withSourcesJar()
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(targetJava.toString()))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(targetJava)
    options.encoding = "UTF-8"
}

tasks.processResources {
    val props = mapOf(
        "version" to project.version.toString(),
        "mod_id" to modId,
        "mod_name" to modName,
        "mod_description" to modDescription,
        "mod_authors" to modAuthors,
        "mod_license" to modLicense,
        "loader_version" to loaderVersion,
        "minecraft_dep" to mcDep,
        "flk_version" to flkVersion,
        "mixin_java_level" to mixinJavaLevel
    )
    inputs.properties(props)

    exclude("META-INF/neoforge.mods.toml", "META-INF/mods.toml")

    filesMatching(listOf("fabric.mod.json", "vibetranslate.mixins.json")) {
        expand(props)
    }
}

tasks.jar {
    dependsOn(coreEmbed)
    from(provider { coreEmbed.map { if (it.isDirectory) it else zipTree(it) } })
    from(rootProject.file("LICENSE")) {
        rename { "${it}_$modId" }
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
