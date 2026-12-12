// Optional plugin that lets plugins written for AuthMe work with bAuth: it provides AuthMe's
// public API (fr.xephi.authme.api.v3 and fr.xephi.authme.events) on top of bAuth. Its own
// implementation, written from AuthMe's published signatures; no AuthMe code.
repositories {
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.258-stable")
    compileOnly(project(":api"))
    // bAuth's internal AuthMeBackend; the bridge only runs with the bAuth it was built with.
    compileOnly(project(":paper"))
}

tasks {
    processResources {
        val props = mapOf("version" to project.version)
        inputs.properties(props)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }

    jar {
        archiveBaseName.set("bAuth-AuthMeBridge")
        from(rootProject.file("LICENSE"))
    }
}
