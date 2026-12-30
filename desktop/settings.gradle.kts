pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
    versionCatalogs {
        // The phone's versions, so the code the two share is built with the same ones.
        create("libs") { from(files("../android/gradle/libs.versions.toml")) }
    }
}

rootProject.name = "nuo-desktop"
