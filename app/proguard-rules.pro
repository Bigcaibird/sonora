# Sonora Car Music R8 / ProGuard Rules

# Manifest entrypoints & Service components
-keep class com.sonora.car.SonoraApp { *; }
-keep class com.sonora.car.ui.MainActivity { *; }
-keep class com.sonora.car.player.SonoraPlaybackService { *; }
-keep class com.sonora.car.player.SonoraPlaybackBridge { *; }
-keep class com.sonora.car.data.LegacyTlsHelper { *; }
-dontwarn androidx.multidex.**

# Keep Fragment constructors
-keep public class * extends androidx.fragment.app.Fragment {
    public <init>();
}

# OkHttp / Okio optional platform dependencies
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**

# Coil / Coroutines / Media3 optional warnings
-dontwarn kotlinx.coroutines.**
-dontwarn androidx.media3.**
-dontwarn com.google.errorprone.annotations.**
