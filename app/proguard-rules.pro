# Xposed API 只在运行时由 LSPosed 提供，保持模块入口类不被裁剪
-keep class com.example.dynamicislandxposed.** { *; }
-keep class de.robv.android.xposed.** { *; }
-dontwarn de.robv.android.xposed.**

# 现代 libxposed API（运行时由 LSPosed 加载）
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**

# java_init.list 与 AndroidManifest 里写的是类名字符串，类名不能被改；
# 整包 keep 已覆盖，这里再兜一层，避免以后调整 keep 范围时把入口改掉
-keepnames class com.example.dynamicislandxposed.** { *; }
-keepnames class * implements io.github.libxposed.api.XposedModule

# 反射 / 枚举 / 诊断用到的附加属性
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, Exceptions

# 不做代码优化（内联/重排）：经验上模块类被改写最容易出「编译过但运行不对」的怪问题，
# 只保留「删无用代码 + 压缩体积」这两件事
-dontoptimize
