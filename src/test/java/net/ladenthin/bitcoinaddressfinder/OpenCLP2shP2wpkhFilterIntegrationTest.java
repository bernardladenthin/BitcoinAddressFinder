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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.ladenthin.bitcoinaddressfinder.configuration.CProducerOpenCL;
import net.ladenthin.bitcoinaddressfinder.configuration.GpuFilterType;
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
 * Runs the real production kernel in compact (GPU filter) mode with
 * {@link CProducerOpenCL#checkP2shP2wpkh} and checks that a key whose nested SegWit (P2SH-P2WPKH,
 * {@code 3…}) script hash is in the database passes the GPU filter.
 *
 * <p>The kernel computes the third hash only to decide whether a key passes the filter; the entry it
 * transfers is unchanged ({@code [index][X][Y][hash160 uncompressed][hash160 compressed]}), and the
 * consumer derives the script hash from the transferred compressed hash. So the assertions are on the
 * hit set, exactly as {@link OpenCLFilterHitSetIntegrationTest} asserts it: the kernel must flag
 * precisely the candidates the CPU filter flags for the same three hashes, false positives included.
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
        Run run = runKernel(filterType, keysPerWorkItem, true, SECRET_BASE, bits, candidates, filterEntries);

        // assert — the setup must discriminate, otherwise set equality proves nothing
        assertThat(
                "at least the inserted half must be flagged",
                run.expected.size(),
                is(greaterThan(candidates.length / 4)));
        assertThat("kernel hit set must equal the CPU filter's answer for " + filterType, run.actual, is(run.expected));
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
        Run run = runKernel(filterType, 1, false, SECRET_BASE, bits, candidates, filterEntries);

        // assert — only false positives of the two key hashes remain
        assertThat("only false positives may be flagged", run.expected.size(), is(lessThan(candidates.length / 4)));
        assertThat("kernel hit set must equal the CPU filter's answer for " + filterType, run.actual, is(run.expected));
    }

    @ParameterizedTest
    @EnumSource(GpuFilterType.class)
    public void bip49ReferenceAddressInFilter_checkOn_kernelTransfersTheKeyWithItsCompressedHash(
            GpuFilterType filterType) throws Exception {
        int bits = assumeDeviceAndGetGridBits();
        BigInteger base = BIP49_REFERENCE_PRIVATE_KEY.shiftRight(bits).shiftLeft(bits);
        PublicKeyBytes[] candidates = deriveCandidates(base, bits);
        byte[] referenceScriptHash = LegacyAddress.fromBase58(
                        BIP49_REFERENCE_ADDRESS, new NetworkParameterFactory().getNetwork())
                .getHash();

        // act
        Run run = runKernel(filterType, 1, true, base, bits, candidates, List.of(referenceScriptHash));

        // assert — the key passed the GPU filter, and the consumer gets the reference script hash from the
        // compressed hash the kernel transferred
        assertThat(run.actual, hasItem(BIP49_REFERENCE_PRIVATE_KEY));
        PublicKeyBytes transferred = run.transferred.stream()
                .filter(key -> key.getSecretKey().equals(BIP49_REFERENCE_PRIVATE_KEY))
                .findFirst()
                .orElseThrow();
        assertThat(
                Hex.encodeHexString(transferred.getP2shP2wpkhScriptHash()),
                is(equalTo(Hex.encodeHexString(referenceScriptHash))));
    }

    /** The outcome of one kernel launch: the CPU's prediction and what the kernel transferred. */
    private record Run(Set<BigInteger> expected, Set<BigInteger> actual, List<PublicKeyBytes> transferred) {}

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

    private CProducerOpenCL compactProducerConfig(
            int batchSizeInBits, GpuFilterType filterType, int keysPerWorkItem, boolean checkP2shP2wpkh) {
        CProducerOpenCL cfg = new CProducerOpenCL();
        cfg.batchSizeInBits = batchSizeInBits;
        cfg.keysPerWorkItem = keysPerWorkItem;
        cfg.enableGpuFilter = true;
        cfg.transferAll = false;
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
            BigInteger base,
            int bits,
            PublicKeyBytes[] candidates,
            List<byte[]> filterEntries)
            throws Exception {
        AddressIterable source = iterableOf(filterEntries);
        Set<BigInteger> expected = new LinkedHashSet<>();
        OpenCLContext context =
                new OpenCLContext(compactProducerConfig(bits, filterType, keysPerWorkItem, checkP2shP2wpkh), bitHelper);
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
            List<PublicKeyBytes> transferred = List.of(result.getPublicKeyBytes());
            Set<BigInteger> actual = new LinkedHashSet<>();
            for (PublicKeyBytes key : transferred) {
                assertThat(
                        "every returned entry must be a genuine derivation",
                        key.runtimePublicKeyCalculationCheck(),
                        is(true));
                actual.add(key.getSecretKey());
            }
            return new Run(expected, actual, transferred);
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
