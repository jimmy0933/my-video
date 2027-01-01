# Unused code is left out, but names stay: the log people send has to be readable.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
-keep class com.yausername.** { *; }
-keep class org.apache.commons.compress.archivers.zip.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.**
-dontwarn org.apache.commons.io.**

