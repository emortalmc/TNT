plugins {
    id("java")

    alias(libs.plugins.weaver.userdev)
}

group = "dev.emortal"

repositories {
    mavenCentral()
    maven("https://maven.canvasmc.io/releases")
}

dependencies {
    paperweight.canvasDevBundle("26.2.build.+")
    compileOnly(project(":core"))
}