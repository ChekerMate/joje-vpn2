/*
 * libjojetor.so — tiny JNI shim that runs Tor in-process.
 *
 * The Tor module is downloaded at runtime, so its libtor.so lives in
 * app-writable storage and can never be exec'd (W^X / SELinux, targetSdk
 * 29+). tor-android's libtor.so is a PIE shared object exporting
 * tor_main(), so we dlopen() it by absolute path and call tor_main()
 * on a dedicated thread instead. No Tor code is copied here.
 *
 * tor_main() is a one-shot main(): after it returns, Tor's global state
 * is spent and it must not be called again in this process. The host
 * app kills the :engine_tor process on stop.
 */
#include <dlfcn.h>
#include <jni.h>
#include <stddef.h>
#include <string.h>

typedef int (*tor_main_fn)(int argc, char *argv[]);

static char g_last_error[512] = "";

static void set_error(const char *msg) {
    if (msg == NULL) msg = "unknown dlopen/dlsym error";
    strncpy(g_last_error, msg, sizeof(g_last_error) - 1);
    g_last_error[sizeof(g_last_error) - 1] = '\0';
}

/* Blocking: returns tor_main()'s exit code, or -1 if libtor.so could
 * not be loaded / tor_main not found (see lastError()). */
JNIEXPORT jint JNICALL
Java_ir_joje_module_tor_TorNative_runTor(JNIEnv *env, jclass clazz,
                                         jstring lib_path,
                                         jstring torrc_path) {
    (void)clazz;
    const char *lib = (*env)->GetStringUTFChars(env, lib_path, NULL);
    const char *torrc = (*env)->GetStringUTFChars(env, torrc_path, NULL);
    if (lib == NULL || torrc == NULL) {
        set_error("out of memory converting paths");
        if (lib) (*env)->ReleaseStringUTFChars(env, lib_path, lib);
        if (torrc) (*env)->ReleaseStringUTFChars(env, torrc_path, torrc);
        return -1;
    }

    /* Copy paths: the JNI strings are released before tor_main runs. */
    char lib_copy[1024];
    char torrc_copy[1024];
    strncpy(lib_copy, lib, sizeof(lib_copy) - 1);
    lib_copy[sizeof(lib_copy) - 1] = '\0';
    strncpy(torrc_copy, torrc, sizeof(torrc_copy) - 1);
    torrc_copy[sizeof(torrc_copy) - 1] = '\0';
    (*env)->ReleaseStringUTFChars(env, lib_path, lib);
    (*env)->ReleaseStringUTFChars(env, torrc_path, torrc);

    dlerror(); /* clear */
    void *handle = dlopen(lib_copy, RTLD_NOW | RTLD_LOCAL);
    if (handle == NULL) {
        /* Fall back to the bare soname in case the host pre-loaded it
         * via System.loadLibrary() through the DexClassLoader path. */
        handle = dlopen("libtor.so", RTLD_NOW | RTLD_LOCAL);
    }
    if (handle == NULL) {
        set_error(dlerror());
        return -1;
    }
    dlerror();
    tor_main_fn tor_main = (tor_main_fn)dlsym(handle, "tor_main");
    if (tor_main == NULL) {
        set_error(dlerror());
        return -1;
    }

    char *argv[] = {(char *)"tor", (char *)"-f", torrc_copy, NULL};
    return (jint)tor_main(3, argv);
}

JNIEXPORT jstring JNICALL
Java_ir_joje_module_tor_TorNative_lastError(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, g_last_error);
}
