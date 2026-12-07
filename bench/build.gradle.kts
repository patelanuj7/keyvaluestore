plugins {
    application
}

dependencies {
    implementation(project(":"))
    implementation(libs.hdrhistogram)
}

application {
    mainClass = "io.github.patelanuj7.keyvaluestore.bench.LoadGenerator"
    applicationDefaultJvmArgs = listOf("-Xmx2g")
}
