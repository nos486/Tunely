# JSch loads its algorithms by class name.
-keep class com.jcraft.jsch.** { *; }
-keep class app.tunely.ssh.ReverseSocksDaemon { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.slf4j.**
-dontwarn com.sun.jna.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.ietf.jgss.**
-dontwarn javax.naming.**
-dontwarn com.jcraft.jsch.**

# hev-socks5-tunnel finds this class and its native methods by name.
-keep class app.tunely.vpn.TProxy { *; }
-keep class app.tunely.vpn.Flows { *; }

# Xray-core (gomobile): Go calls back into these by name.
-keep class go.** { *; }
-keep class libv2ray.** { *; }
