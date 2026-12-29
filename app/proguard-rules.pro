# Keep Shizuku UserService and AIDL Binder stubs for release APKs
-keep class com.auraspace.app.sandbox.UserService {
    public <init>();
    public <init>(android.content.Context);
    *;
}
-keep class com.auraspace.app.IAuraShellService { *; }
-keep class com.auraspace.app.IAuraShellService$* { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**

# Keep AuraSpace data models & AccessibilityService entry points
-keep class com.auraspace.app.model.** { *; }
-keep class com.auraspace.app.sandbox.AuraAccessibilityService { *; }
-keep class com.auraspace.app.agent.AgentForegroundService { *; }
-keep class com.auraspace.app.agent.BootCompletedReceiver { *; }

# Keep kotlinx.serialization & Firebase AI runtime metadata
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keepclassmembers class * implements kotlinx.serialization.KSerializer {
    public static ** INSTANCE;
}
-dontwarn kotlinx.serialization.**
-dontwarn okhttp3.**
