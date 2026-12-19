package org.cutefish.android

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Log
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Debug only. Run before real clients attach, then recreate the daemon.
internal fun checkProtocol(path: String) {
    fun packet(vararg fields: Int): ByteArray =
        ByteBuffer.allocate(4 * fields.size).order(ByteOrder.LITTLE_ENDIAN)
            .apply { fields.forEach { putInt(it) } }.array()
    fun LocalSocket.attach() {
        connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
        soTimeout = 2000
    }
    fun LocalSocket.expect(vararg fields: Int) {
        val bytes = ByteArray(fields.size * 4)
        DataInputStream(inputStream).readFully(bytes)
        check(bytes.contentEquals(packet(*fields)))
    }

    LocalSocket().use { producer ->
        producer.attach()
        producer.outputStream.write(packet(2, 0))
        LocalSocket().use { consumer ->
            consumer.attach()
            val pipe = ParcelFileDescriptor.createPipe()
            pipe[0].use { reader ->
                pipe[1].use { writer ->
                    consumer.setFileDescriptorsForSend(Array(5) { writer.fileDescriptor })
                    consumer.outputStream.write(packet(1, 0))
                    consumer.outputStream.write(packet(7, 16, 1920, 1080, 1, 60))
                    producer.expect(7, 16, 1920, 1080, 1, 60)
                    producer.outputStream.write(packet(9, 0))
                    producer.expect(10, 0)
                    val received = checkNotNull(producer.ancillaryFileDescriptors)
                    try {
                        check(received.size == 5)
                        check(Os.write(received[4], byteArrayOf(42), 0, 1) == 1)
                        val byte = ByteArray(1)
                        check(Os.read(reader.fileDescriptor, byte, 0, 1) == 1 && byte[0].toInt() == 42)
                        consumer.expect(10, 0)
                    } finally {
                        received.forEach { Os.close(it) }
                    }
                }
            }
        }
    }
    Log.i("Cutefish", "Anland OK: screen_info, SCM_RIGHTS x5, pipe, ACK")
}
