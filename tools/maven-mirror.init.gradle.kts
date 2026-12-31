// Looks in Google's mirror of Maven Central first, for where Maven Central itself
// answers 429 (see docs/claude-remote.md). Used only when it's passed to Gradle: -I.
val mirror = "https://maven-central.storage-download.googleapis.com/maven2/"

beforeSettings {
    // The plugin portal sends what it doesn't have to Maven Central, so Google's own comes before it for Android's.
    pluginManagement.repositories { maven(mirror); google(); gradlePluginPortal() }
    dependencyResolutionManagement.repositories { maven(mirror) }
}
