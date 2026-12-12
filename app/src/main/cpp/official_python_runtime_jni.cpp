#include <jni.h>
#include <dlfcn.h>
#include <sys/stat.h>
#include <limits.h>
#include <unistd.h>

#include <mutex>
#include <string>

namespace {
std::mutex g_mutex;
void* g_python_handle = nullptr;
std::string g_loaded_path;

using PyGetVersionFn = const char* (*)();
using PyInitializeFn = void (*)();
using PyIsInitializedFn = int (*)();
using PyRunSimpleStringFlagsFn = int (*)(const char*, void*);
using PyFinalizeExFn = int (*)();

void throwIllegalState(JNIEnv* env, const std::string& message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type != nullptr) env->ThrowNew(type, message.c_str());
}

bool isWithin(const std::string& root, const std::string& path) {
    return path.size() > root.size() &&
           path.compare(0, root.size(), root) == 0 &&
           path[root.size()] == '/';
}
}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_org_droidpy_next_runtime_OfficialPythonRuntimeNative_loadLibrary(
        JNIEnv* env, jclass, jstring runtimePrefixValue, jstring expectedVersionValue) {
    if (runtimePrefixValue == nullptr || expectedVersionValue == nullptr) {
        throwIllegalState(env, "Official CPython runtime path and version are required");
        return nullptr;
    }

    const char* prefixChars = env->GetStringUTFChars(runtimePrefixValue, nullptr);
    const char* versionChars = env->GetStringUTFChars(expectedVersionValue, nullptr);
    if (prefixChars == nullptr || versionChars == nullptr) {
        if (prefixChars != nullptr) env->ReleaseStringUTFChars(runtimePrefixValue, prefixChars);
        if (versionChars != nullptr) env->ReleaseStringUTFChars(expectedVersionValue, versionChars);
        return nullptr;
    }

    const std::string suppliedPrefix(prefixChars);
    const std::string expectedVersion(versionChars);
    env->ReleaseStringUTFChars(runtimePrefixValue, prefixChars);
    env->ReleaseStringUTFChars(expectedVersionValue, versionChars);

    if (expectedVersion != "3.14" && expectedVersion != "3.15") {
        throwIllegalState(env, "Unsupported official CPython minor version: " + expectedVersion);
        return nullptr;
    }

    char canonicalPrefix[PATH_MAX] = {};
    if (realpath(suppliedPrefix.c_str(), canonicalPrefix) == nullptr) {
        throwIllegalState(env, "Official CPython prefix cannot be resolved");
        return nullptr;
    }

    const std::string prefix(canonicalPrefix);
    const std::string libraryPath = prefix + "/lib/libpython" + expectedVersion + ".so";
    char canonicalLibrary[PATH_MAX] = {};
    if (realpath(libraryPath.c_str(), canonicalLibrary) == nullptr) {
        throwIllegalState(env, "Official CPython shared library is missing: " + libraryPath);
        return nullptr;
    }

    const std::string resolvedLibrary(canonicalLibrary);
    if (!isWithin(prefix, resolvedLibrary)) {
        throwIllegalState(env, "Official CPython library resolves outside its runtime prefix");
        return nullptr;
    }

    struct stat info {};
    if (stat(resolvedLibrary.c_str(), &info) != 0 || !S_ISREG(info.st_mode)) {
        throwIllegalState(env, "Official CPython shared library is not a regular file");
        return nullptr;
    }

    std::lock_guard<std::mutex> guard(g_mutex);
    if (g_python_handle != nullptr) {
        if (g_loaded_path != resolvedLibrary) {
            throwIllegalState(
                env,
                "A different CPython runtime is already loaded in this Android process; "
                "restart DroidPy before switching runtime slots"
            );
            return nullptr;
        }
    } else {
        dlerror();
        g_python_handle = dlopen(resolvedLibrary.c_str(), RTLD_NOW | RTLD_GLOBAL);
        if (g_python_handle == nullptr) {
            const char* error = dlerror();
            throwIllegalState(
                env,
                std::string("Android linker could not load official CPython: ") +
                (error == nullptr ? "unknown linker error" : error)
            );
            return nullptr;
        }
        g_loaded_path = resolvedLibrary;
    }

    auto getVersion = reinterpret_cast<PyGetVersionFn>(dlsym(g_python_handle, "Py_GetVersion"));
    auto initialize = reinterpret_cast<PyInitializeFn>(dlsym(g_python_handle, "Py_Initialize"));
    auto isInitialized = reinterpret_cast<PyIsInitializedFn>(dlsym(g_python_handle, "Py_IsInitialized"));
    auto runString = reinterpret_cast<PyRunSimpleStringFlagsFn>(
        dlsym(g_python_handle, "PyRun_SimpleStringFlags")
    );
    auto finalize = reinterpret_cast<PyFinalizeExFn>(dlsym(g_python_handle, "Py_FinalizeEx"));

    if (getVersion == nullptr || initialize == nullptr || isInitialized == nullptr ||
        runString == nullptr || finalize == nullptr) {
        const char* error = dlerror();
        throwIllegalState(
            env,
            std::string("Official CPython is missing required embedding symbols") +
            (error == nullptr ? "" : std::string(": ") + error)
        );
        return nullptr;
    }

    const char* actualVersion = getVersion();
    if (actualVersion == nullptr ||
        std::string(actualVersion).compare(0, expectedVersion.size(), expectedVersion) != 0) {
        throwIllegalState(env, "Loaded libpython version does not match the selected runtime slot");
        return nullptr;
    }

    return env->NewStringUTF(actualVersion);
}
