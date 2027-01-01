# AiChatClient uses Chat Completions (normal, JSON object and SSE). Keep its
# reflective contract without rooting every unrelated OpenAI service.
-keepattributes Exceptions,InnerClasses,EnclosingMethod,Signature,*Annotation*
-keep class kotlin.Metadata { *; }
-keep class kotlin.reflect.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class com.openai.core.ExcludeMissing { *; }
# The annotation values point to nested serializers. Jackson instantiates
# them by reflection; normal reachability does not see the constructor calls.
-keep class com.openai.core.Json** { *; }
-keep class com.openai.core.BaseDeserializer { *; }
-keep class com.openai.core.BaseSerializer { *; }
-keep class com.openai.models.chat.completions.** { *; }
-keep class com.openai.models.completions.CompletionUsage** { *; }
-keep class com.openai.models.ChatModel** { *; }
-keep class com.openai.models.ResponseFormatJsonObject** { *; }

# Retain generic signatures on live TypeReferences. Unused endpoints can disappear.
-keep,allowshrinking class com.openai.** extends com.fasterxml.jackson.core.type.TypeReference { *; }
-keep,allowshrinking class com.openai.models.** { *; }
-keepclassmembers class com.openai.** {
    <init>(...);
    @com.fasterxml.jackson.annotation.* *;
}
-keepclassmembers class com.openai.models.** {
    <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
