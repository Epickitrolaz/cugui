package com.cugui.app.core.recovery

import com.cugui.app.core.model.DarksideData
import com.cugui.app.core.model.NestedNonce
import com.cugui.app.core.protocol.ByteUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

object NativeRecovery {
    init {
        System.loadLibrary("recovery")
    }

    private val nativeMutex = Mutex()

    external fun setCancelled(cancelled: Boolean)

    private external fun nativeDarkside(
        uid: Long,
        nt1: LongArray,
        ks1: LongArray,
        par: LongArray,
        nr: LongArray,
        ar: LongArray
    ): LongArray

    private external fun nativeNested(
        uid: Long,
        dist: Long,
        nt0: Long,
        nt0Enc: Long,
        par0: Int,
        nt1: Long,
        nt1Enc: Long,
        par1: Int
    ): LongArray

    private external fun nativeStaticNested(
        uid: Long,
        keyType: Int,
        nt0: Long,
        nt0Enc: Long,
        nt1: Long,
        nt1Enc: Long
    ): LongArray

    private external fun nativeStaticEncryptedNested(
        uid: Long,
        nt: Long,
        ntEnc: Long,
        ntParEnc: Int
    ): LongArray

    private external fun nativeHardnested(nonces: ByteArray): Long

    private external fun nativeMfkey32(
        uid: Long,
        nt0: Long,
        nt1: Long,
        nr0Enc: Long,
        ar0Enc: Long,
        nr1Enc: Long,
        ar1Enc: Long
    ): Long

    private external fun nativeMfkey64(
        uid: Long,
        nt: Long,
        nrEnc: Long,
        arEnc: Long,
        atEnc: Long
    ): Long

    suspend fun darkside(uid: Long, items: List<DarksideData>): List<Long> = nativeMutex.withLock {
        withContext(Dispatchers.Default) {
            setCancelled(false)
            nativeDarkside(
                uid,
                items.map { it.nt1 }.toLongArray(),
                items.map { it.ks1 }.toLongArray(),
                items.map { it.par }.toLongArray(),
                items.map { it.nr }.toLongArray(),
                items.map { it.ar }.toLongArray()
            ).toList()
        }
    }

    suspend fun nested(
        uid: Long,
        dist: Long,
        n0: NestedNonce,
        n1: NestedNonce
    ): List<Long> = nativeMutex.withLock {
        withContext(Dispatchers.Default) {
            setCancelled(false)
            nativeNested(uid, dist, n0.nt, n0.ntEnc, n0.parity, n1.nt, n1.ntEnc, n1.parity).toList()
        }
    }

    suspend fun staticNested(
        uid: Long,
        keyType: Int,
        n0: NestedNonce,
        n1: NestedNonce
    ): List<Long> = nativeMutex.withLock {
        withContext(Dispatchers.Default) {
            setCancelled(false)
            nativeStaticNested(uid, keyType, n0.nt, n0.ntEnc, n1.nt, n1.ntEnc).toList()
        }
    }

    suspend fun staticEncryptedNested(
        uid: Long,
        nonce: NestedNonce
    ): List<Long> = nativeMutex.withLock {
        withContext(Dispatchers.Default) {
            setCancelled(false)
            nativeStaticEncryptedNested(uid, nonce.nt, nonce.ntEnc, nonce.parity).toList()
        }
    }

    suspend fun hardnested(uid: Long, nonces: List<NestedNonce>): List<Long> = nativeMutex.withLock {
        withContext(Dispatchers.Default) {
            setCancelled(false)
            val packed = ByteArray(6 + nonces.size * 9)
            System.arraycopy(ByteUtils.u32ToBytesBE(uid), 0, packed, 0, 4)
            var pos = 6
            for (n in nonces) {
                System.arraycopy(ByteUtils.u32ToBytesBE(n.nt), 0, packed, pos, 4)
                System.arraycopy(ByteUtils.u32ToBytesBE(n.ntEnc), 0, packed, pos + 4, 4)
                packed[pos + 8] = (n.parity and 0xFF).toByte()
                pos += 9
            }
            val key = nativeHardnested(packed)
            if (key == -1L || key == 0L) emptyList() else listOf(key)
        }
    }

    suspend fun mfkey32(
        uid: Long,
        nt0: Long,
        nt1: Long,
        nr0Enc: Long,
        ar0Enc: Long,
        nr1Enc: Long,
        ar1Enc: Long
    ): Long? = nativeMutex.withLock {
        withContext(Dispatchers.Default) {
            setCancelled(false)
            val key = nativeMfkey32(uid, nt0, nt1, nr0Enc, ar0Enc, nr1Enc, ar1Enc)
            if (key == -1L) null else key
        }
    }
}
