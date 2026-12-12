// Authentication logic. No Paper dependencies.
dependencies {
    // The server provides these at runtime: Bouncy Castle and the PostgreSQL driver via
    // `libraries:` in plugin.yml, and the SQLite and MySQL drivers because Paper bundles them.
    // They are not packed into the jar.
    compileOnly(libs.bouncycastle)
}
