plugins {
    `java-library`
    `maven-publish`
}

group = "dev.nexpdf"
version = "1.1.1"

java {
    withSourcesJar()
    withJavadocJar()
}

repositories { mavenCentral() }

tasks.withType<JavaCompile>().configureEach { options.release.set(17); options.encoding = "UTF-8" }

dependencies {
    api("net.java.dev.jna:jna:5.14.0")
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Native libraries placed in src/main/resources/<jna-platform>/ (darwin-aarch64, linux-x86-64,
// win32-x86-64, ...) ship inside the jar; JNA extracts and loads them.
// Library for the tests: $NEXPDF_LIB_DIR, else ./lib, else target/release of the NexPDF source tree.
val nativeLibDir: File = System.getenv("NEXPDF_LIB_DIR")?.let(::File)
    ?: projectDir.resolve("lib").takeIf { it.isDirectory }
    ?: projectDir.resolve("../../target/release")

tasks.test {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty("jna.library.path", nativeLibDir.absolutePath)
    environment("NEXPDF_FIXTURE", projectDir.resolve("src/test/resources/sample.pdf").absolutePath)
    testLogging { events("passed", "skipped", "failed"); showStandardStreams = true; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

tasks.javadoc { (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:none", "-quiet") }

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            pom {
                name.set("NexPDF for Java")
                description.set("NexPDF for Java: render, edit, convert, sign and validate PDF documents with the native NexPDF engine (JNA bindings).")
                url.set("https://nexpdf.dev")
                licenses {
                    license {
                        name.set("NexPDF License")
                        url.set("https://nexpdf.dev/legal/license")
                        distribution.set("repo")
                    }
                }
                developers { developer { organization.set("Nexdevit"); organizationUrl.set("https://nexpdf.dev") } }
                scm { url.set("https://github.com/nexdevit/nexpdf-java") }
            }
        }
    }
}
