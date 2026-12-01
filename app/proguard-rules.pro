# Keep WireGuard native JNI bindings
-keep class com.wireguard.** { *; }

# Keep Shizuku provider, binder interfaces, and NetForge AIDL UserService
-keep class rikka.shizuku.** { *; }
-keep class com.netforge.booster.turbo.IShellService** { *; }
-keep class com.netforge.booster.turbo.NetForgeShellUserService { *; }

# Keep kotlinx.serialization generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
