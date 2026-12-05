plugins {
    id("org.jetbrains.intellij.platform") version "2.2.1"
}

version = "1.0.0"

tasks.withType<JavaCompile> {
    // 源码为 UTF-8，Windows 下 javac 默认用 GBK 读源码会导致中文常量乱码
    options.encoding = "UTF-8"
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        // 用最低兼容版本 2024.1 作为编译基准，保证 API 只用区间内最旧可用的
        intellijIdeaCommunity("2024.1.7")
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "241"
            // 不设上限：只用最稳定 API（ToolWindow/JBCef/BrowserUtil），官方也推荐不写 untilBuild，
            // 否则每个新 IDEA 大版本（如 263）都会被挡在兼容检查外
            untilBuild = provider { null }
        }
    }
}
