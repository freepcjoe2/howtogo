import java.util.zip.ZipFile

plugins {
    id("java")
    id("idea")
    id("net.neoforged.moddev.legacyforge") version "2.0.148"
}

val modVersion = property("mod_version") as String
val mcVersion = property("minecraft_version") as String
val forgeVersion = property("forge_version") as String
val loaderRange = property("loader_range") as String
val forgeRange = property("forge_range") as String
val minecraftRange = property("minecraft_range") as String
val xaeroCoordinate = property("xaero_coordinate") as String
val xaeroMinimapCoordinate = property("xaero_minimap_coordinate") as String
val xaeroRange = property("xaero_range") as String
val xaerolibMandatory = property("xaerolib_mandatory") as String
val xaerolibRange = property("xaerolib_range") as String

version = "$modVersion+$mcVersion"
group = property("maven_group") as String
base.archivesName = "${property("archives_name") as String}-forge-$mcVersion"

java.toolchain.languageVersion = JavaLanguageVersion.of(17)

legacyForge {
    version = "$mcVersion-$forgeVersion"
    validateAccessTransformers = true
    accessTransformers.from(file("src/main/resources/META-INF/accesstransformer.cfg"))

    runs {
        register("client") {
            client()
            gameDirectory.set(layout.projectDirectory.dir("run"))
            systemProperty("forge.logging.markers", "REGISTRIES")
            systemProperty("howtogo.selftest", findProperty("htgSelftest")?.toString() ?: "")
            systemProperty("howtogo.selftest.quit", findProperty("htgSelftestQuit")?.toString() ?: "")
            systemProperty("howtogo.selftest.screen", findProperty("htgScreen")?.toString() ?: "")
            if (hasProperty("htgQuickPlay")) {
                programArgument("--quickPlaySingleplayer")
                programArgument(property("htgQuickPlay").toString())
            }
        }
    }

    mods {
        register("howtogo") {
            sourceSet(sourceSets.main.get())
        }
    }
}

sourceSets {
    main {
        java.srcDir("src/common/java")
    }
}

val libsDir = file("libs")

// Optional MCphone integration: compiled only when a 1.20.1 Forge MCphone API jar is placed in libs/.
val mcphoneApiJar = fileTree(libsDir) {
    include("mcphone-*-$mcVersion-forge*.jar")
}.find { f ->
    try {
        ZipFile(f).getEntry("com/november/mcphone/api/client/app/IPhoneApp.class") != null
    } catch (_: Exception) {
        false
    }
}

if (mcphoneApiJar == null) {
    sourceSets.main.get().java.exclude("**/compat/mcphone/**")
    sourceSets.main.get().resources.exclude("META-INF/services/com.november.mcphone.api.client.app.IPhoneApp")
}

// Optional Xaero's Minimap overlay: prefer a local 1.20.1 Forge minimap jar in libs/, or fall back to Modrinth.
val minimapApiJar = fileTree(libsDir) {
    include(
        "xaerominimap-forge-$mcVersion-*.jar",
        "Xaeros_Minimap_*_Forge_$mcVersion*.jar",
        "Xaeros_Minimap_*_Forge_1.20*.jar"
    )
}.find { f ->
    try {
        ZipFile(f).getEntry("xaero/hud/minimap/element/render/MinimapElementRenderer.class") != null
    } catch (_: Exception) {
        false
    }
}

repositories {
    mavenCentral()
    maven("https://maven.neoforged.net/releases") { name = "NeoForged" }
    maven("https://neoforged.forgecdn.net/releases") { name = "NeoForgedCDN" }
    maven("https://maven.minecraftforge.net/") { name = "MinecraftForge" }
    maven("https://api.modrinth.com/maven") {
        name = "Modrinth"
        content { includeGroup("maven.modrinth") }
    }
    flatDir { dirs(libsDir) }
}

dependencies {
    val xaeroJar = fileTree(libsDir) {
        include(
            "xaeroworldmap-forge-$mcVersion-*.jar",
            "XaerosWorldMap_*_Forge_1.20*.jar",
            "xaero-$mcVersion-*.jar"
        )
    }
    if (xaeroJar.isEmpty) {
        modCompileOnly(xaeroCoordinate)
    } else {
        modCompileOnly(xaeroJar)
    }

    val xaerolibJar = fileTree(libsDir) {
        include("xaerolib-forge-$mcVersion-*.jar", "xaerolib-$mcVersion-*.jar")
    }
    if (!xaerolibJar.isEmpty) {
        modCompileOnly(xaerolibJar)
    }

    if (minimapApiJar != null) {
        modCompileOnly(files(minimapApiJar))
    } else {
        modCompileOnly(xaeroMinimapCoordinate)
    }
    mcphoneApiJar?.let { modCompileOnly(files(it)) }
}

tasks.named<ProcessResources>("processResources") {
    val replaceProperties = mapOf(
        "mod_version" to modVersion,
        "loader_range" to loaderRange,
        "forge_range" to forgeRange,
        "minecraft_range" to minecraftRange,
        "xaero_range" to xaeroRange,
        "xaerolib_mandatory" to xaerolibMandatory,
        "xaerolib_range" to xaerolibRange,
    )
    inputs.properties(replaceProperties)
    from(file("LICENSE")) { into("META-INF") }
    filesMatching(listOf("META-INF/mods.toml")) { expand(replaceProperties) }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xmaxerrs", "1000"))
}
