plugins {
    id("java")

    alias(libs.plugins.paperweight.userdev)
}

group = "dev.emortal"

repositories {
    mavenCentral()
}

dependencies {
    paperweight.paperDevBundle("26.4.build.+")
    compileOnly(project(":core"))
}