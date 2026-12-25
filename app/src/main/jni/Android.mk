# Builds libhev-socks5-tunnel.so, the engine behind VPN mode, from the submodule plus tunely-flows.c
# and tunely-meter.c.
# The JNI class it binds to is set in app/build.gradle.kts (PKGNAME/CLSNAME).
#
# This follows the shared library part of hev-socks5-tunnel/Android.mk, which has no way to add a
# source file. Compare the two when updating the submodule.
TUNELY_JNI := $(call my-dir)
HEV_PATH := $(TUNELY_JNI)/hev-socks5-tunnel

include $(HEV_PATH)/third-part/yaml/Android.mk
include $(HEV_PATH)/third-part/lwip/Android.mk
ENABLE_MEMALLOC_SLICE := 0
include $(HEV_PATH)/third-part/hev-task-system/Android.mk

LOCAL_PATH := $(TUNELY_JNI)
SRCDIR := $(HEV_PATH)/src
include $(HEV_PATH)/build.mk

include $(CLEAR_VARS)
LOCAL_MODULE := hev-socks5-tunnel
LOCAL_SRC_FILES := $(patsubst $(TUNELY_JNI)/%,%,$(SRCFILES)) tunely-flows.c tunely-meter.c
LOCAL_C_INCLUDES := \
    $(HEV_PATH)/src \
    $(HEV_PATH)/src/misc \
    $(HEV_PATH)/src/core/include \
    $(HEV_PATH)/third-part/yaml/include \
    $(HEV_PATH)/third-part/lwip/src/include \
    $(HEV_PATH)/third-part/lwip/src/ports/include \
    $(HEV_PATH)/third-part/hev-task-system/include
LOCAL_CFLAGS += -DFD_SET_DEFINED -DSOCKLEN_T_DEFINED -DENABLE_LIBRARY
LOCAL_CFLAGS += -fno-stack-clash-protection $(VERSION_CFLAGS)
ifeq ($(TARGET_ARCH_ABI),armeabi-v7a)
LOCAL_CFLAGS += -mfpu=neon
endif
LOCAL_STATIC_LIBRARIES := yaml lwip hev-task-system
LOCAL_LDFLAGS += -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384
# tunely-flows.c
LOCAL_LDFLAGS += -Wl,--wrap=hev_socks5_session_bind
# tunely-meter.c
LOCAL_LDFLAGS += -Wl,--wrap=hev_socks5_session_run -Wl,--wrap=hev_socks5_udp_sendmmsg
LOCAL_LDFLAGS += -Wl,--wrap=tcp_recved -Wl,--wrap=tcp_write -Wl,--wrap=udp_sendfrom
include $(BUILD_SHARED_LIBRARY)

# libtunely-netstack.so: the other way round, a SOCKS5 proxy in front of a tunnel that only speaks
# IP packets (Keyhan, OpenVPN). It has its own copy of lwIP, built with netstack/include/lwipopts.h.
include $(CLEAR_VARS)
LOCAL_PATH := $(TUNELY_JNI)
LWIP_PATH := $(HEV_PATH)/third-part/lwip
LOCAL_MODULE := tunely-netstack
LOCAL_SRC_FILES := \
    netstack/tunely-netstack.c \
    netstack/tunely-netstack-jni.c \
    $(patsubst $(TUNELY_JNI)/%,%,$(foreach dir,. ipv4 ipv6,$(wildcard $(LWIP_PATH)/src/core/$(dir)/*.c)))
LOCAL_C_INCLUDES := \
    $(TUNELY_JNI)/netstack/include \
    $(LWIP_PATH)/src/include \
    $(LWIP_PATH)/src/ports/include
LOCAL_CFLAGS := -fvisibility=hidden -DFD_SET_DEFINED -DSOCKLEN_T_DEFINED
LOCAL_LDFLAGS := -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384
include $(BUILD_SHARED_LIBRARY)
