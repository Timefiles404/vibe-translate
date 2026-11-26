import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("net.neoforged.moddev.legacyforge")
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
val forgeVersion = property("deps.forge").toString()
val mcRange = property("deps.mc_range").toString()
val forgeRange = property("deps.forge_range").toString()
val kffVersion = property("deps.kff").toString()
val kffRange = property("deps.kff_range").toString()
val targetJava = property("build.java").toString().toInt()

group = modGroup
version = "$modVersion+mc$mcVersion-forge"

base {
    archivesName.set("$modId-forge-$mcVersion")
}

repositories {
    mavenCentral()
    maven("https://maven.neoforged.net/releases/") { name = "NeoForged" }
    maven("https://maven.minecraftforge.net/") { name = "MinecraftForge" }
    maven("https://repo.spongepowered.org/repository/maven-public/") { name = "SpongePowered" }
    maven("https://thedarkcolour.github.io/KotlinForForge/") { name = "KotlinForForge" }
}

val coreEmbed = configurations.create("coreEmbed") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

legacyForge {
    version = forgeVersion

    runs {
        create("client") {
            client()
        }
    }

    mods {
        create(modId) {
            sourceSet(sourceSets.main.get())
        }
    }
}

mixin {
    add(sourceSets.main.get(), "$modId.refmap.json")
    config("$modId.mixins.json")
}

dependencies {
    annotationProcessor("org.spongepowered:mixin:0.8.5:processor")
    implementation("thedarkcolour:kotlinforforge:$kffVersion")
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
        "minecraft_version_range" to mcRange,
        "forge_version_range" to forgeRange,
        "kff_loader_range" to kffRange,
        "mixin_java_level" to "JAVA_17"
    )
    inputs.properties(props)

    exclude("fabric.mod.json", "META-INF/neoforge.mods.toml")

    filesMatching(listOf("META-INF/mods.toml", "vibetranslate.mixins.json")) {
        expand(props)
    }
}

tasks.named("reobfJar") {
    doFirst {
        val tsrgFile = layout.buildDirectory.file("mixin/$modId.refmap.json.mappings.tsrg").get().asFile
        if (!tsrgFile.exists()) {
            tsrgFile.parentFile.mkdirs()
            tsrgFile.writeText("tsrg2 left right\n")
        }
    }
}

tasks.jar {
    dependsOn(coreEmbed)
    manifest.attributes(
        mapOf("MixinConfigs" to "$modId.mixins.json")
    )
    from(provider { coreEmbed.map { if (it.isDirectory) it else zipTree(it) } })
    from(rootProject.file("LICENSE")) {
        rename { "${it}_$modId" }
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
