plugins {
    `kotlin-dsl`
}

dependencies {
    // The compiled code of what was published (releasePlan)
    implementation(libs.asm)
    implementation(libs.asm.commons)
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

gradlePlugin {
    plugins {
        register("releaseTools") {
            id = "pageboard.release"
            implementationClass = "ReleaseToolsPlugin"
        }
    }
}
