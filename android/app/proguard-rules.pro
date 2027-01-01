-keep class io.nekohasekai.libbox.** { *; }
-keep class com.wireguard.** { *; }
-keep class ir.joje.vpn2.core.** { *; }
-dontwarn io.nekohasekai.libbox.**
-dontwarn **
-keep class androidx.compose.** { *; }
-keep class kotlinx.coroutines.** { *; }
# JSch loads its crypto implementations (com.jcraft.jsch.jce.*) by class name
# via reflection; R8 must not rename/strip them or SSH breaks in release.
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
