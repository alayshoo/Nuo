# Building in a Claude remote environment

## Maven Central answers 429

Claude's cloud containers share addresses that Maven Central rate-limits. Gradle
then says a plugin or library "was not found in any of the following sources",
though the version exists and the project is fine (`--info` shows the `HTTP 429`).
Don't change versions or repositories: pass the script that looks in Google's
mirror of Maven Central first, from the start.

```bash
cd desktop && ./gradlew -I ../tools/maven-mirror.init.gradle.kts testClasses
```

The same `-I` works in `android`. It's for these containers only: CI and your own
computer don't need it.
