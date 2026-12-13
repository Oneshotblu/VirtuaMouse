# R8 rules for the release build.
# The app's own Kotlin code uses no reflection or JNI (no Class.forName, no
# @JavascriptInterface); only the bundled MediaPipe HandLandmarker needs keeping.

# MediaPipe Tasks and its protos are reached by name from the native libraries
# (JNI FindClass) and from MediaPipe's own reflection.
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }

# flogger (MediaPipe's logger: FluentLogger in Graph, AssetCache, PacketGetter...)
# resolves its backend by name: Class.forName("com.google.common.flogger.backend.system.DefaultPlatform").
# Renamed by R8, that lookup fails, so the tracker dies with NoClassDefFoundError.
-keep class com.google.common.flogger.** { *; }

-dontwarn com.google.mediapipe.**
-dontwarn com.google.protobuf.**
-dontwarn com.google.common.flogger.**

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
