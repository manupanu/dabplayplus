package android_serialport_api;

import android.system.ErrnoException;
import android.system.Os;

import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;

/** The firmware library exports Java_android_1serialport_1api_SerialPortDevice_open. */
public final class SerialPortDevice implements Closeable {
    private static native FileDescriptor open(String path, int baud, int flags);

    public final FileDescriptor descriptor;

    public SerialPortDevice() throws IOException {
        try {
            System.loadLibrary("DabPro");
        } catch (LinkageError | SecurityException e) {
            throw new IOException("Cannot load the Jancar serial library. Package the head unit's "
                    + "ARMv7 libDabPro.so in android/app/src/main/jniLibs/armeabi-v7a/.", e);
        }
        try {
            descriptor = open("/dev/ttyMT3", 9600, 0);
        } catch (LinkageError e) {
            throw new IOException("The packaged libDabPro.so does not provide the Jancar UART driver", e);
        }
        if (descriptor == null || !descriptor.valid()) {
            throw new IOException("Cannot open the Jancar tuner on UART3. Close DABPro and try again.");
        }
    }

    @Override public void close() throws IOException {
        try {
            Os.close(descriptor);
        } catch (ErrnoException e) {
            throw new IOException("Cannot close Jancar UART3", e);
        }
    }
}
