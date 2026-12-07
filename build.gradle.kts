plugins {
    java
    application
    alias(libs.plugins.spotless)
}

allprojects {
    apply(plugin = "java")
    apply(plugin = "com.diffplug.spotless")

    group = "io.github.patelanuj7"
    version = "0.1.0-SNAPSHOT"

    repositories {
        mavenCentral()
    }

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(21)
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
    }

    val libs = rootProject.libs
    dependencies {
        testImplementation(platform(libs.junit.bom))
        testImplementation(libs.junit.jupiter)
        testImplementation(libs.assertj)
        testImplementation(libs.jqwik)
        testRuntimeOnly(libs.junit.launcher)
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }

    spotless {
        java {
            googleJavaFormat(rootProject.libs.versions.googleJavaFormat.get())
            removeUnusedImports()
            trimTrailingWhitespace()
            endWithNewline()
        }
        kotlinGradle {
            target("*.gradle.kts")
            trimTrailingWhitespace()
            endWithNewline()
        }
    }
}

application {
    mainClass = "io.github.patelanuj7.keyvaluestore.Main"
}

tasks.jar {
    manifest {
        attributes("Main-Class" to "io.github.patelanuj7.keyvaluestore.Main")
    }
}

// A second launcher in the distribution: build/install/keyvaluestore/bin/kvcli
val kvcliScripts by tasks.registering(CreateStartScripts::class) {
    mainClass = "io.github.patelanuj7.keyvaluestore.client.KvCli"
    applicationName = "kvcli"
    outputDir = layout.buildDirectory.dir("kvcli-scripts").get().asFile
    classpath = files(tasks.jar) + configurations.runtimeClasspath.get()
}

distributions {
    main {
        contents {
            from(kvcliScripts) { into("bin") }
        }
    }
}
