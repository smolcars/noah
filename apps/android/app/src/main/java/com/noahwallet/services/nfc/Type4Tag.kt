package com.noahwallet.services.nfc

import android.nfc.NdefMessage
import android.nfc.NdefRecord

/**
 * One read of an NFC Forum Type 4 tag holding [uri]: a read-only tag with a capability container and one NDEF file.
 * It keeps the [uri] it started with, so a request that changes mid-read can't mix two payloads.
 */
internal class Type4Tag(uri: String) {
    private val ndef = NdefMessage(NdefRecord.createUri(uri)).toByteArray().let { size(it.size) + it }

    // Length, mapping version 2.0, largest read and write, then the NDEF file: its id, size, open to read, closed to write.
    private val capabilities = hex("000F2000FF00FF0406E104") + size(ndef.size) + hex("00FF")
    private var selected: ByteArray? = null

    /** How much of the NDEF file the reader has, from its start without gaps. */
    private var delivered = 0

    /** The reader has the whole request. */
    val finished get() = delivered == ndef.size

    fun respond(command: ByteArray): ByteArray = when {
        selectsApplication(command) -> ok.also { selected = null }
        command.contentEquals(selectCapabilities) -> ok.also { selected = capabilities }
        command.contentEquals(selectNdef) -> ok.also { selected = ndef }
        command.size == 5 && command[0] == 0.toByte() && command[1] == READ_BINARY -> read(command)
        command.size >= 2 && command[1] == SELECT -> notFound
        else -> unsupported
    }

    private fun read(command: ByteArray): ByteArray {
        val file = selected ?: return notFound
        val offset = unsigned(command[2]) * 256 + unsigned(command[3])
        if (offset >= file.size) return wrongOffset
        // A length of 0 asks for 256 bytes.
        val end = minOf(file.size, offset + (unsigned(command[4]).takeIf { it > 0 } ?: 256))
        if (file === ndef && offset <= delivered) delivered = maxOf(delivered, end)
        return file.copyOfRange(offset, end) + ok
    }

    companion object {
        /** The NFC Forum's NDEF Tag Application, which every NDEF reader selects first. */
        const val APPLICATION = "D2760000850101"
        private const val SELECT = 0xA4.toByte()
        private const val READ_BINARY = 0xB0.toByte()
        private val selectApplication = hex("00A4040007$APPLICATION")
        private val selectCapabilities = hex("00A4000C02E103")
        private val selectNdef = hex("00A4000C02E104")
        private val ok = hex("9000")
        val notFound = hex("6A82")
        private val wrongOffset = hex("6B00")
        private val unsupported = hex("6D00")

        /** With or without the trailing expected length. */
        fun selectsApplication(command: ByteArray) = command.contentEquals(selectApplication) || command.contentEquals(selectApplication + 0)

        private fun unsigned(byte: Byte) = byte.toInt() and 0xFF
        private fun size(value: Int) = byteArrayOf((value shr 8).toByte(), value.toByte())
        private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
