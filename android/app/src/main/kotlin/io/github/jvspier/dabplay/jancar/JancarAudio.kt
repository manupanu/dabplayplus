package io.github.jvspier.dabplay.jancar

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One binding per audio route. Only the tuner worker opens and closes the route. */
internal class JancarAudio(private val context: Context) : ServiceConnection, AutoCloseable {
    private val connected = CountDownLatch(1)
    @Volatile private var service: IBinder? = null
    @Volatile private var bindingFailure: String? = null
    @Volatile private var clockFailure: RuntimeException? = null
    private var binding = false
    private var route: IBinder? = null
    private var track: AudioTrack? = null
    private var clock: Thread? = null

    private val callback = object : Binder() {
        init { attachInterface(null, CALLBACK) }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(CALLBACK)
            data.readInt() // Notification value; not an acknowledgement for OPEN.
            reply?.writeNoException()
            return true
        }
    }

    fun start() {
        checkJancarInterrupted()
        val intent = Intent("com.jancar.services.action.dab").setComponent(
            ComponentName("com.jancar.services", "com.jancar.services.dab.DABService"),
        )
        // Android requires unbind even if bindService returns false.
        binding = true
        try {
            if (!context.bindService(intent, this, Context.BIND_AUTO_CREATE)) {
                throw IllegalStateException("Jancar DAB audio service is unavailable")
            }
        } catch (e: SecurityException) {
            throw IllegalStateException("Jancar DAB audio service denied access", e)
        }
        if (!connected.await(5, TimeUnit.SECONDS)) {
            throw IllegalStateException("Timed out waiting for the Jancar DAB audio service")
        }
        checkPlayback()
        val binder = checkNotNull(service)
        checkJancarInterrupted()
        // DABService itself owns Android audio focus. Close even if OPEN fails after changing the route.
        route = binder
        try {
            transact(binder, OPEN)
            checkJancarInterrupted()
            checkPlayback()
            startClock()
        } catch (e: RemoteException) {
            throw IllegalStateException("Could not open the Jancar DAB audio route", e)
        } catch (e: RuntimeException) {
            throw IllegalStateException("Could not start Jancar DAB audio: ${e.message}", e)
        }
        Log.i(TAG, "Jancar DAB audio route opened")
    }

    // Android dispatches connection callbacks on the main thread. They only publish the result.
    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        service = binder
        connected.countDown()
    }

    override fun onServiceDisconnected(name: ComponentName) = unavailable("Jancar DAB audio service disconnected")
    override fun onBindingDied(name: ComponentName) = unavailable("Jancar DAB audio service binding died")
    override fun onNullBinding(name: ComponentName) = unavailable("Jancar DAB audio service refused the binding")

    private fun unavailable(reason: String) {
        bindingFailure = reason
        connected.countDown()
    }

    fun checkPlayback() {
        bindingFailure?.let { throw IllegalStateException(it) }
        if (route?.isBinderAlive == false) throw IllegalStateException("Jancar DAB audio service disconnected")
        clockFailure?.let { throw IllegalStateException("Jancar DAB audio clock stopped: ${it.message}", it) }
    }

    private fun startClock() {
        val size = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        check(size > 0) { "No 44.1 kHz stereo audio output for the tuner clock ($size)" }
        val attributes = AudioAttributes.Builder().setLegacyStreamType(AudioManager.STREAM_MUSIC).build()
        val format = AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val active = AudioTrack(attributes, format, maxOf(size, CLOCK_BYTES), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        track = active
        check(active.state == AudioTrack.STATE_INITIALIZED) { "Could not initialize the tuner clock" }
        active.play()
        // The firmware needs an active Android music stream to carry its external audio route.
        // Nonblocking writes let the worker stop this pump before releasing the AudioTrack.
        clock = Thread({ pumpSilence(active) }, "Jancar DAB audio clock").also { it.start() }
    }

    private fun pumpSilence(active: AudioTrack) {
        val silence = ByteArray(CLOCK_BYTES)
        try {
            while (!Thread.currentThread().isInterrupted && bindingFailure == null) {
                val written = active.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
                check(written >= 0) { "AudioTrack write returned $written" }
                if (written == 0) Thread.sleep(10)
            }
        } catch (_: InterruptedException) {
            // Normal clock shutdown.
        } catch (e: RuntimeException) {
            clockFailure = e
        }
    }

    private fun stopClock() {
        val pump = clock
        clock = null
        val active = track
        track = null
        var interrupted = false
        try {
            if (pump != null) {
                pump.interrupt()
                while (pump.isAlive) {
                    try {
                        pump.join()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            }
            if (active != null) {
                try {
                    if (active.playState == AudioTrack.PLAYSTATE_PLAYING) active.pause()
                } finally {
                    active.release()
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun transact(binder: IBinder, code: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            if (code == OPEN) data.writeStrongBinder(callback)
            if (!binder.transact(code, data, reply, 0)) throw RemoteException("Unknown Jancar DAB audio request")
            reply.readException()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    override fun close() {
        try {
            stopClock()
        } finally {
            try {
                val binder = route
                route = null
                if (binder != null && binder.isBinderAlive) transact(binder, CLOSE)
            } catch (e: RemoteException) {
                Log.w(TAG, "Closing Jancar DAB audio route", e)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Closing Jancar DAB audio route", e)
            } finally {
                if (binding) {
                    binding = false
                    try {
                        context.unbindService(this)
                    } catch (e: IllegalArgumentException) {
                        Log.w(TAG, "Releasing Jancar DAB audio binding", e)
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "JancarDab"
        const val DESCRIPTOR = "com.jancar.services.dab.IDAB"
        const val CALLBACK = "com.jancar.services.dab.IDABCallback"
        const val OPEN = IBinder.FIRST_CALL_TRANSACTION
        const val CLOSE = OPEN + 1
        const val SAMPLE_RATE = 44100
        const val CLOCK_BYTES = 4096
    }
}
