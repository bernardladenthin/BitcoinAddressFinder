// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.command;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.google.common.util.concurrent.Uninterruptibles;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import net.ladenthin.bitcoinaddressfinder.CommonDataProvider;
import net.ladenthin.bitcoinaddressfinder.LMDBBase;
import net.ladenthin.bitcoinaddressfinder.LMDBHandle;
import net.ladenthin.bitcoinaddressfinder.configuration.AddressLookupBackend;
import net.ladenthin.bitcoinaddressfinder.configuration.CAddressFilesToLMDB;
import net.ladenthin.bitcoinaddressfinder.configuration.CLMDBConfigurationReadOnly;
import net.ladenthin.bitcoinaddressfinder.configuration.CLMDBConfigurationWrite;
import net.ladenthin.bitcoinaddressfinder.persistence.PersistenceUtils;
import net.ladenthin.bitcoinaddressfinder.persistence.lmdb.LMDBPersistence;
import net.ladenthin.bitcoinaddressfinder.staticaddresses.*;
import net.ladenthin.bitcoinaddressfinder.staticaddresses.AddressesFileSpecialUsecases;
import net.ladenthin.bitcoinaddressfinder.staticaddresses.AddressesFiles;
import net.ladenthin.bitcoinaddressfinder.staticaddresses.StaticAddressesFiles;
import net.ladenthin.bitcoinaddressfinder.staticaddresses.TestAddresses;
import net.ladenthin.bitcoinaddressfinder.staticaddresses.TestAddressesFiles;
import net.ladenthin.bitcoinaddressfinder.staticaddresses.enums.P2PKH;
import nl.altindag.log.LogCaptor;
import org.bitcoinj.base.Coin;
import org.bitcoinj.base.LegacyAddress;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/**
 * Direct unit tests for {@link AddressFilesToLMDB}.
 *
 * Tests the run() and interrupt() methods with parameterized test data from existing test providers.
 */
public class AddressFilesToLMDBTest extends LMDBBase {

    /** Far longer than an abort that does not wait for the writer needs to reach the close. */
    private static final Duration HELD_UP_WRITE = Duration.ofMillis(500);

    @BeforeEach
    public void init() throws IOException {}

    @Test
    public void addressFilesToLMDB_addressFileDoesNotExists_throwsIllegalArgumentException() throws IOException {
        // arrange, act
        CAddressFilesToLMDB addressFilesToLMDBConfigurationWrite = new CAddressFilesToLMDB();

        addressFilesToLMDBConfigurationWrite.addressesFiles.add("thisFileDoesNotExists.txt");
        addressFilesToLMDBConfigurationWrite.lmdbConfigurationWrite = new CLMDBConfigurationWrite();
        File lmdbFolder = Files.createDirectory(folder.resolve("lmdb")).toFile();
        String lmdbFolderPath = lmdbFolder.getAbsolutePath();
        addressFilesToLMDBConfigurationWrite.lmdbConfigurationWrite.lmdbDirectory = lmdbFolderPath;
        AddressFilesToLMDB addressFilesToLMDB = new AddressFilesToLMDB(addressFilesToLMDBConfigurationWrite);
        assertThrows(IllegalArgumentException.class, () -> addressFilesToLMDB.run());
    }

    @ParameterizedTest
    @MethodSource(CommonDataProvider.DATA_PROVIDER_COMPRESSED_AND_STATIC_AMOUNT)
    public void addressFilesToLMDB_createLMDB_containingTestAddressesHashesWithCorrectAmount(
            boolean compressed, boolean useStaticAmount) throws Exception {
        // arrange, act
        AddressesFiles addressesFiles = new TestAddressesFiles(compressed);
        try (LMDBHandle handle = createAndFillAndOpenLMDB(useStaticAmount, addressesFiles, false, false)) {
            // assert
            assertThat(handle.persistence().count(), is(equalTo(6L)));

            Coin[] amounts = new Coin[TestAddressesFiles.NUMBER_OF_ADRESSES];
            String[] base58Adresses =
                    addressesFiles.getTestAddresses().getAsBase58StringList().toArray(new String[0]);

            for (int i = 0; i < amounts.length; i++) {
                String base58Adresse = base58Adresses[i];
                LegacyAddress fromBase58 = LegacyAddress.fromBase58(base58Adresse, network);
                ByteBuffer hash160 = keyUtility.addressToByteBuffer(fromBase58);
                amounts[i] = handle.persistence().getAmount(hash160);
                if (useStaticAmount) {
                    assertThat(amounts[i], is(equalTo(Coin.ZERO)));
                } else {
                    assertThat(amounts[i], is(equalTo(TestAddressesFiles.AMOUNTS[i])));
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource(CommonDataProvider.DATA_PROVIDER_STATIC_AMOUNT)
    public void addressFilesToLMDB_createLMDBWithStaticAddresses_containingStaticHashes(boolean useStaticAmount)
            throws Exception {
        // arrange, act
        StaticAddressesFiles staticAddressesFiles = new StaticAddressesFiles();

        // assert
        try (LMDBHandle handle = createAndFillAndOpenLMDB(useStaticAmount, staticAddressesFiles, false, false)) {
            assertThat(handle.persistence().count(), is(equalTo((long)
                    staticAddressesFiles.getSupportedAddresses().size())));

            for (P2PKH staticTestAddress : P2PKH.values()) {
                ByteBuffer hash160AsByteBuffer = staticTestAddress.getPublicKeyHashAsByteBuffer();
                boolean contains = handle.lookup().containsAddress(hash160AsByteBuffer);
                assertThat(contains, is(equalTo(Boolean.TRUE)));
            }
        }
    }

    @ParameterizedTest
    @MethodSource(CommonDataProvider.DATA_PROVIDER_BLOOM_FILTER_ENABLED)
    public void containsAddress_behavesCorrectly_withOrWithoutBloomFilter(boolean useBloomFilter) throws Exception {
        AddressesFiles addressesFiles = new TestAddressesFiles(true);

        try (LMDBHandle handle = createAndFillAndOpenLMDB(false, addressesFiles, false, useBloomFilter)) {
            TestAddresses testAddresses = addressesFiles.getTestAddresses();
            ByteBuffer hash160 = testAddresses.getIndexAsHash160ByteBuffer(0);

            boolean contains = handle.lookup().containsAddress(hash160);
            assertThat("Should find known address", contains, is(true));
        }
    }

    /**
     * I got in the past the exception:
     * {@link java.nio.BufferUnderflowException} because zero values are stored with {@code byteBuffer.capacity() == 0}.
     */
    @Test
    public void addressFilesToLMDB_addressWithAmountOfZero_noExceptionThrown() throws Exception {
        // arrange, act
        AddressesFileSpecialUsecases addressesFileSpecialUsecases = new AddressesFileSpecialUsecases();
        // TestAddressesFiles testAddressesFiles = new TestAddressesFiles(true);

        // assert
        try (LMDBHandle handle = createAndFillAndOpenLMDB(false, addressesFileSpecialUsecases, false, false)) {
            assertThat(handle.persistence().count(), is(equalTo((long)
                    addressesFileSpecialUsecases.getAllAddresses().size())));

            TestAddresses testAddresses = addressesFileSpecialUsecases.getTestAddresses();

            for (int i = 0; i < testAddresses.getNumberOfAddresses(); i++) {
                ByteBuffer hash160 = testAddresses.getIndexAsHash160ByteBuffer(i);
                Coin amount = handle.persistence().getAmount(hash160);
                assertThat(amount, is(equalTo(Coin.ZERO)));

                boolean contains = handle.lookup().containsAddress(hash160);
                assertThat(contains, is(equalTo(Boolean.TRUE)));
            }
        }
    }

    @ParameterizedTest
    @MethodSource(CommonDataProvider.DATA_PROVIDER_BLOOM_FILTER_ENABLED)
    public void containsAddress_returnsFalseForUnknownAddress(boolean useBloomFilter) throws Exception {
        AddressesFiles addressesFiles = new TestAddressesFiles(true);

        try (LMDBHandle handle = createAndFillAndOpenLMDB(false, addressesFiles, false, useBloomFilter)) {
            ByteBuffer hash160 =
                    keyUtility.byteBufferUtility().byteArrayToByteBuffer(TestAddressesFiles.NON_EXISTING_ADDRESS);

            boolean contains = handle.lookup().containsAddress(hash160);
            assertThat(
                    "containsAddress() must return false for a known non-existing address used for negative testing.",
                    contains,
                    is(false));
        }
    }

    // <editor-fold defaultstate="collapsed" desc="multi-threaded import">

    /**
     * The whole address set must be imported regardless of the reader-thread count. {@code threads == 1}
     * is the deterministic single-threaded path; {@code 2} and {@code 4} read files in parallel through
     * the single LMDB writer. With {@code useStaticAmount == true} the order does not matter, so every
     * thread count must yield exactly the same, complete database.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4})
    public void addressFilesToLMDB_multiThreaded_importsCompleteAddressSet(int threads) throws Exception {
        StaticAddressesFiles staticAddressesFiles = new StaticAddressesFiles();
        try (LMDBHandle handle =
                createAndFillAndOpenLMDB(true, staticAddressesFiles, false, AddressLookupBackend.LMDB_ONLY, threads)) {
            assertThat(handle.persistence().count(), is(equalTo((long)
                    staticAddressesFiles.getSupportedAddresses().size())));

            for (P2PKH staticTestAddress : P2PKH.values()) {
                boolean contains = handle.lookup().containsAddress(staticTestAddress.getPublicKeyHashAsByteBuffer());
                assertThat(contains, is(equalTo(Boolean.TRUE)));
            }
        }
    }

    /**
     * With the addresses spread across several files, {@code threads == 4} genuinely reads more than one
     * file at a time. The imported set must still be complete and correct.
     */
    @Test
    public void addressFilesToLMDB_multiThreadedAcrossMultipleFiles_importsAllAddresses() throws Exception {
        List<String> files = writeAddressFilesRoundRobin(base58P2PKHAddresses(), 8, "multi");

        File lmdbDir = runImport(4, true, files, "multi");

        LMDBPersistence lmdb = openReadOnly(lmdbDir);
        try {
            assertThat(lmdb.count(), is(equalTo((long) P2PKH.values().length)));
            for (P2PKH staticTestAddress : P2PKH.values()) {
                assertThat(lmdb.containsAddress(staticTestAddress.getPublicKeyHashAsByteBuffer()), is(true));
            }
        } finally {
            lmdb.close();
        }
    }

    /** Each finished file logs an "X/Y files" progress marker so a long parallel import stays observable. */
    @Test
    public void addressFilesToLMDB_logsPerFileProgress() throws Exception {
        List<String> files = writeAddressFilesRoundRobin(base58P2PKHAddresses(), 8, "progress");
        try (LogCaptor logCaptor = LogCaptor.forClass(AddressFilesToLMDB.class)) {
            runImport(4, true, files, "progress");
            assertThat(logCaptor.getInfoLogs(), hasItem(containsString("/8 files): ")));
            assertThat(logCaptor.getInfoLogs(), hasItem(containsString("finished (8/8 files): ")));
        }
    }

    /**
     * Order-sensitivity warning: it fires only when reading in parallel ({@code threads > 1}) can change
     * the write order <b>and</b> the stored amount depends on that order ({@code useStaticAmount == false}).
     */
    @Test
    public void addressFilesToLMDB_multiThreadedNonStaticAmount_logsOrderWarning() throws Exception {
        List<String> files = writeAddressFilesRoundRobin(base58P2PKHAddresses(), 4, "warn");
        try (LogCaptor logCaptor = LogCaptor.forClass(AddressFilesToLMDB.class)) {
            runImport(2, false, files, "warn");
            assertThat(logCaptor.getWarnLogs(), hasItem(containsString("useStaticAmount=false")));
        }
    }

    /** {@code useStaticAmount == true} is order-safe with any thread count, so no warning is logged. */
    @Test
    public void addressFilesToLMDB_multiThreadedStaticAmount_doesNotLogOrderWarning() throws Exception {
        List<String> files = writeAddressFilesRoundRobin(base58P2PKHAddresses(), 4, "nowarn");
        try (LogCaptor logCaptor = LogCaptor.forClass(AddressFilesToLMDB.class)) {
            runImport(2, true, files, "nowarn");
            assertThat(logCaptor.getWarnLogs(), is(empty()));
        }
    }

    /** {@code threads == 1} preserves the exact order, so it is safe with {@code useStaticAmount == false}. */
    @Test
    public void addressFilesToLMDB_singleThreadNonStaticAmount_doesNotLogOrderWarning() throws Exception {
        List<String> files = writeAddressFilesRoundRobin(base58P2PKHAddresses(), 4, "single");
        try (LogCaptor logCaptor = LogCaptor.forClass(AddressFilesToLMDB.class)) {
            runImport(1, false, files, "single");
            assertThat(logCaptor.getWarnLogs(), is(empty()));
        }
    }

    /**
     * A tiny {@code writeBatchSize} forces the writer through many flushes and a tiny
     * {@code queueCapacity} exercises the queue back-pressure; the imported set must still be complete.
     */
    @Test
    public void addressFilesToLMDB_smallBatchAndQueue_importsAllAddresses() throws Exception {
        List<String> files = writeAddressFilesRoundRobin(base58P2PKHAddresses(), 4, "batch");

        File lmdbDir = runImport(2, true, files, "batch", 3, 8);

        LMDBPersistence lmdb = openReadOnly(lmdbDir);
        try {
            assertThat(lmdb.count(), is(equalTo((long) P2PKH.values().length)));
            for (P2PKH staticTestAddress : P2PKH.values()) {
                assertThat(lmdb.containsAddress(staticTestAddress.getPublicKeyHashAsByteBuffer()), is(true));
            }
        } finally {
            lmdb.close();
        }
    }

    /** Windows editors write UTF-8 with a leading byte order mark; the first address must still be imported. */
    @Test
    public void addressFilesToLMDB_fileWithUtf8ByteOrderMark_importsTheFirstAddress() throws Exception {
        List<String> addresses = base58P2PKHAddresses();
        File file = folder.resolve("bom.txt").toFile();
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] body = String.join("\n", addresses).getBytes(StandardCharsets.UTF_8);
        byte[] content = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, content, 0, bom.length);
        System.arraycopy(body, 0, content, bom.length, body.length);
        Files.write(file.toPath(), content);

        File lmdbDir = runImport(1, true, List.of(file.getAbsolutePath()), "bom");

        LMDBPersistence lmdb = openReadOnly(lmdbDir);
        try {
            assertThat(
                    "the first address after the byte order mark was not imported",
                    lmdb.containsAddress(P2PKH.values()[0].getPublicKeyHashAsByteBuffer()),
                    is(true));
            assertThat(lmdb.count(), is(equalTo((long) addresses.size())));
        } finally {
            lmdb.close();
        }
    }

    /**
     * Unusable amounts keep their addresses with the default amount, and the import says so once, with
     * the number of affected lines and the first one, instead of storing them silently.
     */
    @Test
    public void addressFilesToLMDB_unusableAmounts_warnsOnceAndStoresTheDefault() throws Exception {
        P2PKH[] keys = P2PKH.values();
        File file = folder.resolve("amounts.txt").toFile();
        Files.write(
                file.toPath(),
                List.of(
                        keys[0].getPublicAddress() + ",1.5",
                        keys[1].getPublicAddress() + ",-5",
                        keys[2].getPublicAddress() + ",abc",
                        keys[3].getPublicAddress() + ",42"));

        File lmdbDir;
        try (LogCaptor logCaptor = LogCaptor.forClass(AddressFilesToLMDB.class)) {
            lmdbDir = runImport(1, false, List.of(file.getAbsolutePath()), "amounts");

            List<String> amountWarnings = logCaptor.getWarnLogs().stream()
                    .filter(w -> w.contains("amount"))
                    .toList();
            assertThat(amountWarnings, hasSize(1));
            assertThat(amountWarnings.get(0), containsString("3 line(s)"));
            assertThat(amountWarnings.get(0), containsString(keys[0].getPublicAddress() + ",1.5"));
        }

        LMDBPersistence lmdb = openReadOnly(lmdbDir);
        try {
            assertThat(lmdb.getAmount(keys[1].getPublicKeyHashAsByteBuffer()), is(equalTo(Coin.SATOSHI)));
            assertThat(lmdb.getAmount(keys[3].getPublicKeyHashAsByteBuffer()), is(equalTo(Coin.valueOf(42))));
        } finally {
            lmdb.close();
        }
    }

    /**
     * The header line of a Blockchair export is rejected, not imported, so it is no line with an
     * unusable amount; an import of such a file must not warn.
     */
    @Test
    public void addressFilesToLMDB_blockchairHeaderLine_noAmountWarning() throws Exception {
        P2PKH[] keys = P2PKH.values();
        File file = folder.resolve("blockchair.tsv").toFile();
        Files.write(file.toPath(), List.of("address\tbalance", keys[0].getPublicAddress() + "\t42"));

        try (LogCaptor logCaptor = LogCaptor.forClass(AddressFilesToLMDB.class)) {
            runImport(1, false, List.of(file.getAbsolutePath()), "blockchair-header");

            assertThat(
                    logCaptor.getWarnLogs().stream()
                            .filter(w -> w.contains("amount"))
                            .toList(),
                    is(empty()));
        }
    }

    /**
     * With {@code useStaticAmount} (the default) the amount column is not used at all: every address
     * is stored with {@code staticAmount}. An unusable amount there changes nothing, so there is
     * nothing to warn about — and the old text, "stored with the default amount of 1 satoshi", was
     * wrong in that mode.
     */
    @Test
    public void addressFilesToLMDB_unusableAmountWithStaticAmount_noWarningAndTheStaticAmountIsStored()
            throws Exception {
        P2PKH[] keys = P2PKH.values();
        File file = folder.resolve("static-amounts.txt").toFile();
        Files.write(file.toPath(), List.of(keys[0].getPublicAddress() + ",-5"));

        File lmdbDir;
        try (LogCaptor logCaptor = LogCaptor.forClass(AddressFilesToLMDB.class)) {
            lmdbDir = runImport(1, true, List.of(file.getAbsolutePath()), "static-amounts");

            assertThat(
                    logCaptor.getWarnLogs().stream()
                            .filter(w -> w.contains("amount"))
                            .toList(),
                    is(empty()));
        }
        LMDBPersistence lmdb = openReadOnly(lmdbDir);
        try {
            assertThat(lmdb.getAmount(keys[0].getPublicKeyHashAsByteBuffer()), is(equalTo(Coin.ZERO)));
        } finally {
            lmdb.close();
        }
    }

    /** An import stopped by {@code interrupt()} leaves an incomplete database and must not be reported as done. */
    @Test
    public void addressFilesToLMDB_interruptedBeforeTheImport_doesNotReportTheImportAsDone() throws Exception {
        List<String> files = writeAddressFilesRoundRobin(base58P2PKHAddresses(), 2, "interrupted");
        CAddressFilesToLMDB config = new CAddressFilesToLMDB();
        config.addressesFiles.addAll(files);
        config.lmdbConfigurationWrite = new CLMDBConfigurationWrite();
        File lmdbFolder =
                Files.createDirectory(folder.resolve("lmdb-interrupted")).toFile();
        config.lmdbConfigurationWrite.lmdbDirectory = lmdbFolder.getAbsolutePath();
        AddressFilesToLMDB importer = new AddressFilesToLMDB(config);
        importer.interrupt();

        try (LogCaptor logCaptor = LogCaptor.forClass(AddressFilesToLMDB.class)) {
            importer.run();

            assertThat(logCaptor.getInfoLogs(), not(hasItem("... import done.")));
            assertThat(logCaptor.getWarnLogs(), hasItem(startsWith("... import interrupted")));
        }
    }

    /**
     * An import interrupted while a file is being read reports that file as interrupted, not as
     * finished. A log hook clears the run flag on the {@code "process <path>"} line, which the reader
     * logs right before it reads the file, so the reader leaves the file at its first loop check:
     * deterministic, without a second thread or a large file.
     */
    @Test
    public void addressFilesToLMDB_interruptedWhileReading_reportsTheFileAsInterruptedNotFinished() throws Exception {
        List<String> files = writeAddressFilesRoundRobin(base58P2PKHAddresses(), 1, "interrupted-reading");
        CAddressFilesToLMDB config = new CAddressFilesToLMDB();
        config.addressesFiles.addAll(files);
        config.lmdbConfigurationWrite = new CLMDBConfigurationWrite();
        File lmdbFolder = Files.createDirectory(folder.resolve("lmdb-interrupted-reading"))
                .toFile();
        config.lmdbConfigurationWrite.lmdbDirectory = lmdbFolder.getAbsolutePath();
        AddressFilesToLMDB importer = new AddressFilesToLMDB(config);

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(AddressFilesToLMDB.class);
        AppenderBase<ILoggingEvent> interruptOnProcess = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getFormattedMessage().startsWith("process ")) {
                    importer.interrupt();
                }
            }
        };
        try (LogCaptor logCaptor = LogCaptor.forClass(AddressFilesToLMDB.class)) {
            interruptOnProcess.setContext(logger.getLoggerContext());
            interruptOnProcess.start();
            logger.addAppender(interruptOnProcess);
            try {
                importer.run();
            } finally {
                logger.detachAppender(interruptOnProcess);
                interruptOnProcess.stop();
            }

            assertThat(logCaptor.getInfoLogs(), hasItem(startsWith("process ")));
            assertThat(logCaptor.getWarnLogs(), hasItem(startsWith("interrupted while reading ")));
            assertThat(logCaptor.getInfoLogs(), not(hasItem(startsWith("finished ("))));
            assertThat(logCaptor.getInfoLogs(), not(hasItem("... import done.")));
        }
    }

    /**
     * An aborted import must not close the LMDB environment while the writer is still inside a
     * transaction: the environment is unmapped by the close, and a write that goes on in it ends the JVM
     * with an access violation. The write is held up here, in place of the native one, and aborts the
     * import itself by interrupting the importing thread, so it is certainly in progress at that moment.
     */
    @Test
    public void addressFilesToLMDB_abortedDuringAWrite_closesThePersistenceOnlyAfterTheWriteEnded() throws Exception {
        // arrange
        CAddressFilesToLMDB config = new CAddressFilesToLMDB();
        config.addressesFiles.addAll(writeAddressFilesRoundRobin(base58P2PKHAddresses(), 1, "aborted-write"));
        config.writeBatchSize = 1;
        config.lmdbConfigurationWrite = new CLMDBConfigurationWrite();
        final Thread importingThread = Thread.currentThread();
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        AddressFilesToLMDB importer = new AddressFilesToLMDB(config) {
            @Override
            LMDBPersistence createPersistence(
                    CLMDBConfigurationWrite lmdbConfigurationWrite, PersistenceUtils persistenceUtils) {
                return new LMDBPersistence(lmdbConfigurationWrite, persistenceUtils) {
                    @Override
                    public void init() {}

                    @Override
                    public void putNewAmounts(List<ByteBuffer> hash160s, List<Coin> amounts) {
                        events.add("write started");
                        importingThread.interrupt();
                        try {
                            // until the abort has reached this thread; a native write does not notice it
                            new CountDownLatch(1).await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        Uninterruptibles.sleepUninterruptibly(HELD_UP_WRITE);
                        events.add("write ended");
                    }

                    @Override
                    public void close() {
                        events.add("closed");
                    }
                };
            }
        };

        // act
        assertThrows(UncheckedIOException.class, importer::run);
        final boolean interruptStatusKept = Thread.interrupted();

        // assert
        assertThat(events, contains("write started", "write ended", "closed"));
        assertThat(interruptStatusKept, is(true));
    }

    private List<String> base58P2PKHAddresses() {
        List<String> addresses = new ArrayList<>();
        for (P2PKH staticTestAddress : P2PKH.values()) {
            addresses.add(staticTestAddress.getPublicAddress());
        }
        return addresses;
    }

    private List<String> writeAddressFilesRoundRobin(List<String> addresses, int fileCount, String prefix)
            throws IOException {
        List<List<String>> buckets = new ArrayList<>();
        for (int i = 0; i < fileCount; i++) {
            buckets.add(new ArrayList<>());
        }
        for (int i = 0; i < addresses.size(); i++) {
            buckets.get(i % fileCount).add(addresses.get(i));
        }
        List<String> paths = new ArrayList<>();
        for (int i = 0; i < fileCount; i++) {
            File file = folder.resolve(prefix + "_" + i + ".txt").toFile();
            Files.write(file.toPath(), buckets.get(i));
            paths.add(file.getAbsolutePath());
        }
        return paths;
    }

    private File runImport(int threads, boolean useStaticAmount, List<String> files, String name) throws IOException {
        return runImport(threads, useStaticAmount, files, name, 10_000, 200_000);
    }

    private File runImport(
            int threads,
            boolean useStaticAmount,
            List<String> files,
            String name,
            int writeBatchSize,
            int queueCapacity)
            throws IOException {
        CAddressFilesToLMDB config = new CAddressFilesToLMDB();
        config.addressesFiles.addAll(files);
        config.threads = threads;
        config.writeBatchSize = writeBatchSize;
        config.queueCapacity = queueCapacity;
        config.lmdbConfigurationWrite = new CLMDBConfigurationWrite();
        config.lmdbConfigurationWrite.useStaticAmount = useStaticAmount;
        config.lmdbConfigurationWrite.staticAmount = 0L;
        File lmdbFolder = Files.createDirectory(folder.resolve("lmdb-" + name)).toFile();
        config.lmdbConfigurationWrite.lmdbDirectory = lmdbFolder.getAbsolutePath();
        new AddressFilesToLMDB(config).run();
        return lmdbFolder;
    }

    private LMDBPersistence openReadOnly(File lmdbDir) {
        CLMDBConfigurationReadOnly readOnly = new CLMDBConfigurationReadOnly();
        readOnly.lmdbDirectory = lmdbDir.getAbsolutePath();
        readOnly.addressLookupBackend = AddressLookupBackend.LMDB_ONLY;
        LMDBPersistence lmdb = new LMDBPersistence(readOnly, new PersistenceUtils(network));
        lmdb.init();
        return lmdb;
    }

    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="progress/ETA formatting">

    /** Duration formatting is locale-independent (no decimals), so exact strings can be asserted. */
    @Test
    public void formatDuration_rendersCompactHoursMinutesSeconds() {
        assertThat(AddressFilesToLMDB.formatDuration(0L), is(equalTo("0s")));
        assertThat(AddressFilesToLMDB.formatDuration(45L), is(equalTo("45s")));
        assertThat(AddressFilesToLMDB.formatDuration(60L), is(equalTo("1m 0s")));
        assertThat(AddressFilesToLMDB.formatDuration(125L), is(equalTo("2m 5s")));
        assertThat(AddressFilesToLMDB.formatDuration(3_600L), is(equalTo("1h 0m")));
        assertThat(AddressFilesToLMDB.formatDuration(8_100L), is(equalTo("2h 15m")));
        assertThat(AddressFilesToLMDB.formatDuration(-1L), is(equalTo("?")));
    }

    /**
     * Byte formatting uses the default locale's decimal separator (matching the rest of the log), so
     * assert the chosen unit rather than the exact decimal, which keeps the test locale-independent.
     */
    @Test
    public void humanBytes_picksTheRightUnit() {
        assertThat(AddressFilesToLMDB.humanBytes(0L), is(equalTo("0 B")));
        assertThat(AddressFilesToLMDB.humanBytes(512L), is(equalTo("512 B")));
        assertThat(AddressFilesToLMDB.humanBytes(1L << 10), containsString("KiB"));
        assertThat(AddressFilesToLMDB.humanBytes(1L << 20), containsString("MiB"));
        assertThat(AddressFilesToLMDB.humanBytes(1L << 30), containsString("GiB"));
        assertThat(AddressFilesToLMDB.humanBytes(58L << 30), containsString("GiB"));
    }

    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="interrupt() edge cases">

    @Test
    public void interrupt_withNoCurrentFile_doesNotThrow() {
        // arrange
        CAddressFilesToLMDB config = new CAddressFilesToLMDB();
        AddressFilesToLMDB importer = new AddressFilesToLMDB(config);

        // act - should not throw exception
        importer.interrupt();

        // assert - method completed without exception
    }

    // </editor-fold>
}
