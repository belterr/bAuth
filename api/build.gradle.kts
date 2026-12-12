// Public API for other plugins: the service interface, its types and the Bukkit events.
// Plugins compile against it with compileOnly and never shade it: the classes must be the ones the
// bAuth plugin loaded, or the service lookup does not find them.
repositories {
    maven("https://repo.papermc.io/repository/maven-public/")
}

// Published as bauth-api-<version>.jar.
tasks.jar {
    archiveBaseName.set("bauth-api")
    from(rootProject.file("LICENSE"))
}

dependencies {
    // Only for the events and the service lookup; provided by the server.
    compileOnly("io.papermc.paper:paper-api:26.3.build.258-stable")
}
