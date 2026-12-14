# Hyper Focus R8 / ProGuard rules

# Preserve enum values() / valueOf(String) used by JSON serialization and Bundle restoration.
-keepclassmembers enum ir.night.guard.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Strip verbose and debug logs (which may contain foreground package names) from release builds.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
