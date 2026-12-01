plugins {
    kotlin("jvm") version "2.3.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "graphify"
version = "0.4.10"

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        local(providers.gradleProperty("phpStormPath").orElse("/Applications/PhpStorm.app"))
        bundledPlugin("Git4Idea")
    }
}

kotlin { jvmToolchain(25) }

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "263"
            untilBuild = "263.*"
        }
    }
}

tasks.processResources {
    from("engine") { include("status.py", "runner.py", "provider.py", "agent_rules.py", "graphify_skill.md", "skill_release.py"); into("engine") }
}
