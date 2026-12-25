# Native.kt is resolved by name from librille.so.
-keep class app.rille.dj.audio.Native { *; }
-dontwarn org.jetbrains.annotations.**
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
