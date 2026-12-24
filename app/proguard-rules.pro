# Keep JNI native bridge and callback signatures intact under R8
-keep class com.akhm.app.AkhmNative { *; }
-keep interface com.akhm.app.TokenCallback { *; }
-keep class * implements com.akhm.app.TokenCallback { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Narrowed PdfBox-Android keep rules (only classes used for text extraction + resource loading)
-keep class com.tom_roush.pdfbox.android.PDFBoxResourceLoader { *; }
-keep class com.tom_roush.pdfbox.pdmodel.PDDocument { *; }
-keep class com.tom_roush.pdfbox.text.PDFTextStripper { *; }
-keep class com.tom_roush.pdfbox.pdmodel.font.** { *; }
-keep class com.tom_roush.pdfbox.pdmodel.graphics.color.** { *; }
-dontwarn com.tom_roush.pdfbox.**
-dontwarn org.bouncycastle.**

# Keep UIDT JobService entry point
-keep class com.akhm.app.hub.ModelDownloadJobService { *; }
