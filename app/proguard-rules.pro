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

# hev-socks5-tunnel finds these classes and their native methods by name.
-keep class app.tunely.vpn.TProxy { *; }
-keep class app.tunely.vpn.Flows { *; }
-keep class app.tunely.vpn.Meter { *; }

# Xray-core (gomobile): Go calls back into these by name.
-keep class go.** { *; }
-keep class libv2ray.** { *; }

# Keyhan's library looks these up by name (com.ppnetsec.corejni), and the licence reader comes from
# a separate bundle.
-keep class com.ppnetsec.corejni.** { *; }
-keep class app.tunely.keyhan.UsfReader { <init>(); }

# libtunely-netstack binds to this class by name.
-keep class app.tunely.tunnel.Netstack { *; }
