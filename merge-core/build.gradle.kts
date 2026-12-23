plugins {
    id("org.jetbrains.kotlin.jvm")
}

// Reines Kotlin: keine Minecraft-, keine Xaero-Abhaengigkeit.
dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

// Erzeugt synthetische Xaero-Maps unter testdata/xaero (nie im echten .minecraft).
tasks.register<JavaExec>("generateTestData") {
    group = "verification"
    description = "Schreibt synthetische Test-Maps nach testdata/xaero"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("dev.hiorcraft.mapmerge.core.TestDataGeneratorKt")
    args(rootProject.layout.projectDirectory.dir("testdata/xaero").asFile.absolutePath)
}
