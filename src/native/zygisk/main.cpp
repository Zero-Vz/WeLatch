#include <android/log.h>
#include <jni.h>

#include <cstdio>
#include <string>
#include <vector>

#include "zygisk.hpp"

#define LOG_TAG "RecallGuard"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr const char *TARGET_PACKAGE = "com.tencent.mm";
constexpr const char *DEX_PATH =
        "/data/data/com.tencent.mm/files/recall_guard/payload/antirecall.dex";
constexpr const char *PINE_PATH =
        "/data/data/com.tencent.mm/files/recall_guard/native/libpine.so";

std::vector<jbyte> read_file(const char *path) {
    std::vector<jbyte> out;
    FILE *f = std::fopen(path, "rb");
    if (!f) return out;
    std::fseek(f, 0, SEEK_END);
    long size = std::ftell(f);
    std::fseek(f, 0, SEEK_SET);
    if (size > 0) {
        out.resize(static_cast<size_t>(size));
        std::fread(out.data(), 1, out.size(), f);
    }
    std::fclose(f);
    return out;
}

bool jstring_equals(JNIEnv *env, jstring value, const char *expected) {
    if (value == nullptr) return false;
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return false;
    bool equal = std::string(chars) == expected;
    env->ReleaseStringUTFChars(value, chars);
    return equal;
}

void load_payload(JNIEnv *env) {
    auto bytes = read_file(DEX_PATH);
    if (bytes.empty()) {
        LOGE("payload DEX missing: %s", DEX_PATH);
        return;
    }

    jclass system_class = env->FindClass("java/lang/System");
    jmethodID load_lib = env->GetStaticMethodID(system_class, "load", "(Ljava/lang/String;)V");
    jstring pine_path = env->NewStringUTF(PINE_PATH);
    env->CallStaticVoidMethod(system_class, load_lib, pine_path);
    if (env->ExceptionCheck()) {
        LOGE("failed to load Pine native library");
        env->ExceptionClear();
        return;
    }

    jbyteArray array = env->NewByteArray(static_cast<jsize>(bytes.size()));
    env->SetByteArrayRegion(array, 0, static_cast<jsize>(bytes.size()), bytes.data());

    jclass buffer_class = env->FindClass("java/nio/ByteBuffer");
    jmethodID wrap = env->GetStaticMethodID(buffer_class, "wrap",
                                            "([B)Ljava/nio/ByteBuffer;");
    jobject buffer = env->CallStaticObjectMethod(buffer_class, wrap, array);

    jobjectArray buffers = env->NewObjectArray(1, buffer_class, nullptr);
    env->SetObjectArrayElement(buffers, 0, buffer);

    jclass class_loader_class = env->FindClass("java/lang/ClassLoader");
    jmethodID get_system = env->GetStaticMethodID(class_loader_class,
                                                  "getSystemClassLoader",
                                                  "()Ljava/lang/ClassLoader;");
    jobject parent = env->CallStaticObjectMethod(class_loader_class, get_system);

    jclass dex_loader_class = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    jmethodID dex_loader_ctor = env->GetMethodID(
            dex_loader_class, "<init>", "([Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
    jobject dex_loader = env->NewObject(dex_loader_class, dex_loader_ctor, buffers, parent);

    jmethodID load_class = env->GetMethodID(class_loader_class, "loadClass",
                                            "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring entry_name = env->NewStringUTF("com.silentguard.recallguard.HookEntry");
    jclass entry = static_cast<jclass>(env->CallObjectMethod(dex_loader, load_class, entry_name));
    if (entry == nullptr || env->ExceptionCheck()) {
        LOGE("failed to load HookEntry");
        env->ExceptionClear();
        return;
    }

    jmethodID bootstrap = env->GetStaticMethodID(entry, "bootstrap",
                                                 "(Ljava/lang/ClassLoader;)V");
    env->CallStaticVoidMethod(entry, bootstrap, dex_loader);
    if (env->ExceptionCheck()) {
        LOGE("HookEntry.bootstrap failed");
        env->ExceptionClear();
        return;
    }
    LOGI("payload loaded");
}

class RecallGuardModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        api_ = api;
        env_ = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        if (!jstring_equals(env_, args->nice_name, TARGET_PACKAGE)) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
        }
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *args) override {
        if (!jstring_equals(env_, args->nice_name, TARGET_PACKAGE)) return;
        load_payload(env_);
    }

private:
    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
};

}  // namespace

REGISTER_ZYGISK_MODULE(RecallGuardModule)
