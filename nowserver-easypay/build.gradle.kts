plugins {
    java
    id("com.gradleup.shadow") version "8.3.9"
}

group = "cn.nowserver"
version = "1.0.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/") {
        content { excludeGroup("com.xbaimiao.baipay") }
    }
    maven("https://maven.xbaimiao.com/repository/maven-private/") {
        content { includeGroup("com.xbaimiao.baipay") }
        credentials {
            username = providers.gradleProperty("BaiUser").orNull ?: System.getenv("BAI_MAVEN_USER")
            password = providers.gradleProperty("BaiPassword").orNull ?: System.getenv("BAI_MAVEN_PASSWORD")
        }
    }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
    implementation("com.xbaimiao.baipay:baipay-sdk:2.0.0")
    implementation("com.zaxxer:HikariCP:6.2.1") { exclude(group = "org.slf4j") }
    implementation("com.mysql:mysql-connector-j:9.2.0") { exclude(group = "com.google.protobuf") }
    testImplementation("com.h2database:h2:2.3.232")
    testImplementation("com.google.code.gson:gson:2.11.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.12.1")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.encoding = "UTF-8"
}
tasks.test {
    useJUnitPlatform()
    maxParallelForks = 1
}
tasks.jar { archiveClassifier.set("plain") }
tasks.shadowJar {
    archiveFileName.set("EasyPay-nowserver.jar")
    // 依赖随插件交付，避免同服其他插件加载不同版本。
    for (pkg in listOf("com.xbaimiao.baipay", "okhttp3", "okio", "com.google.gson", "com.zaxxer.hikari")) {
        relocate(pkg, "cn.nowserver.easypay.internal.$pkg")
    }
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "**/module-info.class")
}
tasks.assemble { dependsOn(tasks.shadowJar) }
