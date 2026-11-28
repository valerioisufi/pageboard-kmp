# Module pageboard-bom

The bill of materials of the Pageboard libraries: the version of every library published, aligned.
An application imports it once and names the libraries without their versions:

```kotlin
dependencies {
    implementation(platform("io.github.valerioisufi:pageboard-bom:<version>"))
    implementation("io.github.valerioisufi:pageboard-model")
    implementation("io.github.valerioisufi:pageboard-ui")
}
```

It has no code: every module that applies the convention `pageboard.publish` is named in it.

Every library imports it too: an application that asks for one library at a higher version gets all
of them at that version, never a mix of versions that a 0.x may have broken between them.
