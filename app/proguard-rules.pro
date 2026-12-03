# Preserve Android components declared in the manifest.
-keep public class com.maya.ai.MainActivity { *; }
-keep public class com.maya.ai.MayaListeningService { *; }
-keep public class com.maya.ai.MayaMediaSessionService { *; }
-keep public class com.maya.ai.MayaAccessibilityService { *; }
-keep public class com.maya.ai.BootReceiver { *; }

# Native JNI entry points are resolved by their Java/Kotlin names.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Sherpa-ONNX communicates with native code through JNI.
-keep class com.k2fsa.sherpa.onnx.** { *; }
