// 双人脱口秀 PC sidecar（docs/talkshow-feasibility.md §6.3 路线 B）：
// 独立 JVM 工程，与 Android 根构建完全无关。构建/运行（推荐 run 任务，自动用
// 工具链下载的 JDK 25——watcher 0.5.2 字节码 major 69，JDK 21 跑不了）：
//   ./gradlew -p tools/talkshow-sidecar run --args="--room https://live.douyin.com/xxxx"
// 首次接真实直播间前需要装 Playwright 浏览器（见 README）：
//   ./gradlew -p tools/talkshow-sidecar playwrightInstall

plugins {
    java
    application
}

java {
    toolchain {
        // watcher 0.5.x 字节码 Java 25；foojay resolver 自动 provisioning（见 settings）
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

repositories {
    mavenCentral()
}

dependencies {
    // live-room-watcher 0.5.2 在 Maven Central 有发布（0.5.3 只在 GitHub 源码未发布）；
    // PC 桌面 JVM 上 Playwright/GraalVM 全家桶原生可用——这正是路线 B 存在的理由
    implementation("cool.scx:live-room-watcher:0.5.2")
    // 轻量 WebSocket 服务端（app 侧 SidecarDanmakuSource 是 OkHttp WS 客户端）
    implementation("org.java-websocket:Java-WebSocket:1.5.7")
    // slf4j 绑定用 watcher 自带的 scx-logging（自带 provider，勿再加 slf4j-simple，
    // 否则启动打 multiple SLF4J providers 警告）
}

application {
    mainClass.set("com.neethu.talkshowsidecar.SidecarMain")
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8")
}

// graalvm polyglot-js 的 pom 型聚合依赖会解析出两条同名 lib 条目，允许覆盖
tasks.withType<Zip>().configureEach {
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
}
tasks.withType<Tar>().configureEach {
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
}

/** Playwright 首次使用需下载 chromium 二进制； douyin 模式前跑一次。 */
tasks.register("playwrightInstall", JavaExec::class) {
    group = "talkshow"
    description = "安装 Playwright chromium（douyin 模式首次运行前执行一次）"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.microsoft.playwright.CLI")
    args("install", "chromium")
}
