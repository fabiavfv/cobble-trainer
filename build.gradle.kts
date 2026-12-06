plugins {
    id("fabric-loom") version "1.9-SNAPSHOT"
    kotlin("jvm") version "2.2.20"
}

version = property("mod_version") as String
group = "com.fabiavfv"
base { archivesName.set("CobbleTrainer") }

repositories {
    mavenCentral()
    maven("https://api.modrinth.com/maven") {
        name = "Modrinth"
        content { includeGroup("maven.modrinth") }
    }
    maven("https://maven.impactdev.net/repository/development/") { name = "ImpactDev" }
}

dependencies {
    minecraft("com.mojang:minecraft:${property("minecraft_version")}")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:${property("loader_version")}")
    modImplementation("net.fabricmc.fabric-api:fabric-api:${property("fabric_api_version")}")
    modImplementation("net.fabricmc:fabric-language-kotlin:${property("fabric_kotlin_version")}")
    // Cobblemon 1.7.1 (Fabric, 1.21.1) desde Modrinth
    modCompileOnly("maven.modrinth:MdwFAVRL:s64m1opn")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}
kotlin { jvmToolchain(21) }

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("fabric.mod.json") { expand("version" to project.version) }
}
