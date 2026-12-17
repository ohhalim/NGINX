// 순수 JDK만 사용한다. 런타임 의존성을 추가하지 말 것.
plugins {
    application
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass = "io.github.ohhalim.proxy.Main"
}

tasks.named<JavaExec>("run") {
    workingDir = projectDir
}
