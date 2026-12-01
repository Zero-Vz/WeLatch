#include <android/log.h>
#include <jni.h>
#include <sys/stat.h>

#include <cerrno>
#include <cstdarg>
#include <dlfcn.h>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <string>
#include <vector>

#include <dobby.h>
#include <lsplant.hpp>
#include "art_symbol.h"
#include "zygisk.hpp"

#define LOG_TAG "WeLatch"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr const char *TARGET_PACKAGE = "com.tencent.mm";
constexpr const char *TARGET_DATA_DIR = "/data/data/com.tencent.mm";
constexpr const char *APP_RUNTIME = "/data/data/com.tencent.mm/files/welatch";
constexpr const char *DEX_PATH = "/data/data/com.tencent.mm/files/welatch/payload/antirecall.dex";
// The loader runs inside the host app (SELinux untrusted_app), which usually cannot read
// /data/adb. Prefer the copy placed in the app-private dir at install time, and keep the
// module paths as a fallback for setups where the mount is reachable.
constexpr const char *LSPLANT_CANDIDATES[] = {
        "/data/data/com.tencent.mm/files/welatch/native/liblsplant.so",
        "/data/adb/modules/welatch/native/liblsplant.so",
        "/data/adb/modules_update/welatch/native/liblsplant.so",
};
constexpr const char *DIAG_PATH = "/data/data/com.tencent.mm/files/welatch/diag.log";
constexpr const char *BRIDGE_CLASS = "com/silentguard/welatch/bridge/HookBridge";

void diag(const char *fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    LOGI("%s", buf);
    FILE *f = fopen(DIAG_PATH, "a");
    if (f) { fprintf(f, "%s\n", buf); fclose(f); }
}

constexpr const char *BUILD_TAG = "0.3.4";
constexpr const char *ENGINE = "LSPlant+Dobby";

// Root-context breadcrumb log. onLoad/preAppSpecialize still run with elevated privileges,
// so this is the only channel that proves the module was picked up by Zygisk at all.
constexpr const char *ROOT_LOG = "/data/adb/welatch/loader.log";

void root_log(const char *fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    LOGI("root: %s", buf);
    FILE *f = fopen(ROOT_LOG, "a");
    if (f) {
        fprintf(f, "%s\n", buf);
        fclose(f);
        chmod(ROOT_LOG, 0666);
    }
}

void diag_reset() {
    FILE *f = fopen(DIAG_PATH, "w");
    if (f) {
        fprintf(f, "WeLatch native loader diagnostic\n");
        fprintf(f, "build=%s engine=%s\n", BUILD_TAG, ENGINE);
        fclose(f);
    }
    chmod(DIAG_PATH, 0666);
}

std::vector<jbyte> read_file(const char *path) {
    std::vector<jbyte> out;
    FILE *f = fopen(path, "rb");
    if (!f) return out;
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (size > 0) {
        out.resize((size_t)size);
        fread(out.data(), 1, out.size(), f);
    }
    fclose(f);
    return out;
}

bool jstring_equals(JNIEnv *env, jstring value, const char *expected) {
    if (!value) return false;
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return false;
    bool eq = strcmp(chars, expected) == 0;
    env->ReleaseStringUTFChars(value, chars);
    return eq;
}

// ── JNI methods exposed to HookBridge ────────────────────────────────────────

// static Method nativeHook(Executable target, Object hooker, Method callback)
static jobject jni_hook(JNIEnv *env, jclass, jobject target, jobject hooker, jobject callback) {
    jobject backup = lsplant::Hook(env, target, hooker, callback);
    if (!env->ExceptionCheck() && backup) return env->NewLocalRef(backup);
    return nullptr;
}

// static boolean nativeDeoptimize(Executable target)
static jboolean jni_deoptimize(JNIEnv *env, jclass, jobject target) {
    return lsplant::Deoptimize(env, target) ? JNI_TRUE : JNI_FALSE;
}

static bool register_bridge_natives(JNIEnv *env, jobject class_loader) {
    jclass loader_cls = env->FindClass("java/lang/ClassLoader");
    jmethodID load_class = env->GetMethodID(loader_cls, "loadClass",
                                            "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring name = env->NewStringUTF(BRIDGE_CLASS);
    jclass bridge = (jclass)env->CallObjectMethod(class_loader, load_class, name);
    if (!bridge || env->ExceptionCheck()) {
        diag("register_bridge_natives: HookBridge class not found");
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    JNINativeMethod methods[] = {
        {(char *)"nativeHook",
         (char *)"(Ljava/lang/reflect/Executable;Ljava/lang/Object;Ljava/lang/reflect/Method;)Ljava/lang/reflect/Method;",
         (void *)jni_hook},
        {(char *)"nativeDeoptimize",
         (char *)"(Ljava/lang/reflect/Executable;)Z",
         (void *)jni_deoptimize},
    };
    int ret = env->RegisterNatives(bridge, methods, sizeof(methods)/sizeof(methods[0]));
    if (ret != 0) {
        diag("register_bridge_natives: RegisterNatives failed %d", ret);
        return false;
    }
    diag("register_bridge_natives: OK");
    return true;
}

bool init_lsplant(JNIEnv *env) {
    if (!welatch::ArtSymbol::instance().init()) {
        diag("init_lsplant: ART symbol resolution failed");
        return false;
    }
    lsplant::InitInfo info{
        .inline_hooker = [](void *target, void *hooker) -> void * {
            void *backup = nullptr;
            int rc = DobbyHook(target, (dobby_dummy_func_t)hooker,
                               (dobby_dummy_func_t *)&backup);
            return rc == 0 ? backup : nullptr;
        },
        .inline_unhooker = [](void *func) -> bool { return DobbyDestroy(func) == 0; },
        .art_symbol_resolver = [](std::string_view name) -> void * {
            return welatch::ArtSymbol::instance().resolve(name, false);
        },
        .art_symbol_prefix_resolver = [](std::string_view name) -> void * {
            return welatch::ArtSymbol::instance().resolve(name, true);
        },
    };
    bool ok = lsplant::Init(env, info);
    diag("init_lsplant: %s", ok ? "OK" : "FAILED");
    return ok;
}

void load_payload(JNIEnv *env) {
    diag("load_payload: start");
    mkdir(APP_RUNTIME, 0700);

    // liblsplant.so is a link-time dependency of this module, so the linker already mapped
    // it (via $ORIGIN) when Zygisk loaded us. Only fall back to System.load when that did
    // not happen, otherwise we would end up with two copies of the engine.
    void *already = dlopen("liblsplant.so", RTLD_NOW | RTLD_NOLOAD);
    if (already) {
        diag("load_payload: liblsplant.so already mapped by linker");
    } else {
        const char *lib_path_str = nullptr;
        struct stat st;
        for (const char *candidate : LSPLANT_CANDIDATES) {
            if (stat(candidate, &st) != 0) {
                diag("load_payload: probe %s -> errno=%d", candidate, errno);
                continue;
            }
            // The Android linker rejects owner-writable shared objects.
            if (chmod(candidate, 0500) != 0) {
                diag("load_payload: chmod %s failed errno=%d", candidate, errno);
            }
            diag("load_payload: using %s (size=%ld)", candidate, (long)st.st_size);
            lib_path_str = candidate;
            break;
        }
        if (!lib_path_str) {
            diag("load_payload: FAIL - liblsplant.so not reachable from app context");
            return;
        }
        jclass system_cls = env->FindClass("java/lang/System");
        jmethodID load_lib = env->GetStaticMethodID(system_cls, "load", "(Ljava/lang/String;)V");
        jstring lib_path = env->NewStringUTF(lib_path_str);
        env->CallStaticVoidMethod(system_cls, load_lib, lib_path);
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            diag("load_payload: FAIL - System.load(%s)", lib_path_str);
            return;
        }
        diag("load_payload: liblsplant.so loaded via System.load");
    }

    if (!init_lsplant(env)) return;

    auto bytes = read_file(DEX_PATH);
    if (bytes.empty()) { diag("load_payload: FAIL - DEX missing"); return; }
    diag("load_payload: DEX read OK (%d bytes)", (int)bytes.size());

    jbyteArray array = env->NewByteArray((jsize)bytes.size());
    env->SetByteArrayRegion(array, 0, (jsize)bytes.size(), bytes.data());
    jclass buf_cls = env->FindClass("java/nio/ByteBuffer");
    jmethodID wrap = env->GetStaticMethodID(buf_cls, "wrap", "([B)Ljava/nio/ByteBuffer;");
    jobject buf = env->CallStaticObjectMethod(buf_cls, wrap, array);
    jobjectArray buffers = env->NewObjectArray(1, buf_cls, nullptr);
    env->SetObjectArrayElement(buffers, 0, buf);

    jclass cl_cls = env->FindClass("java/lang/ClassLoader");
    jmethodID get_sys = env->GetStaticMethodID(cl_cls, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
    jobject parent = env->CallStaticObjectMethod(cl_cls, get_sys);

    jclass dex_cls = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    jmethodID dex_ctor = env->GetMethodID(dex_cls, "<init>", "([Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
    jobject dex_loader = env->NewObject(dex_cls, dex_ctor, buffers, parent);
    if (!dex_loader || env->ExceptionCheck()) {
        diag("load_payload: FAIL - InMemoryDexClassLoader");
        if (env->ExceptionCheck()) env->ExceptionClear();
        return;
    }

    if (!register_bridge_natives(env, dex_loader)) return;

    jmethodID load_class = env->GetMethodID(cl_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring entry_name = env->NewStringUTF("com.silentguard.welatch.HookEntry");
    jobject entry_obj = env->CallObjectMethod(dex_loader, load_class, entry_name);
    if (!entry_obj || env->ExceptionCheck()) {
        diag("load_payload: FAIL - HookEntry not found");
        if (env->ExceptionCheck()) env->ExceptionClear();
        return;
    }
    jclass entry = (jclass)entry_obj;
    jmethodID bootstrap = env->GetStaticMethodID(entry, "bootstrap", "(Ljava/lang/ClassLoader;)V");
    if (!bootstrap) { diag("load_payload: FAIL - bootstrap method"); return; }
    env->CallStaticVoidMethod(entry, bootstrap, dex_loader);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        diag("load_payload: FAIL - bootstrap threw");
        return;
    }
    diag("load_payload: payload loaded OK");
}

class WeLatchModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        api_ = api;
        env_ = env;
        root_log("[%s] onLoad: module .so loaded (flags=%u)", BUILD_TAG, (unsigned)api->getFlags());
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        const char *dir = args->app_data_dir ? env_->GetStringUTFChars(args->app_data_dir, nullptr) : nullptr;
        bool match = dir && strcmp(dir, TARGET_DATA_DIR) == 0;
        root_log("[%s] preAppSpecialize: dir=%s match=%d", BUILD_TAG, dir ? dir : "(null)", (int)match);
        if (dir) env_->ReleaseStringUTFChars(args->app_data_dir, dir);
        if (!match) api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *args) override {
        root_log("[%s] postAppSpecialize: reached uid=%d", BUILD_TAG, (int)args->uid);
        if (!is_target(args)) {
            root_log("[%s] postAppSpecialize: not target, skip", BUILD_TAG);
            return;
        }
        diag_reset();
        diag("postAppSpecialize: target matched uid=%d", (int)args->uid);
        load_payload(env_);
    }

private:
    bool is_target(const zygisk::AppSpecializeArgs *args) {
        if (args->app_data_dir) {
            const char *dir = env_->GetStringUTFChars(args->app_data_dir, nullptr);
            if (dir) {
                bool m = strcmp(dir, TARGET_DATA_DIR) == 0;
                env_->ReleaseStringUTFChars(args->app_data_dir, dir);
                if (m) return true;
            }
        }
        if (args->nice_name) {
            const char *n = env_->GetStringUTFChars(args->nice_name, nullptr);
            if (n) {
                bool m = strncmp(n, TARGET_PACKAGE, strlen(TARGET_PACKAGE)) == 0;
                env_->ReleaseStringUTFChars(args->nice_name, n);
                if (m) return true;
            }
        }
        return false;
    }
    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
};

}  // namespace

REGISTER_ZYGISK_MODULE(WeLatchModule)
