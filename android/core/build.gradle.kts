plugins {
    id("org.jetbrains.kotlin.jvm")
}

// Modulo Kotlin puro (niente Android): DSP, analisi effetti, trascrizione, TAB.
// Condiviso dalle due app e testabile sul PC.
kotlin { jvmToolchain(17) }

dependencies {
    testImplementation(kotlin("test"))
}

tasks.test { useJUnitPlatform() }
