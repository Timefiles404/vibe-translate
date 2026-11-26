import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    `java-library`
}

group = "${property("mod.group")}.core"
version = property("mod.version").toString()

base {
    archivesName.set("${property("mod.id")}-core")
}

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    withSourcesJar()
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.encoding = "UTF-8"
}

dependencies {
    val coroutinesVersion = property("coroutines.version").toString()
    val serializationVersion = property("serialization.version").toString()
    val junitVersion = property("junit.version").toString()

    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationVersion")

    testImplementation(platform("org.junit:junit-bom:$junitVersion"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$coroutinesVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    val liveE2e = providers.gradleProperty("vibetranslate.live.e2e")
        .orElse(providers.systemProperty("vibetranslate.live.e2e"))
        .orNull
    if (liveE2e != null) {
        systemProperty("vibetranslate.live.e2e", liveE2e)
    }
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = liveE2e == "true"
    }
}
