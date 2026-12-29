plugins {
    `java-library`

    alias(libs.plugins.paperweight.userdev)
}

group = "dev.emortal"

repositories {
    mavenCentral()
}

dependencies {
    api(project(":common"))
    paperweight.paperDevBundle("${libs.versions.minecraft.get()}.build.+")
    compileOnly(libs.zstd)
}