-keep class dev.jonaharagon.fortress.admin.FortressDeviceAdminReceiver { *; }

# Strip verbose/debug/info logging from RELEASE builds.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
