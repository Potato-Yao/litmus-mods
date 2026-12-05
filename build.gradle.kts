plugins {
    base
}

val modGroup = providers.gradleProperty("mod_group").get()
val modVersion = providers.gradleProperty("mod_version").get()

allprojects {
    group = modGroup
    version = modVersion
}

subprojects {
    if (childProjects.isNotEmpty()) return@subprojects

    apply(plugin = "java")

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(17))
        }
        withSourcesJar()
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(17)
    }
}
