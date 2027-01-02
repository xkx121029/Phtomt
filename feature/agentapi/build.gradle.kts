import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :feature:agentapi —— 本机控制 API + ACP（Agent Communication Protocol）最小实现。
//
// 为什么是 kotlin("jvm") 纯 JVM 模块：协议层（HTTP 解析 / 路由 / 任务状态机 / ACP 模型）
// 一个 android.* 引用都没有，纯 JVM 模块编译与单测都远快于 :app；同时编译期就挡住了
// 「顺手 import 一个 Context / Log」的退化。Android 侧的接线（AgentApiHost /
// EngineControlBackend）留在 :app，依赖方向固定为 app → feature:agentapi。
//
// 只依赖 kotlinx-serialization-json（构造 / 解析 JSON）与 JUnit；HTTP 服务是手写的
// 最小 ServerSocket 实现（见 MiniHttpServer），不引入 Ktor / NanoHTTPD 等额外依赖。
plugins {
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.detekt)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}

detekt {
    buildUponDefaultConfig = true
    parallel = true
    // 规则与 :app 同源（config/detekt/detekt.yml）；本模块是全新代码，不建基线，
    // 所有问题都必须当场修掉。
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
}

tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    setSource(files("src/main/kotlin", "src/test/kotlin"))
    reports {
        html.required.set(false)
        xml.required.set(false)
        txt.required.set(false)
        sarif.required.set(false)
        md.required.set(false)
    }
}
