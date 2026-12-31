import com.vanniktech.maven.publish.MavenPublishBaseExtension
import xyz.jpenilla.resourcefactory.paper.PaperPluginYaml.Load

plugins {
    java

    alias(libs.plugins.weaver.userdev)
    alias(libs.plugins.run)
    alias(libs.plugins.resource.paper)
    alias(libs.plugins.shadow)
    alias(libs.plugins.maven.publish.base)
    alias(libs.plugins.maven.publish) apply false
}

version = "2.0.0"
group = "dev.emortal"
description = "Compact Minecraft world format that loads fast, for Paper and Folia"

repositories {
    mavenCentral()
    maven("https://maven.enginehub.org/repo/")
}

dependencies {
    paperweight.paperDevBundle("${libs.versions.minecraft.get()}.build.+")

    implementation(project(":core")) {
        exclude(group = "dev.hallock.zstd") // downloaded by TntPluginLoader, not shaded
    }

    implementation(project(":paper_26_4"))
    implementation(project(":paper_26_3"))
    implementation(project(":paper_26_2"))
    implementation(project(":paper_26_1_2"))
    implementation(project(":paper_1_21_11"))

    implementation(project(":canvas_26_2"))

    compileOnly(libs.zstd)
    compileOnly(libs.worldedit)
}

tasks {
    runPaper.folia.registerTask()
    runServer {
        minecraftVersion("26.4.1")
    }

    shadowJar {
        archiveClassifier.set("")
    }

    jar {
        enabled = false
    }
}

allprojects {
    plugins.withId("java") {
        extensions.configure<JavaPluginExtension> {
            toolchain {
                languageVersion.set(JavaLanguageVersion.of(25))
            }
        }
    }
}

java {
    // Generate sources JAR
    withSourcesJar()
}

tasks.named("build") {
    dependsOn(tasks.named("shadowJar"))
}

paperPluginYaml {
    name = "TNT"
    version = project.version.toString()
    authors = listOf("emortaldev")
    description = "Compact worlds that load fast, held in memory"
    apiVersion = libs.versions.minecraft.get()

    foliaSupported = true

    main = "dev.emortal.tnt.TntPlugin"
    loader = "dev.emortal.tnt.TntPluginLoader"

    dependencies {
        server("WorldEdit", load = Load.BEFORE, required = false)
        server("FastAsyncWorldEdit", load = Load.BEFORE, required = false)
    }
}

// Maven Central publishing: dev.emortal:tnt-common, tnt-minestom and tnt-paper

// Only sign uploads to Central, so publishToMavenLocal works without a GPG key
val publishingToCentral = gradle.startParameter.taskNames.any { it.contains("MavenCentral") }

allprojects {
    plugins.withId("com.vanniktech.maven.publish.base") {
        val artifact = if (project == rootProject) "tnt-paper" else "tnt-${project.name}"

        extensions.configure<MavenPublishBaseExtension> {
            publishToMavenCentral()
            if (publishingToCentral) signAllPublications()

            coordinates("dev.emortal", artifact, rootProject.version.toString())
            pom {
                name.set(artifact)
                description.set(provider { project.description })
                url.set("https://github.com/emortalmc/TNT")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/license/mit")
                    }
                }
                developers {
                    developer {
                        id.set("emortaldev")
                        name.set("emortaldev")
                        url.set("https://github.com/emortaldev")
                    }
                }
                scm {
                    url.set("https://github.com/emortalmc/TNT")
                    connection.set("scm:git:https://github.com/emortalmc/TNT.git")
                    developerConnection.set("scm:git:ssh://git@github.com/emortalmc/TNT.git")
                }
            }
        }

        // Use the local gpg agent unless a key is supplied (e.g. on CI)
        if (publishingToCentral && !providers.gradleProperty("signingInMemoryKey").isPresent) {
            extensions.configure<SigningExtension> { useGpgCmd() }
        }
    }

    tasks.withType<Javadoc>().configureEach {
        (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:none", "-quiet")
    }
}

// The plugin jar shades core and common, so its sources and docs cover them too
val bundledSources = files("core/src/main/java", "common/src/main/java")

tasks.named<Jar>("sourcesJar") {
    from(bundledSources)
}

tasks.javadoc {
    source(bundledSources)
}

val javadocJar by tasks.registering(Jar::class) {
    archiveClassifier.set("javadoc")
    from(tasks.javadoc)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            // The shadow component has no dependencies on the unpublished subprojects
            from(components["shadow"])
            artifact(tasks.named("sourcesJar"))
            artifact(javadocJar)
        }
    }
}
