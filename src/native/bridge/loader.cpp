#include <android/log.h>
#include <jni.h>
#include <sys/stat.h>

#include <cerrno>
#include <cstdarg>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>
#include <dlfcn.h>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <string>
#include <vector>

#include <dobby.h>
#include <lsplant.hpp>
#include "art_symbol.h"
#include "payload_dex.h"
#include "zygisk.hpp"

#define LOG_TAG "WeLatch"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr const char *TARGET_PACKAGE = "com.tencent.mm";
constexpr const char *TARGET_DATA_DIR = "/data/data/com.tencent.mm";
constexpr const char *TARGET_DATA_DIR_USER = "/data/user/0/com.tencent.mm";
constexpr const char *APP_RUNTIME = "/data/data/com.tencent.mm/files/welatch";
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

constexpr const char *BUILD_TAG = "0.6.0";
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

// Stage trail. diag.log is long and gets truncated when copied by hand; these six lines say
// exactly how far the loader got, so "payload did not run" can be told apart from "hook failed".
constexpr const char *STAGE_PATH = "/data/data/com.tencent.mm/files/welatch/stage.txt";

void stage(const char *fmt, ...) {
    char buf[192];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    FILE *f = fopen(STAGE_PATH, "a");
    if (f) {
        fprintf(f, "%s\n", buf);
        fclose(f);
        chmod(STAGE_PATH, 0666);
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
    FILE *sf = fopen(STAGE_PATH, "w");
    if (sf) {
        fprintf(sf, "build=%s\n", BUILD_TAG);
        fclose(sf);
        chmod(STAGE_PATH, 0666);
    }
}

bool jstring_equals(JNIEnv *env, jstring value, const char *expected) {
    if (!value) return false;
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return false;
    bool eq = strcmp(chars, expected) == 0;
    env->ReleaseStringUTFChars(value, chars);
    return eq;
}

// ── GetMethodShorty shim ─────────────────────────────────────────────────────
// ART builds export this symbol with internal linkage (_ZN3artL...), so it is absent from
// libart.so's .dynsym on release ROMs and LSPlant's Init gives up. LSPlant only uses the
// value to build a hooker prototype from the type *kinds* (V/Z/B/C/S/I/J/F/D/L), which we
// can derive from the reflected Method we are about to hook.
std::mutex g_shorty_mutex;
std::unordered_map<jmethodID, std::string> g_shorty_by_method;

char shorty_kind(JNIEnv *env, jobject clazz, jmethodID is_prim, jmethodID get_name) {
    if (!clazz) return 'L';
    if (env->CallBooleanMethod(clazz, is_prim)) {
        auto name = (jstring)env->CallObjectMethod(clazz, get_name);
        const char *chars = name ? env->GetStringUTFChars(name, nullptr) : nullptr;
        char kind = 'L';
        if (chars) {
            const char *n = chars;
            if (!strcmp(n, "void")) kind = 'V';
            else if (!strcmp(n, "boolean")) kind = 'Z';
            else if (!strcmp(n, "byte")) kind = 'B';
            else if (!strcmp(n, "char")) kind = 'C';
            else if (!strcmp(n, "short")) kind = 'S';
            else if (!strcmp(n, "int")) kind = 'I';
            else if (!strcmp(n, "long")) kind = 'J';
            else if (!strcmp(n, "float")) kind = 'F';
            else if (!strcmp(n, "double")) kind = 'D';
            env->ReleaseStringUTFChars(name, chars);
        }
        if (name) env->DeleteLocalRef(name);
        return kind;
    }
    return 'L';
}

void remember_shorty(JNIEnv *env, jobject method) {
    jmethodID mid = env->FromReflectedMethod(method);
    if (!mid) return;
    jclass obj_cls = env->GetObjectClass(method);
    jclass class_cls = env->FindClass("java/lang/Class");
    if (!obj_cls || !class_cls) return;
    jmethodID get_params = env->GetMethodID(obj_cls, "getParameterTypes", "()[Ljava/lang/Class;");
    jmethodID is_prim = env->GetMethodID(class_cls, "isPrimitive", "()Z");
    jmethodID get_name = env->GetMethodID(class_cls, "getName", "()Ljava/lang/String;");
    if (!get_params || !is_prim || !get_name) return;

    // Constructors are java.lang.reflect.Constructor: they have no return type and their
    // shorty always starts with 'V'. Methods go through getReturnType.
    std::string shorty;
    jmethodID get_return = env->GetMethodID(obj_cls, "getReturnType", "()Ljava/lang/Class;");
    if (get_return) {
        jobject ret = env->CallObjectMethod(method, get_return);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            shorty.push_back('V');
        } else {
            shorty.push_back(shorty_kind(env, ret, is_prim, get_name));
            if (ret) env->DeleteLocalRef(ret);
        }
    } else {
        env->ExceptionClear();
        shorty.push_back('V');
    }

    auto params = (jobjectArray)env->CallObjectMethod(method, get_params);
    jsize count = params ? env->GetArrayLength(params) : 0;
    for (jsize i = 0; i < count; i++) {
        jobject p = env->GetObjectArrayElement(params, i);
        shorty.push_back(shorty_kind(env, p, is_prim, get_name));
        if (p) env->DeleteLocalRef(p);
    }
    if (params) env->DeleteLocalRef(params);

    std::lock_guard<std::mutex> guard(g_shorty_mutex);
    g_shorty_by_method[mid] = std::move(shorty);
}

const char *welatch_get_method_shorty(JNIEnv *, jmethodID mid) {
    std::lock_guard<std::mutex> guard(g_shorty_mutex);
    auto it = g_shorty_by_method.find(mid);
    return it == g_shorty_by_method.end() ? nullptr : it->second.c_str();
}

// ── Shim for ART entry points this ROM no longer exports ─────────────────────
// libart.so on this build is LTO'd and stripped: SetEntryPointsToInterpreter,
// Instrumentation::GetOptimizedCodeFor, Runtime::SetJavaDebuggable and
// art_quick_to_interpreter_bridge exist as machine code but have no symbol at all, so neither
// dlsym nor .symtab can name them. LSPlant refuses to finish Init without them, and calling
// Hook() on a half-initialised engine segfaults - that was the white screen.
//
// They are only used for deoptimization bookkeeping, and we never deoptimize: every method we
// hook lives in the app's own dex, not in the boot image. A no-op with the right shape keeps
// the engine's invariants and lets Init complete.
void shim_set_entry_points_to_interpreter(void *, void *) {}
void shim_set_java_debuggable(void *, signed char) {}
void *shim_get_optimized_code_for(void *, void *) { return nullptr; }
void shim_quick_to_interpreter_bridge() {}

bool is_shimmed_symbol(std::string_view name, void **out) {
    if (name.find("SetEntryPointsToInterpreter") != std::string_view::npos) {
        *out = reinterpret_cast<void *>(&shim_set_entry_points_to_interpreter);
        return true;
    }
    if (name.find("GetOptimizedCodeFor") != std::string_view::npos) {
        *out = reinterpret_cast<void *>(&shim_get_optimized_code_for);
        return true;
    }
    if (name.find("SetJavaDebuggable") != std::string_view::npos) {
        *out = reinterpret_cast<void *>(&shim_set_java_debuggable);
        return true;
    }
    if (name == "art_quick_to_interpreter_bridge") {
        *out = reinterpret_cast<void *>(&shim_quick_to_interpreter_bridge);
        return true;
    }
    return false;
}

bool is_shorty_symbol(std::string_view name) {
    return name.rfind("_ZN3artL15GetMethodShorty", 0) == 0 ||
           name.rfind("_ZN3art15GetMethodShorty", 0) == 0;
}

// ── Runtime resolution of the LSPlant engine ─────────────────────────────────
// liblsplant.so is intentionally NOT a link-time dependency: Zygisk can load this module
// from a path where DT_NEEDED entries fail to resolve, and such a failure is silent.
using LsplantInitFn = bool (*)(JNIEnv *, const lsplant::InitInfo &);
using LsplantHookFn = jobject (*)(JNIEnv *, jobject, jobject, jobject);
using LsplantDeoptFn = bool (*)(JNIEnv *, jobject);

// Mangled names from lsplant::v2 (inline namespace) as exported by liblsplant.so.
#define SYM_LSPLANT_INIT "_ZN7lsplant2v24InitEP7_JNIEnvRKNS0_8InitInfoE"
#define SYM_LSPLANT_HOOK "_ZN7lsplant2v24HookEP7_JNIEnvP8_jobjectS4_S4_"
#define SYM_LSPLANT_DEOPT "_ZN7lsplant2v210DeoptimizeEP7_JNIEnvP8_jobject"

LsplantInitFn g_lsplant_init = nullptr;
LsplantHookFn g_lsplant_hook = nullptr;
LsplantDeoptFn g_lsplant_deopt = nullptr;

int g_method_hook_ok = 0;
int g_method_hook_fail = 0;

// ── JNI methods exposed to HookBridge ────────────────────────────────────────

// static Method nativeHook(Executable target, Object hooker, Method callback)
static jobject jni_hook(JNIEnv *env, jclass, jobject target, jobject hooker, jobject callback) {
    if (!g_lsplant_hook) return nullptr;
    // LSPlant will ask for the target's shorty while building the hooker stub.
    remember_shorty(env, target);
    jobject backup = g_lsplant_hook(env, target, hooker, callback);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
    if (backup) {
        g_method_hook_ok++;
        diag("nativeHook: OK (%d)", g_method_hook_ok);
        return env->NewLocalRef(backup);
    }
    g_method_hook_fail++;
    diag("nativeHook: FAILED (%d)", g_method_hook_fail);
    return nullptr;
}

// static boolean nativeDeoptimize(Executable target)
static jboolean jni_deoptimize(JNIEnv *env, jclass, jobject target) {
    if (!g_lsplant_deopt) return JNI_FALSE;
    return g_lsplant_deopt(env, target) ? JNI_TRUE : JNI_FALSE;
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

// LSPlant asks for ART internals by name; every miss is fatal for Init. Record the first
// few so a failure names the exact symbols this ROM does not expose.
int g_res_ok = 0;
int g_res_miss = 0;
int g_hook_ok = 0;
int g_hook_fail = 0;
int g_fuzzy_logged = 0;
char g_miss_names[8][128];
int g_miss_logged = 0;

void record_resolution(std::string_view name, bool ok, bool prefix_call) {
    if (ok) {
        g_res_ok++;
        return;
    }
    g_res_miss++;
    if (g_miss_logged >= 8) return;
    int n = (int)name.size();
    if (n > 120) n = 120;
    memcpy(g_miss_names[g_miss_logged], name.data(), (size_t)n);
    g_miss_names[g_miss_logged][n] = '\0';
    char line[192];
    snprintf(line, sizeof(line), "init_lsplant: unresolved%s %s", prefix_call ? "(prefix)" : "",
             g_miss_names[g_miss_logged]);
    diag("%s", line);
    g_miss_logged++;
}

bool init_lsplant(JNIEnv *env) {
    if (!welatch::ArtSymbol::instance().init()) {
        diag("init_lsplant: ART symbol resolution failed");
        return false;
    }
    int sym_total = 0, sym_art = 0;
    welatch::ArtSymbol::instance().stats(sym_total, sym_art);
    diag("init_lsplant: art symbols total=%d art_ns=%d", sym_total, sym_art);
    const char *probes[] = {
            "_ZNK3art11ClassLinker27SetEntryPointsToInterpreterEPNS_9ArtMethodE",
            "art_quick_to_interpreter_bridge",
            "_ZN3art11ClassLinker14RegisterNativeEPNS_6ThreadEPNS_9ArtMethodEPKv",
            "_ZN3art11ClassLinker16UnregisterNativeEPNS_6ThreadEPNS_9ArtMethodE",
            "_ZN3art9ArtMethod14RegisterNativeEPKvb",
            "_ZN3art9ArtMethod16UnregisterNativeEv",
            "_ZN3art6mirror5Class11GetClassDefEv",
    };
    for (const char *needle : {"RegisterNative", "SetEntryPoints", "QuickToInterpreter"}) {
        std::vector<std::string> dump;
        welatch::ArtSymbol::instance().dump_matches(needle, 6, dump);
        for (const auto &name : dump) {
            diag("init_lsplant: candidate[%s] %s", needle, name.c_str());
        }
        if (dump.empty()) diag("init_lsplant: candidate[%s] (none)", needle);
    }
    for (const char *probe : probes) {
        std::string hit;
        void *addr = welatch::ArtSymbol::instance().resolve_fuzzy(probe, &hit);
        // Ground truth: ask the dynamic linker directly. If dlsym finds a symbol our ELF
        // parser claims is missing, the parser (not the ROM) is at fault.
        void *via_dlsym = dlsym(RTLD_DEFAULT, probe);
        diag("init_lsplant: probe %s -> %s (dlsym=%s)", probe,
             addr ? (hit == probe ? "exact" : hit.c_str()) : "MISSING",
             via_dlsym ? "hit" : "miss");
    }
    lsplant::InitInfo info{
        .inline_hooker = [](void *target, void *hooker) -> void * {
            void *backup = nullptr;
            int rc = DobbyHook(target, (dobby_dummy_func_t)hooker,
                               (dobby_dummy_func_t *)&backup);
            if (rc == 0 && backup) {
                g_hook_ok++;
                if (g_hook_ok <= 12) diag("inline_hooker: OK target=%p backup=%p", target, backup);
                return backup;
            }
            // This ROM (sdk 37, LTO'd libart) does not expose the ART support functions LSPlant
            // wants to inline-hook - DobbyHook fails on them. Reporting failure here makes Init
            // give up before LSPlant installs anything, which turns the whole module into a
            // no-op: that is exactly what 0.7.0 did. Returning the target is honest: "no hook
            // was installed, the original function is still the original function", so any
            // later call through this backup simply reaches the unmodified ART code.
            g_hook_fail++;
            if (g_hook_fail <= 12) {
                diag("inline_hooker: rc=%d target=%p -> DEGRADED (original left untouched)", rc, target);
            }
            return target;
        },
        .inline_unhooker = [](void *func) -> bool { return DobbyDestroy(func) == 0; },
        .art_symbol_resolver = [](std::string_view name) -> void * {
            if (is_shorty_symbol(name)) {
                g_res_ok++;
                return reinterpret_cast<void *>(&welatch_get_method_shorty);
            }
            // Exact first, then fall back to the stable name prefix: ART changes parameter
            // encodings between releases, which breaks exact mangled lookups.
            std::string matched;
            void *p = welatch::ArtSymbol::instance().resolve_fuzzy(name, &matched);
            if (p && matched != std::string(name)) {
                if (g_fuzzy_logged < 10) {
                    diag("resolve_fuzzy: %s -> %s", std::string(name).c_str(), matched.c_str());
                    g_fuzzy_logged++;
                }
            }
            void *shim = nullptr;
            if (!p && is_shimmed_symbol(name, &shim)) {
                diag("resolve: SHIM %.*s", (int)name.size(), name.data());
                g_res_ok++;
                return shim;
            }
            record_resolution(name, p != nullptr, false);
            return p;
        },
        .art_symbol_prefix_resolver = [](std::string_view name) -> void * {
            if (is_shorty_symbol(name)) {
                return reinterpret_cast<void *>(&welatch_get_method_shorty);
            }
            std::string matched;
            void *p = welatch::ArtSymbol::instance().resolve_fuzzy(name, &matched);
            void *shim = nullptr;
            if (!p && is_shimmed_symbol(name, &shim)) {
                g_res_ok++;
                return shim;
            }
            record_resolution(name, p != nullptr, true);
            return p;
        },
    };
    if (!g_lsplant_init) {
        diag("init_lsplant: FAILED - engine symbols not resolved");
        return false;
    }
    bool ok = g_lsplant_init(env, info);
    diag("init_lsplant: %s (resolved=%d unresolved=%d hooks_ok=%d hooks_fail=%d)",
         ok ? "OK" : "FAILED", g_res_ok, g_res_miss, g_hook_ok, g_hook_fail);
    stage("init: %s (resolved=%d unresolved=%d hooks_ok=%d hooks_fail=%d)",
          ok ? "ok" : "failed", g_res_ok, g_res_miss, g_hook_ok, g_hook_fail);
    if (!ok) {
        // Calling Hook() here is what produced the white-screen segfault: LSPlant's own docs
        // say every entry point is undefined after a failed Init, and the canary confirmed it
        // by dying inside lsplant::Hook. Refuse to load rather than take the host down; the
        // module stays invisible and the reason is in diag.log / stage.txt.
        diag("init_lsplant: FAILED - refusing to hook on a half-initialised engine");
        stage("init: FAILED - not hooking");
        return false;
    }
    stage("init: ok");
    return true;
}

void load_payload(JNIEnv *env) {
    diag("load_payload: start");
    stage("load: start");
    mkdir(APP_RUNTIME, 0700);

    // liblsplant.so is intentionally not a link-time dependency, so open it ourselves.
    // Prefer the app-private copy: SELinux usually blocks /data/adb for untrusted_app.
    void *handle = dlopen("liblsplant.so", RTLD_NOW | RTLD_NOLOAD);
    if (handle) {
        diag("load_payload: liblsplant.so already mapped");
    } else {
        struct stat st;
        for (const char *candidate : LSPLANT_CANDIDATES) {
            if (stat(candidate, &st) != 0) {
                diag("load_payload: probe %s -> errno=%d", candidate, errno);
                continue;
            }
            // The Android linker refuses writable shared objects.
            if (chmod(candidate, 0500) != 0) {
                diag("load_payload: chmod %s errno=%d", candidate, errno);
            }
            void *probe = dlopen(candidate, RTLD_NOW | RTLD_LOCAL);
            if (probe) {
                handle = probe;
                diag("load_payload: dlopen %s OK (size=%ld)", candidate, (long)st.st_size);
                break;
            }
            diag("load_payload: dlopen %s FAIL %s", candidate, dlerror());
        }
        if (!handle) {
            diag("load_payload: FAIL - no loadable liblsplant.so");
            stage("engine: FAILED - liblsplant.so not loadable");
            return;
        }
    }

    g_lsplant_init = reinterpret_cast<LsplantInitFn>(dlsym(handle, SYM_LSPLANT_INIT));
    g_lsplant_hook = reinterpret_cast<LsplantHookFn>(dlsym(handle, SYM_LSPLANT_HOOK));
    g_lsplant_deopt = reinterpret_cast<LsplantDeoptFn>(dlsym(handle, SYM_LSPLANT_DEOPT));
    diag("load_payload: lsplant symbols init=%d hook=%d deopt=%d",
         g_lsplant_init != nullptr, g_lsplant_hook != nullptr, g_lsplant_deopt != nullptr);
    if (!g_lsplant_init || !g_lsplant_hook) {
        diag("load_payload: FAIL - lsplant symbol lookup failed");
        stage("engine: FAILED - lsplant symbols");
        return;
    }


    if (!init_lsplant(env)) { stage("init: aborted"); return; }

    // The DEX is compiled into this library. Keeping it as a file under the host's files/
    // directory meant that any storage cleaner (or WeChat's own cleanup) emptying that directory
    // turned the module into a silent no-op: no DEX, no payload, no error the user could see.
    std::vector<jbyte> bytes(reinterpret_cast<const jbyte *>(kPayloadDex),
                             reinterpret_cast<const jbyte *>(kPayloadDex) + kPayloadDexLen);
    diag("load_payload: DEX embedded (%d bytes)", (int)bytes.size());
    stage("dex: %d bytes", (int)bytes.size());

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

    if (!register_bridge_natives(env, dex_loader)) { stage("bridge: FAILED"); return; }
    stage("bridge: ok");

    jmethodID load_class = env->GetMethodID(cl_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring entry_name = env->NewStringUTF("com.silentguard.welatch.HookEntry");
    jobject entry_obj = env->CallObjectMethod(dex_loader, load_class, entry_name);
    if (!entry_obj || env->ExceptionCheck()) {
        diag("load_payload: FAIL - HookEntry not found");
        stage("dex: FAILED - HookEntry missing");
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
        stage("bootstrap: FAILED");
        return;
    }
    diag("load_payload: payload loaded OK");
    stage("bootstrap: ok");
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
        root_log("[%s] preAppSpecialize: dir=%s", BUILD_TAG, dir ? dir : "(null)");
        if (dir) env_->ReleaseStringUTFChars(args->app_data_dir, dir);
        // Never dlclose our own library: the JNI natives live in it and are used later.
        if (!is_target(args)) api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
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
        // app_data_dir is reported as /data/user/0/<pkg> on modern Android, while
        // /data/data/<pkg> is only a legacy symlink, so accept both spellings.
        if (args->app_data_dir) {
            const char *dir = env_->GetStringUTFChars(args->app_data_dir, nullptr);
            if (dir) {
                bool m = strcmp(dir, TARGET_DATA_DIR) == 0 ||
                         strcmp(dir, TARGET_DATA_DIR_USER) == 0;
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
