// The encrypted login of Minecraft 26.4, which is not the one of 26.3: the part of premium login
// that has to be compiled against that server. Packed into the plugin jar by the paper module.
plugins {
    id("io.papermc.paperweight.userdev")
}

repositories {
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly(project(":core"))
    paperweight.paperDevBundle("26.4.build.70-alpha")
}
