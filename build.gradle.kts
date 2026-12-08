import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test

plugins {
    id("net.neoforged.moddev.legacyforge") version "2.0.141"
}

group = property("mod.group") as String
version = "${property("mod.version")}-${property("deps.minecraft")}-forge"

base {
    archivesName = property("mod.id") as String
}

repositories {
    maven("https://maven.parchmentmc.org") { name = "ParchmentMC" }
    maven("https://api.modrinth.com/maven/") { name = "Modrinth Maven" }
    mavenCentral()
}

dependencies {
    modImplementation("maven.modrinth:rhino:${property("deps.rhino")}")
    annotationProcessor("org.spongepowered:mixin:0.8.5:processor")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testImplementation("com.google.code.gson:gson:2.10.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

mixin {
    add(sourceSets["main"], "neurobridge.refmap.json")
    config("neurobridge.mixins.json")
}

legacyForge {
    version = "${property("deps.minecraft")}-${property("deps.forge")}"
    validateAccessTransformers = true

    parchment {
        val (mc, ver) = (property("deps.parchment") as String).split(':')
        minecraftVersion = mc
        mappingsVersion = ver
    }

    runs {
        register("client") {
            gameDirectory = file("run/")
            client()
        }
    }

    mods {
        register(property("mod.id") as String) {
            sourceSet(sourceSets["main"])
        }
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

tasks.named<ProcessResources>("processResources") {
    val props = mapOf(
        "mod_id" to (project.property("mod.id") as String),
        "mod_name" to (project.property("mod.name") as String),
        "mod_version" to (project.property("mod.version") as String)
    )
    inputs.properties(props)
    filesMatching("META-INF/mods.toml") {
        expand(props)
    }
}

tasks.named<Jar>("jar") {
    manifest.attributes["MixinConfigs"] = "neurobridge.mixins.json"
    finalizedBy("reobfJar")
}

// Source files are UTF-8. Without this, javac falls back to the platform encoding
// (windows-1251 on a Russian Windows), which mangles or rejects any non-ASCII
// character whose UTF-8 bytes are undefined there - including plain Russian
// comments. That failure is intermittent and very hard to attribute.
tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}
