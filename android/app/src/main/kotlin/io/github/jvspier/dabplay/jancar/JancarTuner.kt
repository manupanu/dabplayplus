package io.github.jvspier.dabplay.jancar

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import android_serialport_api.SerialPortDevice
import io.github.jvspier.dabplay.engine.BuiltInService
import io.github.jvspier.dabplay.engine.BuiltInTuner
import io.github.jvspier.dabplay.jancar.DabProtocol.COUNT
import io.github.jvspier.dabplay.jancar.DabProtocol.COUNT_REPLY
import io.github.jvspier.dabplay.jancar.DabProtocol.LINK
import io.github.jvspier.dabplay.jancar.DabProtocol.READY
import io.github.jvspier.dabplay.jancar.DabProtocol.SCAN
import io.github.jvspier.dabplay.jancar.DabProtocol.SCAN_REPLY
import io.github.jvspier.dabplay.jancar.DabProtocol.STATION
import io.github.jvspier.dabplay.jancar.DabProtocol.STATION_REPLY
import io.github.jvspier.dabplay.jancar.DabProtocol.STOP
import io.github.jvspier.dabplay.jancar.DabProtocol.TEXT
import io.github.jvspier.dabplay.jancar.DabProtocol.TEXT_REPLY
import io.github.jvspier.dabplay.jancar.DabProtocol.TUNE
import io.github.jvspier.dabplay.jancar.DabProtocol.TUNE_REPLY
import java.io.IOException
import java.io.InterruptedIOException

/** Firmware tuner on UART3. Construction, commands and cleanup run on the engine worker. */
class JancarTuner(context: Context) : BuiltInTuner {
    private val appContext = context.applicationContext
    private val decoder = DabProtocol.Decoder()
    private val command = byteArrayOf(DabProtocol.START.toByte(), 0, 0, 0, DabProtocol.END.toByte())
    private val incoming = ByteArray(512)
    private var readAt = 0
    private var readCount = 0
    private val port = openPort()
    private val fd = port.descriptor
    private val pollfd = StructPollfd().apply { this.fd = this@JancarTuner.fd }
    private val fds = arrayOf(pollfd)
    private var audio: JancarAudio? = null
    private var scanActive = false
    private var needsStop = false
    private var closed = false
    private var nextTextAt = 0L

    init {
        try {
            // Bound writes as well as reads; never wait inside a UART transfer during cancellation.
            val flags = serialIo("read UART3 flags") { Os.fcntlInt(fd, OsConstants.F_GETFL, 0) }
            if (flags and OsConstants.O_NONBLOCK == 0) {
                serialIo("set UART3 nonblocking") { Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK) }
            }
            needsStop = true
            send(READY)
            Thread.sleep(120)
            send(LINK, 1)
            Thread.sleep(120)
        } catch (e: Exception) {
            try {
                close()
            } catch (cleanup: Exception) {
                e.addSuppressed(cleanup)
            }
            throw e
        }
    }

    override fun storedStations(): List<BuiltInService> {
        send(COUNT)
        val deadline = now() + 2000
        while (readFrame(deadline)) {
            if (decoder.type == COUNT_REPLY && decoder.payloadSize >= 2) return readStations(decoder.pair(0))
        }
        throw IOException("No stored-station count from the Jancar tuner. Close DABPro and try again.")
    }

    override fun scan(progress: (Int, Int) -> Unit): List<BuiltInService> = stopOnFailure {
        stop(force = true)
        Thread.sleep(130)
        scanActive = true
        needsStop = true
        send(SCAN)
        Log.i(TAG, "Jancar DAB scan started")
        val stations = readStations(awaitScan(progress))
        Log.i(TAG, "Jancar DAB scan read ${stations.size} named stations")
        stations
    }

    private fun awaitScan(progress: (Int, Int) -> Unit): Int {
        var deadline = now() + SCAN_IDLE_MS
        var lastProgress = -1
        while (readFrame(deadline)) {
            if (decoder.type != SCAN_REPLY || decoder.payloadSize < 1) continue
            val percent = decoder.byte(0)
            if (percent == 100 && decoder.payloadSize >= 3) {
                scanActive = false
                val count = decoder.pair(1)
                checkStationCount(count)
                progress(100, count)
                return count
            }
            if (percent < 100 && percent > lastProgress) {
                lastProgress = percent
                deadline = now() + SCAN_IDLE_MS
                progress(percent, 0)
            }
        }
        throw IOException("The Jancar DAB scan stopped reporting progress")
    }

    private fun readStations(count: Int): List<BuiltInService> {
        checkStationCount(count)
        if (count == 0) return emptyList()
        val stations = ArrayList<BuiltInService>(count)
        for (index in 1..count) {
            val station = readStation(index)
            if (station.label.isNotEmpty()) stations.add(station)
        }
        return stations
    }

    private fun readStation(index: Int): BuiltInService {
        repeat(3) {
            send(STATION, index)
            val deadline = now() + 1600
            while (readFrame(deadline)) {
                if (decoder.type == STATION_REPLY && decoder.payloadSize >= 40 && decoder.pair(0) == index) {
                    return BuiltInService(index, decoder.label(8, 16), decoder.label(24, 16))
                }
            }
        }
        throw IOException("Could not read Jancar station $index. Close DABPro or tap Scan to refresh the station list.")
    }

    private fun checkStationCount(count: Int) {
        if (count > 512) throw IOException("The Jancar tuner returned an invalid station count ($count)")
    }

    override fun tune(station: BuiltInService) = stopOnFailure {
        val index = station.index
        if (readStation(index) != station) {
            throw IOException("The Jancar station list changed. Tap Scan to refresh it.")
        }
        // The working firmware has the PCM route running before the tuner starts playing.
        val path = audio ?: JancarAudio(appContext).also {
            audio = it
            it.start()
        }
        path.checkPlayback()
        needsStop = true
        awaitTune(index)
        checkJancarInterrupted()
        path.checkPlayback()
        Log.i(TAG, "Jancar tuner confirmed station index $index")
        nextTextAt = now() + 250
    }

    private fun awaitTune(index: Int) {
        repeat(2) {
            send(TUNE, index)
            val deadline = now() + 2700
            while (readFrame(deadline)) {
                if (decoder.type != TUNE_REPLY || decoder.payloadSize < 2 || decoder.byte(0) != (index and 0xff)) continue
                if (decoder.byte(1) != 0) throw IOException("The Jancar tuner rejected this station. Try another station or scan again.")
                return
            }
        }
        throw IOException("No Jancar tune confirmation. Close DABPro or rescan if the station list has changed.")
    }

    override fun pollText(timeoutMs: Int): String? {
        if (audio == null) return null
        val deadline = now() + timeoutMs
        while (true) {
            checkJancarInterrupted()
            audio?.checkPlayback()
            val current = now()
            if (current >= deadline) return null
            if (current >= nextTextAt) {
                send(TEXT)
                nextTextAt = now() + 3500
            }
            if (readFrame(minOf(deadline, nextTextAt)) && decoder.type == TEXT_REPLY) {
                return decoder.label(0, decoder.payloadSize)
            }
        }
    }

    private fun closeAudio() {
        val path = audio
        audio = null
        path?.close()
    }

    override fun stop() = stop(force = false)

    private fun stop(force: Boolean) {
        try {
            closeAudio()
        } finally {
            try {
                if (scanActive) {
                    write(DabProtocol.cancelScan, interruptible = false)
                    scanActive = false
                }
            } finally {
                if (needsStop || force) {
                    send(STOP, interruptible = false)
                    needsStop = false
                }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        port.use { stop() }
    }

    private inline fun <T> stopOnFailure(operation: () -> T): T {
        try {
            return operation()
        } catch (e: Exception) {
            try {
                stop()
            } catch (cleanup: Exception) {
                e.addSuppressed(cleanup)
            }
            throw e
        }
    }

    private fun send(op: Int, data: Int = 0, interruptible: Boolean = true) {
        command[1] = op.toByte()
        command[2] = (data ushr 8).toByte()
        command[3] = data.toByte()
        write(command, interruptible)
    }

    private fun write(packet: ByteArray, interruptible: Boolean) {
        val deadline = now() + 500
        var offset = 0
        while (offset < packet.size) {
            if (interruptible) checkJancarInterrupted()
            val written = transfer("write to UART3") { Os.write(fd, packet, offset, packet.size - offset) }
            if (written > 0) {
                offset += written
            } else {
                if (now() >= deadline) throw IllegalStateException("Jancar UART3 write timed out")
                poll(OsConstants.POLLOUT, deadline)
            }
        }
    }

    // Leave unread bytes in the buffer, so multiple packets in one UART read are not lost.
    private fun readFrame(deadline: Long): Boolean {
        while (true) {
            checkJancarInterrupted()
            audio?.checkPlayback()
            if (now() >= deadline) return false
            while (readAt < readCount) {
                if (decoder.accept(incoming[readAt++])) return true
            }
            if (poll(OsConstants.POLLIN, deadline)) {
                readCount = transfer("read from UART3") { Os.read(fd, incoming, 0, incoming.size) }
                readAt = 0
            }
        }
    }

    private fun poll(event: Int, deadline: Long): Boolean {
        val waitMs = (deadline - now()).coerceIn(0L, 90L).toInt()
        pollfd.events = event.toShort()
        val ready = transfer("poll UART3") { Os.poll(fds, waitMs) }
        if (ready == 0) return false
        val events = pollfd.revents.toInt()
        if (events and (OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL) != 0) {
            throw IllegalStateException("Jancar UART3 disconnected")
        }
        return events and event != 0
    }

    private inline fun serialIo(action: String, operation: () -> Int): Int {
        try {
            return operation()
        } catch (e: ErrnoException) {
            throw IllegalStateException("Could not $action for the Jancar tuner", e)
        }
    }

    private inline fun transfer(action: String, operation: () -> Int): Int {
        try {
            return operation()
        } catch (e: InterruptedIOException) {
            throw InterruptedException("Interrupted Jancar tuner I/O").apply { initCause(e) }
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EINTR || e.errno == OsConstants.EAGAIN) return 0
            throw IllegalStateException("Could not $action for the Jancar tuner", e)
        }
    }

    private companion object {
        const val TAG = "JancarDab"
        const val SCAN_IDLE_MS = 30_000L

        fun now() = SystemClock.elapsedRealtime()

        fun openPort(): SerialPortDevice {
            checkJancarInterrupted()
            check(Build.DISPLAY.startsWith("JCAC10003-")) { "Built-in DAB requires Jancar JCAC10003 firmware" }
            try {
                return SerialPortDevice()
            } catch (e: IOException) {
                throw IllegalStateException(e.message, e)
            }
        }
    }
}

internal fun checkJancarInterrupted() {
    if (Thread.interrupted()) throw InterruptedException("Jancar tuner interrupted")
}
