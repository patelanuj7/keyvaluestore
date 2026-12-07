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

tasks.register<JavaExec>("recoveryBench") {
    group = "benchmark"
    description = "Measures recovery time vs WAL size, with and without a snapshot."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "io.github.patelanuj7.keyvaluestore.bench.RecoveryBenchmark"
    jvmArgs("-Xmx4g")
}
