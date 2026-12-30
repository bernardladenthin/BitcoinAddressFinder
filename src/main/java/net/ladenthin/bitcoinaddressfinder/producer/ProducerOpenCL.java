// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.producer;

import com.google.common.annotations.VisibleForTesting;
import java.math.BigInteger;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import lombok.ToString;
import net.ladenthin.bitcoinaddressfinder.configuration.CProducerOpenCL;
import net.ladenthin.bitcoinaddressfinder.consumer.Consumer;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducer;
import net.ladenthin.bitcoinaddressfinder.model.PublicKeyBytes;
import net.ladenthin.bitcoinaddressfinder.opencl.OpenCLContext;
import net.ladenthin.bitcoinaddressfinder.opencl.OpenCLGridResult;
import net.ladenthin.bitcoinaddressfinder.statistics.RuntimeStatistics;
import net.ladenthin.bitcoinaddressfinder.util.BitHelper;
import net.ladenthin.bitcoinaddressfinder.util.KeyUtility;
import net.ladenthin.bitcoinaddressfinder.util.PrivateKeyTooLargeException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * GPU-based producer using OpenCL kernels to derive public keys in batches.
 */
@ToString(callSuper = true)
public class ProducerOpenCL extends AbstractProducer {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProducerOpenCL.class);

    private final CProducerOpenCL producerOpenCL;

    // ThreadPoolExecutor toString is verbose internal pool state — not useful in logs.
    @ToString.Exclude
    private final ThreadPoolExecutor resultReaderThreadPoolExecutor;

    /**
     * Slot semaphore that gates submission to {@link #resultReaderThreadPoolExecutor}.
     * Acquired in {@link #processSecretBase(BigInteger)} before {@code execute()},
     * released in the runnable's {@code finally}. Replaces the previous
     * {@code Thread.sleep}-based spin on {@code getActiveCount()}, eliminating
     * idle GPU-pacing latency and giving correct event-driven backpressure on
     * the otherwise unbounded inner work queue (the default
     * {@code Executors.newFixedThreadPool} uses an unbounded
     * {@link java.util.concurrent.LinkedBlockingQueue}; without this semaphore
     * the GPU would submit faster than result-readers can drain, holding result
     * buffers in memory indefinitely).
     */
    @ToString.Exclude
    private final Semaphore submitSlot;

    // OpenCLContext aggregates OpenCL native handles + own state — exposed via the
    // isInitialized() getter below instead so callers see "initialized=true/false"
    // without the heavyweight inner dump.
    @ToString.Exclude
    private @Nullable OpenCLContext openCLContext;

    /**
     * All six filter parameters bundled into one record so {@link #setGpuFilter} can publish
     * them to {@link #initProducer} with a single atomic write, establishing a happens-before
     * edge between the engine thread (writer) and the producer-init thread (reader).
     *
     * <p>The {@code byte[]} component is intentional: the array is written once by the engine
     * before {@link #initProducer()} is called, and consumed immediately during
     * {@link OpenCLContext#uploadGpuFilter}. The identity-based {@code equals}/{@code hashCode}
     * from {@code Object} are acceptable for a private, single-use holder that is never compared
     * or stored in a collection.
     */
    @SuppressWarnings({"ArrayRecordComponent", "java:S6218"})
    private record GpuFilterSnapshot(
            byte[] fingerprints, int seedLo, int seedHi, int segLen, int segLenMask, int segCountLen) {}

    /**
     * Filter staged for GPU upload, or {@code null} when no GPU filter is configured.
     * Written by the engine via {@link #setGpuFilter} and read by {@link #initProducer()}.
     * Atomic so the single-write / single-read ordering is visible across threads.
     */
    @ToString.Exclude
    private final AtomicReference<@Nullable GpuFilterSnapshot> gpuFilterSnapshot = new AtomicReference<>();

    /**
     * The Binary Fuse 16 counterpart of {@link GpuFilterSnapshot}. Kept as its own record rather
     * than folding both widths into one type so that a 16-bit payload can never be handed to the
     * 8-bit upload path — that mistake produces silent false negatives, not an exception.
     * Its identity-based {@code equals}/{@code hashCode} are acceptable as they are there.
     */
    @SuppressWarnings({"ArrayRecordComponent", "java:S6218"})
    private record GpuFilterSnapshot16(
            short[] fingerprints, int seedLo, int seedHi, int segLen, int segLenMask, int segCountLen) {}

    /**
     * Binary Fuse 16 filter staged for GPU upload, or {@code null} when no 16-bit filter is
     * configured. At most one of this and {@link #gpuFilterSnapshot} is ever non-{@code null}.
     * Atomic for the same single-write / single-read cross-thread visibility reason.
     */
    @ToString.Exclude
    private final AtomicReference<@Nullable GpuFilterSnapshot16> gpuFilterSnapshot16 = new AtomicReference<>();

    /**
     * Stages a Binary Fuse 8 filter for upload to this producer's GPU at {@link #initProducer()}.
     *
     * <p>The OpenCL layer accepts only primitives, so the engine decomposes the filter's payload
     * (seed split into low/high {@code int}s) before calling this method &mdash; the producer
     * never depends on the persistence filter type.
     *
     * @param fingerprints the fingerprint slot array
     * @param seedLo       low 32 bits of the construction seed
     * @param seedHi       high 32 bits of the construction seed
     * @param segLen       per-segment {@code reduce} length
     * @param segLenMask   {@code segLen - 1}
     * @param segCountLen  total fingerprint slot count
     */
    public void setGpuFilter(byte[] fingerprints, int seedLo, int seedHi, int segLen, int segLenMask, int segCountLen) {
        gpuFilterSnapshot.set(new GpuFilterSnapshot(fingerprints, seedLo, seedHi, segLen, segLenMask, segCountLen));
    }

    /**
     * Stages a Binary Fuse <b>16</b> filter for upload at {@link #initProducer()}.
     *
     * <p>Separate from {@link #setGpuFilter} and holding a {@code short[]} rather than a widened
     * common type on purpose: the fingerprint width is the filter, so a payload staged at one width
     * and probed at the other yields silent false negatives instead of an error. Distinct staging
     * methods make the width explicit at the call site, and the caller is responsible for setting
     * {@code producerOpenCL.gpuFilterType} to match.
     *
     * @param fingerprints the 16-bit fingerprint slot array
     * @param seedLo       low 32 bits of the construction seed
     * @param seedHi       high 32 bits of the construction seed
     * @param segLen       per-segment {@code reduce} length
     * @param segLenMask   {@code segLen - 1}
     * @param segCountLen  total fingerprint slot count
     */
    public void setGpuFilter16(
            short[] fingerprints, int seedLo, int seedHi, int segLen, int segLenMask, int segCountLen) {
        gpuFilterSnapshot16.set(new GpuFilterSnapshot16(fingerprints, seedLo, seedHi, segLen, segLenMask, segCountLen));
    }

    /**
     * Returns whether the OpenCL context has been initialised and not yet released.
     *
     * <p>The context is {@code null} both before {@link #initProducer()} and after
     * {@link #releaseProducer()}; this getter lets callers and tests observe the
     * initialised/released lifecycle state without needing direct access to the
     * internal {@code openCLContext} field.
     *
     * @return {@code true} when the context has been initialised and is still open;
     *     {@code false} when not yet initialised or after release
     */
    @ToString.Include(name = "initialized")
    public boolean isInitialized() {
        return openCLContext != null;
    }

    /**
     * Creates a new OpenCL producer with a default fixed-size result-reader thread pool
     * sized by {@code producerOpenCL.maxResultReaderThreads}.
     *
     * @param producerOpenCL    the OpenCL producer configuration
     * @param consumer          the downstream consumer
     * @param keyUtility        cryptographic helper
     * @param keyProducer       the secret supplying strategy
     * @param bitHelper         bit/batch-size helper
     * @param runtimeStatistics shared runtime metrics sink for per-producer batch counts
     * @throws IllegalArgumentException if {@code producerOpenCL.maxResultReaderThreads} is less than one
     */
    public ProducerOpenCL(
            CProducerOpenCL producerOpenCL,
            Consumer consumer,
            KeyUtility keyUtility,
            KeyProducer keyProducer,
            BitHelper bitHelper,
            RuntimeStatistics runtimeStatistics) {
        this(producerOpenCL, consumer, keyUtility, keyProducer, bitHelper, runtimeStatistics, (ThreadPoolExecutor)
                Executors.newFixedThreadPool(requireResultReaderThread(producerOpenCL).maxResultReaderThreads));
    }

    /**
     * Rejects a {@code maxResultReaderThreads} below one. The field sizes both the result-reader pool
     * and the semaphore that admits a grid: without the check a {@code 0} failed in
     * {@code Executors.newFixedThreadPool} with an {@link IllegalArgumentException} that names nothing,
     * and with an injected pool a semaphore without permits would block the first grid forever.
     *
     * @param producerOpenCL the OpenCL producer configuration
     * @return {@code producerOpenCL}, unchanged
     * @throws IllegalArgumentException if {@code maxResultReaderThreads} is less than one
     */
    private static CProducerOpenCL requireResultReaderThread(CProducerOpenCL producerOpenCL) {
        if (producerOpenCL.maxResultReaderThreads < 1) {
            throw new IllegalArgumentException("producerOpenCL.maxResultReaderThreads must be at least 1 but was "
                    + producerOpenCL.maxResultReaderThreads);
        }
        return producerOpenCL;
    }

    @Override
    protected ProducerType producerType() {
        return ProducerType.GPU;
    }

    /**
     * Test-friendly constructor that injects the result-reader thread pool.
     *
     * <p>Production callers should use the 5-arg constructor above; this overload exists
     * so tests can substitute their own {@link ThreadPoolExecutor} and assert on its
     * post-shutdown state without reaching into the producer's internal field.
     *
     * @param producerOpenCL                  the OpenCL producer configuration
     * @param consumer                        the downstream consumer
     * @param keyUtility                      cryptographic helper
     * @param keyProducer                     the secret supplying strategy
     * @param bitHelper                       bit/batch-size helper
     * @param runtimeStatistics               shared runtime metrics sink for per-producer batch counts
     * @param resultReaderThreadPoolExecutor  pool used to drain GPU results back to the host
     * @throws IllegalArgumentException if {@code producerOpenCL.maxResultReaderThreads} is less than one
     */
    @VisibleForTesting
    ProducerOpenCL(
            CProducerOpenCL producerOpenCL,
            Consumer consumer,
            KeyUtility keyUtility,
            KeyProducer keyProducer,
            BitHelper bitHelper,
            RuntimeStatistics runtimeStatistics,
            ThreadPoolExecutor resultReaderThreadPoolExecutor) {
        super(
                requireResultReaderThread(producerOpenCL),
                consumer,
                keyUtility,
                keyProducer,
                bitHelper,
                runtimeStatistics);
        this.producerOpenCL = producerOpenCL;
        this.resultReaderThreadPoolExecutor = resultReaderThreadPoolExecutor;
        this.submitSlot = new Semaphore(producerOpenCL.maxResultReaderThreads);
        if (false) {
            int prestartedThreads = resultReaderThreadPoolExecutor.prestartAllCoreThreads();
            if (prestartedThreads != producerOpenCL.maxResultReaderThreads) {
                throw new RuntimeException("Unable to prestart core threads.");
            }
        }
    }

    @Override
    public void initProducer() throws Exception {
        super.initProducer();
        OpenCLContext localOpenCLContext = new OpenCLContext(producerOpenCL, bitHelper);
        try {
            localOpenCLContext.init();
            final GpuFilterSnapshot snapshot = gpuFilterSnapshot.get();
            if (snapshot != null) {
                localOpenCLContext.uploadGpuFilter(
                        snapshot.fingerprints(),
                        snapshot.seedLo(),
                        snapshot.seedHi(),
                        snapshot.segLen(),
                        snapshot.segLenMask(),
                        snapshot.segCountLen());
                // The GPU copy is now the live one; release the host-side reference so the
                // fingerprint byte[] (potentially megabytes for large address sets) can be GC'd.
                gpuFilterSnapshot.set(null);
            }
            final GpuFilterSnapshot16 snapshot16 = gpuFilterSnapshot16.get();
            if (snapshot16 != null) {
                localOpenCLContext.uploadGpuFilter16(
                        snapshot16.fingerprints(),
                        snapshot16.seedLo(),
                        snapshot16.seedHi(),
                        snapshot16.segLen(),
                        snapshot16.segLenMask(),
                        snapshot16.segCountLen());
                gpuFilterSnapshot16.set(null);
            }
        } catch (Exception e) {
            localOpenCLContext.close();
            throw e;
        }
        openCLContext = localOpenCLContext;
    }

    @Override
    public void processSecretBase(BigInteger secretBase) {
        final OpenCLContext localOpenCLContext = openCLContext;
        if (localOpenCLContext == null) {
            throw new IllegalStateException("ProducerOpenCL.processSecretBase(" + secretBase
                    + ") called before initProducer(); openCLContext is null");
        }
        try {
            submitSlot.acquire();
            boolean submitted = false;
            try {
                if (LOGGER.isDebugEnabled()) {
                    LOGGER.debug("openCLContext.createKeys for secretBase: " + secretBase);
                }
                OpenCLGridResult openCLGridResult = localOpenCLContext.createKeys(secretBase);
                ResultReaderRunnable resultReaderRunnable =
                        new ResultReaderRunnable(openCLGridResult, consumer, secretBase, this, submitSlot);

                if (LOGGER.isDebugEnabled()) {
                    LOGGER.debug("submit resultReaderRunnable for secretBase: " + secretBase);
                }
                // Use execute() rather than submit() because we never consume the
                // returned Future: ResultReaderRunnable reports completion via the
                // consumer pipeline, and this producer submits in a tight loop
                // without joining per-task.
                resultReaderThreadPoolExecutor.execute(resultReaderRunnable);
                submitted = true;
            } finally {
                if (!submitted) {
                    // Release the permit if createKeys threw or execute rejected
                    // (e.g. shutdown race); otherwise ownership transfers to the
                    // runnable, which releases in its own finally.
                    submitSlot.release();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logErrorInProduceKeys(e, secretBase);
        } catch (PrivateKeyTooLargeException e) {
            // The last aligned grid below the group order contains n, which the kernel cannot compute
            // (n·G has no public key, and the batched inversion would spoil its neighbours). Expected
            // at the end of the key space, so a warning rather than an error; still recorded, so an
            // orchestrator reading getLastFailure() sees that this grid was not computed.
            LOGGER.warn(
                    "Grid at secretBase {} skipped on the GPU: it reaches the group order n. Its keys below n"
                            + " are not checked by this producer.",
                    secretBase.toString(16).toUpperCase(Locale.ROOT));
            recordFailure(e);
        } catch (RuntimeException e) {
            logErrorInProduceKeys(e, secretBase);
        }
    }

    /**
     * Waits until every result reader has put its batch into the consumer. A reader holds one
     * {@link #submitSlot} permit until it is done, so holding all of them means none is running.
     * Bounded by {@link #remainingShutdownNanos()}: what is left of {@code shutdownTimeoutSeconds} since
     * the interrupt, the whole of it when the run ended by itself. A reader still busy at the deadline is
     * logged, not waited for, so a stuck consumer cannot hold the producer forever -- and the releaser,
     * whose wait runs to the same deadline, sees the producer stop instead of giving it up a grid earlier.
     */
    @Override
    protected void awaitPendingBatches() {
        final int permits = producerOpenCL.maxResultReaderThreads;
        final long waitNanos = remainingShutdownNanos();
        try {
            if (submitSlot.tryAcquire(permits, waitNanos, TimeUnit.NANOSECONDS)) {
                submitSlot.release(permits);
            } else {
                LOGGER.error(
                        "{} of {} result reader(s) still busy after {} ({}, shutdownTimeoutSeconds {}); their batches"
                                + " may not reach the consumer.",
                        permits - submitSlot.availablePermits(),
                        permits,
                        formatSeconds(waitNanos),
                        describeTimeSinceInterrupt(),
                        producerOpenCL.shutdownTimeoutSeconds);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warn("Interrupted while waiting for the result readers; their batches may not reach the consumer.");
        }
    }

    @Override
    public void processSecrets(BigInteger[] secrets) {
        throw new UnsupportedOperationException("Not supported yet.");
    }

    /**
     * Reads OpenCL kernel results back to the host and forwards them to the consumer.
     */
    protected static class ResultReaderRunnable implements Runnable {

        private static final Logger LOGGER = LoggerFactory.getLogger(ResultReaderRunnable.class);

        private final OpenCLGridResult openCLGridResult;
        private final Consumer consumer;
        private final BigInteger secretBase;
        private final AbstractProducer abstractProducer;
        private final Semaphore submitSlot;

        ResultReaderRunnable(
                OpenCLGridResult openCLGridResult,
                Consumer consumer,
                BigInteger secretBase,
                AbstractProducer abstractProducer,
                Semaphore submitSlot) {
            this.openCLGridResult = openCLGridResult;
            this.consumer = consumer;
            this.secretBase = secretBase;
            this.abstractProducer = abstractProducer;
            this.submitSlot = submitSlot;
        }

        @Override
        public void run() {
            LOGGER.trace("ResultReaderRunnable started");
            try {
                try {
                    PublicKeyBytes[] publicKeyBytesArray = openCLGridResult.getPublicKeyBytes();
                    consumer.consumeKeys(publicKeyBytesArray, secretBase);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    abstractProducer.logErrorInProduceKeys(e, secretBase);
                } catch (Throwable e) {
                    abstractProducer.logErrorInProduceKeys(e, secretBase);
                } finally {
                    // Reading is done: return the readback buffer to the reuse pool before releasing
                    // the submit permit, so the next launch can pick it up instead of allocating.
                    openCLGridResult.close();
                }
            } finally {
                // Outer finally — survives any task exception or Error so the
                // submitter unblocks even when the result-reader crashes.
                submitSlot.release();
            }
            LOGGER.trace("ResultReaderRunnable finished");
        }
    }

    /**
     * Returns the number of slots currently available for new GPU result-reader
     * submissions. Backed by {@link Semaphore#availablePermits()} so the
     * diagnostic value matches the actual backpressure primitive.
     *
     * @return number of free submission slots
     */
    int getFreeThreads() {
        return submitSlot.availablePermits();
    }

    /**
     * Returns the submit-slot semaphore, so a test can hold a slot with a reader that is stuck in the
     * consumer -- what a grid's reader does -- without a device: {@link #processSecretBase(BigInteger)}
     * is the only other way to a held slot, and it needs an initialised OpenCL context.
     *
     * @return the semaphore gating the result-reader submissions
     */
    @VisibleForTesting
    Semaphore getSubmitSlot() {
        return submitSlot;
    }

    @Override
    public void releaseProducer() {
        super.releaseProducer();
        resultReaderThreadPoolExecutor.shutdown();
        if (openCLContext != null) {
            openCLContext.close();
            openCLContext = null;
        }
    }
}
