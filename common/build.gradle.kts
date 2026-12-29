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
    compileOnly(libs.zstd)
    compileOnly(libs.annotations)
}
