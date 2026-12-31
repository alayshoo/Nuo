# Nuo

- In a Claude remote environment (cloud container), pass `-I ../tools/maven-mirror.init.gradle.kts`
  to every `./gradlew` in `desktop` and `android`: Maven Central rate-limits these containers.
  See [docs/claude-remote.md](docs/claude-remote.md).
