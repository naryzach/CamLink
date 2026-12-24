# Crash reports: keep the file names and line numbers, which the mapping file turns back into readable ones
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# JSch instantiates cipher, KEX, MAC, and signature implementations by reflection
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
-keep class com.naryzach.camlink.sync.Ed25519 { <init>(); }
-dontwarn org.bouncycastle.**
-dontwarn org.ietf.jgss.**
