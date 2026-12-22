// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.consumer;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import net.ladenthin.bitcoinaddressfinder.LMDBPlatformAssume;
import net.ladenthin.bitcoinaddressfinder.command.AddressFilesToLMDB;
import net.ladenthin.bitcoinaddressfinder.configuration.CAddressFilesToLMDB;
import net.ladenthin.bitcoinaddressfinder.configuration.CConsumerJava;
import net.ladenthin.bitcoinaddressfinder.configuration.CLMDBConfigurationReadOnly;
import net.ladenthin.bitcoinaddressfinder.configuration.CLMDBConfigurationWrite;
import net.ladenthin.bitcoinaddressfinder.constants.OpenClKernelConstants;
import net.ladenthin.bitcoinaddressfinder.core.BatchResult;
import net.ladenthin.bitcoinaddressfinder.core.Hit;
import net.ladenthin.bitcoinaddressfinder.core.ResultListener;
import net.ladenthin.bitcoinaddressfinder.keyproducer.BIP39KeyProducer;
import net.ladenthin.bitcoinaddressfinder.model.PublicKeyBytes;
import net.ladenthin.bitcoinaddressfinder.persistence.PersistenceUtils;
import net.ladenthin.bitcoinaddressfinder.util.ByteBufferUtility;
import net.ladenthin.bitcoinaddressfinder.util.KeyUtility;
import net.ladenthin.bitcoinaddressfinder.util.NetworkParameterFactory;
import nl.altindag.log.LogCaptor;
import org.bitcoinj.base.Network;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Tests that a nested SegWit address (P2SH-P2WPKH, {@code 3…}) of a BIP49 wallet is found when
 * {@link CConsumerJava#enableP2shP2wpkh} is on, and only then.
 *
 * <p>Every case runs the production path end to end: the address goes through the address-file import
 * into an LMDB, and the key is derived by the project's own {@link BIP39KeyProducer}. The reference
 * vector is the first receive address of the well-known test mnemonic "abandon … about" (empty
 * passphrase) for each of the three wallet standards; the three addresses are published values, so a
 * wrong derivation or a wrong script hash fails here and not in production.
 */
class ConsumerJavaP2shP2wpkhTest {

    @TempDir
    public Path folder;

    private final Network network = new NetworkParameterFactory().getNetwork();
    private final KeyUtility keyUtility = new KeyUtility(network, new ByteBufferUtility(false));
    private final PersistenceUtils persistenceUtils = new PersistenceUtils(network);

    private static final String MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about";

    /** BIP44, legacy P2PKH: first receive address {@code m/44'/0'/0'/0/0}. */
    private static final String BIP44_PATH = "M/44H/0H/0H/0";

    private static final String BIP44_ADDRESS = "1LqBGSKuX5yYUonjxT5qGfpUsXKYYWeabA";

    /** BIP49, nested SegWit P2SH-P2WPKH: first receive address {@code m/49'/0'/0'/0/0}. */
    private static final String BIP49_PATH = "M/49H/0H/0H/0";

    private static final String BIP49_ADDRESS = "37VucYSaXLCAsxYyAPfbSi9eh4iEcbShgf";

    /** The hash160 inside {@link #BIP49_ADDRESS}: the hash of the redeem script, not of the key. */
    private static final String BIP49_SCRIPT_HASH_HEX = "3fb6e95812e57bb4691f9a4a628862a61a4f769b";

    /** BIP84, native SegWit P2WPKH: first receive address {@code m/84'/0'/0'/0/0}. */
    private static final String BIP84_PATH = "M/84H/0H/0H/0";

    private static final String BIP84_ADDRESS = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu";

    /** Collects every reported batch. */
    private static final class RecordingResultListener implements ResultListener {

        private final List<BatchResult> received = new CopyOnWriteArrayList<>();

        @Override
        public void onBatchChecked(BatchResult batchResult) {
            received.add(batchResult);
        }

        List<Hit> hits() {
            List<Hit> hits = new ArrayList<>();
            for (BatchResult batchResult : received) {
                hits.addAll(batchResult.hits());
            }
            return hits;
        }
    }

    static Stream<Arguments> firstReceiveAddressOfEachWalletStandard() {
        return Stream.of(
                Arguments.of(BIP44_PATH, BIP44_ADDRESS),
                Arguments.of(BIP49_PATH, BIP49_ADDRESS),
                Arguments.of(BIP84_PATH, BIP84_ADDRESS));
    }

    // <editor-fold defaultstate="collapsed" desc="enableP2shP2wpkh">
    @ParameterizedTest
    @MethodSource("firstReceiveAddressOfEachWalletStandard")
    void consumeOneCycle_firstReceiveAddressAndItsKeyP2shP2wpkhEnabled_isOneHit(String path, String address)
            throws Exception {
        new LMDBPlatformAssume().assumeLMDBExecution();

        // arrange
        File lmdb = importAddresses(address);
        ConsumerJava consumerJava = createConsumer(lmdb, true, new RecordingResultListener());
        try {
            // act
            consumeKeyAt(consumerJava, path);

            // assert
            assertThat(consumerJava.hits.get(), is(equalTo(1L)));
        } finally {
            consumerJava.interrupt();
        }
    }

    @Test
    void consumeOneCycle_bip49AddressAndItsKeyP2shP2wpkhDisabled_isNoHit() throws Exception {
        new LMDBPlatformAssume().assumeLMDBExecution();

        // arrange — the default configuration
        File lmdb = importAddresses(BIP49_ADDRESS);
        ConsumerJava consumerJava =
                createConsumer(lmdb, new CConsumerJava().enableP2shP2wpkh, new RecordingResultListener());
        try {
            // act
            consumeKeyAt(consumerJava, BIP49_PATH);

            // assert
            assertThat(consumerJava.hits.get(), is(equalTo(0L)));
        } finally {
            consumerJava.interrupt();
        }
    }

    @Test
    void consumeOneCycle_bip49AddressAndItsKeyP2shP2wpkhEnabled_reportsTheNestedSegwitAddress() throws Exception {
        new LMDBPlatformAssume().assumeLMDBExecution();

        // arrange
        File lmdb = importAddresses(BIP49_ADDRESS);
        RecordingResultListener listener = new RecordingResultListener();
        ConsumerJava consumerJava = createConsumer(lmdb, true, listener);
        try {
            // act
            BigInteger privateKey = consumeKeyAt(consumerJava, BIP49_PATH);

            // pre-assert
            assertThat(listener.hits(), hasSize(1));

            // assert
            Hit hit = listener.hits().get(0);
            assertThat(hit.address(), is(equalTo(BIP49_ADDRESS)));
            assertThat(hit.hash160Hex(), is(equalTo(BIP49_SCRIPT_HASH_HEX)));
            assertThat(hit.privateKey(), is(equalTo(privateKey)));
            assertThat(hit.compressed(), is(true));
            assertThat(hit.vanity(), is(false));
        } finally {
            consumerJava.interrupt();
        }
    }

    @Test
    void consumeOneCycle_bip49AddressAndItsKeyP2shP2wpkhEnabled_logsTheHitWithTheNestedSegwitAddress()
            throws Exception {
        new LMDBPlatformAssume().assumeLMDBExecution();

        // arrange
        File lmdb = importAddresses(BIP49_ADDRESS);
        ConsumerJava consumerJava = createConsumer(lmdb, true, new RecordingResultListener());
        try (LogCaptor logCaptor = LogCaptor.forClass(ConsumerJava.class)) {
            // act
            consumeKeyAt(consumerJava, BIP49_PATH);

            // assert — the log is the authoritative record of a hit
            assertThat(logCaptor.getInfoLogs(), hasItem(startsWith(ConsumerJava.HIT_PREFIX)));
            assertThat(String.join("\n", logCaptor.getInfoLogs()), containsString(BIP49_ADDRESS));
        } finally {
            consumerJava.interrupt();
        }
    }

    @Test
    void consumeOneCycle_allThreeAddressesP2shP2wpkhEnabled_eachKeyHitsOnlyItsOwnAddress() throws Exception {
        new LMDBPlatformAssume().assumeLMDBExecution();

        // arrange — all three addresses in one database, the BIP49 key alone
        File lmdb = importAddresses(BIP44_ADDRESS, BIP49_ADDRESS, BIP84_ADDRESS);
        RecordingResultListener listener = new RecordingResultListener();
        ConsumerJava consumerJava = createConsumer(lmdb, true, listener);
        try {
            // act
            consumeKeyAt(consumerJava, BIP49_PATH);

            // assert
            List<String> addresses = new ArrayList<>();
            for (Hit hit : listener.hits()) {
                addresses.add(hit.address());
            }
            assertThat(addresses, contains(BIP49_ADDRESS));
        } finally {
            consumerJava.interrupt();
        }
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="getCheckedKeys">
    @Test
    void getCheckedKeys_p2shP2wpkhEnabled_countsThreeLookupsPerKey() throws Exception {
        new LMDBPlatformAssume().assumeLMDBExecution();

        // arrange
        File lmdb = importAddresses(BIP44_ADDRESS);
        ConsumerJava consumerJava = createConsumer(lmdb, true, new RecordingResultListener());
        try {
            // act
            consumeKeyAt(consumerJava, BIP49_PATH);

            // assert — and the statistics line reckons its pre-filter share with the same number
            assertThat(consumerJava.getCheckedKeys(), is(equalTo(3L)));
            assertThat(consumerJava.getLookupsPerCandidate(), is(equalTo(3)));
        } finally {
            consumerJava.interrupt();
        }
    }

    @Test
    void getCheckedKeys_p2shP2wpkhDisabled_countsTwoLookupsPerKey() throws Exception {
        new LMDBPlatformAssume().assumeLMDBExecution();

        // arrange
        File lmdb = importAddresses(BIP44_ADDRESS);
        ConsumerJava consumerJava = createConsumer(lmdb, false, new RecordingResultListener());
        try {
            // act
            consumeKeyAt(consumerJava, BIP49_PATH);

            // assert
            assertThat(consumerJava.getCheckedKeys(), is(equalTo(2L)));
            assertThat(consumerJava.getLookupsPerCandidate(), is(equalTo(2)));
        } finally {
            consumerJava.interrupt();
        }
    }
    // </editor-fold>

    /**
     * Imports the given addresses through the address-file import into a fresh LMDB.
     *
     * @param addresses the addresses, one per line of the imported file
     * @return the LMDB directory
     * @throws IOException if a file cannot be written
     */
    private File importAddresses(String... addresses) throws IOException {
        Path addressFile = folder.resolve("addresses.txt");
        Files.write(addressFile, List.of(addresses), StandardCharsets.UTF_8);
        File lmdbFolder = Files.createDirectory(folder.resolve("lmdb")).toFile();

        CAddressFilesToLMDB cAddressFilesToLMDB = new CAddressFilesToLMDB();
        cAddressFilesToLMDB.addressesFiles.add(addressFile.toAbsolutePath().toString());
        cAddressFilesToLMDB.lmdbConfigurationWrite = new CLMDBConfigurationWrite();
        cAddressFilesToLMDB.lmdbConfigurationWrite.initialMapSizeInMiB = 1;
        cAddressFilesToLMDB.lmdbConfigurationWrite.lmdbDirectory = lmdbFolder.getAbsolutePath();
        new AddressFilesToLMDB(cAddressFilesToLMDB).run();
        return lmdbFolder;
    }

    private ConsumerJava createConsumer(File lmdbFolder, boolean enableP2shP2wpkh, ResultListener listener)
            throws Exception {
        CConsumerJava cConsumerJava = new CConsumerJava();
        cConsumerJava.lmdbConfigurationReadOnly = new CLMDBConfigurationReadOnly();
        cConsumerJava.lmdbConfigurationReadOnly.lmdbDirectory = lmdbFolder.getAbsolutePath();
        cConsumerJava.enableP2shP2wpkh = enableP2shP2wpkh;
        ConsumerJava consumerJava = new ConsumerJava(cConsumerJava, keyUtility, persistenceUtils, List.of(listener));
        consumerJava.initLMDB();
        return consumerJava;
    }

    /**
     * Derives the first receive key of {@link #MNEMONIC} on {@code path} and checks it in one cycle.
     *
     * @param consumerJava the consumer to check the key with
     * @param path         the BIP32 base path of the receive chain
     * @return the derived private key
     * @throws InterruptedException if the queue hand-over is interrupted
     */
    private BigInteger consumeKeyAt(ConsumerJava consumerJava, String path) throws InterruptedException {
        BIP39KeyProducer bip39KeyProducer = new BIP39KeyProducer(MNEMONIC, "", path, Instant.ofEpochSecond(0), false);
        BigInteger privateKey = bip39KeyProducer.nextKey().getPrivKey();
        consumerJava.consumeKeys(new PublicKeyBytes[] {PublicKeyBytes.fromPrivate(privateKey)}, null);
        consumerJava.consumeOneCycle(ByteBuffer.allocateDirect(OpenClKernelConstants.RIPEMD160_HASH_NUM_BYTES));
        return privateKey;
    }
}
