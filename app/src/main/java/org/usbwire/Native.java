package org.usbwire;

/**
 * JNI bridge to the embedded usbwire server (libusbwire_server.so).
 *
 * <p>The native method is bound at load time by the library's {@code JNI_OnLoad}
 * via {@code RegisterNatives}, which looks this class up by name
 * ({@code org/usbwire/Native}). That is the <em>only</em> Java name baked into
 * the {@code .so}, so this class is kept in a stable, library-owned package:
 * the host app may use any {@code applicationId} / package for its own classes
 * and rename them freely without rebuilding the native lib. Keep this class's
 * fully-qualified name and the {@link #startServer} signature in step with
 * {@code crates/server/src/jni.rs} in the usbwire tree.
 */
public final class Native {
    static {
        System.loadLibrary("usbwire_server");
    }

    /**
     * Run the usbwire QUIC server in-process, exporting the device behind
     * {@code fd} (an already-open usbdevfs fd from
     * UsbDeviceConnection.getFileDescriptor()). Blocks until the server ends.
     *
     * @param fd       usbdevfs file descriptor (not dup'd; keep the
     *                 UsbDeviceConnection open for the lifetime of the call)
     * @param stateDir writable dir for config.json, identity and server.log
     * @param listen   bind address, e.g. "0.0.0.0:7443"; "" uses config.json
     * @return 0 on clean shutdown, negative on error
     */
    public static native int startServer(int fd, String stateDir, String listen);

    private Native() {}
}
