plugins {
    `kotlin-dsl`
}

gradlePlugin {
    plugins {
        register("nativeTools") {
            id = "pageboard.native.tools"
            implementationClass = "NativeToolsPlugin"
        }
    }
}
