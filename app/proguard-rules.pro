# Xposed API 只在运行时由 LSPosed 提供，保持模块入口类不被裁剪
-keep class com.example.dynamicislandxposed.** { *; }
-keep class de.robv.android.xposed.** { *; }
-dontwarn de.robv.android.xposed.**
