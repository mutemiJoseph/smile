
# MediaPipe finds its protobuf fields and JNI entry points by name at runtime.
# Renaming them breaks model loading ("Field platform_ ... not found").
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }
-dontwarn com.google.mediapipe.**
-dontwarn com.google.protobuf.**
# Flogger (MediaPipe's logger) finds its caller by walking the stack for its own
# class names; renamed, Graph's static initialiser throws "no caller found".
-keep class com.google.common.flogger.** { *; }
-dontwarn com.google.common.flogger.**
