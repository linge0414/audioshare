# Keep JNI native bridge methods and class intact for Rust (.so) binding
-keep class com.audioshare.app.core.NativeCore { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# OkHttp / Okio optional platform annotations
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**

# ZXing barcode scanner
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**
