# Builds libhev-socks5-tunnel.so, the engine behind VPN mode, from the submodule.
# The JNI class it binds to is set in app/build.gradle.kts (PKGNAME/CLSNAME).
include $(call all-subdir-makefiles)
