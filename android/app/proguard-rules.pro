# Keep all JNI native methods and bridge class signatures
-keep class io.mhrv.android.nativebridge.MhrvNativeBridge {
    native <methods>;
}
-keepclasseswithmembernames class * {
    native <methods>;
}
