// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.opencl;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.ladenthin.bitcoinaddressfinder.constants.OpenClKernelConstants;
import net.ladenthin.bitcoinaddressfinder.model.PublicKeyBytes;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link OpenCLGridResult}.
 */
public class OpenCLGridResultTest {

    private static byte[] filled(int length, int value) {
        byte[] b = new byte[length];
        java.util.Arrays.fill(b, (byte) value);
        return b;
    }

    private static void putBytes(ByteBuffer buffer, int offset, byte[] src) {
        for (int i = 0; i < src.length; i++) {
            buffer.put(offset + i, src[i]);
        }
    }

    /** Builds a full-transfer unified output buffer (sentinel header + dense 128-byte entries). */
    private static ByteBuffer buildFullTransferBuffer(byte[][] xs, byte[][] ys, byte[][] hus, byte[][] hcs) {
        int workSize = xs.length;
        int[] indices = new int[workSize];
        for (int i = 0; i < workSize; i++) {
            indices[i] = i;
        }
        return buildBuffer(OpenClKernelConstants.OUTPUT_COUNT_FULL_TRANSFER_SENTINEL, indices, xs, ys, hus, hcs);
    }

    /** Builds a compact unified output buffer (count word K, then K entries with explicit indices). */
    private static ByteBuffer buildCompactBuffer(
            int count, int[] indices, byte[][] xs, byte[][] ys, byte[][] hus, byte[][] hcs) {
        return buildBuffer(count, indices, xs, ys, hus, hcs);
    }

    private static ByteBuffer buildBuffer(
            int countWord, int[] indices, byte[][] xs, byte[][] ys, byte[][] hus, byte[][] hcs) {
        int entries = indices.length;
        int size = OpenClKernelConstants.OUTPUT_HEADER_SIZE_BYTES
                + OpenClKernelConstants.OUTPUT_ENTRY_SIZE_BYTES * Math.max(entries, 1);
        ByteBuffer buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(0, countWord);
        for (int slot = 0; slot < entries; slot++) {
            int base = OpenClKernelConstants.OUTPUT_HEADER_SIZE_BYTES
                    + OpenClKernelConstants.OUTPUT_ENTRY_SIZE_BYTES * slot;
            buffer.putInt(base + OpenClKernelConstants.OUTPUT_ENTRY_INDEX_BYTE_OFFSET, indices[slot]);
            putBytes(buffer, base + OpenClKernelConstants.OUTPUT_ENTRY_X_BYTE_OFFSET, xs[slot]);
            putBytes(buffer, base + OpenClKernelConstants.OUTPUT_ENTRY_Y_BYTE_OFFSET, ys[slot]);
            putBytes(buffer, base + OpenClKernelConstants.OUTPUT_ENTRY_HASH160_UNCOMPRESSED_BYTE_OFFSET, hus[slot]);
            putBytes(buffer, base + OpenClKernelConstants.OUTPUT_ENTRY_HASH160_COMPRESSED_BYTE_OFFSET, hcs[slot]);
        }
        return buffer;
    }

    // <editor-fold defaultstate="collapsed" desc="getSecretKeyBase">
    @Test
    public void getSecretKeyBase_validInput_returnsExpectedValue() {
        // arrange
        BigInteger secretKeyBase = BigInteger.valueOf(12345678L);
        int workSize = 1;
        ByteBuffer result = ByteBuffer.allocate(OpenClKernelConstants.CHUNK_SIZE_NUM_BYTES * workSize);
        OpenCLGridResult gridResult = new OpenCLGridResult(secretKeyBase, workSize, result);

        // act
        BigInteger actual = gridResult.getSecretKeyBase();

        // assert
        assertThat(actual, is(equalTo(secretKeyBase)));
    }

    @Test
    public void getSecretKeyBase_zeroBigInteger_returnsZero() {
        // arrange
        BigInteger secretKeyBase = BigInteger.ZERO;
        int workSize = 1;
        ByteBuffer result = ByteBuffer.allocate(OpenClKernelConstants.CHUNK_SIZE_NUM_BYTES * workSize);
        OpenCLGridResult gridResult = new OpenCLGridResult(secretKeyBase, workSize, result);

        // act
        BigInteger actual = gridResult.getSecretKeyBase();

        // assert
        assertThat(actual, is(equalTo(BigInteger.ZERO)));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="getWorkSize">
    @Test
    public void getWorkSize_validInput_returnsExpectedValue() {
        // arrange
        BigInteger secretKeyBase = BigInteger.ONE;
        int workSize = 64;
        ByteBuffer result = ByteBuffer.allocate(OpenClKernelConstants.CHUNK_SIZE_NUM_BYTES * workSize);
        OpenCLGridResult gridResult = new OpenCLGridResult(secretKeyBase, workSize, result);

        // act
        int actual = gridResult.getWorkSize();

        // assert
        assertThat(actual, is(equalTo(workSize)));
    }

    @Test
    public void getWorkSize_workSizeOne_returnsOne() {
        // arrange
        BigInteger secretKeyBase = BigInteger.ONE;
        int workSize = 1;
        ByteBuffer result = ByteBuffer.allocate(OpenClKernelConstants.CHUNK_SIZE_NUM_BYTES * workSize);
        OpenCLGridResult gridResult = new OpenCLGridResult(secretKeyBase, workSize, result);

        // act
        int actual = gridResult.getWorkSize();

        // assert
        assertThat(actual, is(equalTo(1)));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="getResult">
    @Test
    public void getResult_validInput_returnsExpectedBuffer() {
        // arrange
        BigInteger secretKeyBase = BigInteger.ONE;
        int workSize = 1;
        ByteBuffer expectedBuffer = ByteBuffer.allocate(OpenClKernelConstants.CHUNK_SIZE_NUM_BYTES * workSize);
        OpenCLGridResult gridResult = new OpenCLGridResult(secretKeyBase, workSize, expectedBuffer);

        // act
        ByteBuffer actual = gridResult.getResult();

        // assert
        assertThat(actual, is(notNullValue()));
        assertThat(actual, is(equalTo(expectedBuffer)));
    }

    @Test
    public void getResult_validInput_returnsSameBufferReference() {
        // arrange
        BigInteger secretKeyBase = BigInteger.ONE;
        int workSize = 1;
        ByteBuffer buffer = ByteBuffer.allocate(OpenClKernelConstants.CHUNK_SIZE_NUM_BYTES * workSize);
        OpenCLGridResult gridResult = new OpenCLGridResult(secretKeyBase, workSize, buffer);

        // act
        ByteBuffer actual = gridResult.getResult();

        // assert
        assertThat(actual == buffer, is(true));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="trimU32PrefixBytes">
    @Test
    public void trimU32PrefixBytes_sevenByteArray_returnsFourBytes() {
        // arrange
        byte[] input = {0x00, 0x00, 0x00, 0x01, 0x02, 0x03, 0x04};

        // act
        byte[] result = OpenCLGridResult.trimU32PrefixBytes(input);

        // assert
        assertThat(result.length, is(equalTo(4)));
    }

    @Test
    public void trimU32PrefixBytes_sevenByteArray_returnsLastFourBytes() {
        // arrange
        byte[] input = {0x00, 0x00, 0x00, 0x01, 0x02, 0x03, 0x04};

        // act
        byte[] result = OpenCLGridResult.trimU32PrefixBytes(input);

        // assert
        assertThat(result[0], is(equalTo((byte) 0x01)));
        assertThat(result[1], is(equalTo((byte) 0x02)));
        assertThat(result[2], is(equalTo((byte) 0x03)));
        assertThat(result[3], is(equalTo((byte) 0x04)));
    }

    @Test
    public void trimU32PrefixBytes_exactlyThreeBytes_returnsEmptyArray() {
        // arrange
        byte[] input = {0x00, 0x00, 0x00};

        // act
        byte[] result = OpenCLGridResult.trimU32PrefixBytes(input);

        // assert
        assertThat(result.length, is(equalTo(0)));
    }

    @Test
    public void trimU32PrefixBytes_fourByteArray_returnsOneByteArray() {
        // arrange
        byte[] input = {0x00, 0x00, 0x00, (byte) 0xFF};

        // act
        byte[] result = OpenCLGridResult.trimU32PrefixBytes(input);

        // assert
        assertThat(result.length, is(equalTo(1)));
        assertThat(result[0], is(equalTo((byte) 0xFF)));
    }

    @Test
    public void trimU32PrefixBytes_largeArray_returnsCorrectLength() {
        // arrange
        byte[] input = new byte[35]; // 35 - 3 = 32 expected bytes
        input[3] = (byte) 0xAB;

        // act
        byte[] result = OpenCLGridResult.trimU32PrefixBytes(input);

        // assert
        assertThat(result.length, is(equalTo(32)));
        assertThat(result[0], is(equalTo((byte) 0xAB)));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="getPublicKeyBytes — unified full-transfer layout (Step E)">
    @Test
    public void getPublicKeyBytes_sentinelCount_dispatchesToFullTransfer() {
        // arrange — two dense entries with distinct X/Y/hash160 fillers
        byte[] x0 = filled(32, 0x11);
        byte[] y0 = filled(32, 0x22);
        byte[] hu0 = filled(20, 0x33);
        byte[] hc0 = filled(20, 0x44);
        byte[] x1 = filled(32, 0x55);
        byte[] y1 = filled(32, 0x66);
        byte[] hu1 = filled(20, 0x77);
        byte[] hc1 = filled(20, (byte) 0x88);
        ByteBuffer buffer = buildFullTransferBuffer(
                new byte[][] {x0, x1}, new byte[][] {y0, y1}, new byte[][] {hu0, hu1}, new byte[][] {hc0, hc1});
        BigInteger secretKeyBase = BigInteger.valueOf(1000);
        OpenCLGridResult gridResult = new OpenCLGridResult(secretKeyBase, 2, buffer);

        // act
        PublicKeyBytes[] keys = gridResult.getPublicKeyBytes();

        // assert
        assertThat(keys.length, is(equalTo(2)));
        // secret = base + index (ADD combine mode used by OpenCLGridResult)
        assertThat(keys[0].getSecretKey(), is(equalTo(BigInteger.valueOf(1000))));
        assertThat(keys[1].getSecretKey(), is(equalTo(BigInteger.valueOf(1001))));
        // precomputed hashes surface verbatim
        assertThat(keys[0].getUncompressedKeyHash(), is(equalTo(hu0)));
        assertThat(keys[0].getCompressedKeyHash(), is(equalTo(hc0)));
        assertThat(keys[1].getUncompressedKeyHash(), is(equalTo(hu1)));
        assertThat(keys[1].getCompressedKeyHash(), is(equalTo(hc1)));
        // uncompressed key is the SEC prefix 0x04 followed by X then Y
        assertThat(keys[0].getUncompressed(), is(equalTo(PublicKeyBytes.assembleUncompressedPublicKey(x0, y0))));
        assertThat(keys[1].getUncompressed(), is(equalTo(PublicKeyBytes.assembleUncompressedPublicKey(x1, y1))));
    }

    @Test
    public void getPublicKeyFromByteBufferXY_offsetShiftedByHeaderAndIndex() {
        // arrange — distinctive first X byte; the count word (bytes 0..3) and the work_item_index
        // (bytes 4..7) precede the X coordinate, so X[0] must be read from byte 8.
        byte[] x0 = new byte[32];
        x0[0] = (byte) 0xAB;
        byte[] y0 = filled(32, 0x01);
        byte[] hu0 = filled(20, 0x02);
        byte[] hc0 = filled(20, 0x03);
        ByteBuffer buffer =
                buildFullTransferBuffer(new byte[][] {x0}, new byte[][] {y0}, new byte[][] {hu0}, new byte[][] {hc0});
        OpenCLGridResult gridResult = new OpenCLGridResult(BigInteger.valueOf(5), 1, buffer);

        // assert the buffer really places X[0] at byte 8 (header 4 + index 4)
        assertThat(buffer.get(8), is(equalTo((byte) 0xAB)));

        // act
        PublicKeyBytes[] keys = gridResult.getPublicKeyBytes();

        // assert — uncompressed is 0x04 then X then Y, so uncompressed[1] is X[0] read from byte 8
        assertThat(keys[0].getUncompressed()[1], is(equalTo((byte) 0xAB)));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="getPublicKeyBytes — nested SegWit script hash slot">
    @Test
    public void getPublicKeyBytes_p2shP2wpkhScriptHashTransferred_usesTheKernelsHashAsItIs() {
        // arrange — a marker no CPU hash of these fillers can produce: the value must be the slot's
        byte[] p2shP2wpkhScriptHash = filled(20, 0x5A);
        ByteBuffer buffer = buildFullTransferBuffer(
                new byte[][] {filled(32, 0x11)},
                new byte[][] {filled(32, 0x22)},
                new byte[][] {filled(20, 0x33)},
                new byte[][] {filled(20, 0x44)});
        putBytes(
                buffer,
                OpenClKernelConstants.OUTPUT_HEADER_SIZE_BYTES
                        + OpenClKernelConstants.OUTPUT_ENTRY_HASH160_P2SH_P2WPKH_BYTE_OFFSET,
                p2shP2wpkhScriptHash);
        OpenCLGridResult gridResult = new OpenCLGridResult(BigInteger.valueOf(1000), 1, buffer, null, true);

        // act
        PublicKeyBytes[] keys = gridResult.getPublicKeyBytes();

        // assert
        assertThat(keys[0].getP2shP2wpkhScriptHash(), is(equalTo(p2shP2wpkhScriptHash)));
    }

    @Test
    public void getPublicKeyBytes_p2shP2wpkhScriptHashNotTransferred_ignoresTheSlot() {
        // arrange — a kernel built without the third hash leaves the slot unwritten
        byte[] compressedKeyHash = filled(20, 0x44);
        ByteBuffer buffer = buildFullTransferBuffer(
                new byte[][] {filled(32, 0x11)},
                new byte[][] {filled(32, 0x22)},
                new byte[][] {filled(20, 0x33)},
                new byte[][] {compressedKeyHash});
        putBytes(
                buffer,
                OpenClKernelConstants.OUTPUT_HEADER_SIZE_BYTES
                        + OpenClKernelConstants.OUTPUT_ENTRY_HASH160_P2SH_P2WPKH_BYTE_OFFSET,
                filled(20, 0x5A));
        OpenCLGridResult gridResult = new OpenCLGridResult(BigInteger.valueOf(1000), 1, buffer, null, false);
        PublicKeyBytes reference = new PublicKeyBytes(
                BigInteger.valueOf(1000),
                PublicKeyBytes.assembleUncompressedPublicKey(filled(32, 0x11), filled(32, 0x22)),
                filled(20, 0x33),
                compressedKeyHash);

        // act
        PublicKeyBytes[] keys = gridResult.getPublicKeyBytes();

        // assert — derived from the compressed key hash, not taken from the stale slot
        assertThat(keys[0].getP2shP2wpkhScriptHash(), is(equalTo(reference.getP2shP2wpkhScriptHash())));
    }

    @Test
    public void getPublicKeyBytes_compactModeP2shP2wpkhScriptHashTransferred_readsEachEntrysOwnSlot() {
        // arrange — two compact entries out of order, each with its own marker
        byte[] firstHash = filled(20, 0x5A);
        byte[] secondHash = filled(20, 0x6B);
        ByteBuffer buffer = buildCompactBuffer(
                2,
                new int[] {7, 3},
                new byte[][] {filled(32, 0x11), filled(32, 0x55)},
                new byte[][] {filled(32, 0x22), filled(32, 0x66)},
                new byte[][] {filled(20, 0x33), filled(20, 0x77)},
                new byte[][] {filled(20, 0x44), filled(20, (byte) 0x88)});
        putBytes(
                buffer,
                OpenClKernelConstants.OUTPUT_HEADER_SIZE_BYTES
                        + OpenClKernelConstants.OUTPUT_ENTRY_HASH160_P2SH_P2WPKH_BYTE_OFFSET,
                firstHash);
        putBytes(
                buffer,
                OpenClKernelConstants.OUTPUT_HEADER_SIZE_BYTES
                        + OpenClKernelConstants.OUTPUT_ENTRY_SIZE_BYTES
                        + OpenClKernelConstants.OUTPUT_ENTRY_HASH160_P2SH_P2WPKH_BYTE_OFFSET,
                secondHash);
        OpenCLGridResult gridResult = new OpenCLGridResult(BigInteger.valueOf(1000), 16, buffer, null, true);

        // act
        PublicKeyBytes[] keys = gridResult.getPublicKeyBytes();

        // assert
        assertThat(keys[0].getSecretKey(), is(equalTo(BigInteger.valueOf(1007))));
        assertThat(keys[0].getP2shP2wpkhScriptHash(), is(equalTo(firstHash)));
        assertThat(keys[1].getSecretKey(), is(equalTo(BigInteger.valueOf(1003))));
        assertThat(keys[1].getP2shP2wpkhScriptHash(), is(equalTo(secondHash)));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="getPublicKeyBytes — compact mode (Step G)">
    @Test
    public void readCompact_countZero_returnsEmptyArray() {
        // arrange — compact count = 0, no entries
        ByteBuffer buffer =
                buildCompactBuffer(0, new int[0], new byte[0][], new byte[0][], new byte[0][], new byte[0][]);
        // workSize is irrelevant in compact mode (the count word drives the entry count)
        OpenCLGridResult gridResult = new OpenCLGridResult(BigInteger.valueOf(42), 1024, buffer);

        // act
        PublicKeyBytes[] keys = gridResult.getPublicKeyBytes();

        // assert
        assertThat(keys.length, is(equalTo(0)));
    }

    @Test
    public void readCompact_countTwo_returnsCorrectSecretsAndHashes() {
        // arrange — two compact hits with non-contiguous work_item_indices 5 and 9
        int[] indices = {5, 9};
        byte[] x0 = filled(32, 0x11);
        byte[] y0 = filled(32, 0x22);
        byte[] hu0 = filled(20, 0x33);
        byte[] hc0 = filled(20, 0x44);
        byte[] x1 = filled(32, 0x55);
        byte[] y1 = filled(32, 0x66);
        byte[] hu1 = filled(20, 0x77);
        byte[] hc1 = filled(20, (byte) 0x88);
        ByteBuffer buffer = buildCompactBuffer(
                2, indices, new byte[][] {x0, x1}, new byte[][] {y0, y1}, new byte[][] {hu0, hu1}, new byte[][] {
                    hc0, hc1
                });
        BigInteger secretKeyBase = BigInteger.valueOf(1000);
        OpenCLGridResult gridResult = new OpenCLGridResult(secretKeyBase, 4096, buffer);

        // act
        PublicKeyBytes[] keys = gridResult.getPublicKeyBytes();

        // assert
        assertThat(keys.length, is(equalTo(2)));
        // secret = base + work_item_index (read from each entry)
        assertThat(keys[0].getSecretKey(), is(equalTo(BigInteger.valueOf(1005))));
        assertThat(keys[1].getSecretKey(), is(equalTo(BigInteger.valueOf(1009))));
        assertThat(keys[0].getUncompressed(), is(equalTo(PublicKeyBytes.assembleUncompressedPublicKey(x0, y0))));
        assertThat(keys[1].getUncompressed(), is(equalTo(PublicKeyBytes.assembleUncompressedPublicKey(x1, y1))));
        assertThat(keys[0].getUncompressedKeyHash(), is(equalTo(hu0)));
        assertThat(keys[0].getCompressedKeyHash(), is(equalTo(hc0)));
        assertThat(keys[1].getUncompressedKeyHash(), is(equalTo(hu1)));
        assertThat(keys[1].getCompressedKeyHash(), is(equalTo(hc1)));
    }

    @Test
    public void readCompact_invalidSecretZero_returnsInvalidKeyOne() {
        // arrange — base 0 + work_item_index 0 -> secret 0 (invalid)
        ByteBuffer buffer = buildCompactBuffer(
                1,
                new int[] {0},
                new byte[][] {filled(32, 0x01)},
                new byte[][] {filled(32, 0x02)},
                new byte[][] {filled(20, 0x03)},
                new byte[][] {filled(20, 0x04)});
        OpenCLGridResult gridResult = new OpenCLGridResult(BigInteger.ZERO, 16, buffer);

        // act
        PublicKeyBytes[] keys = gridResult.getPublicKeyBytes();

        // assert
        assertThat(keys.length, is(equalTo(1)));
        assertThat(keys[0] == PublicKeyBytes.INVALID_KEY_ONE, is(true));
    }

    @Test
    public void getPublicKeyBytes_sentinelDispatch_doesNotCallCompactPath() {
        // arrange — sentinel count with workSize=2 dense entries
        byte[] x0 = filled(32, 0x11);
        byte[] y0 = filled(32, 0x22);
        byte[] hu0 = filled(20, 0x33);
        byte[] hc0 = filled(20, 0x44);
        byte[] x1 = filled(32, 0x55);
        byte[] y1 = filled(32, 0x66);
        byte[] hu1 = filled(20, 0x77);
        byte[] hc1 = filled(20, (byte) 0x88);
        ByteBuffer buffer = buildFullTransferBuffer(
                new byte[][] {x0, x1}, new byte[][] {y0, y1}, new byte[][] {hu0, hu1}, new byte[][] {hc0, hc1});
        OpenCLGridResult gridResult = new OpenCLGridResult(BigInteger.valueOf(7), 2, buffer);

        // act
        PublicKeyBytes[] keys = gridResult.getPublicKeyBytes();

        // assert — full transfer reads workSize entries (NOT the sentinel value as a count)
        assertThat(keys.length, is(equalTo(2)));
        assertThat(keys[0].getSecretKey(), is(equalTo(BigInteger.valueOf(7))));
        assertThat(keys[1].getSecretKey(), is(equalTo(BigInteger.valueOf(8))));
    }
    // </editor-fold>
}
