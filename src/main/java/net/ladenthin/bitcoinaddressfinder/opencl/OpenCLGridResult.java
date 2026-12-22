// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.opencl;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.Arrays;
import lombok.ToString;
import net.ladenthin.bitcoinaddressfinder.configuration.CConsumerJava;
import net.ladenthin.bitcoinaddressfinder.constants.OpenClKernelConstants;
import net.ladenthin.bitcoinaddressfinder.model.PublicKeyBytes;
import net.ladenthin.bitcoinaddressfinder.util.KeyUtility;
import org.jspecify.annotations.Nullable;

/**
 * Holds the raw OpenCL grid result for a single secret-key base together with helpers to convert
 * it into {@link PublicKeyBytes} objects.
 */
@ToString
public class OpenCLGridResult implements AutoCloseable {

    /**
     * Enable additional validation to check if generated uncompressed keys are not all zero.
     * <p>
     * This should remain <b>disabled in production</b> to avoid unnecessary performance overhead.
     * Useful only during debugging or when validating OpenCL/GPU kernel correctness.
     * </p>
     * <p>
     * Superseded by {@link PublicKeyBytes#runtimePublicKeyCalculationCheck()}
     * and its activation via {@link CConsumerJava#runtimePublicKeyCalculationCheck}.
     * </p>
     */
    private static final boolean ENABLE_UNCOMPRESSED_KEY_VALIDATION = false;

    private final BigInteger secretKeyBase;
    private final int workSize;
    // ByteBuffer.toString is "HeapByteBuffer[pos=N lim=M cap=K]" — useless in logs.
    @ToString.Exclude
    private final ByteBuffer result;

    // Returns the result buffer to the OpenClTask reuse pool when this result is closed. Null for
    // results not backed by a pooled buffer (e.g. unit tests that construct a result directly), in
    // which case close() is a no-op and the buffer is simply garbage-collected.
    @ToString.Exclude
    private final @Nullable Runnable onClose;

    /**
     * Whether the kernel wrote the nested SegWit (P2SH-P2WPKH) script hash slot of every entry: it was built
     * with {@code -D CHECK_P2SH_P2WPKH}. Only then is the slot read; a kernel built without it leaves the slot
     * unwritten, so whatever the pooled buffer holds there is no hash of this batch.
     */
    private final boolean p2shP2wpkhScriptHashTransferred;

    private boolean closed = false;

    /**
     * Constructs a result whose buffer is not pooled; {@link #close()} is a no-op. Used by tests.
     *
     * @param secretKeyBase the base secret used by the kernel for this batch
     * @param workSize      the number of keys in this batch
     * @param result        the raw OpenCL result buffer
     */
    OpenCLGridResult(BigInteger secretKeyBase, int workSize, ByteBuffer result) {
        this(secretKeyBase, workSize, result, null);
    }

    /**
     * Constructs a result backed by a pooled buffer.
     *
     * @param secretKeyBase the base secret used by the kernel for this batch
     * @param workSize      the number of keys in this batch
     * @param result        the raw OpenCL result buffer (checked out from the task's pool)
     * @param onClose       returns {@code result} to the pool; run once by {@link #close()}
     */
    OpenCLGridResult(BigInteger secretKeyBase, int workSize, ByteBuffer result, @Nullable Runnable onClose) {
        this(secretKeyBase, workSize, result, onClose, false);
    }

    /**
     * Constructs a result backed by a pooled buffer, saying whether the kernel wrote the script hash slot.
     *
     * @param secretKeyBase                    the base secret used by the kernel for this batch
     * @param workSize                         the number of keys in this batch
     * @param result                           the raw OpenCL result buffer (checked out from the task's pool)
     * @param onClose                          returns {@code result} to the pool; run once by {@link #close()}
     * @param p2shP2wpkhScriptHashTransferred  whether the kernel was built with {@code -D CHECK_P2SH_P2WPKH} and
     *                                         wrote the nested SegWit script hash of every entry
     */
    OpenCLGridResult(
            BigInteger secretKeyBase,
            int workSize,
            ByteBuffer result,
            @Nullable Runnable onClose,
            boolean p2shP2wpkhScriptHashTransferred) {
        this.secretKeyBase = secretKeyBase;
        this.workSize = workSize;
        this.result = result;
        this.onClose = onClose;
        this.p2shP2wpkhScriptHashTransferred = p2shP2wpkhScriptHashTransferred;
    }

    /**
     * Releases this result, returning its backing buffer to the reusable pool (if pooled). Idempotent.
     *
     * <p>After {@code close()} the buffer may be handed to a later launch, so {@link #getResult()}
     * and {@link #getPublicKeyBytes()} must not be called afterwards. Callers that read the result
     * must finish reading <em>before</em> closing (the asynchronous result reader does exactly this).
     */
    @Override
    public void close() {
        if (!closed) {
            closed = true;
            if (onClose != null) {
                onClose.run();
            }
        }
    }

    /**
     * Returns the base secret used by the kernel for this batch.
     *
     * @return the base secret used by the kernel for this batch
     */
    public BigInteger getSecretKeyBase() {
        return secretKeyBase;
    }

    /**
     * Returns the number of keys in this batch.
     *
     * @return the number of keys in this batch
     */
    public int getWorkSize() {
        return workSize;
    }

    /**
     * Returns the raw OpenCL result buffer.
     *
     * @return the raw OpenCL result buffer
     */
    public ByteBuffer getResult() {
        return result;
    }

    /**
     * Reads the computed public keys from the OpenCL result buffer and converts them into the correct format.
     * <p>
     * OpenCL writes 32-bit integers (u32) into memory using the device's native endianness (typically Little-Endian).
     * However, Bitcoin/ECC standards expect public keys in Big-Endian (MSB-first) byte order.
     * <p>
     * Therefore, after reading X and Y coordinates for each public key, the bytes of each coordinate
     * must be reversed if the device endianness differs from the target Big-Endian format.
     * <p>
     * The resulting format matches the uncompressed SEC (Standards for Efficient Cryptography) format:
     * <ul>
     *   <li>Prefix byte 0x04</li>
     *   <li>Followed by 32 bytes for X coordinate (Big-Endian)</li>
     *   <li>Followed by 32 bytes for Y coordinate (Big-Endian)</li>
     * </ul>
     * <p>
     * <b>Note:</b> This operation is relatively time-consuming because it involves memory copying and per-key byte order correction.
     *
     * @return an array of {@link PublicKeyBytes} containing the reconstructed public keys.
     */
    public PublicKeyBytes[] getPublicKeyBytes() {
        // OpenCL writes u32 words (the count header and per-entry work_item_index) in the
        // device's native little-endian order; read the view as little-endian. The X/Y/hash
        // byte slots are copied verbatim (the kernel already produced big-endian coordinates),
        // so the buffer order does not affect those absolute byte-range reads.
        ByteBuffer readOnlyResult = result.asReadOnlyBuffer().order(OpenClKernelConstants.GPU_NATIVE_WORD_ORDER);

        final int count = readOnlyResult.getInt(0);

        // Unified layout, two write modes:
        //   - sentinel count -> full transfer: walk all workSize dense entries.
        //   - any other K    -> compact mode:  walk only the K hit entries.
        // Both share the same per-entry parser, which reads each entry's own work_item_index.
        final int entryCount = count == OpenClKernelConstants.OUTPUT_COUNT_FULL_TRANSFER_SENTINEL ? workSize : count;

        PublicKeyBytes[] publicKeys = new PublicKeyBytes[entryCount];
        for (int slot = 0; slot < entryCount; slot++) {
            publicKeys[slot] = readEntry(readOnlyResult, slot, secretKeyBase, p2shP2wpkhScriptHashTransferred);
        }
        return publicKeys;
    }

    /**
     * Trims the leading {@code u32} prefix bytes written by the OpenCL kernel.
     *
     * @param fullArray the raw array with prefix bytes
     * @return a new array with the leading prefix bytes removed
     */
    public static byte[] trimU32PrefixBytes(byte[] fullArray) {
        final int PREFIX_BYTES_TO_SKIP = 3;
        return Arrays.copyOfRange(fullArray, PREFIX_BYTES_TO_SKIP, fullArray.length);
    }

    /**
     * Reconstructs a {@link PublicKeyBytes} object from the OpenCL kernel output.
     * <p>
     * This method extracts a block of bytes for one key from the given {@link ByteBuffer},
     * based on the work-item index ({@code keyNumber}). The layout of each chunk is defined
     * by constants in {@link OpenClKernelConstants}:
     * <ul>
     *   <li>{@code CHUNK_SIZE_00_NUM_BYTES_BIG_ENDIAN_X}: X coordinate (Big-Endian)</li>
     *   <li>{@code CHUNK_SIZE_01_NUM_BYTES_BIG_ENDIAN_Y}: Y coordinate (Big-Endian)</li>
     *   <li>{@code CHUNK_SIZE_10_NUM_BYTES_RIPEMD160_UNCOMPRESSED}: RIPEMD-160 hash of the uncompressed key</li>
     *   <li>{@code CHUNK_SIZE_11_NUM_BYTES_RIPEMD160_COMPRESSED}: RIPEMD-160 hash of the compressed key</li>
     *   <li>{@code CHUNK_SIZE_12_NUM_BYTES_RIPEMD160_P2SH_P2WPKH}: hash160 of the nested SegWit redeem script,
     *       read only when the kernel wrote it</li>
     * </ul>
     * <p>
     * The method reads and assembles the uncompressed public key in SEC format
     * ({@code 04 || X || Y}) using the provided X and Y coordinates. It also
     * extracts the precomputed RIPEMD-160 hashes for both uncompressed and
     * compressed formats from the buffer.
     * <p>
     * If the reconstructed secret key is zero, a predefined fallback key is returned.
     *
     * @param resultBuffer the buffer containing OpenCL results (read as little-endian)
     * @param slot the zero-based slot position of the entry within the output buffer
     * @param secretKeyBase the base secret key used to derive the current key
     * @param p2shP2wpkhScriptHashTransferred whether the entry's nested SegWit script hash slot was written
     * @return the reconstructed {@link PublicKeyBytes} object
     * @throws RuntimeException if the key bytes are invalid (e.g. all coordinate bytes are zero)
     */
    private static final PublicKeyBytes readEntry(
            ByteBuffer resultBuffer, int slot, BigInteger secretKeyBase, boolean p2shP2wpkhScriptHashTransferred) {
        // Unified entry: a leading 4-byte count header, then 128-byte entries whose first 4
        // bytes are the work_item_index, followed by X/Y/hash160 at the OUTPUT_ENTRY_* offsets.
        final int entryBaseInByteBuffer =
                OpenClKernelConstants.OUTPUT_HEADER_SIZE_BYTES + OpenClKernelConstants.OUTPUT_ENTRY_SIZE_BYTES * slot;

        // The secret is derived from the entry's own work_item_index (essential in compact mode,
        // where slots are claimed out of order; in full transfer it equals the slot index).
        final int workItemIndex =
                resultBuffer.getInt(entryBaseInByteBuffer + OpenClKernelConstants.OUTPUT_ENTRY_INDEX_BYTE_OFFSET);
        BigInteger secret =
                // ADD combine mode: CalculateSecretKeyBenchmark measures ADD faster than OR for the aligned base +
                // offset.
                KeyUtility.calculateSecretKey(secretKeyBase, workItemIndex, KeyUtility.CALCULATE_SECRET_KEY_USE_OR);
        if (BigInteger.ZERO.equals(secret)) {
            // the calculated key is invalid, return a fallback
            return PublicKeyBytes.INVALID_KEY_ONE;
        }

        // Get X
        byte[] xFromBigEndian = new byte[OpenClKernelConstants.CHUNK_SIZE_00_NUM_BYTES_BIG_ENDIAN_X];
        resultBuffer.get(
                entryBaseInByteBuffer + OpenClKernelConstants.OUTPUT_ENTRY_X_BYTE_OFFSET,
                xFromBigEndian,
                0,
                xFromBigEndian.length);

        // Get Y
        byte[] yFromBigEndian = new byte[OpenClKernelConstants.CHUNK_SIZE_01_NUM_BYTES_BIG_ENDIAN_Y];
        resultBuffer.get(
                entryBaseInByteBuffer + OpenClKernelConstants.OUTPUT_ENTRY_Y_BYTE_OFFSET,
                yFromBigEndian,
                0,
                yFromBigEndian.length);

        // Assemble uncompressed key
        byte[] uncompressedFromBigEndian = PublicKeyBytes.assembleUncompressedPublicKey(xFromBigEndian, yFromBigEndian);

        // Get RIPEMD160 for uncompressed key
        byte[] ripemd160Uncompressed = new byte[OpenClKernelConstants.CHUNK_SIZE_10_NUM_BYTES_RIPEMD160_UNCOMPRESSED];
        resultBuffer.get(
                entryBaseInByteBuffer + OpenClKernelConstants.OUTPUT_ENTRY_HASH160_UNCOMPRESSED_BYTE_OFFSET,
                ripemd160Uncompressed,
                0,
                ripemd160Uncompressed.length);

        // Get RIPEMD160 for compressed key
        byte[] ripemd160Compressed = new byte[OpenClKernelConstants.CHUNK_SIZE_11_NUM_BYTES_RIPEMD160_COMPRESSED];
        resultBuffer.get(
                entryBaseInByteBuffer + OpenClKernelConstants.OUTPUT_ENTRY_HASH160_COMPRESSED_BYTE_OFFSET,
                ripemd160Compressed,
                0,
                ripemd160Compressed.length);

        if (ENABLE_UNCOMPRESSED_KEY_VALIDATION) {
            boolean allZero = PublicKeyBytes.isAllCoordinateBytesZero(uncompressedFromBigEndian);
            if (allZero) {
                throw new RuntimeException(
                        "Invalid GPU result: all coordinate bytes are zero in uncompressed public key.");
            }
        }

        if (p2shP2wpkhScriptHashTransferred) {
            // Computed by the kernel; the host must not hash a GPU key itself.
            byte[] ripemd160P2shP2wpkh = new byte[OpenClKernelConstants.CHUNK_SIZE_12_NUM_BYTES_RIPEMD160_P2SH_P2WPKH];
            resultBuffer.get(
                    entryBaseInByteBuffer + OpenClKernelConstants.OUTPUT_ENTRY_HASH160_P2SH_P2WPKH_BYTE_OFFSET,
                    ripemd160P2shP2wpkh,
                    0,
                    ripemd160P2shP2wpkh.length);
            return new PublicKeyBytes(
                    secret,
                    uncompressedFromBigEndian,
                    PublicKeyBytes.createCompressedBytes(uncompressedFromBigEndian),
                    ripemd160Uncompressed,
                    ripemd160Compressed,
                    ripemd160P2shP2wpkh);
        }
        return new PublicKeyBytes(secret, uncompressedFromBigEndian, ripemd160Uncompressed, ripemd160Compressed);
    }
}
