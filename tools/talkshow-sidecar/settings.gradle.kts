rootProject.name = "talkshow-sidecar"

// live-room-watcher 0.5.2 的字节码是 Java 25（class major 69），本机只有 JDK 17/21——
// 允许 Gradle 按工具链要求自动下载 JDK 25（Temurin），下载一次存 ~/.gradle/jdks/
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
