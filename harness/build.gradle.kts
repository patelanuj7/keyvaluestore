plugins {
    application
}

dependencies {
    implementation(project(":"))
}

application {
    mainClass = "io.github.patelanuj7.keyvaluestore.harness.CrashHarness"
}
