dependencies {
    api(project(":driver-api"))
    implementation(project(":communication"))
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.datetime)
    implementation(libs.slf4j.api)
    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
}

tasks.withType<Test>().configureEach {
    // 真机集成测试参数透传（所有 -Dmt.* / -Dscaleplex.* → 测试 JVM）
    System.getProperties().propertyNames().asSequence()
        .map { it.toString() }
        .filter { it.startsWith("mt.") || it.startsWith("scaleplex.") }
        .forEach { systemProperty(it, System.getProperty(it)) }

    // 真机 IT 会向实体秤下发/删除商品，默认不跑；需要时显式 -Dmt.liveTests=true
    // 并配合 --tests 指定单个类。否则 CI/普通 gradle test 不应改动现场设备。
    if (System.getProperty("mt.liveTests") != "true") {
        exclude(
            "**/*RealMachineIT*",
            "**/*RealMachineTest*",
            "**/*RestoreTest*",
            "**/*55Restore*",
            "**/*BulkRestoreIT*",
            "**/*ControlProbeIT*",
            "**/*RegressionIT*",
        )
    }
}
