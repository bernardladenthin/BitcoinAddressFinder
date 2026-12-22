// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.consumer;

import com.google.common.annotations.VisibleForTesting;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.ToString;
import net.ladenthin.bitcoinaddressfinder.configuration.AddressLookupBackend;
import net.ladenthin.bitcoinaddressfinder.configuration.CConsumerJava;
import net.ladenthin.bitcoinaddressfinder.configuration.CLMDBConfigurationReadOnly;
import net.ladenthin.bitcoinaddressfinder.configuration.GpuFilterType;
import net.ladenthin.bitcoinaddressfinder.constants.OpenClKernelConstants;
import net.ladenthin.bitcoinaddressfinder.core.BatchResult;
import net.ladenthin.bitcoinaddressfinder.core.FireAndForget;
import net.ladenthin.bitcoinaddressfinder.core.Hit;
import net.ladenthin.bitcoinaddressfinder.core.InterruptedRuntimeException;
import net.ladenthin.bitcoinaddressfinder.core.ResultListener;
import net.ladenthin.bitcoinaddressfinder.model.PublicKeyBytes;
import net.ladenthin.bitcoinaddressfinder.persistence.AddressIterable;
import net.ladenthin.bitcoinaddressfinder.persistence.AddressPresence;
import net.ladenthin.bitcoinaddressfinder.persistence.Persistence;
import net.ladenthin.bitcoinaddressfinder.persistence.PersistenceUtils;
import net.ladenthin.bitcoinaddressfinder.persistence.bloom.BloomFilterAccelerator;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BinaryFuse16AddressPresence;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BinaryFuse16GpuFilterData;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BinaryFuse8AddressPresence;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BinaryFuse8GpuFilterData;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BinaryFuseAccelerator;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BlockedBloomAccelerator;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BlockedBloomAddressPresence;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.HashSetAddressPresence;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.TruncatedLong64SortedArrayPresence;
import net.ladenthin.bitcoinaddressfinder.persistence.lmdb.LMDBPersistence;
import net.ladenthin.bitcoinaddressfinder.statistics.RuntimeStatistics;
import net.ladenthin.bitcoinaddressfinder.statistics.SlidingWindowRate;
import net.ladenthin.bitcoinaddressfinder.statistics.Statistics;
import net.ladenthin.bitcoinaddressfinder.util.KeyUtility;
import org.apache.commons.codec.binary.Hex;
import org.bitcoinj.base.LegacyAddress;
import org.bitcoinj.base.ScriptType;
import org.bitcoinj.crypto.ECKey;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single-process consumer that pulls candidate public keys from a queue and matches them
 * against the LMDB persistence layer.
 */
@ToString
public class ConsumerJava implements Consumer {

    /**
     * Marker for the {@link #consumeKeysRunner} poll loop's intentional
     * InterruptedException swallow. Cancellation is via {@link #shouldRun}, not via
     * {@link Thread#interrupt()}. Restoring the flag would make the next
     * {@link LinkedBlockingQueue#poll(long, TimeUnit)} call immediately re-throw,
     * producing a tight CPU loop until {@code shouldRun} also flips. The constant
     * is {@code false} so the if-branch is dead code (eliminated by the JIT) but
     * kept in source for readers and IDE navigation.
     */
    private static final boolean POLL_LOOP_RESTORES_INTERRUPT_FLAG = false;

    /** Log prefix for misses in trace-level logging. */
    public static final String MISS_PREFIX = "miss: Could not find the address: ";
    /** Log prefix for confirmed address hits. */
    public static final String HIT_PREFIX = "hit: Found the address: ";
    /** Log prefix for vanity-pattern matches. */
    public static final String VANITY_HIT_PREFIX = "vanity pattern match: ";
    /** Log prefix used by {@code safeLog} to record key details immediately on a hit. */
    public static final String HIT_SAFE_PREFIX = "hit: safe log: ";

    private static final Logger LOGGER = LoggerFactory.getLogger(ConsumerJava.class);

    /** Cadence, in seconds, at which the throughput sampler records an odometer sample. */
    private static final long RATE_SAMPLE_INTERVAL_SECONDS = 1L;

    private final KeyUtility keyUtility;
    /** Total number of address lookups performed. */
    protected final AtomicLong checkedKeys = new AtomicLong();
    /**
     * Cumulative time spent inside the persistence's {@code containsAddress} calls, in nanoseconds: a
     * lookup takes micro- to nanoseconds, so a millisecond clock measured almost every one as 0.
     */
    protected final AtomicLong checkedKeysSumOfTimeToCheckContains = new AtomicLong();
    /**
     * Number of consume cycles in which the consumer found no work and was therefore ready
     * for more — the keys queue was empty for the entire wait window (nothing drained and
     * the timed {@code poll} timed out).
     *
     * <p><b>A rising value is normal and healthy</b>, not a problem: an empty queue means
     * the CPU drains everything the producers generate and has spare capacity, ready to
     * consume the next batch immediately. For GPU scanning this counter climbing (with
     * {@code keysQueue} near empty) is the expected operating point. It is only worth
     * attention if you expected the producers to saturate the CPU and they do not, or if
     * <b>nothing</b> is producing (a stalled or misconfigured producer also shows up as a
     * consistently ready consumer, alongside zero throughput). The genuine bottleneck
     * warning is {@link #producerBlockedCount}.
     *
     * <p>Counted per consumer thread; with multiple threads this is a heuristic gauge,
     * not exact accounting.
     */
    protected final AtomicLong consumerReadyCount = new AtomicLong();
    /**
     * Number of times a producer reached a <b>full</b> keys queue when enqueuing a batch
     * (the bounded queue had no remaining capacity, so {@code put} must block until a
     * slot frees). A rising value means the consumer/CPU is too slow to drain what the
     * producers generate (CPU-bound). Stays near zero when the consumer keeps up. Sampled
     * at enqueue time across all producer threads; a heuristic gauge, not exact accounting.
     */
    protected final AtomicLong producerBlockedCount = new AtomicLong();
    /**
     * Shared runtime metrics sink. Producers write per-producer batch counts here and the
     * statistics line reads them; also exposes the live running-producer gauge. Excluded
     * from {@link ToString} — shared aggregate, not part of this consumer's identity.
     */
    @ToString.Exclude
    protected final RuntimeStatistics runtimeStatistics;
    /** Total number of address hits found so far. */
    protected final AtomicLong hits = new AtomicLong();
    /**
     * Wall-clock start time (epoch ms) of the consumer for statistics. Volatile so the
     * single write in {@link #startStatisticsTimer()} (caller thread) publishes to the
     * scheduled-executor task that reads it on every tick (fb-contrib AT_NONATOMIC_64BIT_PRIMITIVE).
     */
    protected volatile long startTime = 0;

    /** Consumer configuration. */
    protected final CConsumerJava consumerJava;

    // ScheduledExecutorService toString is verbose pool internals — not useful in aggregate logs.
    @ToString.Exclude
    private final ScheduledExecutorService scheduledExecutorService;

    /**
     * The persistence implementation; initialised in {@link #initLMDB()}. May be set to
     * {@code null} after population when the chosen accelerator does not require the
     * backing storage to stay open (see
     * {@link AddressPresence#requiresBackend()}).
     */
    protected @Nullable Persistence persistence;

    /**
     * Read-only presence chain the scan hot path queries through. Always non-null after
     * {@link #initLMDB()} returns; may be the LMDB instance itself ({@code LMDB_ONLY}),
     * a {@code BloomFilterAccelerator} wrapping it ({@code BLOOM}), or a self-contained
     * in-memory snapshot ({@code HASHSET}, {@code TRUNCATED_LONG_64}).
     */
    protected @Nullable AddressPresence lookup;

    /**
     * Whether {@link #initLMDB()} should build the Binary Fuse 8 GPU pre-filter payload.
     * Set by the engine ({@code Finder}) <em>before</em> {@link #initLMDB()} when any OpenCL
     * producer runs in compact mode. It must be decided up-front because the payload has to be
     * built while LMDB is still open — for a self-contained backend ({@code HASHSET},
     * {@code TRUNCATED_LONG_64}) {@link #initLMDB()} closes the env once the snapshot is built,
     * so a later build would have no source to read from.
     */
    private volatile boolean gpuFilterRequested = false;

    /**
     * The Binary Fuse 8 GPU-upload payload built by {@link #initLMDB()} when
     * {@link #gpuFilterRequested} is set. Held until the engine uploads it to the OpenCL
     * producers and then released via {@link #discardGpuFilterData()} so the (potentially
     * multi-GB) fingerprint array does not linger on the host for the whole session.
     */
    @ToString.Exclude
    private @Nullable BinaryFuse8GpuFilterData gpuFilterData;

    /**
     * The Binary Fuse 16 GPU-upload payload, built by {@link #initLMDB()} instead of
     * {@link #gpuFilterData} when the requested {@link GpuFilterType} is
     * {@link GpuFilterType#FUSE_16}. At most one of the two is ever non-{@code null}: the width is
     * chosen once, up-front, and building both would double a multi-GB allocation for no purpose.
     */
    @ToString.Exclude
    private @Nullable BinaryFuse16GpuFilterData gpuFilterData16;

    /**
     * Fingerprint width the GPU pre-filter payload is built for. Set by the engine alongside
     * {@link #gpuFilterRequested}, before {@link #initLMDB()} runs, from the OpenCL producer
     * configuration. Defaults to {@link GpuFilterType#FUSE_8} so a caller that only sets the
     * request flag keeps the previous behaviour exactly.
     */
    private volatile GpuFilterType gpuFilterType = GpuFilterType.FUSE_8;

    private final PersistenceUtils persistenceUtils;

    // List of Future<Void> for the in-flight consumer iterations; toString is identity-style noise.
    @ToString.Exclude
    private final List<Future<Void>> consumers = new ArrayList<>();

    /**
     * Queue of pending public-key batches; bounded by {@code consumerJava.queueSize}.
     *
     * <p>Excluded from {@link ToString} — dumping every queued {@code PublicKeyBytes[]}
     * batch would be log-killing.
     */
    @ToString.Exclude
    protected final LinkedBlockingQueue<QueuedBatch> keysQueue;

    /**
     * Sinks notified once per checked batch. Empty unless something was configured, in which case
     * nothing about the pipeline changes.
     */
    @ToString.Exclude
    private final List<ResultListener> resultListeners;

    /** Total number of vanity-pattern hits found so far. */
    protected final AtomicLong vanityHits = new AtomicLong();

    private final @Nullable Pattern vanityPattern;

    // Lifecycle flag — uninformative in aggregate toString.
    @ToString.Exclude
    private final AtomicBoolean shouldRun = new AtomicBoolean(true);

    /**
     * Set by {@link #interrupt()} before it closes the persistence. A lookup on a closed persistence
     * answers "absent", so a batch a worker finishes after this point was not really checked.
     */
    @ToString.Exclude
    private final AtomicBoolean persistenceClosed = new AtomicBoolean(false);

    /**
     * Returns the current value of the cancellation flag — {@code true} as long as no
     * one has asked this consumer to stop, {@code false} after {@link #interrupt()}.
     *
     * <p>This is the read side of the cancellation signal documented on the class
     * (the worker loop body is {@code while (shouldRun()) { ... }}). The return value
     * is the request/intent state of the flag, NOT a thread-liveness observation:
     * returning {@code true} does not guarantee the worker thread is currently
     * executing (it may not be started yet), and returning {@code false} does not
     * guarantee the worker thread has finished (it may still be mid-iteration). The
     * flag only reflects whether cancellation has been requested.
     *
     * <p>Exposed so tests can assert the pre-/post-{@code interrupt()} flag state.
     *
     * @return {@code true} while the cancellation flag is still set to "keep
     *     running", {@code false} once {@link #interrupt()} has flipped it
     */
    public boolean shouldRun() {
        return shouldRun.get();
    }

    // ExecutorService toString is verbose pool internals — not useful in aggregate logs.
    @ToString.Exclude
    private final ExecutorService consumeKeysExecutorService;

    /**
     * Creates a new consumer with default executors: a single-thread scheduler for the
     * stats logger and a fixed-size pool sized by {@code consumerJava.threads} for the
     * key-consumer workers.
     *
     * @param consumerJava     consumer configuration
     * @param keyUtility       cryptographic helper
     * @param persistenceUtils persistence helper used to construct the LMDB layer
     */
    public ConsumerJava(CConsumerJava consumerJava, KeyUtility keyUtility, PersistenceUtils persistenceUtils) {
        this(consumerJava, keyUtility, persistenceUtils, new RuntimeStatistics());
    }

    /**
     * Creates a new consumer with the shared metrics sink and the result listeners.
     *
     * @param consumerJava      consumer configuration
     * @param keyUtility        cryptographic helper
     * @param persistenceUtils  persistence helper used to construct the LMDB layer
     * @param runtimeStatistics shared runtime metrics sink (also written by the producers)
     * @param resultListeners   sinks notified once per checked batch
     */
    public ConsumerJava(
            CConsumerJava consumerJava,
            KeyUtility keyUtility,
            PersistenceUtils persistenceUtils,
            RuntimeStatistics runtimeStatistics,
            List<ResultListener> resultListeners) {
        this(
                consumerJava,
                keyUtility,
                persistenceUtils,
                runtimeStatistics,
                Executors.newSingleThreadScheduledExecutor(),
                Executors.newFixedThreadPool(consumerJava.threads),
                resultListeners);
    }

    /**
     * Creates a new consumer that reports every checked batch to the given listeners.
     *
     * @param consumerJava     consumer configuration
     * @param keyUtility       cryptographic helper
     * @param persistenceUtils persistence helper used to construct the LMDB layer
     * @param resultListeners  sinks notified once per checked batch
     */
    public ConsumerJava(
            CConsumerJava consumerJava,
            KeyUtility keyUtility,
            PersistenceUtils persistenceUtils,
            List<ResultListener> resultListeners) {
        this(
                consumerJava,
                keyUtility,
                persistenceUtils,
                new RuntimeStatistics(),
                Executors.newSingleThreadScheduledExecutor(),
                Executors.newFixedThreadPool(consumerJava.threads),
                resultListeners);
    }

    /**
     * Production constructor that injects the shared {@link RuntimeStatistics} so the
     * statistics line can report per-producer batch counts and the running-producer gauge.
     *
     * @param consumerJava     consumer configuration
     * @param keyUtility       cryptographic helper
     * @param persistenceUtils persistence helper used to construct the LMDB layer
     * @param runtimeStatistics shared runtime metrics sink (also written by the producers)
     */
    public ConsumerJava(
            CConsumerJava consumerJava,
            KeyUtility keyUtility,
            PersistenceUtils persistenceUtils,
            RuntimeStatistics runtimeStatistics) {
        this(
                consumerJava,
                keyUtility,
                persistenceUtils,
                runtimeStatistics,
                Executors.newSingleThreadScheduledExecutor(),
                Executors.newFixedThreadPool(consumerJava.threads),
                List.of());
    }

    /**
     * Test-friendly constructor that injects the runtime metrics and both executor services.
     *
     * <p>Production callers should use the 3- or 4-arg constructors above; this overload
     * exists so tests can substitute their own executors and assert on post-shutdown state
     * without reaching into the consumer's internal fields.
     *
     * @param consumerJava              consumer configuration
     * @param keyUtility                cryptographic helper
     * @param persistenceUtils          persistence helper used to construct the LMDB layer
     * @param runtimeStatistics         shared runtime metrics sink
     * @param scheduledExecutorService  scheduler used for the periodic stats logger
     * @param consumeKeysExecutorService pool used for the worker threads that drain the keys queue
     */
    @VisibleForTesting
    ConsumerJava(
            CConsumerJava consumerJava,
            KeyUtility keyUtility,
            PersistenceUtils persistenceUtils,
            RuntimeStatistics runtimeStatistics,
            ScheduledExecutorService scheduledExecutorService,
            ExecutorService consumeKeysExecutorService) {
        this(
                consumerJava,
                keyUtility,
                persistenceUtils,
                runtimeStatistics,
                scheduledExecutorService,
                consumeKeysExecutorService,
                List.of());
    }

    /**
     * Full constructor: injects the executors and the result listeners.
     *
     * @param consumerJava              consumer configuration
     * @param keyUtility                cryptographic helper
     * @param persistenceUtils          persistence helper used to construct the LMDB layer
     * @param runtimeStatistics         shared runtime metrics sink
     * @param scheduledExecutorService  scheduler used for the periodic stats logger
     * @param consumeKeysExecutorService pool used for the worker threads that drain the keys queue
     * @param resultListeners           sinks notified once per checked batch
     */
    ConsumerJava(
            CConsumerJava consumerJava,
            KeyUtility keyUtility,
            PersistenceUtils persistenceUtils,
            RuntimeStatistics runtimeStatistics,
            ScheduledExecutorService scheduledExecutorService,
            ExecutorService consumeKeysExecutorService,
            List<ResultListener> resultListeners) {
        this.consumerJava = consumerJava;
        this.keysQueue = new LinkedBlockingQueue<>(consumerJava.queueSize);
        this.resultListeners = List.copyOf(resultListeners);
        this.keyUtility = keyUtility;
        this.persistenceUtils = persistenceUtils;
        this.runtimeStatistics = runtimeStatistics;
        this.scheduledExecutorService = scheduledExecutorService;
        this.consumeKeysExecutorService = consumeKeysExecutorService;
        if (consumerJava.enableVanity && consumerJava.vanityPattern != null) {
            this.vanityPattern = Pattern.compile(consumerJava.vanityPattern);
        } else {
            vanityPattern = null;
        }
    }

    /**
     * Initialises the LMDB persistence layer and builds the address-lookup chain selected
     * by {@code consumerJava.lmdbConfigurationReadOnly.addressLookupBackend}.
     *
     * <p>If the chosen chain is self-contained
     * ({@link AddressPresence#requiresBackend()} returns {@code false}), the LMDB env is
     * closed and the {@code persistence} reference is dropped after the in-memory
     * snapshot is built; the on-disk store becomes eligible for garbage collection.
     *
     * @throws Exception if the LMDB env cannot be opened, the snapshot population fails,
     *     or the LMDB cannot be closed after population for self-contained backends
     */
    public void initLMDB() throws Exception {
        var cfg = consumerJava.lmdbConfigurationReadOnly;
        if (cfg.disableAddressLookup && !gpuFilterRequested) {
            // Nothing reads from LMDB: address lookup is disabled and no GPU pre-filter has to be
            // built from the database. Skip opening the env entirely so the scan can run with no
            // database on disk (a pure key-generation benchmark, or the tuner's paste-ready config
            // before a database exists). Opening it here would fail when lmdbDirectory is absent,
            // which is exactly what disabling the lookup is meant to allow.
            LOGGER.info("Address lookup is disabled and no GPU pre-filter is requested; skipping LMDB open."
                    + " Every address is reported as absent.");
            lookup = AbsentAddressPresence.INSTANCE;
            persistence = null;
            return;
        }
        LMDBPersistence lmdb = new LMDBPersistence(cfg, persistenceUtils);
        lmdb.init();
        persistence = lmdb;

        AddressPresence chain = buildLookupChain(lmdb, cfg.addressLookupBackend, cfg.bloomFilterFpp, cfg);
        lookup = chain;

        // Build the GPU pre-filter payload now, while LMDB is guaranteed open. This must happen
        // before the self-contained close below, otherwise a HASHSET/TRUNCATED_LONG_64 backend
        // would have already released the only source the filter can be built from.
        if (gpuFilterRequested) {
            if (gpuFilterType == GpuFilterType.FUSE_16) {
                gpuFilterData16 = computeGpuFilterPayload16(chain, lmdb);
            } else {
                gpuFilterData = computeGpuFilterPayload(chain, lmdb);
            }
        }

        if (!chain.requiresBackend()) {
            LOGGER.info(
                    "Address lookup backend {} is self-contained; closing LMDB env to release on-disk resources.",
                    cfg.addressLookupBackend);
            lmdb.close();
            persistence = null;
        }
    }

    /**
     * Initialises this consumer against an already-built presence lookup, instead of opening LMDB.
     *
     * <p>Alternative entry point to {@link #initLMDB()} for callers that legitimately have no
     * database: the {@code TuneConfiguration} command measures pipeline throughput with a filter
     * sized to the database the operator <em>intends</em> to use, which need not exist yet. Without
     * this seam such a caller would have to fabricate an empty scratch LMDB purely to satisfy
     * {@link #initLMDB()} — a directory written and deleted for no reason, whose emptiness would
     * then also mis-size any GPU filter payload built from it.
     *
     * <p>{@link #persistence} is deliberately left {@code null}: there is nothing to close, and
     * {@link #interrupt()} already treats a null persistence as "nothing to release". The supplied
     * lookup's lifecycle belongs to the caller.
     *
     * <p>Not a substitute for {@link #initLMDB()} in a scan: no GPU filter payload is built here,
     * because a caller that supplies its own lookup necessarily also owns whatever it wants
     * uploaded to the device.
     *
     * @param lookup the presence lookup the scan hot path should query
     */
    public void initWithLookup(AddressPresence lookup) {
        this.lookup = lookup;
    }

    /**
     * An {@link AddressPresence} that reports every address as absent, used when address lookup is
     * disabled and no database is opened. Self-contained, so it never needs a backend and nothing has
     * to be closed after a scan.
     */
    private enum AbsentAddressPresence implements AddressPresence {
        INSTANCE;

        @Override
        public boolean containsAddress(ByteBuffer hash160) {
            return false;
        }

        @Override
        public boolean requiresBackend() {
            return false;
        }
    }

    /**
     * Returns the running total of address lookups performed by this consumer.
     *
     * <p>One <em>address</em>, not one candidate key: the scan checks both the compressed and the
     * uncompressed hash160 of every key, so a saturated pipeline advances this by two per candidate,
     * and by three with {@link CConsumerJava#enableP2shP2wpkh}.
     * Exposed so the {@code TuneConfiguration} command can read net throughput from the same
     * odometer the statistics line renders, rather than introducing a parallel counter that could
     * disagree with the log.
     *
     * @return the number of address lookups performed since this consumer started
     */
    public long getCheckedKeys() {
        return checkedKeys.get();
    }

    /**
     * Returns how many address lookups one candidate key stands for: its uncompressed and its compressed hash160,
     * and with {@link CConsumerJava#enableP2shP2wpkh} its nested SegWit script hash.
     *
     * @return {@code 2}, or {@code 3} with the nested SegWit lookup
     */
    @VisibleForTesting
    int getLookupsPerCandidate() {
        return consumerJava.enableP2shP2wpkh ? 3 : 2;
    }

    /**
     * Requests (or clears the request for) the Binary Fuse 8 GPU pre-filter to be built during
     * {@link #initLMDB()}. Must be called <em>before</em> {@link #initLMDB()}.
     *
     * <p>The engine sets this when any OpenCL producer runs in compact mode. The decision has to
     * be made up-front because the payload is built while LMDB is still open; for a self-contained
     * backend {@link #initLMDB()} closes the env afterwards, so a later build would find no source.
     *
     * @param requested {@code true} to build the GPU filter payload in {@link #initLMDB()}
     */
    public void setGpuFilterRequested(boolean requested) {
        this.gpuFilterRequested = requested;
    }

    /**
     * Returns the Binary Fuse 8 GPU-upload payload built by {@link #initLMDB()}, if it was
     * requested via {@link #setGpuFilterRequested(boolean)} before init.
     *
     * <p>The GPU pre-filter and the CPU lookup are deliberately decoupled: the CPU lookup may be
     * {@code LMDB_ONLY} (exact, no CPU-side filter) while the GPU still runs a Fuse-8 filter to
     * shrink the GPU&#x2192;CPU transfer. The filter is a transient artifact for VRAM upload — it
     * is <em>not</em> the lookup, so survivors of the GPU pre-filter are verified directly against
     * LMDB and never "double filtered".
     *
     * @return the Binary Fuse 8 GPU-upload payload, or {@link Optional#empty()} if it was not
     *     requested, has already been discarded, or {@link #initLMDB()} has not run
     */
    public Optional<BinaryFuse8GpuFilterData> getGpuFilterData() {
        return Optional.ofNullable(gpuFilterData);
    }

    /**
     * Releases the host-side reference to the GPU filter payload after the engine has uploaded it
     * to the OpenCL producers. The producers free their own copy once it is in VRAM, so dropping
     * this reference lets the (potentially multi-GB) fingerprint array be garbage-collected
     * instead of lingering for the whole session.
     */
    public void discardGpuFilterData() {
        gpuFilterData = null;
        gpuFilterData16 = null;
    }

    /**
     * Selects the fingerprint width of the GPU pre-filter payload built by {@link #initLMDB()}.
     * Must be called <em>before</em> {@link #initLMDB()}, for the same reason as
     * {@link #setGpuFilterRequested(boolean)}: the payload is built while LMDB is still open.
     *
     * <p>Only one width is built. Which one has to be known up-front because a Binary Fuse filter
     * over the full address set is a multi-GB allocation and a full LMDB scan; speculatively
     * building both would double both costs to discard one of them.
     *
     * @param type the fingerprint width to build; {@link GpuFilterType#FUSE_8} by default
     */
    public void setGpuFilterType(GpuFilterType type) {
        this.gpuFilterType = type;
    }

    /**
     * Returns the Binary Fuse 16 GPU-upload payload built by {@link #initLMDB()}, if the requested
     * {@link GpuFilterType} was {@link GpuFilterType#FUSE_16}.
     *
     * <p>A separate accessor from {@link #getGpuFilterData()} rather than a common return type: the
     * two payloads are not interchangeable, and confusing them on the upload path yields silent
     * false negatives rather than a failure. The caller asks for the width it intends to probe.
     *
     * @return the Binary Fuse 16 GPU-upload payload, or {@link Optional#empty()} if a 16-bit filter
     *     was not requested, has already been discarded, or {@link #initLMDB()} has not run
     */
    public Optional<BinaryFuse16GpuFilterData> getGpuFilterData16() {
        return Optional.ofNullable(gpuFilterData16);
    }

    /**
     * Builds the Binary Fuse 8 GPU-upload payload from the still-open LMDB env. Reuses the CPU
     * lookup's filter if the backend is {@code BINARY_FUSE_8} (avoiding a second full LMDB scan);
     * otherwise builds a fresh transient filter from the LMDB address stream.
     *
     * @param chain the lookup chain just built by {@link #initLMDB()}
     * @param lmdb  the open LMDB persistence (also an {@link AddressIterable} source)
     * @return the GPU-upload payload (never {@code null})
     */
    private static BinaryFuse8GpuFilterData computeGpuFilterPayload(AddressPresence chain, AddressIterable lmdb) {
        if (chain instanceof BinaryFuseAccelerator accelerator) {
            Optional<BinaryFuse8GpuFilterData> existing = accelerator.getGpuFilterData();
            if (existing.isPresent()) {
                return existing.get();
            }
        }
        return BinaryFuse8AddressPresence.populateFrom(lmdb).toGpuFilterData();
    }

    /**
     * Binary Fuse 16 counterpart of {@link #computeGpuFilterPayload(AddressPresence,
     * AddressIterable)}. Reuses the CPU lookup's filter only when the backend is
     * {@code BINARY_FUSE_16} — i.e. when the widths actually match — and otherwise builds a fresh
     * transient 16-bit filter from the LMDB address stream.
     *
     * <p>The reuse branch is deliberately width-exact. A {@code BINARY_FUSE_8} CPU lookup cannot be
     * reused here even though it is also a {@link BinaryFuseAccelerator}: its 8-bit slots are a
     * different filter, and uploading them to be probed as 16-bit would silently miss stored
     * addresses.
     *
     * @param chain the lookup chain just built by {@link #initLMDB()}
     * @param lmdb  the open LMDB persistence (also an {@link AddressIterable} source)
     * @return the 16-bit GPU-upload payload (never {@code null})
     */
    private static BinaryFuse16GpuFilterData computeGpuFilterPayload16(AddressPresence chain, AddressIterable lmdb) {
        if (chain instanceof BinaryFuseAccelerator accelerator) {
            Optional<BinaryFuse16GpuFilterData> existing = accelerator.getGpuFilterData16();
            if (existing.isPresent()) {
                return existing.get();
            }
        }
        return BinaryFuse16AddressPresence.populateFrom(lmdb).toGpuFilterData();
    }

    /** Honours the configured blocked-Bloom geometry, falling back to the defaults when unset. */
    private static BlockedBloomAddressPresence buildBlockedBloom(LMDBPersistence lmdb, CLMDBConfigurationReadOnly cfg) {
        if (cfg.blockedBloomBitsPerEntry > 0 && cfg.blockedBloomK > 0) {
            return BlockedBloomAddressPresence.populateFrom(lmdb, cfg.blockedBloomK, cfg.blockedBloomBitsPerEntry);
        }
        return BlockedBloomAddressPresence.populateFrom(lmdb);
    }

    private static AddressPresence buildLookupChain(
            LMDBPersistence lmdb, AddressLookupBackend choice, double bloomFpp, CLMDBConfigurationReadOnly cfg) {
        return switch (choice) {
            case LMDB_ONLY -> lmdb;
            case BLOOM -> BloomFilterAccelerator.populateFrom(lmdb, lmdb, bloomFpp);
            case HASHSET -> HashSetAddressPresence.populateFrom(lmdb);
            case TRUNCATED_LONG_64 -> TruncatedLong64SortedArrayPresence.populateFrom(lmdb);
            case BINARY_FUSE_8 -> new BinaryFuseAccelerator(BinaryFuse8AddressPresence.populateFrom(lmdb), lmdb);
            case BINARY_FUSE_16 -> new BinaryFuseAccelerator(BinaryFuse16AddressPresence.populateFrom(lmdb), lmdb);
            case BLOCKED_BLOOM -> new BlockedBloomAccelerator(buildBlockedBloom(lmdb, cfg), lmdb);
        };
    }

    /**
     * Starts the periodic statistics-printing scheduler plus the throughput sampler that feeds the
     * trailing windowed keys/second rate. Both tasks run on the same single-thread scheduler.
     */
    @FireAndForget("scheduler shutdown via interrupt() drives both tasks' stop")
    @SuppressWarnings("FutureReturnValueIgnored")
    public void startStatisticsTimer() {
        long period = consumerJava.printStatisticsEveryNSeconds;
        if (period <= 0) {
            throw new IllegalArgumentException(
                    "consumerJava.printStatisticsEveryNSeconds must be > 0 but was " + period);
        }
        long rateWindowSeconds = consumerJava.statisticsRateWindowSeconds;
        if (rateWindowSeconds <= 0) {
            throw new IllegalArgumentException(
                    "consumerJava.statisticsRateWindowSeconds must be > 0 but was " + rateWindowSeconds);
        }
        long rateWindowMillis = rateWindowSeconds * 1_000L;

        // Two trailing-window rate estimators sharing the same window and sampled at the same instant,
        // so the checked (post-filter) and generated (pre-filter) rates come from the same window.
        final SlidingWindowRate keysRateWindow = new SlidingWindowRate(rateWindowMillis);
        final SlidingWindowRate generatedRateWindow = new SlidingWindowRate(rateWindowMillis);

        startTime = System.currentTimeMillis();

        // Sampler: record an odometer sample once per second and evict samples older than the
        // window. Sampling only begins once keys actually flow, so the one-time startup dead time
        // (filter build, kernel compile) never contaminates the window.
        scheduledExecutorService.scheduleAtFixedRate(
                () -> {
                    long keysNow = checkedKeys.get();
                    if (keysNow == 0L) {
                        return;
                    }
                    long now = System.currentTimeMillis();
                    // Sample both odometers at the same instant: checked (post-filter, reaching LMDB)
                    // and generated (pre-filter, the producers' total output), so both windowed rates
                    // come from the same trailing window.
                    keysRateWindow.sample(now, keysNow);
                    generatedRateWindow.sample(now, runtimeStatistics.getGeneratedKeys());
                },
                RATE_SAMPLE_INTERVAL_SECONDS,
                RATE_SAMPLE_INTERVAL_SECONDS,
                TimeUnit.SECONDS);

        // Printer: emit the statistics line every period, using the current windowed rate.
        scheduledExecutorService.scheduleAtFixedRate(
                () -> {
                    long now = System.currentTimeMillis();
                    long keysNow = checkedKeys.get();
                    long generatedNow = runtimeStatistics.getGeneratedKeys();
                    double rate = keysRateWindow.ratePerSecond(now, keysNow);
                    double generatedRate = generatedRateWindow.ratePerSecond(now, generatedNow);
                    long uptime = Math.max(now - startTime, 1);

                    String message = new Statistics()
                            .createStatisticsMessage(
                                    uptime,
                                    keysNow,
                                    rate,
                                    generatedNow,
                                    generatedRate,
                                    getLookupsPerCandidate(),
                                    rateWindowSeconds,
                                    checkedKeysSumOfTimeToCheckContains.get(),
                                    runtimeStatistics.generatedKeysByProducerSnapshot(),
                                    runtimeStatistics.getRunningProducers(),
                                    runningConsumerCount(),
                                    consumerReadyCount.get(),
                                    producerBlockedCount.get(),
                                    keysQueue.size(),
                                    hits.get());

                    // log the information
                    LOGGER.info(message);
                },
                period,
                period,
                TimeUnit.SECONDS);
    }

    @Override
    public void startConsumer() {
        LOGGER.debug("Starting {} consumer threads...", consumerJava.threads);
        for (int i = 0; i < consumerJava.threads; i++) {
            consumers.add(consumeKeysExecutorService.submit(() -> {
                consumeKeysRunner();
                return null;
            }));
        }
        LOGGER.debug("Successfully started {} consumer threads.", consumers.size());
    }

    /**
     * This method runs in multiple threads.
     */
    private void consumeKeysRunner() {
        LOGGER.info("start consumeKeysRunner");
        final ByteBuffer threadLocalReuseableByteBuffer =
                ByteBuffer.allocateDirect(OpenClKernelConstants.RIPEMD160_HASH_NUM_BYTES);

        while (shouldRun.get()) {
            try {
                consumeOneCycle(threadLocalReuseableByteBuffer);
            } catch (InterruptedException e) {
                LOGGER.warn("Consumer poll loop interrupted; relying on shouldRun for shutdown.", e);
                if (POLL_LOOP_RESTORES_INTERRUPT_FLAG) {
                    Thread.currentThread().interrupt();
                }
            } catch (Exception e) {
                // log every Exception because it's hard to debug and we do not break down the thread loop
                LOGGER.error("Error in consumeKeysRunner().", e);
            }
        }

        // The producers stop before the consumer does, so what is still queued is the last of the
        // work -- the end of a finite range, the last lines of a secrets file. interrupt() waits
        // awaitQueueEmptySeconds for exactly this drain; leaving the loop without it dropped those
        // batches unchecked.
        try {
            consumeKeys(threadLocalReuseableByteBuffer);
        } catch (Exception e) {
            LOGGER.error("Error while draining the keys queue at shutdown.", e);
        }

        LOGGER.info("end consumeKeysRunner");
    }

    /**
     * Runs a single drain-and-wait cycle of {@link #consumeKeysRunner()}: first drains
     * every batch already queued, then waits up to {@code queuePollTimeoutMillis} for one
     * more. A cycle is counted as <b>ready</b> (see {@link #consumerReadyCount}) when it
     * did no work at all — nothing was drained and the timed wait returned nothing — which
     * means the consumer emptied the queue and is ready for more work (normal/healthy; the
     * CPU is keeping up with the producers).
     *
     * <p>Extracted from the run loop so the ready/idle accounting can be unit-tested
     * directly with a pre-filled or empty queue, without spawning the consumer threads.
     *
     * @param threadLocalReuseableByteBuffer thread-local buffer reused across address lookups
     * @return {@code true} if this cycle was ready for work (queue empty, no work done),
     *     {@code false} otherwise
     * @throws InterruptedException if the timed wait is interrupted (shutdown)
     */
    @VisibleForTesting
    boolean consumeOneCycle(ByteBuffer threadLocalReuseableByteBuffer) throws InterruptedException {
        long drained = consumeKeys(threadLocalReuseableByteBuffer);
        // Wait for the next batch instead of an unconditional sleep — wakes the instant a
        // producer enqueues, so queuePollTimeoutMillis is the max idle wait window per
        // cycle, not a fixed back-off.
        QueuedBatch next = keysQueue.poll(consumerJava.queuePollTimeoutMillis, TimeUnit.MILLISECONDS);
        if (next != null) {
            processBatch(next, threadLocalReuseableByteBuffer);
        }
        boolean readyForWork = drained == 0 && next == null;
        if (readyForWork) {
            consumerReadyCount.incrementAndGet();
        }
        return readyForWork;
    }

    /**
     * Drains and processes every batch currently in the keys queue using non-blocking
     * polls, returning once the queue is momentarily empty.
     *
     * @param threadLocalReuseableByteBuffer thread-local buffer reused across address lookups
     * @return the number of batches drained and processed in this call
     */
    long consumeKeys(ByteBuffer threadLocalReuseableByteBuffer) {
        LOGGER.trace("consumeKeys");
        long drained = 0;
        QueuedBatch publicKeyBytesArray = keysQueue.poll();
        while (publicKeyBytesArray != null) {
            processBatch(publicKeyBytesArray, threadLocalReuseableByteBuffer);
            drained++;
            publicKeyBytesArray = keysQueue.poll();
        }
        return drained;
    }

    /**
     * Processes a single batch of public keys: address lookup, hit logging, optional
     * vanity matching. Extracted so {@link #consumeKeysRunner()} can dispatch the
     * batch returned by its timed wait between drain cycles without re-entering the
     * non-blocking drain loop in {@link #consumeKeys(ByteBuffer)}.
     *
     * @param queuedBatch                      the batch to process, with the base it was expanded from
     * @param threadLocalReuseableByteBuffer   thread-local buffer reused across address lookups
     */
    private void processBatch(QueuedBatch queuedBatch, ByteBuffer threadLocalReuseableByteBuffer) {
        final PublicKeyBytes[] publicKeyBytesArray = queuedBatch.keys();
        // Collected rather than only logged, so the batch can be reported as a whole below.
        final List<Hit> batchHits = new ArrayList<>();
        for (PublicKeyBytes publicKeyBytes : publicKeyBytesArray) {
            if (publicKeyBytes.isOutsidePrivateKeyRange()) {
                continue;
            }

            byte[] hash160Uncompressed = publicKeyBytes.getUncompressedKeyHash();
            boolean containsAddressUncompressed = containsAddress(threadLocalReuseableByteBuffer, hash160Uncompressed);

            byte[] hash160Compressed = publicKeyBytes.getCompressedKeyHash();
            boolean containsAddressCompressed = containsAddress(threadLocalReuseableByteBuffer, hash160Compressed);

            // The third hash: a nested SegWit (3…) address carries the hash of a redeem script, not of the key.
            boolean containsAddressP2shP2wpkh = consumerJava.enableP2shP2wpkh
                    && containsAddress(threadLocalReuseableByteBuffer, publicKeyBytes.getP2shP2wpkhScriptHash());

            if (consumerJava.runtimePublicKeyCalculationCheck) {
                publicKeyBytes.runtimePublicKeyCalculationCheck();
            }

            if (containsAddressUncompressed) {
                // immediately log the secret
                safeLog(publicKeyBytes, hash160Uncompressed, hash160Compressed);
                hits.incrementAndGet();
                ECKey ecKeyUncompressed = ECKey.fromPrivateAndPrecalculatedPublic(
                        publicKeyBytes.getSecretKey().toByteArray(), publicKeyBytes.getUncompressed());
                String hitMessageUncompressed = HIT_PREFIX + keyUtility.createKeyDetails(ecKeyUncompressed);
                LOGGER.info(hitMessageUncompressed);
                batchHits.add(toHit(publicKeyBytes, hash160Uncompressed, ecKeyUncompressed, false, false));
            }

            if (containsAddressCompressed) {
                // immediately log the secret
                safeLog(publicKeyBytes, hash160Uncompressed, hash160Compressed);
                hits.incrementAndGet();
                ECKey ecKeyCompressed = ECKey.fromPrivateAndPrecalculatedPublic(
                        publicKeyBytes.getSecretKey().toByteArray(), publicKeyBytes.getCompressed());
                String hitMessageCompressed = HIT_PREFIX + keyUtility.createKeyDetails(ecKeyCompressed);
                LOGGER.info(hitMessageCompressed);
                batchHits.add(toHit(publicKeyBytes, hash160Compressed, ecKeyCompressed, true, false));
            }

            if (containsAddressP2shP2wpkh) {
                // immediately log the secret
                safeLog(publicKeyBytes, hash160Uncompressed, hash160Compressed);
                byte[] p2shP2wpkhScriptHash = publicKeyBytes.getP2shP2wpkhScriptHash();
                LOGGER.info(HIT_SAFE_PREFIX + "p2shP2wpkhScriptHash: " + Hex.encodeHexString(p2shP2wpkhScriptHash));
                hits.incrementAndGet();
                ECKey ecKeyCompressed = ECKey.fromPrivateAndPrecalculatedPublic(
                        publicKeyBytes.getSecretKey().toByteArray(), publicKeyBytes.getCompressed());
                String p2shP2wpkhAddress = LegacyAddress.fromScriptHash(keyUtility.network(), p2shP2wpkhScriptHash)
                        .toString();
                String hitMessageP2shP2wpkh = HIT_PREFIX + "P2SH-P2WPKH address: [" + p2shP2wpkhAddress + "] "
                        + "scriptHashHex: [" + Hex.encodeHexString(p2shP2wpkhScriptHash) + "] "
                        + keyUtility.createKeyDetails(ecKeyCompressed);
                LOGGER.info(hitMessageP2shP2wpkh);
                batchHits.add(new Hit(
                        publicKeyBytes.getSecretKey(),
                        Hex.encodeHexString(p2shP2wpkhScriptHash),
                        p2shP2wpkhAddress,
                        true,
                        false));
            }

            if (consumerJava.enableVanity) {
                var localVanityPattern = Objects.requireNonNull(vanityPattern);
                String uncompressedKeyHashAsBase58 = publicKeyBytes.getUncompressedKeyHashAsBase58(keyUtility);
                Matcher uncompressedKeyHashAsBase58Matcher = localVanityPattern.matcher(uncompressedKeyHashAsBase58);
                if (uncompressedKeyHashAsBase58Matcher.matches()) {
                    // immediately log the secret
                    safeLog(publicKeyBytes, hash160Uncompressed, hash160Compressed);
                    vanityHits.incrementAndGet();
                    ECKey ecKeyUncompressed = ECKey.fromPrivateAndPrecalculatedPublic(
                            publicKeyBytes.getSecretKey().toByteArray(), publicKeyBytes.getUncompressed());
                    String vanityHitMessageUncompressed =
                            VANITY_HIT_PREFIX + keyUtility.createKeyDetails(ecKeyUncompressed);
                    LOGGER.info(vanityHitMessageUncompressed);
                    batchHits.add(toHit(publicKeyBytes, hash160Uncompressed, ecKeyUncompressed, false, true));
                }

                String compressedKeyHashAsBase58 = publicKeyBytes.getCompressedKeyHashAsBase58(keyUtility);
                Matcher compressedKeyHashAsBase58Matcher = vanityPattern.matcher(compressedKeyHashAsBase58);
                if (compressedKeyHashAsBase58Matcher.matches()) {
                    // immediately log the secret
                    safeLog(publicKeyBytes, hash160Uncompressed, hash160Compressed);
                    vanityHits.incrementAndGet();
                    ECKey ecKeyCompressed = ECKey.fromPrivateAndPrecalculatedPublic(
                            publicKeyBytes.getSecretKey().toByteArray(), publicKeyBytes.getCompressed());
                    String vanityHitMessageCompressed =
                            VANITY_HIT_PREFIX + keyUtility.createKeyDetails(ecKeyCompressed);
                    LOGGER.info(vanityHitMessageCompressed);
                    batchHits.add(toHit(publicKeyBytes, hash160Compressed, ecKeyCompressed, true, true));
                }
            }

            if (!containsAddressUncompressed && !containsAddressCompressed && !containsAddressP2shP2wpkh) {
                if (LOGGER.isTraceEnabled()) {
                    ECKey ecKeyUncompressed = ECKey.fromPrivateAndPrecalculatedPublic(
                            publicKeyBytes.getSecretKey().toByteArray(), publicKeyBytes.getUncompressed());
                    String missMessageUncompressed = MISS_PREFIX + keyUtility.createKeyDetails(ecKeyUncompressed);
                    LOGGER.trace(missMessageUncompressed);

                    ECKey ecKeyCompressed = ECKey.fromPrivateAndPrecalculatedPublic(
                            publicKeyBytes.getSecretKey().toByteArray(), publicKeyBytes.getCompressed());
                    String missMessageCompressed = MISS_PREFIX + keyUtility.createKeyDetails(ecKeyCompressed);
                    LOGGER.trace(missMessageCompressed);
                }
            }
        }

        // A worker still busy when interrupt() gave up waiting ran (part of) these lookups against
        // the closed persistence, which answers "absent": the batch was not checked.
        if (persistenceClosed.get()) {
            LOGGER.warn(
                    "Batch of {} keys (secret base {}) was checked after the persistence was closed at shutdown"
                            + " and is not reported as checked.",
                    publicKeyBytesArray.length,
                    String.valueOf(queuedBatch.secretBase()));
            return;
        }

        // One event per batch, emitted after the checks so it is exact. Reported even when
        // nothing was found: a client sweeping a range needs 'checked, empty' to be
        // distinguishable from 'never checked'.
        notifyResultListeners(new BatchResult(queuedBatch.secretBase(), publicKeyBytesArray.length, batchHits));
    }

    /**
     * Builds the reportable form of a hit.
     *
     * @param publicKeyBytes the candidate that matched
     * @param hash160        the matching address hash
     * @param ecKey          the key pair for the matching representation
     * @param compressed     whether the compressed representation matched
     * @param vanity         whether this was a vanity-pattern match rather than a database hit
     * @return the hit as reported to the result listeners
     */
    private Hit toHit(PublicKeyBytes publicKeyBytes, byte[] hash160, ECKey ecKey, boolean compressed, boolean vanity) {
        return new Hit(
                publicKeyBytes.getSecretKey(),
                Hex.encodeHexString(hash160),
                ecKey.toAddress(ScriptType.P2PKH, keyUtility.network()).toString(),
                compressed,
                vanity);
    }

    /**
     * Reports a checked batch to every configured listener.
     *
     * <p>A listener that throws must not take the scan down with it: this runs on the worker thread
     * that drains the key queue, and the batch has already been checked by the time we get here.
     *
     * @param batchResult the outcome to report
     */
    private void notifyResultListeners(BatchResult batchResult) {
        for (ResultListener resultListener : resultListeners) {
            try {
                resultListener.onBatchChecked(batchResult);
            } catch (RuntimeException e) {
                LOGGER.error("Result listener failed; continuing the scan.", e);
            }
        }
    }

    /**
     * Looks up the given hash160 in the persistence layer, reusing the supplied buffer.
     *
     * @param threadLocalReuseableByteBuffer a thread-local buffer to avoid allocation per lookup
     * @param hash160                        the 20-byte address hash to look up
     * @return {@code true} if the address is present in the database
     */
    public boolean containsAddress(ByteBuffer threadLocalReuseableByteBuffer, byte[] hash160) {
        threadLocalReuseableByteBuffer.rewind();
        threadLocalReuseableByteBuffer.put(hash160);
        threadLocalReuseableByteBuffer.flip();
        return containsAddress(threadLocalReuseableByteBuffer);
    }

    /**
     * Logs key information in a safe and robust way to avoid losing critical data
     * in case of a runtime exception.
     * <p>
     * The primary goal of this method is to ensure that if a valid secret key (i.e., a hit)
     * is found, its corresponding BigInteger value is immediately logged. Since logging a
     * BigInteger is unlikely to fail, this is the first and most essential piece of information.
     * <p>
     * Logging additional details such as the uncompressed/compressed public keys and their
     * hash160 values may theoretically trigger runtime exceptions (e.g., due to malformed data
     * or encoding issues). To mitigate the risk of losing the crucial secret value in such rare
     * cases, it is logged first.
     * <p>
     * All logs are prefixed consistently with {@code HIT_SAFE_PREFIX} to make hits easily searchable.
     *
     * @param publicKeyBytes         the public key bytes wrapper
     * @param hash160Uncompressed    the hash160 of the uncompressed public key
     * @param hash160Compressed      the hash160 of the compressed public key
     */
    private void safeLog(PublicKeyBytes publicKeyBytes, byte[] hash160Uncompressed, byte[] hash160Compressed) {
        LOGGER.info(HIT_SAFE_PREFIX + "publicKeyBytes.getSecretKey(): " + publicKeyBytes.getSecretKey());
        LOGGER.info(HIT_SAFE_PREFIX + "publicKeyBytes.getUncompressed(): "
                + Hex.encodeHexString(publicKeyBytes.getUncompressed()));
        LOGGER.info(HIT_SAFE_PREFIX + "publicKeyBytes.getCompressed(): "
                + Hex.encodeHexString(publicKeyBytes.getCompressed()));
        LOGGER.info(HIT_SAFE_PREFIX + "hash160Uncompressed: " + Hex.encodeHexString(hash160Uncompressed));
        LOGGER.info(HIT_SAFE_PREFIX + "hash160Compressed: " + Hex.encodeHexString(hash160Compressed));
    }

    private boolean containsAddress(ByteBuffer hash160AsByteBuffer) {
        long timeBefore = System.nanoTime();
        if (LOGGER.isTraceEnabled()) {
            LOGGER.trace("Time before lookup.containsAddress: " + timeBefore);
        }
        AddressPresence localLookup = Objects.requireNonNull(lookup);
        boolean containsAddress = localLookup.containsAddress(hash160AsByteBuffer);
        long timeAfter = System.nanoTime();
        long timeDelta = timeAfter - timeBefore;
        checkedKeys.incrementAndGet();
        checkedKeysSumOfTimeToCheckContains.addAndGet(timeDelta);
        if (LOGGER.isTraceEnabled()) {
            LOGGER.trace("Time after lookup.containsAddress: " + timeAfter);
            LOGGER.trace("Time delta: " + timeDelta);
        }
        return containsAddress;
    }

    @Override
    public void consumeKeys(PublicKeyBytes[] publicKeyBytes, @Nullable BigInteger secretBase)
            throws InterruptedException {
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("keysQueue.put(publicKeyBytes) with length: " + publicKeyBytes.length);
        }

        if (keysQueue.remainingCapacity() == 0) {
            // The bounded queue is full, so the following put() will block this producer
            // until the consumer frees a slot. A rising count means the consumer/CPU is
            // the bottleneck (cannot drain as fast as producers generate).
            producerBlockedCount.incrementAndGet();
        }
        keysQueue.put(new QueuedBatch(publicKeyBytes, secretBase));

        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("keysQueue.size(): " + keysQueue.size());
        }
    }

    /**
     * Initiates a graceful shutdown of the consumer:
     * <ul>
     *   <li>Stops internal execution by setting the control flag</li>
     *   <li>Shuts down scheduled tasks and consumer thread pool</li>
     *   <li>Waits for all consumer threads to finish within a defined timeout</li>
     *   <li>Logs any unclean terminations</li>
     *   <li>Closes LMDB persistence and releases resources</li>
     * </ul>
     *
     * This method ensures a clean and deterministic shutdown without relying on thread interruption signals.
     */
    @Override
    public void interrupt() {
        LOGGER.info("Interrupt initiated: stopping consumer execution...");
        shouldRun.set(false);
        scheduledExecutorService.shutdown();
        consumeKeysExecutorService.shutdown();
        LOGGER.info(
                "Waiting for termination of {} consumer threads (timeout: {} seconds)...",
                consumers.size(),
                consumerJava.awaitQueueEmptySeconds);
        try {
            boolean terminated =
                    consumeKeysExecutorService.awaitTermination(consumerJava.awaitQueueEmptySeconds, TimeUnit.SECONDS);
            if (!terminated) {
                LOGGER.warn("Timeout reached. Some consumer threads may not have terminated cleanly.");
            }
        } catch (InterruptedException e) {
            LOGGER.error("Interrupted while awaiting consumer termination.", e);
            Thread.currentThread().interrupt();
            throw new InterruptedRuntimeException(
                    "Interrupted while awaiting consumer termination on thread "
                            + Thread.currentThread().getName(),
                    e);
        }
        try {
            if (persistence != null) {
                // Before the close, so a worker that is still running sees it after its lookups.
                persistenceClosed.set(true);
                Persistence localPersistence = Objects.requireNonNull(persistence);
                localPersistence.close();
                persistence = null;
            }
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to close persistence during ConsumerJava shutdown ("
                            + e.getClass().getSimpleName() + ")",
                    e);
        }
        LOGGER.debug("Interrupt complete: resources released and persistence closed.");
    }

    @VisibleForTesting
    int keysQueueSize() {
        return keysQueue.size();
    }

    /**
     * Counts the consumer worker threads that are still running (their {@link Future} has
     * not completed). Surfaced in the statistics line as "Consumers running".
     *
     * @return the number of consumer worker threads currently running
     */
    @VisibleForTesting
    long runningConsumerCount() {
        return consumers.stream().filter(future -> !future.isDone()).count();
    }
}
