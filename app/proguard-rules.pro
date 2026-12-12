-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.echelon.isolation.ai.** { *; }
-keep class com.echelon.isolation.model.** { *; }
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}
-dontwarn okhttp3.**
-dontwarn okio.**
