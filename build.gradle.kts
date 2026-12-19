plugins {
    java
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.24"
    id("io.github.goooler.shadow") version "8.1.8"
}

group = "top.chancelethay"
version = "1.0.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.codemc.io/repository/maven-public/")
    maven("https://repo.extendedclip.com/releases/")
}

dependencies {
    paperweight.paperDevBundle("26.3.build.+")
    compileOnly("org.popcraft:chunky-common:1.5.3")
    compileOnly("me.clip:placeholderapi:2.12.2")

    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly(platform("org.junit:junit-bom:5.11.4"))
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
        vendor.set(JvmVendorSpec.AZUL)
    }
}

// Keep Paperweight's full server runtime out of the unit test process.
val junitRuntime = configurations.create("junitRuntime") {
    isCanBeConsumed = false
    extendsFrom(configurations.testRuntimeOnly.get())
    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
}

tasks {
    compileJava {
        options.encoding = "UTF-8"
        options.release.set(25)
    }
    test {
        useJUnitPlatform()
        inputs.dir("src/main/resources")
        classpath = sourceSets.test.get().output + sourceSets.test.get().compileClasspath + junitRuntime
    }
    shadowJar {
    }

    // Paper 1.20.5+ runs Mojang-mapped; dev bundles no longer provide reobf mappings,
    // so the shippable artifact is the (Mojang-mapped) shadowJar, not reobfJar.
    assemble {
        dependsOn(shadowJar)
    }
}