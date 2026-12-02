# Keep WireGuard native JNI bindings
-keep class com.wireguard.** { *; }

# Keep Built-In Wireless ADB (libadb-android, Conscrypt, sun-security-android)
-keep class io.github.muntashirakon.adb.** { *; }
-keep class org.conscrypt.** { *; }
-keep class sun.security.** { *; }
-keep class android.sun.security.** { *; }
-dontwarn org.conscrypt.**
-dontwarn sun.security.**
-dontwarn android.sun.security.**
-dontwarn io.github.muntashirakon.adb.**

# Keep Shizuku provider, binder interfaces, and NetForge AIDL UserService
-keep class rikka.shizuku.** { *; }
-keep class com.netforge.booster.turbo.IShellService** { *; }
-keep class com.netforge.booster.turbo.NetForgeShellUserService { *; }

# Keep kotlinx.serialization @Serializable classes and generated serializers
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt
-keep,includedescriptorclasses class com.netforge.booster.**$$serializer { *; }
-keepclassmembers @kotlinx.serialization.Serializable class com.netforge.booster.** {
    *** Companion;
}
-keepclasseswithmembers @kotlinx.serialization.Serializable class com.netforge.booster.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
