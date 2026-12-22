plugins {
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-Xlint:-options")
}

dependencies {
    compileOnly("org.json:json:20240303")       // Android 內建 org.json
    testImplementation("org.json:json:20240303")
    testImplementation(libs.junit)
}
