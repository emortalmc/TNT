plugins {
    `java-library`
    alias(libs.plugins.maven.publish)
}

group = "dev.emortal"
version = rootProject.version
description = "Shared format and storage code for the TNT Minecraft world format"

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.zstd)
    runtimeOnly(libs.zstd.platforms) // native libraries
    compileOnly(libs.annotations)
}
