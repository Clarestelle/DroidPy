#include <jni.h>
#include <dlfcn.h>
#include <sys/stat.h>
#include <limits.h>
#include <unistd.h>
#include <dirent.h>

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <cstdlib>
#include <mutex>
#include <string>
#include <vector>

namespace {
std::mutex g_mutex;
void* g_python_handle = nullptr;
std::vector<void*> g_python_external_handles;
std::vector<std::string> g_python_external_paths;
std::string g_loaded_path;
std::string g_loaded_prefix;
std::string g_python_version;
bool g_python_initialized = false;
std::atomic<bool> g_execution_active{false};
std::atomic<bool> g_pause_requested{false};
std::atomic<bool> g_pause_trace_installed{false};
std::mutex g_pause_mutex;
std::condition_variable g_pause_cv;

using PyGetVersionFn = const char* (*)();
using PyInitializeFn = void (*)();
using PyIsInitializedFn = int (*)();
using PyRunSimpleStringFlagsFn = int (*)(const char*, void*);
using PyFinalizeExFn = int (*)();
using PyEvalSaveThreadFn = void* (*)();
using PyGILStateEnsureFn = int (*)();
using PyGILStateReleaseFn = void (*)(int);
using PyErrSetInterruptFn = void (*)();
using PyTraceCallback = int (*)(void*, void*, int, void*);
using PyEvalSetTraceFn = void (*)(PyTraceCallback, void*);
using PyAddPendingCallFn = int (*)(int (*)(void*), void*);

PyGetVersionFn g_get_version = nullptr;
PyInitializeFn g_initialize = nullptr;
PyIsInitializedFn g_is_initialized = nullptr;
PyRunSimpleStringFlagsFn g_run_string = nullptr;
PyFinalizeExFn g_finalize = nullptr;
PyEvalSaveThreadFn g_save_thread = nullptr;
PyGILStateEnsureFn g_gil_ensure = nullptr;
PyGILStateReleaseFn g_gil_release = nullptr;
PyErrSetInterruptFn g_set_interrupt = nullptr;
PyEvalSetTraceFn g_eval_set_trace = nullptr;
PyAddPendingCallFn g_add_pending_call = nullptr;

int pauseAtNextLine(void*, void*, int event, void*) {
    // CPython's PyTrace_LINE event value is stable across the supported 3.14/3.15 runtimes.
    if (event != 2) return 0;
    std::unique_lock<std::mutex> lock(g_pause_mutex);
    g_pause_cv.wait(lock, [] {
        return !g_pause_requested.load(std::memory_order_acquire);
    });
    if (g_eval_set_trace != nullptr) g_eval_set_trace(nullptr, nullptr);
    g_pause_trace_installed.store(false, std::memory_order_release);
    return 0;
}

int installPauseTrace(void*) {
    if (g_pause_requested.load(std::memory_order_acquire) && g_eval_set_trace != nullptr) {
        g_eval_set_trace(pauseAtNextLine, nullptr);
        g_pause_trace_installed.store(true, std::memory_order_release);
    }
    return 0;
}

void throwIllegalState(JNIEnv* env, const std::string& message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type != nullptr) env->ThrowNew(type, message.c_str());
}

bool isWithin(const std::string& root, const std::string& path) {
    return path.size() > root.size() &&
           path.compare(0, root.size(), root) == 0 &&
           path[root.size()] == '/';
}

bool isPythonExternalLibraryName(const std::string& name) {
    static const std::string prefix = "lib";
    static const std::string suffix = "_python.so";
    return name.size() > prefix.size() + suffix.size() &&
           name.compare(0, prefix.size(), prefix) == 0 &&
           name.compare(name.size() - suffix.size(), suffix.size(), suffix) == 0;
}

bool loadPythonExternalLibraries(
        const std::string& runtimePrefix,
        std::vector<void*>* handles,
        std::vector<std::string>* loadedPaths,
        std::string* failure) {
    const std::string libraryDirectory = runtimePrefix + "/lib";
    DIR* directory = opendir(libraryDirectory.c_str());
    if (directory == nullptr) {
        *failure = "Cannot open official CPython library directory: " + libraryDirectory;
        return false;
    }

    std::vector<std::string> candidates;
    while (dirent* entry = readdir(directory)) {
        const std::string name(entry->d_name);
        if (!isPythonExternalLibraryName(name)) continue;
        const std::string suppliedPath = libraryDirectory + "/" + name;
        char canonicalPath[PATH_MAX] = {};
        if (realpath(suppliedPath.c_str(), canonicalPath) == nullptr) {
            closedir(directory);
            *failure = "Cannot resolve official CPython external library: " + suppliedPath;
            return false;
        }
        const std::string resolvedPath(canonicalPath);
        if (!isWithin(libraryDirectory, resolvedPath)) {
            closedir(directory);
            *failure = "Official CPython external library escapes its prefix: " + suppliedPath;
            return false;
        }
        struct stat info {};
        if (stat(resolvedPath.c_str(), &info) != 0 || !S_ISREG(info.st_mode)) {
            closedir(directory);
            *failure = "Official CPython external library is not a regular file: " + resolvedPath;
            return false;
        }
        candidates.push_back(resolvedPath);
    }
    closedir(directory);
    std::sort(candidates.begin(), candidates.end());
    candidates.erase(std::unique(candidates.begin(), candidates.end()), candidates.end());

    for (const std::string& path : candidates) {
        dlerror();
        void* handle = dlopen(path.c_str(), RTLD_NOW | RTLD_GLOBAL);
        if (handle == nullptr) {
            const char* error = dlerror();
            for (auto it = handles->rbegin(); it != handles->rend(); ++it) dlclose(*it);
            handles->clear();
            loadedPaths->clear();
            *failure = std::string("Android linker could not load official CPython external library ") +
                       path + ": " + (error == nullptr ? "unknown linker error" : error);
            return false;
        }
        handles->push_back(handle);
        loadedPaths->push_back(path);
    }
    return true;
}

void closePythonExternalLibraries(std::vector<void*>* handles) {
    for (auto it = handles->rbegin(); it != handles->rend(); ++it) dlclose(*it);
    handles->clear();
    g_python_external_paths.clear();
}

struct SavedEnvironmentValue {
    explicit SavedEnvironmentValue(const char* key)
        : name(key), existed(std::getenv(key) != nullptr),
          value(existed ? std::getenv(key) : "") {}
    ~SavedEnvironmentValue() {
        if (existed) setenv(name.c_str(), value.c_str(), 1);
        else unsetenv(name.c_str());
    }
    std::string name;
    bool existed;
    std::string value;
};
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
        std::string externalLoadFailure;
        if (!loadPythonExternalLibraries(
                prefix,
                &g_python_external_handles,
                &g_python_external_paths,
                &externalLoadFailure)) {
            closePythonExternalLibraries(&g_python_external_handles);
            throwIllegalState(env, externalLoadFailure);
            return nullptr;
        }

        dlerror();
        g_python_handle = dlopen(resolvedLibrary.c_str(), RTLD_NOW | RTLD_GLOBAL);
        if (g_python_handle == nullptr) {
            const char* error = dlerror();
            closePythonExternalLibraries(&g_python_external_handles);
            throwIllegalState(
                env,
                std::string("Android linker could not load official CPython: ") +
                (error == nullptr ? "unknown linker error" : error)
            );
            return nullptr;
        }
        g_loaded_path = resolvedLibrary;
        g_loaded_prefix = prefix;
    }

    g_get_version = reinterpret_cast<PyGetVersionFn>(dlsym(g_python_handle, "Py_GetVersion"));
    g_initialize = reinterpret_cast<PyInitializeFn>(dlsym(g_python_handle, "Py_Initialize"));
    g_is_initialized = reinterpret_cast<PyIsInitializedFn>(dlsym(g_python_handle, "Py_IsInitialized"));
    g_run_string = reinterpret_cast<PyRunSimpleStringFlagsFn>(
        dlsym(g_python_handle, "PyRun_SimpleStringFlags")
    );
    g_finalize = reinterpret_cast<PyFinalizeExFn>(dlsym(g_python_handle, "Py_FinalizeEx"));
    g_save_thread = reinterpret_cast<PyEvalSaveThreadFn>(dlsym(g_python_handle, "PyEval_SaveThread"));
    g_gil_ensure = reinterpret_cast<PyGILStateEnsureFn>(dlsym(g_python_handle, "PyGILState_Ensure"));
    g_gil_release = reinterpret_cast<PyGILStateReleaseFn>(dlsym(g_python_handle, "PyGILState_Release"));
    g_set_interrupt = reinterpret_cast<PyErrSetInterruptFn>(dlsym(g_python_handle, "PyErr_SetInterrupt"));
    g_eval_set_trace = reinterpret_cast<PyEvalSetTraceFn>(dlsym(g_python_handle, "PyEval_SetTrace"));
    g_add_pending_call = reinterpret_cast<PyAddPendingCallFn>(dlsym(g_python_handle, "Py_AddPendingCall"));

    if (g_get_version == nullptr || g_initialize == nullptr || g_is_initialized == nullptr ||
        g_run_string == nullptr || g_finalize == nullptr || g_save_thread == nullptr ||
        g_gil_ensure == nullptr || g_gil_release == nullptr || g_set_interrupt == nullptr ||
        g_eval_set_trace == nullptr || g_add_pending_call == nullptr) {
        throwIllegalState(env, "Official CPython is missing required embedding or GIL symbols");
        return nullptr;
    }

    const char* actualVersion = g_get_version();
    if (actualVersion == nullptr ||
        std::string(actualVersion).compare(0, expectedVersion.size(), expectedVersion) != 0) {
        throwIllegalState(env, "Loaded libpython version does not match the selected runtime slot");
        return nullptr;
    }
    g_python_version = actualVersion;
    return env->NewStringUTF(actualVersion);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_droidpy_next_runtime_OfficialPythonRuntimeNative_initialize(
        JNIEnv* env, jclass, jstring runtimePrefixValue) {
    if (runtimePrefixValue == nullptr) {
        throwIllegalState(env, "Official CPython runtime prefix is required");
        return nullptr;
    }
    const char* prefixChars = env->GetStringUTFChars(runtimePrefixValue, nullptr);
    if (prefixChars == nullptr) return nullptr;
    const std::string suppliedPrefix(prefixChars);
    env->ReleaseStringUTFChars(runtimePrefixValue, prefixChars);

    char canonicalPrefix[PATH_MAX] = {};
    if (realpath(suppliedPrefix.c_str(), canonicalPrefix) == nullptr) {
        throwIllegalState(env, "Official CPython runtime prefix cannot be resolved");
        return nullptr;
    }

    std::lock_guard<std::mutex> guard(g_mutex);
    if (g_python_handle == nullptr || g_loaded_prefix != canonicalPrefix) {
        throwIllegalState(env, "Load and verify this exact CPython runtime before initialization");
        return nullptr;
    }
    if (g_python_initialized || g_is_initialized()) {
        g_python_initialized = true;
        return env->NewStringUTF(g_python_version.c_str());
    }

    // CPython reads PYTHONHOME during initialization. Restore the app process
    // environment immediately afterward so Termux child processes are unaffected.
    SavedEnvironmentValue oldHome("PYTHONHOME");
    SavedEnvironmentValue oldPath("PYTHONPATH");
    SavedEnvironmentValue oldNoUserSite("PYTHONNOUSERSITE");
    if (setenv("PYTHONHOME", g_loaded_prefix.c_str(), 1) != 0 ||
        unsetenv("PYTHONPATH") != 0 ||
        setenv("PYTHONNOUSERSITE", "1", 1) != 0) {
        throwIllegalState(env, "Cannot prepare an isolated environment for CPython initialization");
        return nullptr;
    }

    g_initialize();
    if (!g_is_initialized()) {
        throwIllegalState(env, "Official CPython did not complete initialization");
        return nullptr;
    }

    // The initializing JNI thread must release the GIL. Every later call acquires
    // it explicitly, allowing execution from DroidPy's worker threads.
    if (g_save_thread() == nullptr) {
        throwIllegalState(env, "Official CPython could not release its initialization thread state");
        return nullptr;
    }
    g_python_initialized = true;
    return env->NewStringUTF(g_python_version.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_org_droidpy_next_runtime_OfficialPythonRuntimeNative_runSimpleString(
        JNIEnv* env, jclass, jstring codeValue) {
    if (codeValue == nullptr) {
        throwIllegalState(env, "Python source code is required");
        return -1;
    }
    const char* code = env->GetStringUTFChars(codeValue, nullptr);
    if (code == nullptr) return -1;

    PyRunSimpleStringFlagsFn runString = nullptr;
    PyGILStateEnsureFn gilEnsure = nullptr;
    PyGILStateReleaseFn gilRelease = nullptr;
    PyEvalSetTraceFn setTrace = nullptr;
    {
        std::lock_guard<std::mutex> guard(g_mutex);
        if (!g_python_initialized || g_run_string == nullptr ||
            g_gil_ensure == nullptr || g_gil_release == nullptr ||
            g_eval_set_trace == nullptr) {
            env->ReleaseStringUTFChars(codeValue, code);
            throwIllegalState(env, "Official CPython has not been initialized");
            return -1;
        }
        runString = g_run_string;
        gilEnsure = g_gil_ensure;
        gilRelease = g_gil_release;
        setTrace = g_eval_set_trace;
        g_pause_requested.store(false, std::memory_order_release);
        g_pause_trace_installed.store(false, std::memory_order_release);
        g_execution_active.store(true, std::memory_order_release);
    }

    const int gilState = gilEnsure();
    const int result = runString(code, nullptr);
    // Remove only DroidPy's temporary trace hook; ordinary Python tracing remains untouched.
    if (g_pause_trace_installed.exchange(false, std::memory_order_acq_rel)) {
        setTrace(nullptr, nullptr);
    }
    gilRelease(gilState);
    g_pause_requested.store(false, std::memory_order_release);
    g_execution_active.store(false, std::memory_order_release);
    g_pause_cv.notify_all();
    env->ReleaseStringUTFChars(codeValue, code);
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_droidpy_next_runtime_OfficialPythonRuntimeNative_setExecutionPaused(
        JNIEnv*, jclass, jboolean paused) {
    PyAddPendingCallFn addPendingCall = nullptr;
    {
        std::lock_guard<std::mutex> guard(g_mutex);
        if (!g_python_initialized || !g_execution_active.load(std::memory_order_acquire)) {
            return JNI_FALSE;
        }
        addPendingCall = g_add_pending_call;
    }

    if (paused == JNI_TRUE) {
        bool expected = false;
        if (!g_pause_requested.compare_exchange_strong(
                expected, true, std::memory_order_acq_rel, std::memory_order_acquire)) {
            return JNI_TRUE;
        }
        if (addPendingCall == nullptr || addPendingCall(installPauseTrace, nullptr) != 0) {
            g_pause_requested.store(false, std::memory_order_release);
            g_pause_cv.notify_all();
            return JNI_FALSE;
        }
        return JNI_TRUE;
    }

    g_pause_requested.store(false, std::memory_order_release);
    g_pause_cv.notify_all();
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_droidpy_next_runtime_OfficialPythonRuntimeNative_requestInterrupt(
        JNIEnv* env, jclass) {
    PyErrSetInterruptFn setInterrupt = nullptr;
    {
        std::lock_guard<std::mutex> guard(g_mutex);
        if (!g_python_initialized || g_set_interrupt == nullptr) {
            throwIllegalState(env, "Official CPython has not been initialized");
            return;
        }
        setInterrupt = g_set_interrupt;
    }
    // A Stop request must also release a paused interpreter before delivering KeyboardInterrupt.
    g_pause_requested.store(false, std::memory_order_release);
    g_pause_cv.notify_all();
    // PyErr_SetInterrupt is specifically designed to be called from a signal
    // handler or another thread; CPython raises KeyboardInterrupt at its next
    // bytecode evaluation opportunity.
    setInterrupt();
}
