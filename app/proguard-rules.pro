# Keep RemMeta code shrinking & resource shrinking enabled,
# while preserving readable class/method names to reduce AV heuristic false positives
-dontobfuscate
-keepattributes Signature
-keepattributes *Annotation*
-dontwarn kotlin.reflect.**
-dontwarn kotlinx.coroutines.**
