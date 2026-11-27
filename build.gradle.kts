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

tasks.named("jar") {
    finalizedBy("reobfJar")
}
