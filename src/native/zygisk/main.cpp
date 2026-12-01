#include <android/log.h>
#include <jni.h>
#include <sys/stat.h>

#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "zygisk.hpp"

#define LOG_TAG "WeLatch"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr const char *TARGET_PACKAGE = "com.tencent.mm";
constexpr const char *TARGET_DATA_DIR = "/data/data/com.tencent.mm";
constexpr const char *APP_RUNTIME = "/data/data/com.tencent.mm/files/welatch";
constexpr const char *DEX_PATH =
        "/data/data/com.tencent.mm/files/welatch/payload/antirecall.dex";
constexpr const char *PINE_PATH =
        "/data/data/com.tencent.mm/files/welatch/native/libpine.so";
constexpr const char *DIAG_PATH =
        "/data/data/com.tencent.mm/files/welatch/diag.log";

// Append a diagnostic line to logcat and to the app-private diag.log that the
// root WebUI reads. Runs in the app process, so app-private files are writable.
void diag(const char *fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    LOGI("%s", buf);
    FILE *f = std::fopen(DIAG_PATH, "a");
    if (f) {
        std::fprintf(f, "%s\n", buf);
        std::fclose(f);
    }
}

void diag_reset() {
    FILE *f = std::fopen(DIAG_PATH, "w");
    if (f) {
        std::fprintf(f, "WeLatch native loader diagnostic\n");
        std::fclose(f);
    }
    ::chmod(APP_RUNTIME, 0700);
    ::chmod(DIAG_PATH, 0666);
}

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

bool is_target(JNIEnv *env, const zygisk::AppSpecializeArgs *args) {
    // app_data_dir is the most reliable across ROMs; nice_name is a fallback.
    if (args->app_data_dir != nullptr) {
        const char *dir = env->GetStringUTFChars(args->app_data_dir, nullptr);
        if (dir != nullptr) {
            bool match = std::strcmp(dir, TARGET_DATA_DIR) == 0;
            env->ReleaseStringUTFChars(args->app_data_dir, dir);
            if (match) return true;
        }
    }
    if (args->nice_name != nullptr) {
        const char *name = env->GetStringUTFChars(args->nice_name, nullptr);
        if (name != nullptr) {
            bool match = std::strncmp(name, TARGET_PACKAGE, strlen(TARGET_PACKAGE)) == 0;
            env->ReleaseStringUTFChars(args->nice_name, name);
            if (match) return true;
        }
    }
    return false;
}

void throw_if_exception(JNIEnv *env, const char *where) {
    if (!env->ExceptionCheck()) return;
    jthrowable exc = env->ExceptionOccurred();
    env->ExceptionClear();
    if (exc != nullptr) {
        jclass str_class = env->FindClass("java/lang/String");
        jmethodID value_of = env->GetStaticMethodID(
                str_class, "valueOf", "(Ljava/lang/Object;)Ljava/lang/String;");
        jobject str_obj = env->CallStaticObjectMethod(str_class, value_of, exc);
        if (str_obj != nullptr) {
            const char *text = env->GetStringUTFChars((jstring) str_obj, nullptr);
            if (text != nullptr) {
                diag("%s exception: %s", where, text);
                env->ReleaseStringUTFChars((jstring) str_obj, text);
            }
        }
        env->DeleteLocalRef(exc);
    }
    LOGE("%s threw an exception", where);
    env->ExceptionDescribe();
    env->ExceptionClear();
}

void load_payload(JNIEnv *env) {
    diag("load_payload: start");
    ::mkdir("/data/data/com.tencent.mm/files", 0700);
    ::mkdir(APP_RUNTIME, 0700);

    auto bytes = read_file(DEX_PATH);
    if (bytes.empty()) {
        diag("load_payload: FAIL - DEX missing at %s", DEX_PATH);
        return;
    }
    diag("load_payload: DEX read OK (%d bytes)", (int) bytes.size());

    // Android 10+ refuses to dlopen a writable file. The installer sets 0500, but on some ROMs
    // an app-private file copied by root stays owner-writable, so enforce read+execute here too.
    ::chmod(PINE_PATH, 0500);
    struct stat st;
    if (::stat(PINE_PATH, &st) == 0) {
        diag("load_payload: libpine.so mode=%o", (unsigned) (st.st_mode & 0777));
    }

    jclass system_class = env->FindClass("java/lang/System");
    jmethodID load_lib = env->GetStaticMethodID(system_class, "load", "(Ljava/lang/String;)V");
    jstring pine_path = env->NewStringUTF(PINE_PATH);
    env->CallStaticVoidMethod(system_class, load_lib, pine_path);
    if (env->ExceptionCheck()) {
        diag("load_payload: FAIL - System.load(libpine.so) threw");
        throw_if_exception(env, "System.load");
        diag("load_payload: Pine ABI may be unsupported on this Android version");
        return;
    }
    diag("load_payload: libpine.so loaded OK");

    jbyteArray array = env->NewByteArray(static_cast<jsize>(bytes.size()));
    env->SetByteArrayRegion(array, 0, static_cast<jsize>(bytes.size()), bytes.data());

    jclass buffer_class = env->FindClass("java/nio/ByteBuffer");
    jmethodID wrap = env->GetStaticMethodID(buffer_class, "wrap", "([B)Ljava/nio/ByteBuffer;");
    jobject buffer = env->CallStaticObjectMethod(buffer_class, wrap, array);

    jobjectArray buffers = env->NewObjectArray(1, buffer_class, nullptr);
    env->SetObjectArrayElement(buffers, 0, buffer);

    jclass class_loader_class = env->FindClass("java/lang/ClassLoader");
    jmethodID get_system = env->GetStaticMethodID(class_loader_class, "getSystemClassLoader",
                                                  "()Ljava/lang/ClassLoader;");
    jobject parent = env->CallStaticObjectMethod(class_loader_class, get_system);

    jclass dex_loader_class = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    jmethodID dex_loader_ctor = env->GetMethodID(
            dex_loader_class, "<init>", "([Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
    jobject dex_loader = env->NewObject(dex_loader_class, dex_loader_ctor, buffers, parent);
    if (dex_loader == nullptr || env->ExceptionCheck()) {
        diag("load_payload: FAIL - InMemoryDexClassLoader creation threw");
        throw_if_exception(env, "InMemoryDexClassLoader");
        return;
    }
    diag("load_payload: InMemoryDexClassLoader created OK");

    jmethodID load_class = env->GetMethodID(class_loader_class, "loadClass",
                                            "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring entry_name = env->NewStringUTF("com.silentguard.welatch.HookEntry");
    jobject entry_obj = env->CallObjectMethod(dex_loader, load_class, entry_name);
    if (entry_obj == nullptr || env->ExceptionCheck()) {
        diag("load_payload: FAIL - cannot load HookEntry class");
        throw_if_exception(env, "loadClass(HookEntry)");
        return;
    }
    auto entry = static_cast<jclass>(entry_obj);
    diag("load_payload: HookEntry class loaded OK");

    jmethodID bootstrap = env->GetStaticMethodID(entry, "bootstrap", "(Ljava/lang/ClassLoader;)V");
    if (bootstrap == nullptr || env->ExceptionCheck()) {
        diag("load_payload: FAIL - no bootstrap(ClassLoader) method");
        throw_if_exception(env, "GetStaticMethodID(bootstrap)");
        return;
    }
    env->CallStaticVoidMethod(entry, bootstrap, dex_loader);
    if (env->ExceptionCheck()) {
        diag("load_payload: FAIL - HookEntry.bootstrap threw");
        throw_if_exception(env, "HookEntry.bootstrap");
        return;
    }
    diag("load_payload: HookEntry.bootstrap returned OK");
}

class WeLatchModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        api_ = api;
        env_ = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        if (!is_target(env_, args)) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
        }
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *args) override {
        if (!is_target(env_, args)) return;
        diag_reset();
        diag("postAppSpecialize: target matched, uid=%d", (int) args->uid);
        load_payload(env_);
    }

private:
    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
};

}  // namespace

REGISTER_ZYGISK_MODULE(WeLatchModule)
