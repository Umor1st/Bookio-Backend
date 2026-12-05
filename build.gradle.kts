import java.net.URI
import org.gradle.jvm.application.scripts.JavaAppStartScriptGenerationDetails
import org.gradle.jvm.application.scripts.ScriptGenerator

plugins {
    alias(libs.plugins.kotlin.jvm)
    application
    alias(libs.plugins.kotlin.serialization)
}

group = "ru.bookio"
version = "1.0.0-SNAPSHOT"

application { mainClass = "ru.bookio.bootstrap.MainKt" }
kotlin { jvmToolchain(21) }

dependencies {
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.json)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.exposed.java.time)
    implementation(libs.spring.security.crypto)
    implementation(libs.ktor.server.core)
    implementation(platform(libs.netty.bom))
    implementation(libs.ktor.server.netty)
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.hikari)
    implementation(libs.postgresql)
    implementation(libs.webp.imageio)
    runtimeOnly(libs.jcl.over.slf4j)
    runtimeOnly(libs.logback.classic)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    testRuntimeOnly(libs.junit.platform.launcher)

    constraints {
        testImplementation("commons-codec:commons-codec:1.23.0") {
            because("Fixes CVE-2026-119078 pulled in transitively by Testcontainers")
        }
    }
}

tasks.test { useJUnitPlatform() }

val windowsClasspathJarName = "bookio-windows-classpath.jar"
val windowsClasspathEntries = tasks.startScripts.map { scripts ->
    checkNotNull(scripts.classpath).joinToString(" ") { jar ->
        URI(null, null, jar.name, null).toASCIIString()
    }
}
val windowsClasspathJar = tasks.register<Jar>("windowsClasspathJar") {
    archiveFileName.set(windowsClasspathJarName)
    val classpathEntries = windowsClasspathEntries
    inputs.property("classpathEntries", classpathEntries)
    doFirst {
        manifest.attributes("Class-Path" to classpathEntries.get())
    }
}

tasks.startScripts {
    // Один JAR с манифестом сохраняет порядок зависимостей и укладывается в лимит cmd.exe.
    val classpathJarName = windowsClasspathJarName
    inputs.property("windowsClasspathJarName", classpathJarName)
    val defaultWindowsGenerator = windowsStartScriptGenerator
    windowsStartScriptGenerator = ScriptGenerator { details, writer ->
        val windowsDetails = object : JavaAppStartScriptGenerationDetails by details {
            override fun getClasspath() = listOf("lib/$classpathJarName")
        }
        defaultWindowsGenerator.generateScript(windowsDetails, writer)
    }
}

distributions.main {
    contents.into("lib") {
        from(windowsClasspathJar)
    }
}
