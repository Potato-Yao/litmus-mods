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

val explicitProtoDir = providers.gradleProperty("litmusProtoDir")
    .orElse(providers.environmentVariable("LITMUS_PROTO_DIR"))
    .orNull
    ?.takeIf { it.isNotBlank() }

val protoCandidates = buildList {
    if (explicitProtoDir != null) {
        add(file(explicitProtoDir))
    } else {
        add(rootProject.file("proto"))
        add(rootProject.file("../litmus-proto"))
    }
}

val litmusProtoDir = protoCandidates.firstOrNull {
    it.resolve("litmus/server/v1/server.proto").isFile
} ?: throw GradleException(
    "Could not locate litmus-proto schema (litmus/server/v1/server.proto). " +
        "Checked: ${protoCandidates.joinToString { it.absolutePath }}. " +
        "Initialize the proto submodule (git submodule update --init), clone litmus-proto next to mods, or set -PlitmusProtoDir / LITMUS_PROTO_DIR."
)

sourceSets.main {
    proto {
        srcDir(litmusProtoDir)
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
