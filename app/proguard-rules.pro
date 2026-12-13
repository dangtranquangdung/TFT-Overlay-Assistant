# Keep JNI native bridge methods for llama.cpp
-keep class com.tftoverlay.assistant.ai.LocalLlamaEngine {
    native <methods>;
}

# Keep TFT data models & validator
-keep class com.tftoverlay.assistant.model.** { *; }
-keep class com.tftoverlay.assistant.validator.** { *; }

# Keep Google ML Kit Text Recognition runtime classes
-keep class com.google.mlkit.vision.text.** { *; }

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
