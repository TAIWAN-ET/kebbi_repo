plugins {
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

// 電腦上跑同一份核心：./gradlew :solo-core:cli --args="plan 動作庫.json 姿態.json 輸出.json"
val cli: SourceSet by sourceSets.creating {
    java.srcDir("../tools/cli")
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
tasks.register<JavaExec>("cli") {
    classpath = cli.runtimeClasspath
    mainClass = "com.taiwanet.kebbi.solo.cli.SoloCli"
    workingDir = rootDir
}

// 舞步辨識：分數表（每支舞步在每支影片的最高分）與合成資料的 ROC
//   ./gradlew :solo-core:moveReport --args="solo/library/dist/kebbi_motion_library.json pose1.json pose2.json"
//   ./gradlew :solo-core:moveBench --args="solo/library/dist/kebbi_motion_library.json --rounds 6"
tasks.register<JavaExec>("moveReport") {
    classpath = cli.runtimeClasspath
    mainClass = "com.taiwanet.kebbi.solo.cli.MoveReport"
    workingDir = rootDir
}
tasks.register<JavaExec>("moveBench") {
    classpath = cli.runtimeClasspath
    mainClass = "com.taiwanet.kebbi.solo.cli.MoveBench"
    workingDir = rootDir
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-Xlint:-options")
}

dependencies {
    compileOnly("org.json:json:20240303")       // Android 內建 org.json
    "cliImplementation"("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation(cli.output)              // 合成舞者 SyntheticDancer
    testImplementation(libs.junit)
}
