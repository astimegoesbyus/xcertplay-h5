LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := xcertplay_i2c
LOCAL_SRC_FILES := linux_i2c_jni.c
include $(BUILD_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := xcertplay_tun
LOCAL_SRC_FILES := tun_helper.c
LOCAL_LDLIBS := -llog
include $(BUILD_SHARED_LIBRARY)
