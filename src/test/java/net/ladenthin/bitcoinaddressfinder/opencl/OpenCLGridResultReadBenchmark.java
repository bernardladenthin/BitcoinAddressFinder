// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.opencl;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import net.ladenthin.bitcoinaddressfinder.constants.OpenClKernelConstants;
import net.ladenthin.bitcoinaddressfinder.model.PublicKeyBytes;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Cost per key of reading a full-transfer output buffer into {@link PublicKeyBytes} on the host: what
 * {@link OpenCLGridResult#getPublicKeyBytes()} does for every key the kernel transfers. No OpenCL device needed;
 * the buffer is filled with random entries in the kernel's layout.
 *
 * <p>It lives in this package and not next to the other benchmarks because the constructor of
 * {@link OpenCLGridResult} is package-private.
 *
 * <pre>
 * mvn test-compile exec:java -Dexec.args="OpenCLGridResultReadBenchmark -prof gc"
 * </pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 4, time = 1)
@Fork(3)
public class OpenCLGridResultReadBenchmark {

    /** Entries per buffer; the reported time and allocation are per entry. */
    private static final int ENTRIES = 1 << 15;

    /** Any base with its low bits zero, as the producers align it. */
    private static final BigInteger SECRET_BASE = BigInteger.ONE.shiftLeft(200);

    private OpenCLGridResult gridResult = new OpenCLGridResult(SECRET_BASE, 0, ByteBuffer.allocate(0));

    /** Fills a direct buffer, as the readback uses one, with random entries. */
    @Setup
    public void setup() {
        byte[] entry = new byte[OpenClKernelConstants.OUTPUT_ENTRY_SIZE_BYTES];
        ByteBuffer buffer = ByteBuffer.allocateDirect(
                        OpenClKernelConstants.OUTPUT_HEADER_SIZE_BYTES + ENTRIES * entry.length)
                .order(OpenClKernelConstants.GPU_NATIVE_WORD_ORDER);
        buffer.putInt(0, OpenClKernelConstants.OUTPUT_COUNT_FULL_TRANSFER_SENTINEL);
        Random random = new Random(1L);
        for (int i = 0; i < ENTRIES; i++) {
            random.nextBytes(entry);
            int offset = OpenClKernelConstants.OUTPUT_HEADER_SIZE_BYTES + i * entry.length;
            buffer.put(offset, entry);
            buffer.putInt(offset + OpenClKernelConstants.OUTPUT_ENTRY_INDEX_BYTE_OFFSET, i);
        }
        gridResult = new OpenCLGridResult(SECRET_BASE, ENTRIES, buffer);
    }

    /**
     * Reads every entry of the buffer.
     *
     * @return the keys, so the work is not eliminated
     */
    @Benchmark
    @OperationsPerInvocation(ENTRIES)
    public PublicKeyBytes[] getPublicKeyBytes() {
        return gridResult.getPublicKeyBytes();
    }
}
