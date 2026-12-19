# Two processes load this APK. The framework resolves MainHook and its
# lifecycle callbacks from metadata, outside the normal Android call graph.
# Keep this small boundary intact, including controller reflection and hot reload.
-keep class io.github.a1175815821.chesspilot.** { *; }
-keep class io.github.libxposed.service.** { *; }
-keep class io.github.libxposed.interface.** { *; }

# DexKit's JNI bindings look up descriptors by their original names.
-keep class org.luckypray.dexkit.DexKitBridge { *; }

# Preserve readable field diagnostics and stack traces from user devices.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable,InnerClasses,EnclosingMethod,Signature,RuntimeVisibleAnnotations
