package com.infinifolder.storage

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** SCSI transparent command set over USB Mass Storage Bulk-Only Transport (LUN 0). */
internal class UsbMassStorageDevice private constructor(
    private val connection: UsbDeviceConnection,
    private val intf: UsbInterface,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
) : AutoCloseable {
    private var tag = 0
    private var closed = false
    var sectorSize = 0
        private set
    var size = 0L
        private set

    private fun exchange(command: ByteArray, bytes: ByteArray, write: Boolean = false) {
        check(!closed) { "USB drive connection is closed" }
        val commandTag = ++tag
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x43425355).putInt(commandTag).putInt(bytes.size)
            .put(if (write || bytes.isEmpty()) 0.toByte() else 0x80.toByte())
            .put(0).put(command.size.toByte()).put(command).array()
        try {
            if (connection.bulkTransfer(output, cbw, cbw.size, TIMEOUT) != cbw.size)
                throw IOException("USB command transfer failed")
            var transferred = 0
            while (transferred < bytes.size) {
                val count = minOf(16384, bytes.size - transferred)
                val n = connection.bulkTransfer(if (write) output else input, bytes, transferred, count, TIMEOUT)
                if (n <= 0) {
                    // A command failure can stall its data endpoint before returning CSW.
                    clearHalt(if (write) output else input)
                    break
                }
                transferred += n
                if (n < count) break
            }
            val csw = ByteArray(13)
            var statusLength = connection.bulkTransfer(input, csw, csw.size, TIMEOUT)
            if (statusLength < 0) {
                clearHalt(input)
                statusLength = connection.bulkTransfer(input, csw, csw.size, TIMEOUT)
            }
            val status = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
            if (statusLength != 13 || status.int != 0x53425355 || status.int != commandTag)
                throw IOException("Invalid USB command status")
            val residue = status.int.toLong() and 0xffffffffL
            val code = status.get().toInt() and 0xff
            if (code == 1 && residue <= bytes.size) throw CommandFailed()
            if (code != 0 || residue != 0L || transferred != bytes.size)
                throw IOException("Incomplete USB mass-storage command (status $code, residue $residue)")
        } catch (failure: CommandFailed) {
            throw failure
        } catch (failure: Exception) {
            // Recover BOT framing before allowing another command. Never retry a write.
            val reset = connection.controlTransfer(0x21, 0xff, 0, intf.id, null, 0, TIMEOUT)
            val inReset = clearHalt(input)
            val outReset = clearHalt(output)
            if (reset < 0 || !inReset || !outReset) close()
            throw failure
        }
    }

    private fun clearHalt(endpoint: UsbEndpoint): Boolean =
        connection.controlTransfer(0x02, 1, 0, endpoint.address, null, 0, TIMEOUT) >= 0

    private class CommandFailed : IOException("USB drive rejected the SCSI command")

    private fun initialize() {
        // Clear a possible power-on unit attention, then query the medium.
        var capacity: ByteArray? = null
        for (attempt in 0 until 4) {
            try {
                capacity = ByteArray(8)
                exchange(byteArrayOf(0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0), capacity)
                break
            } catch (error: CommandFailed) {
                capacity = null
                runCatching { exchange(byteArrayOf(3, 0, 0, 0, 18, 0), ByteArray(18)) }
            }
        }
        val first = ByteBuffer.wrap(capacity ?: throw IOException("USB drive is not ready")).order(ByteOrder.BIG_ENDIAN)
        var last = first.int.toLong() and 0xffffffffL
        var block = first.int.toLong() and 0xffffffffL
        if (last == 0xffffffffL) {
            val response = ByteArray(32)
            val cdb = ByteBuffer.allocate(16).put(0x9e.toByte()).put(0x10)
            cdb.position(10)
            cdb.putInt(response.size)
            exchange(cdb.array(), response)
            val extended = ByteBuffer.wrap(response)
            last = extended.long
            block = extended.int.toLong() and 0xffffffffL
        }
        // Vault's partition table offsets currently assume 512-byte LBAs.
        if (block != 512L) throw IOException("Raw USB browsing currently requires 512-byte logical sectors (drive reports $block)")
        if (last < 0 || last >= Long.MAX_VALUE / block)
            throw IOException("Unsupported USB drive capacity")
        sectorSize = block.toInt()
        size = (last + 1) * block
    }

    private fun transfer(lba: Long, bytes: ByteArray, write: Boolean) {
        val sectors = bytes.size / sectorSize
        val cdb = if (lba <= 0xffffffffL && lba + sectors - 1 <= 0xffffffffL) {
            ByteBuffer.allocate(10).put(if (write) 0x2a.toByte() else 0x28.toByte())
                .put(0).putInt(lba.toInt()).put(0).putShort(sectors.toShort()).array()
        } else {
            ByteBuffer.allocate(16).put(if (write) 0x8a.toByte() else 0x88.toByte())
                .put(0).putLong(lba).putInt(sectors).array()
        }
        exchange(cdb, bytes, write)
    }

    /** The provider serializes these operations, including partial-sector read/modify/write. */
    fun read(offset: Long, bytes: ByteArray, start: Int, count: Int) {
        var done = 0
        while (done < count) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("USB read cancelled")
            val position = offset + done
            val within = (position % sectorSize).toInt()
            val length = minOf(count - done, MAX_TRANSFER - within)
            val blocks = (within + length + sectorSize - 1) / sectorSize
            val data = ByteArray(blocks * sectorSize)
            transfer(position / sectorSize, data, false)
            data.copyInto(bytes, start + done, within, within + length)
            done += length
        }
    }

    fun write(offset: Long, bytes: ByteArray, start: Int, count: Int) {
        var done = 0
        while (done < count) {
            val position = offset + done
            val within = (position % sectorSize).toInt()
            val length = minOf(count - done, MAX_TRANSFER - within)
            val blocks = (within + length + sectorSize - 1) / sectorSize
            val data = ByteArray(blocks * sectorSize)
            if (within != 0 || length != data.size) transfer(position / sectorSize, data, false)
            bytes.copyInto(data, within, start + done, start + done + length)
            transfer(position / sectorSize, data, true)
            done += length
        }
    }

    fun flush() = exchange(byteArrayOf(0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0), ByteArray(0))

    override fun close() {
        if (closed) return
        closed = true
        try { connection.releaseInterface(intf) } finally { connection.close() }
    }

    companion object {
        private const val TIMEOUT = 5000
        private const val MAX_TRANSFER = 128 * 1024

        fun findInterface(device: UsbDevice): UsbInterface? =
            (0 until device.interfaceCount).map(device::getInterface).firstOrNull {
                it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                    it.interfaceSubclass == 6 && it.interfaceProtocol == 0x50 &&
                    endpoint(it, UsbConstants.USB_DIR_IN) != null &&
                    endpoint(it, UsbConstants.USB_DIR_OUT) != null
            }

        private fun endpoint(intf: UsbInterface, direction: Int) =
            (0 until intf.endpointCount).map(intf::getEndpoint).firstOrNull {
                it.direction == direction && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
            }

        fun open(manager: UsbManager, device: UsbDevice, allowDriverDetach: Boolean): UsbMassStorageDevice {
            val intf = findInterface(device) ?: throw IOException("USB drive does not support SCSI Bulk-Only Transport")
            val connection = manager.openDevice(device) ?: throw IOException("Cannot open USB drive")
            if (!connection.claimInterface(intf, false) &&
                (!allowDriverDetach || !connection.claimInterface(intf, true))) {
                connection.close()
                throw IOException("USB drive is in use. Eject or unmount it in Android settings, then reconnect if needed.")
            }
            val transport = UsbMassStorageDevice(connection, intf,
                requireNotNull(endpoint(intf, UsbConstants.USB_DIR_IN)),
                requireNotNull(endpoint(intf, UsbConstants.USB_DIR_OUT)))
            try {
                transport.initialize()
                return transport
            } catch (error: Exception) {
                transport.close()
                throw error
            }
        }
    }
}
