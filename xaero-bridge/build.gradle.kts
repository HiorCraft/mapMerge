plugins {
    id("net.fabricmc.fabric-loom")
    id("org.jetbrains.kotlin.jvm")
}

repositories {
    maven("https://api.modrinth.com/maven") {
        name = "Modrinth"
        content { includeGroup("maven.modrinth") }
    }
}

dependencies {
    minecraft("com.mojang:minecraft:${property("minecraft_version")}")
    implementation("net.fabricmc:fabric-loader:${property("loader_version")}")

    // Xaeros Mods sind "All Rights Reserved": nur zum Kompilieren, nie ausliefern.
    compileOnly("maven.modrinth:xaeros-world-map:${property("xaero_worldmap_modrinth")}")
    compileOnly("maven.modrinth:xaeros-minimap:${property("xaero_minimap_modrinth")}")
}
