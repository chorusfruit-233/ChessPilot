import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.security.MessageDigest

plugins {
    id("com.android.library")
}

android {
    namespace = "io.github.a1175815821.chesspilot"
    compileSdk = 37

    defaultConfig {
        minSdk = 27
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    // Supplied by the framework in the target process; never package the API.
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("org.luckypray:dexkit:2.3.0")
    testImplementation("junit:junit:4.13.2")
}

// Package the profiles from the audited APKs with the module code. The target
// process may not have access to the module's Android resources or assets.
val generateRemapTable by tasks.registering {
    val input = file("src/main/assets/dex-profiles.json")
    val outDir = layout.buildDirectory.dir("generated/remap/io/github/a1175815821/chesspilot")
    val scanner = fileTree("src/main/java") { include("**/DexRemapper.kt", "**/Remap.kt", "**/RemapCache.kt") }
    inputs.file(input)
    inputs.files(scanner).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(outDir)
    doLast {
        val dir = outDir.get().asFile.apply { mkdirs() }
        val profiles = JsonSlurper().parse(input, "UTF-8") as Map<*, *>
        val schema = MessageDigest.getInstance("SHA-256").apply {
            update(input.readBytes())
            scanner.sortedBy { it.name }.forEach { update(it.readBytes()) }
        }.digest().joinToString("") { "%02x".format(it) }
        val body = buildString {
            appendLine("package io.github.a1175815821.chesspilot")
            appendLine()
            appendLine("/** Auto-generated from module/src/main/assets/dex-profiles.json. */")
            appendLine("internal object RemapTable {")
            appendLine("    const val SCHEMA = \"$schema\"")
            appendLine("    fun profile(key: String): String? = when (key) {")
            for ((key, profile) in profiles) {
                require(key is String && key.matches(Regex("[a-f0-9]{64}")))
                val runtime = (profile as Map<*, *>).filterKeys { it in setOf("classes", "fields", "methods", "promotion") }
                // JSON escaping also produces a Kotlin string literal after escaping interpolation.
                val literal = JsonOutput.toJson(JsonOutput.toJson(runtime)).replace("$", "\\$")
                appendLine("        \"$key\" -> $literal")
            }
            appendLine("        else -> null")
            appendLine("    }")
            appendLine("}")
        }
        File(dir, "RemapTable.kt").writeText(body, Charsets.UTF_8)
    }
}

android {
    sourceSets {
        getByName("main").kotlin.directories.add(layout.buildDirectory.dir("generated/remap").get().asFile.absolutePath)
    }
}

tasks.named("preBuild") { dependsOn(generateRemapTable) }
