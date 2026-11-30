import java.util.zip.ZipFile

plugins {
    java
}

group = "io.github.wjiangzhi"
version = "0.1.0"

repositories {
    mavenCentral()
}

java {
    // 不绑定工具链：用当前 JDK 编译，但字节码固定为 17（与 BaruSikoZako 支持的最低版本一致）。
    withSourcesJar()
}

/* ---------------------------------------------------------------------------
 * BaruSikoZako 公共 API 只作为编译期与测试期输入，不会打进产物：
 * 运行时由主模组的 barusikozako_api 提供。
 *
 * 解析顺序：
 *   1. -PzakobakApiJar=<path>（显式指定）
 *   2. 环境变量 ZAKOBAK_API_JAR
 *   3. 同级目录 ../BaruSikoZako/api/common/build/libs/public-api-*.jar 中的最高版本
 * ------------------------------------------------------------------------- */

fun versionScore(name: String): Int {
    val match = Regex("""(\d+)\.(\d+)\.(\d+)""").find(name) ?: return 0
    val (a, b, c) = match.destructured
    return a.toInt() * 1_000_000 + b.toInt() * 1_000 + c.toInt()
}

val apiJar: File = run {
    val explicit = providers.gradleProperty("zakobakApiJar").orNull
        ?: providers.environmentVariable("ZAKOBAK_API_JAR").orNull
    if (explicit != null) {
        file(explicit)
    } else {
        val libs = file("../BaruSikoZako/api/common/build/libs")
        val candidates = libs.listFiles { f: File -> f.name.startsWith("public-api-") && f.name.endsWith(".jar") }
            ?.filter { !it.name.contains("-agent") }?.toList() ?: listOf<File>()
        candidates.maxByOrNull { f: File -> versionScore(f.name) }
            ?: file("../BaruSikoZako/api/common/build/libs/public-api-1.3.0.jar")
    }
}

if (!apiJar.isFile) {
    throw GradleException(
        "BaruSikoZako public API jar not found: ${apiJar.path}\n" +
            "Build it with ':api:common:jar' in the BaruSikoZako repository, or pass -PzakobakApiJar=<path>."
    )
}

// 使用包含 GameContext 的正式 API；不再兼容更旧的编译期接口。
val apiHasGameContext = ZipFile(apiJar).use { zip ->
    zip.getEntry("io/github/zct_studio/barusikozako/api/GameContext.class") != null
}
if (!apiHasGameContext) {
    throw GradleException(
        "BaruSikoZako API jar ${apiJar.path} does not contain GameContext; use the official 1.3.0 or newer API."
    )
}

dependencies {
    compileOnly(files(apiJar))
    testImplementation(files(apiJar))
    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.13.4")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial", "-Xlint:-processing", "-Xlint:-this-escape"))
    options.release = 17
}

val productManifest = mapOf(
    "Implementation-Title" to "ZakoBak Automation DSL",
    "Implementation-Version" to project.version.toString(),
    "Implementation-Vendor" to "WJiangzhi",
    "Specification-Version" to "1",
    "Multi-Release" to "false"
)

tasks.jar {
    archiveBaseName.set("zakobakadsl")
    manifest { attributes(productManifest) }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.FAIL
}

tasks.processResources {
    val version = project.version.toString()
    inputs.property("version", version)
    listOf(
        "fabric.mod.json",
        "META-INF/mods.toml",
        "META-INF/neoforge.mods.toml",
        "zakobakadsl-version.properties"
    ).forEach { path ->
        filesMatching(path) { expand(mapOf("version" to version)) }
    }
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "512m"
    systemProperty("java.awt.headless", "true")
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = false
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
