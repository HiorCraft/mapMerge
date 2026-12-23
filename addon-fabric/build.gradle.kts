import java.util.zip.ZipFile

plugins {
    id("net.fabricmc.fabric-loom")
    id("org.jetbrains.kotlin.jvm")
}

base {
    archivesName.set("mapmerge")
}

repositories {
    maven("https://api.modrinth.com/maven") {
        name = "Modrinth"
        content { includeGroup("maven.modrinth") }
    }
}

// Eigene Module, deren Klassen mit in die Mod-Jar kommen.
evaluationDependsOn(":merge-core")
evaluationDependsOn(":xaero-bridge")
val mergeCore = project(":merge-core")
val xaeroBridge = project(":xaero-bridge")
val bundled = listOf(mergeCore, xaeroBridge)

loom {
    // Dev-Instanz liegt im Projekt unter run/ -- nie im echten .minecraft.
    runs.configureEach {
        runDir = "../run"
    }
    mods {
        register("mapmerge") {
            sourceSet(sourceSets.main.get())
            bundled.forEach { sourceSet(it.sourceSets.main.get()) }
        }
    }
}

dependencies {
    minecraft("com.mojang:minecraft:${property("minecraft_version")}")
    implementation("net.fabricmc:fabric-loader:${property("loader_version")}")
    implementation("net.fabricmc.fabric-api:fabric-api:${property("fabric_api_version")}")
    implementation("net.fabricmc:fabric-language-kotlin:${property("fabric_kotlin_version")}")

    // merge-core ist reines Kotlin ohne Loom und wird deshalb ueber seine Klassen eingebunden.
    implementation(mergeCore.sourceSets.main.get().output)
    implementation(xaeroBridge)

    // Nur fuer die Dev-Instanz (runClient). Landet nicht in der Jar.
    runtimeOnly("maven.modrinth:xaeros-world-map:${property("xaero_worldmap_modrinth")}")
    runtimeOnly("maven.modrinth:xaeros-minimap:${property("xaero_minimap_modrinth")}")
}

tasks.processResources {
    val version = project.version
    inputs.property("version", version)
    filesMatching("fabric.mod.json") {
        expand("version" to version)
    }
}

tasks.jar {
    // merge-core und xaero-bridge sind eigener Code und werden mit eingepackt.
    bundled.forEach { from(it.sourceSets.main.get().output) }
    from(rootProject.file("LICENSE")) { rename { "${it}_mapmerge" } }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

// Sicherheitsnetz: bricht den Build ab, falls je Xaero-Klassen in der Jar landen.
val verifyNoXaero = tasks.register("verifyNoXaeroInJar") {
    val jarFile = tasks.jar.flatMap { it.archiveFile }
    inputs.file(jarFile)
    doLast {
        ZipFile(jarFile.get().asFile).use { zip ->
            val bad = zip.entries().asSequence().map { it.name }
                .filter { it.startsWith("xaero/") || it.startsWith("META-INF/jars/") }.toList()
            check(bad.isEmpty()) { "Xaero-Inhalte in der Jar gefunden: $bad" }
        }
    }
}
tasks.check { dependsOn(verifyNoXaero) }
