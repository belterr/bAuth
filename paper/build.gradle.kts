plugins {
    id("xyz.jpenilla.run-paper") version "3.1.0"
    id("io.papermc.paperweight.userdev")
}

val minecraftVersion = "26.3"

repositories {
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.opencollab.dev/main/") {
        content { includeGroupByRegex("org\\.geysermc.*") }
    }
    maven("https://repo.extendedclip.com/releases/") {
        content { includeGroup("me.clip") }
    }
}

// Own modules packed into the plugin jar. Not transitive: external libraries are
// downloaded by the server from `libraries:` in plugin.yml.
val bundle = configurations.create("bundle") {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    implementation(project(":api"))
    implementation(project(":core"))
    bundle(project(":api"))
    bundle(project(":core"))
    bundle(project(":paper-26-4", "runtimeElements"))
    // Server internals, for premium logins (Paper has no API to verify one connection with Mojang).
    paperweight.paperDevBundle("26.3.build.258-stable")
    compileOnly(libs.log4j.core)
    compileOnly(libs.jakarta.mail.api)

    compileOnly(libs.floodgate.api) {
        isTransitive = false
    }
    compileOnly(libs.placeholderapi) {
        isTransitive = false
    }
}

tasks {
    processResources {
        val props = mapOf(
            "version" to project.version,
            "apiVersion" to minecraftVersion,
            "bouncycastle" to libs.bouncycastle.get().toString(),
            "postgresql" to libs.postgresql.get().toString(),
            "angusMail" to libs.angus.mail.get().toString(),
        )
        inputs.properties(props)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }

    jar {
        archiveBaseName.set("bAuth")
        from(rootProject.file("LICENSE"))
        from(bundle.elements.map { files -> files.map { zipTree(it) } })
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }

    runServer {
        minecraftVersion(minecraftVersion)
    }
}

// Registers the runFolia task, with its own folder so it does not share worlds with Paper.
runPaper.folia.registerTask {
    minecraftVersion(minecraftVersion)
    runDirectory.set(layout.projectDirectory.dir("run-folia"))
}
