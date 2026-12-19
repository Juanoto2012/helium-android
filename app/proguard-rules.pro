# Strict R8 rules for Helium Browser (< 6 MB APK)
-optimizationpasses 5
-allowaccessmodification
-repackageclasses 'h'
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

-dontwarn org.robolectric.**
