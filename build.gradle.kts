plugins { java; id("com.gradleup.shadow") version "9.4.1" }
repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://maven.maxhenkel.de/repository/public")
}
dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.+")
    compileOnly("de.maxhenkel.voicechat:voicechat-api:2.6.0")
    implementation("dev.arbjerg:lavaplayer:2.2.4") { exclude(group = "org.slf4j") }
}
java { toolchain.languageVersion.set(JavaLanguageVersion.of(25)) }
tasks.shadowJar { archiveFileName.set("MusikGUI.jar"); mergeServiceFiles() }
