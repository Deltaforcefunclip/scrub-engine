# Keep JNI entry points and native bridge methods.
-keep class com.cupcake.scrubengine.NativeScrubEngine { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
