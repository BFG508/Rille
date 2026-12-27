# Native.kt and ByteSource.kt are resolved by name from librille.so.
-keep class app.rille.dj.audio.Native { *; }
-keep class app.rille.dj.audio.ByteSource { *; }
-dontwarn org.jetbrains.annotations.**
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
