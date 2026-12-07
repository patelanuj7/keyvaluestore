plugins {
    java
    application
}

group = "io.github.patelanuj7"
version = "0.1.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

application {
    mainClass = "io.github.patelanuj7.keyvaluestore.Main"
}
