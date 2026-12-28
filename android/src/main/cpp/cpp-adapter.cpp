#include <jni.h>
#include <fbjni/fbjni.h>
#include "audiomanagerOnLoad.hpp"

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
  return facebook::jni::initialize(vm, []() {
    margelo::nitro::audiomanager::registerAllNatives();
  });
}
