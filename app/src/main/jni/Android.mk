# Builds libhev-socks5-tunnel.so, the engine behind VPN mode, from the submodule plus tunely-flows.c.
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
LOCAL_SRC_FILES := $(patsubst $(TUNELY_JNI)/%,%,$(SRCFILES)) tunely-flows.c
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
LOCAL_LDFLAGS += -Wl,--wrap=hev_socks5_session_bind
include $(BUILD_SHARED_LIBRARY)
