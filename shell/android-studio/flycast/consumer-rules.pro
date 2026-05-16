# Keep Flycast classes and members for JNI/reflective lookups in consumer app release builds.
# Native code calls GetMethodID/GetFieldID with hardcoded names/signatures.
-keep class com.flycast.** { *; }
-keepclassmembers class com.flycast.** { *; }
