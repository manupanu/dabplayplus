package io.github.jvspier.dabplay.jancar

internal object DabProtocol {
    const val START = 0xaa
    const val END = 0xbb
    const val SCAN = 0x01
    const val TUNE = 0x02
    const val STOP = 0x05
    const val LINK = 0x0c
    const val STATION = 0x0d
    const val READY = 0x20
    const val TEXT = 0x21
    const val COUNT = 0x24
    const val SCAN_REPLY = 0x81
    const val TUNE_REPLY = 0x82
    const val TEXT_REPLY = 0xa1
    const val COUNT_REPLY = 0xa4
    const val STATION_REPLY = 0xa6

    // Scan cancellation uses a different packet layout from ordinary commands.
    val cancelScan = byteArrayOf(START.toByte(), SCAN.toByte(), 4, 0xff.toByte(), 0, 0, 0, END.toByte())

    // ETSI TS 101 756 EBU Latin alphabet. The receiver sends single-byte labels and text.
    private const val LOW = "\u0000ĘĮŲĂĖĎȘȚĊ\u0000\u0000ĠĹŻŃąęįųăėďșțċŇĚġĺż\u0000"
    private const val HIGH = "áàéèíìóòúùÑÇŞß¡Ÿâäêëîïôöûüñçşğıÿ" +
        "ĶŅ©ĢĞěňőŐ€£\$ĀĒĪŪķņĻģļİńűŰ¿ľ°āēīū" +
        "ÁÀÉÈÍÌÓÒÚÙŘČŠŽÐĿÂÄÊËÎÏÔÖÛÜřčšžđŀ" +
        "ÃÅÆŒŷÝÕØÞŊŔĆŚŹŤðãåæœŵýõøþŋŕćśźťħ"

    class Decoder {
        private val frame = ByteArray(4096)
        private var size = 0
        val type: Int get() = unsigned(1)
        var payloadSize = 0
            private set

        private fun unsigned(index: Int) = frame[index].toInt() and 0xff
        fun byte(offset: Int) = unsigned(offset + 4)
        fun pair(offset: Int) = (byte(offset) shl 8) or byte(offset + 1)

        fun label(offset: Int, length: Int): String = buildString(length) {
            for (i in offset until offset + length) {
                val b = byte(i)
                val char = when {
                    b < 32 -> LOW[b]
                    b >= 128 -> HIGH[b - 128]
                    else -> when (b) {
                        0x24 -> 'ł'
                        0x5c -> 'Ů'
                        0x5e -> 'Ł'
                        0x60 -> 'Ą'
                        0x7b -> '«'
                        0x7c -> 'ů'
                        0x7d -> '»'
                        0x7e -> 'Ľ'
                        0x7f -> 'Ħ'
                        else -> b.toChar()
                    }
                }
                if (char != '\u0000') append(char)
            }
        }.trim()

        // The last accepted frame is available until the next byte is fed.
        fun accept(b: Byte): Boolean {
            val value = b.toInt() and 0xff
            if (size == 0 && value != START) return false
            frame[size++] = b
            if (size < 4) return false
            val length = (unsigned(2) shl 8) or unsigned(3)
            if (length > frame.size - 5) {
                size = if (value == START) 1 else 0
            } else if (size == length + 5) {
                size = if (value == START) 1 else 0
                if (value == END) {
                    payloadSize = length
                    return true
                }
            }
            return false
        }
    }
}
