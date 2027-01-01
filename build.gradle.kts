plugins {
    java
}

group = "fi.alavesa"
version = "0.3.0"

repositories {
    mavenCentral()
    // Paper's 26.x API is published here as <mc>.build.<n>-<channel>; there is no -R0.1-SNAPSHOT any more.
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.258-stable")
    // The server's own netty, compile-only: same-port delivery and the pack-push filter hook its channels.
    compileOnly(fileTree("libs") { include("netty-*.jar") })

    testImplementation(fileTree("libs") { include("netty-*.jar") })
    testImplementation("io.papermc.paper:paper-api:26.3.build.258-stable")
    // the server's netty, also for the tests: the same-port handler is exercised against a real netty server
    testImplementation(fileTree("libs") { include("netty-*.jar") })
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed", "skipped") }
}

tasks.withType<JavaCompile>().configureEach {
    // Paper 26.3 requires Java 25. --release 25 lets any JDK >= 25 build it.
    options.release.set(25)
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Xlint:unchecked"))
}

tasks.processResources {
    val props = mapOf("version" to project.version)
    inputs.properties(props)
    filesMatching("paper-plugin.yml") { expand(props) }
}
