package ir.joje.module.tor;

/** JNI entry into libjojetor.so (see modules/tor/jni/jojetor.c). */
final class TorNative {
    private TorNative() {
    }

    /** Blocking call into tor_main() via dlopen(libPath). Returns its
     *  exit code, or -1 when libtor.so/tor_main could not be loaded. */
    static native int runTor(String libPath, String torrcPath);

    /** dlerror() text for the last failed runTor() load, "" if none. */
    static native String lastError();
}
