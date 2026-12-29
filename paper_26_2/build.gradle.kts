plugins {
    id("java")

    alias(libs.plugins.paperweight.userdev)
}

group = "dev.emortal"

repositories {
    mavenCentral()
}

dependencies {
    paperweight.paperDevBundle("26.2.build.+")
    compileOnly(project(":core"))
}