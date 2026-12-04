# Module pageboard-ml-litert

LiteRT-LM as the `ModelRuntime` of `pageboard-ml`: `LiteRtRuntime` loads the `.litertlm` models
(Gemma 4, EmbeddingGemma 2) on the GPU when it can be used, on the processor otherwise. On Android
and the desktop JVM a request giving a JSON schema is answered in it (constrained decoding); on iOS
the schema is asked in the instructions.

* **Desktop JVM**: Windows x86-64, macOS on Apple silicon and Linux (x86-64, arm64), the native
  libraries of `litertlm-jvm`.
* **Android**: `litertlm-android`.
* **iOS**: the C API of LiteRT-LM, `CLiteRTLM.framework` of its release, which the application
  embeds (see `native/litertlm/litertlm.properties` and the task `embedLiteRtLmForXcode` of the
  repository). The library opens it at run time and does not link it: without it,
  `LiteRtRuntime.isAvailable` is false and the applications use their other models.

Headless: no Compose.
