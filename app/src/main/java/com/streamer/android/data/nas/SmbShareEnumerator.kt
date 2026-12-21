package com.streamer.android.data.nas

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.PipeShare
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet

/**
 * Pure-Kotlin SMB2/3 DCE/RPC v5 `srvsvc` NetrShareEnum (InfoLevel 1) enumerator over `IPC$`.
 * Automatically discovers non-hidden disk shares exposed by ASUSWRT Samba (e.g., `sda1`, `Movies`, `USB_HDD`).
 */
object SmbShareEnumerator {

    private const val STYPE_DISKTREE = 0x00000000
    private const val STYPE_SPECIAL_MASK = 0x80000000.toInt()
    private const val RPC_PTYPE_REQUEST = 0
    private const val RPC_PTYPE_RESPONSE = 2
    private const val RPC_PTYPE_BIND = 11
    private const val RPC_PTYPE_BIND_ACK = 12
    private const val RPC_FLAG_FIRST_FRAG = 0x01
    private const val RPC_FLAG_LAST_FRAG = 0x02

    // srvsvc UUID: 4b324fc8-1670-01d3-1278-5a47bf6ee188 (version 3.0)
    private val SRVSVC_UUID_LE = byteArrayOf(
        0xc8.toByte(), 0x4f, 0x32, 0x4b,
        0x70, 0x16,
        0xd3.toByte(), 0x01,
        0x12, 0x78,
        0x5a, 0x47, 0xbf.toByte(), 0x6e, 0xe1.toByte(), 0x88.toByte()
    )

    // NDR 32-bit Transfer Syntax UUID: 8a885d04-1ceb-11c9-9fe8-08002b104860 (version 2.0)
    private val NDR_UUID_LE = byteArrayOf(
        0x04, 0x5d, 0x88.toByte(), 0x8a.toByte(),
        0xeb.toByte(), 0x1c,
        0xc9.toByte(), 0x11,
        0x9f.toByte(), 0xe8.toByte(),
        0x08, 0x00, 0x2b, 0x10, 0x48, 0x60
    )

    fun enumerateDiskShares(session: Session, serverHost: String): List<String> {
        return runCatching {
            val share = session.connectShare("IPC$")
            val pipeShare = share as? PipeShare ?: run {
                runCatching { share.close() }
                return emptyList()
            }
            pipeShare.use { ipc ->
                val pipe = ipc.open(
                    "srvsvc",
                    SMB2ImpersonationLevel.Impersonation,
                    EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
                pipe.use { namedPipe ->
                    val bindPdu = buildBindPdu(callId = 1)
                    val bindResp = transactOrWriteRead(namedPipe, bindPdu)
                    if (bindResp.size < 24 || (bindResp[2].toInt() and 0xFF) != RPC_PTYPE_BIND_ACK) {
                        return emptyList()
                    }

                    val requestPdu = buildNetrShareEnumRequest(callId = 2, serverHost = serverHost)
                    val fullStub = readAllRpcResponseStubs(namedPipe, requestPdu)
                    if (fullStub.isEmpty()) return emptyList()

                    parseShareInfoLevel1(fullStub)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun transactOrWriteRead(pipe: com.hierynomus.smbj.share.NamedPipe, payload: ByteArray): ByteArray {
        val transacted = runCatching { pipe.transact(payload) }.getOrNull()
        if (transacted != null && transacted.size >= 24) {
            return transacted
        }
        val written = pipe.write(payload)
        if (written <= 0) return ByteArray(0)
        val buf = ByteArray(16 * 1024)
        val read = pipe.read(buf)
        return if (read > 0) buf.copyOf(read) else ByteArray(0)
    }

    private fun readAllRpcResponseStubs(
        pipe: com.hierynomus.smbj.share.NamedPipe,
        requestPdu: ByteArray
    ): ByteArray {
        val stubOut = ByteArrayOutputStream()
        val firstResp = runCatching { pipe.transact(requestPdu) }.getOrNull()
        if (firstResp != null && firstResp.size >= 24) {
            val ptype = firstResp[2].toInt() and 0xFF
            val pfcFlags = firstResp[3].toInt() and 0xFF
            if (ptype == RPC_PTYPE_RESPONSE) {
                val fragLen = ((firstResp[9].toInt() and 0xFF) shl 8) or (firstResp[8].toInt() and 0xFF)
                val usableEnd = minOf(firstResp.size, fragLen).coerceAtLeast(24)
                if (usableEnd > 24) {
                    stubOut.write(firstResp, 24, usableEnd - 24)
                }
                if ((pfcFlags and RPC_FLAG_LAST_FRAG) != 0) {
                    return stubOut.toByteArray()
                }
                val chunkBuf = ByteArray(32 * 1024)
                var fragments = 1
                while (fragments < 16) {
                    fragments++
                    val read = runCatching { pipe.read(chunkBuf) }.getOrDefault(-1)
                    if (read < 24) break
                    val nextType = chunkBuf[2].toInt() and 0xFF
                    val nextFlags = chunkBuf[3].toInt() and 0xFF
                    if (nextType != RPC_PTYPE_RESPONSE) break
                    val nextFragLen = ((chunkBuf[9].toInt() and 0xFF) shl 8) or (chunkBuf[8].toInt() and 0xFF)
                    val nextEnd = minOf(read, nextFragLen).coerceAtLeast(24)
                    if (nextEnd > 24) {
                        stubOut.write(chunkBuf, 24, nextEnd - 24)
                    }
                    if ((nextFlags and RPC_FLAG_LAST_FRAG) != 0) break
                }
                return stubOut.toByteArray()
            }
        }

        // Fallback: explicit write + read loop for older Samba implementations
        val written = pipe.write(requestPdu)
        if (written <= 0) return ByteArray(0)

        val chunkBuf = ByteArray(32 * 1024)
        var fragments = 0
        while (fragments < 16) {
            fragments++
            val read = pipe.read(chunkBuf)
            if (read < 24) break
            val ptype = chunkBuf[2].toInt() and 0xFF
            val pfcFlags = chunkBuf[3].toInt() and 0xFF
            if (ptype != RPC_PTYPE_RESPONSE) break
            val fragLen = ((chunkBuf[9].toInt() and 0xFF) shl 8) or (chunkBuf[8].toInt() and 0xFF)
            val usableEnd = minOf(read, fragLen).coerceAtLeast(24)
            if (usableEnd > 24) {
                stubOut.write(chunkBuf, 24, usableEnd - 24)
            }
            if ((pfcFlags and RPC_FLAG_LAST_FRAG) != 0) break
        }
        return stubOut.toByteArray()
    }

    private fun buildBindPdu(callId: Int): ByteArray {
        val totalLen = 72
        val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(5) // rpc_vers
        buf.put(0) // rpc_vers_minor
        buf.put(RPC_PTYPE_BIND.toByte())
        buf.put((RPC_FLAG_FIRST_FRAG or RPC_FLAG_LAST_FRAG).toByte())
        buf.putInt(0x00000010) // Little-endian ASCII IEEE float data representation
        buf.putShort(totalLen.toShort()) // frag_length
        buf.putShort(0) // auth_length
        buf.putInt(callId)
        buf.putShort(4280) // max_xmit_frag
        buf.putShort(4280) // max_recv_frag
        buf.putInt(0) // assoc_group_id
        buf.put(1) // num_ctx_items
        buf.put(0)
        buf.putShort(0)
        // Context item 0
        buf.putShort(0) // context_id
        buf.put(1) // num_trans_items
        buf.put(0)
        buf.put(SRVSVC_UUID_LE)
        buf.putShort(3) // srvsvc major version 3
        buf.putShort(0) // srvsvc minor version 0
        buf.put(NDR_UUID_LE)
        buf.putInt(2) // NDR version 2
        return buf.array()
    }

    private fun buildNetrShareEnumRequest(callId: Int, serverHost: String): ByteArray {
        val stub = ByteArrayOutputStream()
        fun putIntLE(v: Int) {
            stub.write(v and 0xFF)
            stub.write((v ushr 8) and 0xFF)
            stub.write((v ushr 16) and 0xFF)
            stub.write((v ushr 24) and 0xFF)
        }

        // ServerUnc conformant varying UTF-16LE string: "\\<host>\0"
        val unc = "\\\\${serverHost.trim()}\u0000"
        val utf16 = unc.toByteArray(Charsets.UTF_16LE)
        val charCount = unc.length
        putIntLE(0x00020000) // Referent ID
        putIntLE(charCount) // MaxCount
        putIntLE(0) // Offset
        putIntLE(charCount) // ActualCount
        stub.write(utf16)
        // 4-byte NDR alignment padding
        val pad = (4 - (utf16.size % 4)) % 4
        repeat(pad) { stub.write(0) }

        // SHARE_ENUM_STRUCT (InfoLevel = 1, empty container)
        putIntLE(1) // Level = 1
        putIntLE(1) // Switch value = 1
        putIntLE(0x00020004) // Container pointer
        putIntLE(0) // EntriesRead = 0
        putIntLE(0) // Buffer = NULL

        // PreferedMaximumLength = 0xFFFFFFFF (unlimited)
        putIntLE(-1)
        // ResumeHandle pointer -> 0
        putIntLE(0x00020008)
        putIntLE(0)

        val stubBytes = stub.toByteArray()
        val totalLen = 24 + stubBytes.size
        val pdu = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        pdu.put(5)
        pdu.put(0)
        pdu.put(RPC_PTYPE_REQUEST.toByte())
        pdu.put((RPC_FLAG_FIRST_FRAG or RPC_FLAG_LAST_FRAG).toByte())
        pdu.putInt(0x00000010)
        pdu.putShort(totalLen.toShort())
        pdu.putShort(0) // auth_length
        pdu.putInt(callId)
        pdu.putInt(stubBytes.size) // alloc_hint
        pdu.putShort(0) // context_id
        pdu.putShort(15) // opnum = 15 (NetrShareEnum)
        pdu.put(stubBytes)
        return pdu.array()
    }

    /**
     * Parses NDR-encoded SHARE_ENUM_STRUCT (Level 1) response stub safely with strict bounds checks.
     */
    private fun parseShareInfoLevel1(stub: ByteArray): List<String> {
        val bb = ByteBuffer.wrap(stub).order(ByteOrder.LITTLE_ENDIAN)
        fun has(bytes: Int) = bb.remaining() >= bytes
        fun align4() {
            val rem = bb.position() % 4
            if (rem != 0) {
                val skip = 4 - rem
                if (bb.remaining() >= skip) bb.position(bb.position() + skip)
            }
        }
        fun readNdrUnicodeString(): String? {
            align4()
            if (!has(12)) return null
            val maxCount = bb.int
            val offset = bb.int
            val actualCount = bb.int
            if (maxCount < 0 || offset < 0 || actualCount < 0 || actualCount > 4096) return null
            val byteLen = actualCount * 2
            if (!has(byteLen)) return null
            val raw = ByteArray(byteLen)
            bb.get(raw)
            align4()
            return String(raw, Charsets.UTF_16LE).trimEnd('\u0000').trim()
        }

        if (!has(24)) return emptyList()
        val level = bb.int
        val switchVal = bb.int
        val containerPtr = bb.int
        if (level != 1 || switchVal != 1 || containerPtr == 0) return emptyList()

        val entriesRead = bb.int
        val bufferPtr = bb.int
        if (entriesRead <= 0 || entriesRead > 512 || bufferPtr == 0) return emptyList()

        // Conformant array max_count
        if (!has(4)) return emptyList()
        val arrayMaxCount = bb.int
        val count = minOf(entriesRead, arrayMaxCount).coerceIn(0, 512)
        if (!has(count * 12)) return emptyList()

        data class RawShareHeader(val namePtr: Int, val type: Int, val remarkPtr: Int)
        val headers = ArrayList<RawShareHeader>(count)
        repeat(count) {
            headers.add(RawShareHeader(namePtr = bb.int, type = bb.int, remarkPtr = bb.int))
        }

        val shares = LinkedHashSet<String>()
        for (h in headers) {
            val name = if (h.namePtr != 0) readNdrUnicodeString() else null
            if (h.remarkPtr != 0) {
                readNdrUnicodeString() // consume remark string to stay aligned
            }
            val isDiskTree = (h.type and 0x0FFFFFFF) == STYPE_DISKTREE
            val isSpecial = (h.type and STYPE_SPECIAL_MASK) != 0
            if (!name.isNullOrBlank() && isDiskTree && !isSpecial && !name.endsWith("$")) {
                shares.add(name)
            }
        }
        return shares.toList().sortedWith(NaturalNameComparator)
    }
}
