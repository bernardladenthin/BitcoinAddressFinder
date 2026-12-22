// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.ladenthin.bitcoinaddressfinder.configuration.CProducerOpenCL;
import net.ladenthin.bitcoinaddressfinder.configuration.GpuFilterType;
import net.ladenthin.bitcoinaddressfinder.configuration.KernelProfileStage;
import net.ladenthin.bitcoinaddressfinder.constants.OpenClKernelConstants;
import net.ladenthin.bitcoinaddressfinder.model.PublicKeyBytes;
import net.ladenthin.bitcoinaddressfinder.opencl.OpenCLContext;
import net.ladenthin.bitcoinaddressfinder.opencl.OpenCLGridResult;
import net.ladenthin.bitcoinaddressfinder.persistence.AddressIterable;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BinaryFuse16AddressPresence;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BinaryFuse16GpuFilterData;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BinaryFuse8AddressPresence;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BinaryFuse8GpuFilterData;
import net.ladenthin.bitcoinaddressfinder.util.BitHelper;
import net.ladenthin.bitcoinaddressfinder.util.NetworkParameterFactory;
import org.apache.commons.codec.binary.Hex;
import org.bitcoinj.base.LegacyAddress;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Runs the real production kernel with {@link CProducerOpenCL#checkP2shP2wpkh} and checks the nested SegWit
 * (P2SH-P2WPKH, {@code 3…}) script hash it computes.
 *
 * <p>Two things are checked against the CPU. The hit set, exactly as
 * {@link OpenCLFilterHitSetIntegrationTest} checks it: in compact mode the kernel must flag precisely the
 * candidates the CPU filter flags for the same three hashes, false positives included. And the hash itself:
 * the kernel writes it into the entry's own slot ({@code [index][X][Y][hash160 uncompressed][hash160
 * compressed][hash160 P2SH-P2WPKH]}), and the raw bytes of that slot must equal the CPU's hash of the
 * redeem script for every entry, in compact and in full-transfer mode.
 */
public class OpenCLP2shP2wpkhFilterIntegrationTest {

    private final BitHelper bitHelper = new BitHelper();

    /** Aligned base secret: low 24 bits are zero, so {@code secretBase + i == secretBase | i}. */
    private static final BigInteger SECRET_BASE = BigInteger.ONE.shiftLeft(24);

    /**
     * Private key at {@code m/49'/0'/0'/0/0} of the mnemonic "abandon abandon abandon abandon abandon abandon
     * abandon abandon abandon abandon abandon about" (empty passphrase).
     */
    private static final BigInteger BIP49_REFERENCE_PRIVATE_KEY =
            new BigInteger("508c73a06f6b6c817238ba61be232f5080ea4616c54f94771156934666d38ee3", 16);

    /** The published nested SegWit address of {@link #BIP49_REFERENCE_PRIVATE_KEY}. */
    private static final String BIP49_REFERENCE_ADDRESS = "37VucYSaXLCAsxYyAPfbSi9eh4iEcbShgf";

    @ParameterizedTest(name = "[{index}] {0} keysPerWorkItem={1}")
    @CsvSource({"FUSE_8, 1", "FUSE_16, 1", "FUSE_8, 8", "FUSE_16, 8"})
    public void everySecondCandidatesScriptHashInserted_checkOn_kernelHitSetMatchesCpuExactly(
            GpuFilterType filterType, int keysPerWorkItem) throws Exception {
        int bits = assumeDeviceAndGetGridBits();
        PublicKeyBytes[] candidates = deriveCandidates(SECRET_BASE, bits);
        List<byte[]> filterEntries = new ArrayList<>();
        for (int i = 0; i < candidates.length; i += 2) {
            filterEntries.add(candidates[i].getP2shP2wpkhScriptHash());
        }

        // act
        Run run = runKernel(filterType, keysPerWorkItem, true, false, SECRET_BASE, bits, candidates, filterEntries);

        // assert — the setup must discriminate, otherwise set equality proves nothing
        assertThat(
                "at least the inserted half must be flagged",
                run.expected.size(),
                is(greaterThan(candidates.length / 4)));
        assertThat("kernel hit set must equal the CPU filter's answer for " + filterType, run.actual, is(run.expected));
        assertTheKernelWroteEveryScriptHash(run, SECRET_BASE);
    }

    @ParameterizedTest(name = "[{index}] keysPerWorkItem={0}")
    @CsvSource({"1", "8"})
    public void fullTransfer_checkOn_kernelWritesTheScriptHashOfEveryKey(int keysPerWorkItem) throws Exception {
        int bits = assumeDeviceAndGetGridBits();
        PublicKeyBytes[] candidates = deriveCandidates(SECRET_BASE, bits);

        // act — no filter decides here; every key is transferred with its three hashes
        Run run = runKernel(
                GpuFilterType.FUSE_16,
                keysPerWorkItem,
                true,
                true,
                SECRET_BASE,
                bits,
                candidates,
                List.of(new byte[OpenClKernelConstants.RIPEMD160_HASH_NUM_BYTES]));

        // assert
        assertThat(run.rawScriptHashHex.size(), is(equalTo(candidates.length)));
        assertTheKernelWroteEveryScriptHash(run, SECRET_BASE);
    }

    @ParameterizedTest
    @EnumSource(GpuFilterType.class)
    public void everySecondCandidatesScriptHashInserted_checkOff_kernelIgnoresTheScriptHashes(GpuFilterType filterType)
            throws Exception {
        int bits = assumeDeviceAndGetGridBits();
        PublicKeyBytes[] candidates = deriveCandidates(SECRET_BASE, bits);
        List<byte[]> filterEntries = new ArrayList<>();
        for (int i = 0; i < candidates.length; i += 2) {
            filterEntries.add(candidates[i].getP2shP2wpkhScriptHash());
        }

        // act — the default kernel, built without the third hash
        Run run = runKernel(filterType, 1, false, false, SECRET_BASE, bits, candidates, filterEntries);

        // assert — only false positives of the two key hashes remain
        assertThat("only false positives may be flagged", run.expected.size(), is(lessThan(candidates.length / 4)));
        assertThat("kernel hit set must equal the CPU filter's answer for " + filterType, run.actual, is(run.expected));
    }

    @ParameterizedTest
    @EnumSource(GpuFilterType.class)
    public void bip49ReferenceAddressInFilter_checkOn_kernelTransfersTheKeyWithTheReferenceScriptHash(
            GpuFilterType filterType) throws Exception {
        int bits = assumeDeviceAndGetGridBits();
        BigInteger base = BIP49_REFERENCE_PRIVATE_KEY.shiftRight(bits).shiftLeft(bits);
        PublicKeyBytes[] candidates = deriveCandidates(base, bits);
        byte[] referenceScriptHash = LegacyAddress.fromBase58(
                        BIP49_REFERENCE_ADDRESS, new NetworkParameterFactory().getNetwork())
                .getHash();

        // act
        Run run = runKernel(filterType, 1, true, false, base, bits, candidates, List.of(referenceScriptHash));

        // assert — the key passed the GPU filter, its slot holds the reference script hash, and the consumer
        // gets exactly that value
        assertThat(run.actual, hasItem(BIP49_REFERENCE_PRIVATE_KEY));
        assertThat(
                run.rawScriptHashHex.get(BIP49_REFERENCE_PRIVATE_KEY),
                is(equalTo(Hex.encodeHexString(referenceScriptHash))));
        PublicKeyBytes transferred = run.transferred.stream()
                .filter(key -> key.getSecretKey().equals(BIP49_REFERENCE_PRIVATE_KEY))
                .findFirst()
                .orElseThrow();
        assertThat(
                Hex.encodeHexString(transferred.getP2shP2wpkhScriptHash()),
                is(equalTo(Hex.encodeHexString(referenceScriptHash))));
    }

    /**
     * The profiling stages attribute kernel time by leaving hash160 chains out, so the third chain has to go with
     * them: {@code NO_HASH160} is documented as EC arithmetic only. A stage without the chain fills the slot from
     * the compressed slot, as the other skipped slots are filled, so the filter and output path still runs.
     */
    @ParameterizedTest
    @EnumSource(
            value = KernelProfileStage.class,
            names = {"ONE_HASH160", "NO_HASH160"})
    public void profileStageWithSkippedChains_checkOn_skipsTheThirdChainToo(KernelProfileStage stage) throws Exception {
        int bits = assumeDeviceAndGetGridBits();
        CProducerOpenCL cfg = producerConfig(bits, GpuFilterType.FUSE_16, 8, true, true);
        cfg.kernelProfileStage = stage;

        try (OpenCLContext context = new OpenCLContext(cfg, bitHelper)) {
            context.init();

            // act
            try (OpenCLGridResult result = context.createKeys(SECRET_BASE)) {
                // assert
                assertThat(
                        readRawHashes(
                                result,
                                SECRET_BASE,
                                OpenClKernelConstants.OUTPUT_ENTRY_HASH160_P2SH_P2WPKH_BYTE_OFFSET),
                        is(equalTo(readRawHashes(
                                result,
                                SECRET_BASE,
                                OpenClKernelConstants.OUTPUT_ENTRY_HASH160_COMPRESSED_BYTE_OFFSET))));
            }
        }
    }

    /**
     * The outcome of one kernel launch: the CPU's prediction, what the kernel transferred, and the raw bytes of
     * every transferred entry's script hash slot, by its key.
     */
    private record Run(
            Set<BigInteger> expected,
            Set<BigInteger> actual,
            List<PublicKeyBytes> transferred,
            Map<BigInteger, String> rawScriptHashHex) {}

    /** Every slot the kernel wrote holds the CPU's script hash of that entry's key. */
    private static void assertTheKernelWroteEveryScriptHash(Run run, BigInteger base) {
        assertThat("the kernel must transfer at least one entry", run.rawScriptHashHex.isEmpty(), is(false));
        for (Map.Entry<BigInteger, String> entry : run.rawScriptHashHex.entrySet()) {
            String expected = Hex.encodeHexString(
                    PublicKeyBytes.fromPrivate(entry.getKey()).getP2shP2wpkhScriptHash());
            assertThat(
                    "script hash slot of key " + entry.getKey().subtract(base),
                    entry.getValue(),
                    is(equalTo(expected)));
        }
        for (PublicKeyBytes key : run.transferred) {
            assertThat(
                    Hex.encodeHexString(key.getP2shP2wpkhScriptHash()),
                    is(equalTo(run.rawScriptHashHex.get(key.getSecretKey()))));
        }
    }

    /** Reads one hash160 slot of every entry straight from the kernel's output buffer. */
    private static Map<BigInteger, String> readRawHashes(OpenCLGridResult result, BigInteger base, int slotByteOffset) {
        ByteBuffer buffer = result.getResult().asReadOnlyBuffer().order(OpenClKernelConstants.GPU_NATIVE_WORD_ORDER);
        int count = buffer.getInt(0);
        int entries = count == OpenClKernelConstants.OUTPUT_COUNT_FULL_TRANSFER_SENTINEL ? result.getWorkSize() : count;
        Map<BigInteger, String> hashes = new LinkedHashMap<>();
        for (int slot = 0; slot < entries; slot++) {
            int entryBase = OpenClKernelConstants.OUTPUT_HEADER_SIZE_BYTES
                    + OpenClKernelConstants.OUTPUT_ENTRY_SIZE_BYTES * slot;
            int workItemIndex = buffer.getInt(entryBase + OpenClKernelConstants.OUTPUT_ENTRY_INDEX_BYTE_OFFSET);
            byte[] hash = new byte[OpenClKernelConstants.RIPEMD160_HASH_NUM_BYTES];
            buffer.get(entryBase + slotByteOffset, hash, 0, hash.length);
            hashes.put(base.add(BigInteger.valueOf(workItemIndex)), Hex.encodeHexString(hash));
        }
        return hashes;
    }

    private int assumeDeviceAndGetGridBits() {
        OpenCLPlatformAssume assume = new OpenCLPlatformAssume();
        assume.assumeOpenClLibraryAvailableAndOneOpenCL2_0OrGreaterDeviceAvailable();
        return Math.min(8, assume.maxGridBitsForAvailableDevice());
    }

    private static PublicKeyBytes[] deriveCandidates(BigInteger base, int bits) {
        PublicKeyBytes[] candidates = new PublicKeyBytes[1 << bits];
        for (int i = 0; i < candidates.length; i++) {
            candidates[i] = PublicKeyBytes.fromPrivate(base.add(BigInteger.valueOf(i)));
        }
        return candidates;
    }

    private static AddressIterable iterableOf(List<byte[]> entries) {
        return new AddressIterable() {
            @Override
            public Stream<ByteBuffer> addresses() {
                return entries.stream().map(ByteBuffer::wrap);
            }

            @Override
            public long count() {
                return entries.size();
            }
        };
    }

    private CProducerOpenCL producerConfig(
            int batchSizeInBits,
            GpuFilterType filterType,
            int keysPerWorkItem,
            boolean checkP2shP2wpkh,
            boolean transferAll) {
        CProducerOpenCL cfg = new CProducerOpenCL();
        cfg.batchSizeInBits = batchSizeInBits;
        cfg.keysPerWorkItem = keysPerWorkItem;
        cfg.enableGpuFilter = true;
        cfg.transferAll = transferAll;
        cfg.gpuFilterType = filterType;
        cfg.checkP2shP2wpkh = checkP2shP2wpkh;
        return cfg;
    }

    /**
     * Builds the filter, predicts the kernel's hit set with the same filter on the CPU, and runs the kernel.
     */
    private Run runKernel(
            GpuFilterType filterType,
            int keysPerWorkItem,
            boolean checkP2shP2wpkh,
            boolean transferAll,
            BigInteger base,
            int bits,
            PublicKeyBytes[] candidates,
            List<byte[]> filterEntries)
            throws Exception {
        AddressIterable source = iterableOf(filterEntries);
        Set<BigInteger> expected = new LinkedHashSet<>();
        OpenCLContext context = new OpenCLContext(
                producerConfig(bits, filterType, keysPerWorkItem, checkP2shP2wpkh, transferAll), bitHelper);
        try {
            context.init();
            switch (filterType) {
                case FUSE_8 -> {
                    BinaryFuse8AddressPresence filter = BinaryFuse8AddressPresence.populateFrom(source);
                    predict(filter::containsAddress, checkP2shP2wpkh, candidates, expected);
                    BinaryFuse8GpuFilterData d = filter.toGpuFilterData();
                    context.uploadGpuFilter(
                            d.fingerprints(),
                            (int) d.seed(),
                            (int) (d.seed() >>> 32),
                            d.segmentLength(),
                            d.segmentLengthMask(),
                            d.segmentCountLength());
                }
                case FUSE_16 -> {
                    BinaryFuse16AddressPresence filter = BinaryFuse16AddressPresence.populateFrom(source);
                    predict(filter::containsAddress, checkP2shP2wpkh, candidates, expected);
                    BinaryFuse16GpuFilterData d = filter.toGpuFilterData();
                    context.uploadGpuFilter16(
                            d.fingerprints(),
                            (int) d.seed(),
                            (int) (d.seed() >>> 32),
                            d.segmentLength(),
                            d.segmentLengthMask(),
                            d.segmentCountLength());
                }
            }

            OpenCLGridResult result = context.createKeys(base);
            Map<BigInteger, String> rawScriptHashHex =
                    readRawHashes(result, base, OpenClKernelConstants.OUTPUT_ENTRY_HASH160_P2SH_P2WPKH_BYTE_OFFSET);
            List<PublicKeyBytes> transferred = List.of(result.getPublicKeyBytes());
            Set<BigInteger> actual = new LinkedHashSet<>();
            for (PublicKeyBytes key : transferred) {
                assertThat(
                        "every returned entry must be a genuine derivation",
                        key.runtimePublicKeyCalculationCheck(),
                        is(true));
                actual.add(key.getSecretKey());
            }
            return new Run(expected, actual, transferred, rawScriptHashHex);
        } finally {
            context.close();
        }
    }

    /** The kernel flags a candidate when any hash it computes passes: two, or three with the check. */
    private static void predict(
            Predicate<ByteBuffer> filter,
            boolean checkP2shP2wpkh,
            PublicKeyBytes[] candidates,
            Set<BigInteger> expected) {
        for (PublicKeyBytes candidate : candidates) {
            boolean flagged = filter.test(ByteBuffer.wrap(candidate.getUncompressedKeyHash()))
                    || filter.test(ByteBuffer.wrap(candidate.getCompressedKeyHash()))
                    || (checkP2shP2wpkh && filter.test(ByteBuffer.wrap(candidate.getP2shP2wpkhScriptHash())));
            if (flagged) {
                expected.add(candidate.getSecretKey());
            }
        }
    }
}
