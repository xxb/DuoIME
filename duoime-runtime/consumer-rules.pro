# Consumer ProGuard / R8 rules for :duoime-runtime
# Keep kotlinx.serialization serializers generated for internal persistence/backup DTOs.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class dev.duoime.runtime.**$$serializer {
    static ** INSTANCE;
}
