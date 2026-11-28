import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    id("net.fabricmc.fabric-loom")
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

group = modGroup
version = "$modVersion+mc$mcVersion-fabric"

base {
    archivesName.set("$modId-fabric-$mcVersion")
}

loom {
    noIntermediateMappings()
    val customRunDir = providers.gradleProperty("vibetranslate.runDir").orNull
    val quickPlayServer = providers.gradleProperty("vibetranslate.quickPlay").orNull
    if (customRunDir != null || quickPlayServer != null) {
        runs {
            configureEach {
                if (customRunDir != null) {
                    runDir(customRunDir)
                }
            }
            if (quickPlayServer != null) {
                named("client") {
                    programArgs("--quickPlayMultiplayer", quickPlayServer)
                    vmArgs(
                        "-Dvibetranslate.e2e.log=true",
                        "-Dhttp.proxyHost=127.0.0.1",
                        "-Dhttp.proxyPort=7890",
                        "-Dhttps.proxyHost=127.0.0.1",
                        "-Dhttps.proxyPort=7890",
                        "-Dhttp.nonProxyHosts=localhost|127.*|[::1]"
                    )
                }
            }
        }
    }
}

repositories {
    mavenCentral()
    maven("https://maven.fabricmc.net/") { name = "FabricMC" }
}

// Keep Mixin @Redirect/@ModifyVariable `at` annotation ABI compatible across Fabric Loader 0.16..0.20+
// strictly during compilation without downgrading Fabric Loader 0.19+ runtime sponge-mixin!
configurations.matching {
    it.name.contains("compile", ignoreCase = true) || it.name.contains("annotationProcessor", ignoreCase = true)
}.configureEach {
    resolutionStrategy.force("net.fabricmc:sponge-mixin:0.17.0+mixin.0.8.7")
}

val coreEmbed = configurations.create("coreEmbed") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    minecraft("com.mojang:minecraft:$mcVersion")
    implementation("net.fabricmc:fabric-loader:$loaderVersion")
    implementation("net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
    implementation("net.fabricmc:fabric-language-kotlin:$flkVersion")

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
        "mixin_java_level" to "JAVA_21"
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
