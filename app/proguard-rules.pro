# Keep JNI native bridge and callback signatures intact under R8
-keep class com.akhm.app.AkhmNative { *; }
-keep interface com.akhm.app.TokenCallback { *; }
-keep interface com.akhm.app.SdProgressCallback { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# PdfBox-Android reflection-safe keep rules
-keep class com.tom_roush.pdfbox.** { *; }
-dontwarn com.tom_roush.pdfbox.**
-dontwarn org.bouncycastle.**
