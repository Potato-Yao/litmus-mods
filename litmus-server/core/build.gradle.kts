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

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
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
