# Keep JNI native bridges and callbacks intact under R8
-keep class com.akhm.app.AkhmNative { *; }
-keep interface com.akhm.app.TokenCallback { *; }
-keep class * implements com.akhm.app.TokenCallback { *; }
-keep class com.akhm.sd.SdNative { *; }
-keep interface com.akhm.sd.SdProgressCallback { *; }
-keep class * implements com.akhm.sd.SdProgressCallback { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep AIDL IPC interfaces and EngineService
-keep class com.akhm.app.engine.IEngineService { *; }
-keep class com.akhm.app.engine.IEngineService$* { *; }
-keep class com.akhm.app.engine.IEngineCallback { *; }
-keep class com.akhm.app.engine.IEngineCallback$* { *; }
-keep class com.akhm.app.engine.EngineService { *; }
