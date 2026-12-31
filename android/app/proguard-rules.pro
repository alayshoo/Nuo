# argon2kt ships no keep rules; its native code finds these classes by name.
-keep class com.lambdapioneer.argon2kt.** { *; }

# Bouncy Castle, for post-quantum TLS to the server, finds its algorithms by class name.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.pqc.jcajce.provider.** { *; }
-keep class org.bouncycastle.jsse.provider.** { *; }
-dontwarn javax.naming.**
