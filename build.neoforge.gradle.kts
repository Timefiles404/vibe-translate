import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("net.neoforged.moddev")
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
val neoVersion = property("deps.neoforge").toString()
val mcRange = property("deps.mc_range").toString()
val neoRange = property("deps.neo_range").toString()
val kffVersion = property("deps.kff").toString()
val kffRange = property("deps.kff_range").toString()
val targetJava = property("build.java").toString().toInt()

group = modGroup
version = "$modVersion+mc$mcVersion-neoforge"

base {
    archivesName.set("$modId-neoforge-$mcVersion")
}

repositories {
    mavenCentral()
    maven("https://maven.neoforged.net/releases/") { name = "NeoForged" }
    maven("https://thedarkcolour.github.io/KotlinForForge/") { name = "KotlinForForge" }
}

val coreEmbed = configurations.create("coreEmbed") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

neoForge {
    version = neoVersion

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

dependencies {
    implementation("thedarkcolour:kotlinforforge-neoforge:$kffVersion")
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

tasks.named<JavaCompile>("compileJava") {
    dependsOn("compileKotlin")
    classpath += files(tasks.named("compileKotlin"))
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
        "neo_version_range" to neoRange,
        "kff_loader_range" to kffRange,
        "mixin_java_level" to "JAVA_21"
    )
    inputs.properties(props)

    exclude("fabric.mod.json", "META-INF/mods.toml")

    filesMatching(listOf("META-INF/neoforge.mods.toml", "vibetranslate.mixins.json")) {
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
