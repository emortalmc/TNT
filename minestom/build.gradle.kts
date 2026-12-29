plugins {
    `java-library`
    alias(libs.plugins.maven.publish)
}

group = "dev.emortal"
version = rootProject.version
description = "TNT world format loader for Minestom"

repositories {
    mavenCentral()
}

dependencies {
    api(project(":common"))
    api(libs.zstd)
    runtimeOnly(libs.zstd.platforms) // native libraries
    implementation(libs.fastutil)
    compileOnly(libs.minestom)
    compileOnly(libs.slf4j.api)
    compileOnly(libs.annotations)

    testImplementation(libs.minestom)
    testImplementation(libs.polar)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("-Xmx2G", "-Xms1G", "--enable-native-access=ALL-UNNAMED")
}

tasks.register<JavaExec>("benchmark") {
    group = "verification"
    description = "Run head-to-head TNT vs hollow-cube/polar benchmark on Minestom"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.emortal.tnt.minestom.PolarVsTntBenchmark")
    jvmArgs("-Xmx4G", "-Xms2G", "--enable-native-access=ALL-UNNAMED")
}
