plugins {
    `java-library`
    `maven-publish`
    kotlin("jvm")
}

group = "org.radare"
version = providers.gradleProperty("r2pipeVersion").getOrElse("0.1.0-SNAPSHOT")

java {
    withSourcesJar()
}

kotlin {
    jvmToolchain(17)
}

sourceSets {
    create("examples") {
        kotlin.srcDir("examples")
        compileClasspath += sourceSets["main"].output + configurations["compileClasspath"]
        runtimeClasspath += output + compileClasspath + configurations["runtimeClasspath"]
    }
}

dependencies {
    api(kotlin("stdlib"))
    implementation("com.squareup.okhttp3:okhttp:5.3.2")

    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    inputs.property(
        "r2TestBin",
        providers.environmentVariable("R2_TEST_BIN")
            .orElse(providers.environmentVariable("R2"))
            .orElse("")
    )
    inputs.property(
        "r2RequireR2",
        providers.environmentVariable("R2PIPE_REQUIRE_R2").orElse("")
    )
}

tasks.named("check") {
    dependsOn(tasks.named("compileExamplesKotlin"))
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            artifactId = "r2pipe-kotlin"
            pom {
                name.set("r2pipe-kotlin")
                description.set("Kotlin/JVM r2pipe client library for radare2")
                url.set("https://github.com/radareorg/radare2-r2pipe")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/radareorg/radare2-r2pipe.git")
                    developerConnection.set("scm:git:ssh://github.com/radareorg/radare2-r2pipe.git")
                    url.set("https://github.com/radareorg/radare2-r2pipe")
                }
            }
        }
    }
}
