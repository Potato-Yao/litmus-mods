plugins {
    `java-library`
    alias(libs.plugins.protobuf)
}

repositories {
    mavenCentral()
}

dependencies {
    api(libs.protobuf.java)
    implementation(libs.lz4.java)
    // Shipped by the Minecraft/Fabric runtime, so it must not be bundled into the mod jar.
    compileOnly(libs.slf4j.api)
    compileOnly(libs.netty.all)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly(libs.slf4j.api)
    testImplementation(libs.netty.all)
}

val sharedProtoDir = rootProject.file("../proto")
if (sharedProtoDir.exists()) {
    sourceSets.main {
        proto {
            srcDir(sharedProtoDir)
        }
    }
}

protobuf {
    protoc {
        artifact = libs.protoc.get().toString()
    }
}

tasks.test {
    useJUnitPlatform()
}
