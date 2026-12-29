plugins {
    id("java")

    alias(libs.plugins.paperweight.userdev)
}

group = "dev.emortal"

repositories {
    mavenCentral()
}

dependencies {
    paperweight.paperDevBundle("26.3.build.+")
    compileOnly(project(":core"))
}