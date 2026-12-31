/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.util.Log;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe JNI binding for {@code libtinyasr_jni.so} wrapping {@code tinyasr.h}
 * and {@code tinylid.h}.
 *
 * <p>Degrades gracefully when the native library is unavailable on an unsupported ABI
 * or during JVM unit tests.</p>
 */
public final class TinyAsrNative {
    // ===== CONFIGURATION =====
    private static final String TAG = "PixelBoardTinyASR";
    private static final String NATIVE_LIB_NAME = "tinyasr_jni";

    // ===== TYPES / INTERFACES =====
    public interface Bridge {
        boolean isAvailable();
        String getLoadError();
        int version();
        int pinBigCores();
        long loadModel(String asrPath, String vadPath, String paraPath, int threads, String[] errOut);
        void freeModel(long modelHandle);
        int getChunkMs(long modelHandle);
        List<String> getModelLanguages(long modelHandle);
        long sessionNew(long modelHandle, String lang, int beam, boolean lowCpu, String[] errOut);
        void sessionSetContext(long sessionHandle, String title, String description, String caption, float score);
        String sessionPush(long sessionHandle, float[] pcm, int length);
        String sessionFinish(long sessionHandle);
        void sessionFree(long sessionHandle);

        default long lidLoadFile(String lidPath, String vadPath, int threads, String[] errOut) {
            return 0L;
        }

        default String lidDetect(long lidHandle, float[] pcm, int length, String candidatesCsv, float[] probOut) {
            return null;
        }

        default void lidFree(long lidHandle) {
        }
    }

    // ===== STATE =====
    private static final AtomicBoolean LOAD_ATTEMPTED = new AtomicBoolean(false);
    private static volatile boolean nativeLoaded;
    private static volatile String nativeLoadError;
    private static volatile Bridge activeBridge = new JniBridge();

    private TinyAsrNative() {
    }

    // ===== INITIALIZATION =====
    public static boolean ensureLoaded() {
        if (nativeLoaded) {
            return true;
        }
        if (LOAD_ATTEMPTED.compareAndSet(false, true)) {
            try {
                System.loadLibrary(NATIVE_LIB_NAME);
                nativeLoaded = true;
                nativeLoadError = null;
            } catch (Throwable throwable) {
                nativeLoaded = false;
                nativeLoadError = throwable.getClass().getSimpleName()
                        + ": " + throwable.getMessage();
                Log.w(TAG, "Failed to load native library " + NATIVE_LIB_NAME, throwable);
            }
        }
        return nativeLoaded;
    }

    public static Bridge bridge() {
        return activeBridge;
    }

    /** Package-private hook for unit testing without loading arm64 native binaries on JVM. */
    static void setBridgeForTesting(Bridge bridge) {
        activeBridge = bridge != null ? bridge : new JniBridge();
    }

    public static boolean isAvailable() {
        return activeBridge.isAvailable();
    }

    public static String getLoadError() {
        return activeBridge.getLoadError();
    }

    public static int version() {
        return activeBridge.version();
    }

    public static int pinBigCores() {
        return activeBridge.pinBigCores();
    }

    // ===== JNI DECLARATIONS =====
    private static native int nativeVersion();
    private static native int nativePinBigCores();
    private static native long nativeLoadModel(
            String asrPath,
            String vadPath,
            String paraPath,
            int threads,
            String[] errOut);
    private static native void nativeFreeModel(long modelHandle);
    private static native int nativeGetChunkMs(long modelHandle);
    private static native String[] nativeGetModelLanguages(long modelHandle);
    private static native long nativeSessionNew(
            long modelHandle,
            String lang,
            int beam,
            boolean lowCpu,
            String[] errOut);
    private static native void nativeSessionSetContext(
            long sessionHandle,
            String title,
            String description,
            String caption,
            float score);
    private static native String nativeSessionPush(long sessionHandle, float[] pcm, int length);
    private static native String nativeSessionFinish(long sessionHandle);
    private static native void nativeSessionFree(long sessionHandle);

    private static native long nativeLidLoadFile(
            String lidPath,
            String vadPath,
            int threads,
            String[] errOut);
    private static native String nativeLidDetect(
            long lidHandle,
            float[] pcm,
            int length,
            String candidates,
            float[] probOut);
    private static native void nativeLidFree(long lidHandle);

    // ===== DEFAULT JNI BRIDGE =====
    private static final class JniBridge implements Bridge {
        @Override
        public boolean isAvailable() {
            return ensureLoaded();
        }

        @Override
        public String getLoadError() {
            ensureLoaded();
            return nativeLoadError;
        }

        @Override
        public int version() {
            return ensureLoaded() ? nativeVersion() : 0;
        }

        @Override
        public int pinBigCores() {
            return ensureLoaded() ? nativePinBigCores() : 0;
        }

        @Override
        public long loadModel(
                String asrPath,
                String vadPath,
                String paraPath,
                int threads,
                String[] errOut) {
            if (!ensureLoaded()) {
                if (errOut != null && errOut.length > 0) {
                    errOut[0] = nativeLoadError != null ? nativeLoadError : "Native library unavailable";
                }
                return 0L;
            }
            return nativeLoadModel(asrPath, vadPath, paraPath, threads, errOut);
        }

        @Override
        public void freeModel(long modelHandle) {
            if (modelHandle != 0L && ensureLoaded()) {
                nativeFreeModel(modelHandle);
            }
        }

        @Override
        public int getChunkMs(long modelHandle) {
            if (modelHandle == 0L || !ensureLoaded()) {
                return 0;
            }
            return nativeGetChunkMs(modelHandle);
        }

        @Override
        public List<String> getModelLanguages(long modelHandle) {
            if (modelHandle == 0L || !ensureLoaded()) {
                return Collections.emptyList();
            }
            String[] raw = nativeGetModelLanguages(modelHandle);
            if (raw == null || raw.length == 0) {
                return Collections.emptyList();
            }
            return Collections.unmodifiableList(Arrays.asList(raw));
        }

        @Override
        public long sessionNew(
                long modelHandle,
                String lang,
                int beam,
                boolean lowCpu,
                String[] errOut) {
            if (modelHandle == 0L || !ensureLoaded()) {
                if (errOut != null && errOut.length > 0) {
                    errOut[0] = "Model not loaded";
                }
                return 0L;
            }
            return nativeSessionNew(modelHandle, lang, beam, lowCpu, errOut);
        }

        @Override
        public void sessionSetContext(
                long sessionHandle,
                String title,
                String description,
                String caption,
                float score) {
            if (sessionHandle != 0L && ensureLoaded()) {
                nativeSessionSetContext(sessionHandle, title, description, caption, score);
            }
        }

        @Override
        public String sessionPush(long sessionHandle, float[] pcm, int length) {
            if (sessionHandle == 0L || pcm == null || length <= 0 || !ensureLoaded()) {
                return null;
            }
            return nativeSessionPush(sessionHandle, pcm, length);
        }

        @Override
        public String sessionFinish(long sessionHandle) {
            if (sessionHandle == 0L || !ensureLoaded()) {
                return null;
            }
            return nativeSessionFinish(sessionHandle);
        }

        @Override
        public void sessionFree(long sessionHandle) {
            if (sessionHandle != 0L && ensureLoaded()) {
                nativeSessionFree(sessionHandle);
            }
        }

        @Override
        public long lidLoadFile(String lidPath, String vadPath, int threads, String[] errOut) {
            if (lidPath == null || lidPath.isEmpty() || !ensureLoaded()) {
                if (errOut != null && errOut.length > 0) {
                    errOut[0] = nativeLoadError != null ? nativeLoadError : "Native library unavailable";
                }
                return 0L;
            }
            return nativeLidLoadFile(lidPath, vadPath, threads, errOut);
        }

        @Override
        public String lidDetect(
                long lidHandle, float[] pcm, int length, String candidatesCsv, float[] probOut) {
            if (lidHandle == 0L || pcm == null || length <= 0 || !ensureLoaded()) {
                return null;
            }
            return nativeLidDetect(lidHandle, pcm, length, candidatesCsv, probOut);
        }

        @Override
        public void lidFree(long lidHandle) {
            if (lidHandle != 0L && ensureLoaded()) {
                nativeLidFree(lidHandle);
            }
        }
    }
}
