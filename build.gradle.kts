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

// NeoForm remaps the development classes, so upstream signature digests do not match them.
// Give the plain JVM unit tests their own archive; do not modify game or release artifacts.
val mappedForge = sourceSets.main.get().compileClasspath.filter { it.name.startsWith("forge-") }
val forgeUnitTestJar by tasks.registering(Zip::class) {
    dependsOn("createMinecraftArtifacts")
    inputs.files(mappedForge)
    destinationDirectory.set(layout.buildDirectory.dir("test-libs"))
    archiveFileName.set("forge-unit-test-fixture.jar")
    from({ mappedForge.files.map { zipTree(it) } }) {
        exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA", "META-INF/*.EC", "META-INF/SIG-*")
    }
}

dependencies {
    annotationProcessor("org.spongepowered:mixin:0.8.5:processor")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testImplementation("com.google.code.gson:gson:2.10.1")
    testImplementation(files(forgeUnitTestJar))
    testRuntimeOnly("org.apache.commons:commons-lang3:3.12.0")
    testRuntimeOnly("org.apache.logging.log4j:log4j-api:2.19.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

apply(from = "gradle/graal.gradle")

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
    from("scripts/agent") {
        include("mine.js", "region.js", "deposit.js", "play/*.js")
        into("neurobridge/agent")
    }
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

// Standalone gameplay skill. Share the tested CLI and guides without installing
// anything into a user's skill directory or changing the project's default port.
val exportCatalog by tasks.registering(JavaExec::class) {
    val catalog = layout.buildDirectory.file("generated/agent/catalog.json")
    dependsOn(tasks.compileJava)
    classpath = files(sourceSets.main.get().output.classesDirs, configurations.compileClasspath.get().filter { it.name.startsWith("gson-") })
    mainClass.set("com.neurobridge.mcp.ToolCatalog")
    args(catalog.get().asFile.absolutePath)
    outputs.file(catalog)
}
val playSkill by tasks.registering(Sync::class) {
    into(layout.buildDirectory.dir("skills/neurobridge-play"))
    duplicatesStrategy = DuplicatesStrategy.FAIL
    filteringCharset = "UTF-8"
    val modVersion = project.property("mod.version").toString()
    inputs.property("modVersion", modVersion)
    from(exportCatalog) { into("scripts") }
    from("skills/neurobridge-play") {
        filesMatching("SKILL.md") { filter { it.replace("@VERSION@", modVersion) } }
    }
    from("scripts/agent") {
        include("*.cjs", "*.js", "examples/*.js", "examples/*.json")
        exclude("*.test.cjs")
        into("scripts")
    }
    from("docs") {
        include("agent-cli.md", "flow.md", "script-library.md", "gameplay.md")
        filter { it.replace("scripts/agent/", "scripts/")
            .replace("127.0.0.1:25566", "127.0.0.1:25566")
            .replace("из корня проекта", "из корня скилла") }
        into("references")
    }
}

tasks.named("assemble") { dependsOn(playSkill) }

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
