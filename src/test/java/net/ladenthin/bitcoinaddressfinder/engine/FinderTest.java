// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.engine;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.util.concurrent.ForwardingExecutorService;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.ladenthin.bitcoinaddressfinder.AwaitTimeTest;
import net.ladenthin.bitcoinaddressfinder.AwaitTimeTests;
import net.ladenthin.bitcoinaddressfinder.CommonDataProvider;
import net.ladenthin.bitcoinaddressfinder.LogLevelChange;
import net.ladenthin.bitcoinaddressfinder.MockConsumer;
import net.ladenthin.bitcoinaddressfinder.MockKeyProducer;
import net.ladenthin.bitcoinaddressfinder.OpenCLPlatformAssume;
import net.ladenthin.bitcoinaddressfinder.OpenCLTest;
import net.ladenthin.bitcoinaddressfinder.configuration.CConsumerJava;
import net.ladenthin.bitcoinaddressfinder.configuration.CFinder;
import net.ladenthin.bitcoinaddressfinder.configuration.CKeyProducerJavaBip39;
import net.ladenthin.bitcoinaddressfinder.configuration.CKeyProducerJavaIncremental;
import net.ladenthin.bitcoinaddressfinder.configuration.CKeyProducerJavaRandom;
import net.ladenthin.bitcoinaddressfinder.configuration.CKeyProducerJavaRandomAlgorithm;
import net.ladenthin.bitcoinaddressfinder.configuration.CKeyProducerJavaSocket;
import net.ladenthin.bitcoinaddressfinder.configuration.CKeyProducerJavaWebSocket;
import net.ladenthin.bitcoinaddressfinder.configuration.CKeyProducerJavaZmq;
import net.ladenthin.bitcoinaddressfinder.configuration.CLMDBConfigurationReadOnly;
import net.ladenthin.bitcoinaddressfinder.configuration.CProducer;
import net.ladenthin.bitcoinaddressfinder.configuration.CProducerJava;
import net.ladenthin.bitcoinaddressfinder.configuration.CProducerJavaSecretsFiles;
import net.ladenthin.bitcoinaddressfinder.configuration.CProducerOpenCL;
import net.ladenthin.bitcoinaddressfinder.keyproducer.*;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducer;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducerIdIsNotUniqueException;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducerIdNullException;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducerIdUnknownException;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducerJavaBip39;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducerJavaIncremental;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducerJavaRandom;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducerJavaSocket;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducerJavaSocketTest;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducerJavaTest;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducerJavaWebSocket;
import net.ladenthin.bitcoinaddressfinder.keyproducer.KeyProducerJavaZmq;
import net.ladenthin.bitcoinaddressfinder.keyproducer.WebSocketEndpoint;
import net.ladenthin.bitcoinaddressfinder.producer.AbstractProducerTestImpl;
import net.ladenthin.bitcoinaddressfinder.producer.Producer;
import net.ladenthin.bitcoinaddressfinder.producer.ProducerState;
import net.ladenthin.bitcoinaddressfinder.producer.ProducerStateProvider;
import net.ladenthin.bitcoinaddressfinder.staticaddresses.TestAddressesFiles;
import net.ladenthin.bitcoinaddressfinder.staticaddresses.TestAddressesLMDB;
import net.ladenthin.bitcoinaddressfinder.statistics.RuntimeStatistics;
import net.ladenthin.bitcoinaddressfinder.util.BitHelper;
import net.ladenthin.bitcoinaddressfinder.util.ByteBufferUtility;
import net.ladenthin.bitcoinaddressfinder.util.KeyUtility;
import net.ladenthin.bitcoinaddressfinder.util.NetworkParameterFactory;
import nl.altindag.log.LogCaptor;
import org.bitcoinj.base.Network;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

public class FinderTest {

    /** How long the slow test listener holds the consumer per batch. */
    private static final long SLOW_LISTENER_MILLIS = 200;

    /** Grid of the GPU end-to-end test: large enough that reading it back takes noticeably long. */
    private static final int OPENCL_GRID_BITS = 18;

    @TempDir
    public Path folder;

    private final Network network = new NetworkParameterFactory().getNetwork();
    private final KeyUtility keyUtility = new KeyUtility(network, new ByteBufferUtility(false));
    private final BitHelper bitHelper = new BitHelper();

    // <editor-fold defaultstate="collapsed" desc="interrupt">
    @Test
    public void interrupt_noProducersSet_noExceptionThrown() throws IOException {
        // arrange
        CFinder cFinder = new CFinder();
        Finder finder = new Finder(cFinder);
        // act
        finder.interrupt();
        // assert
    }

    /** A ZeroMQ broadcaster whose first close() is held until released. */
    private static final class HeldCloseZmqBroadcaster extends ZmqResultBroadcaster {
        private final java.util.concurrent.CountDownLatch closeEntered = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.CountDownLatch releaseClose = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.atomic.AtomicBoolean held = new java.util.concurrent.atomic.AtomicBoolean();

        private HeldCloseZmqBroadcaster(String publishAddress) {
            super(publishAddress);
        }

        @Override
        public void close() {
            if (held.compareAndSet(false, true)) {
                closeEntered.countDown();
                try {
                    releaseClose.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            super.close();
        }
    }

    @Test
    public void teardown_calledFromTwoThreadsAtOnce_neitherFails() throws Exception {
        // arrange: two teardowns overlap (the shutdown hook's interrupt() and the main thread's own);
        // each runs interrupt() and then closes the broadcasters, and the first is held inside a
        // broadcaster's close() while the second runs
        Finder finder = new Finder(new CFinder());
        HeldCloseZmqBroadcaster held = new HeldCloseZmqBroadcaster("inproc://finder-test-held");
        ZmqResultBroadcaster other = new ZmqResultBroadcaster("inproc://finder-test-other");
        java.lang.reflect.Field field = Finder.class.getDeclaredField("zmqBroadcasters");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<ZmqResultBroadcaster> broadcasters = (List<ZmqResultBroadcaster>) field.get(finder);
        broadcasters.add(held);
        broadcasters.add(other);
        java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        Runnable interrupt = () -> {
            try {
                finder.abortStart();
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        };

        // act
        Thread first = new Thread(interrupt, "first");
        first.start();
        assertThat(held.closeEntered.await(5, java.util.concurrent.TimeUnit.SECONDS), is(true));
        Thread second = new Thread(interrupt, "second");
        second.start();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (second.isAlive() && second.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            second.join(10);
        }
        held.releaseClose.countDown();
        first.join(5_000);
        second.join(5_000);

        // assert
        assertThat(failure.get(), is(nullValue()));
    }

    /** Collects everything a WebSocket server sends, in order. */
    private static final class RecordingWebSocketClient extends WebSocketClient {

        private final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();

        RecordingWebSocketClient(URI uri) {
            super(uri);
        }

        @Override
        public void onOpen(ServerHandshake handshake) {
            // nothing to do
        }

        @Override
        public void onMessage(String message) {
            messages.add(message);
        }

        @Override
        public void onClose(int code, String reason, boolean remote) {
            // nothing to do
        }

        @Override
        public void onError(Exception ex) {
            // recorded through the absence of expected messages
        }

        @Nullable
        String awaitMessage() throws InterruptedException {
            return messages.poll(15, TimeUnit.SECONDS);
        }
    }

    /**
     * A client of a WebSocket key producer steps by the grid it is told. Only the producers that key
     * producer feeds expand its bases, so only their grid counts: a producer on another key producer
     * must not change it, and among producers of different grids on the same key producer the smallest
     * is the step that leaves no gap (each base goes to one producer, and a larger grid aligns the base
     * down over the block, so the smaller step only checks blocks twice).
     */
    @ParameterizedTest
    @CsvSource({"random, 4", "ws, 4"})
    public void configureProducer_producersWithDifferentGrids_webSocketAnnouncesTheGridItsBasesAreExpandedTo(
            String keyProducerIdOfTheSecondProducer, int expectedBatchSizeInBits) throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        CKeyProducerJavaWebSocket webSocket = new CKeyProducerJavaWebSocket();
        webSocket.port = KeyProducerJavaSocketTest.findFreePort();
        webSocket.timeoutMillis = KeyProducerJavaTest.TIMEOUT_FOR_TERMINATE;
        webSocket.keyProducerId = "ws";
        webSocket.broadcastResults = true;
        cFinder.keyProducerJavaWebSocket.add(webSocket);
        configureKeyProducerJavaRandom("random", cFinder);

        CProducerJava fedByTheWebSocket = new CProducerJava();
        fedByTheWebSocket.keyProducerId = "ws";
        fedByTheWebSocket.batchSizeInBits = 4;
        cFinder.producerJava.add(fedByTheWebSocket);
        CProducerJava second = new CProducerJava();
        second.keyProducerId = keyProducerIdOfTheSecondProducer;
        second.batchSizeInBits = 8;
        cFinder.producerJava.add(second);
        configureConsumerJava(cFinder);

        Finder finder = new Finder(cFinder);
        RecordingWebSocketClient client = new RecordingWebSocketClient(URI.create("ws://127.0.0.1:" + webSocket.port));
        try {
            finder.startKeyProducer();
            finder.startConsumer();
            finder.configureProducer();
            ConnectionUtils.waitUntilTcpPortOpen("127.0.0.1", webSocket.port, 15_000);

            // act
            assertThat(client.connectBlocking(15, TimeUnit.SECONDS), is(true));
            String greeting = client.awaitMessage();

            // assert
            assertThat(greeting, is(notNullValue()));
            JsonNode config = new ObjectMapper().readTree(greeting);
            assertThat(config.get("type").asText(), is(equalTo("config")));
            assertThat(config.get("batchSizeInBits").asInt(), is(equalTo(expectedBatchSizeInBits)));
        } finally {
            client.closeBlocking();
            finder.interrupt();
            finder.shutdownAndAwaitTermination();
        }
    }

    /**
     * A broadcaster whose key producer feeds no producer has no grid to announce: none of the
     * configured producers expands its bases, so any step would be a guess. Nothing must be announced
     * (neither a default nor another key producer's grid), and the configuration must say why.
     *
     * <p>The client connects before {@link Finder#configureProducer()} and waits until the server has
     * opened its connection, so an announcement would reach it through {@code greetAll}. A marker sent
     * on the same connection after {@code configureProducer} then arrives after any greeting that call
     * sent: the marker as the first message proves that none was sent, without waiting for an absence.
     */
    @Test
    public void configureProducer_broadcasterWhoseKeyProducerFeedsNoProducer_announcesNothingAndWarns()
            throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        CKeyProducerJavaWebSocket webSocket = new CKeyProducerJavaWebSocket();
        webSocket.port = KeyProducerJavaSocketTest.findFreePort();
        webSocket.timeoutMillis = KeyProducerJavaTest.TIMEOUT_FOR_TERMINATE;
        webSocket.keyProducerId = "ws";
        webSocket.broadcastResults = true;
        cFinder.keyProducerJavaWebSocket.add(webSocket);
        configureKeyProducerJavaRandom("random", cFinder);

        CProducerJava fedByRandom = new CProducerJava();
        fedByRandom.keyProducerId = "random";
        fedByRandom.batchSizeInBits = 4;
        cFinder.producerJava.add(fedByRandom);
        configureConsumerJava(cFinder);

        final String marker = "{\"type\":\"marker\"}";
        Finder finder = new Finder(cFinder);
        RecordingWebSocketClient client = new RecordingWebSocketClient(URI.create("ws://127.0.0.1:" + webSocket.port));
        try (LogCaptor finderLog = LogCaptor.forClass(Finder.class);
                LogCaptor endpointLog = LogCaptor.forClass(WebSocketEndpoint.class)) {
            finder.startKeyProducer();
            finder.startConsumer();
            ConnectionUtils.waitUntilTcpPortOpen("127.0.0.1", webSocket.port, 15_000);
            assertThat(client.connectBlocking(15, TimeUnit.SECONDS), is(true));
            awaitConnectionOpenedByTheServer(endpointLog);

            // act
            finder.configureProducer();
            ((KeyProducerJavaWebSocket)
                            Objects.requireNonNull(finder.getKeyProducers().get("ws")))
                    .getEndpoint()
                    .broadcast(marker);

            // assert
            assertThat(client.awaitMessage(), is(equalTo(marker)));
            assertThat(
                    finderLog.getWarnLogs().stream()
                            .filter(warning -> warning.contains("keyProducerId ws")
                                    && warning.contains("no producer draws from it"))
                            .count(),
                    is(equalTo(1L)));
        } finally {
            client.closeBlocking();
            finder.interrupt();
            finder.shutdownAndAwaitTermination();
        }
    }

    /**
     * Waits until the WebSocket server has run {@code onOpen} for a client. Java-WebSocket registers
     * the connection before {@code onOpen}, so from then on a broadcast reaches it.
     *
     * @param endpointLog captures the {@link WebSocketEndpoint} log, which {@code onOpen} writes first
     * @throws InterruptedException if the wait is interrupted
     */
    private static void awaitConnectionOpenedByTheServer(LogCaptor endpointLog) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (endpointLog.getInfoLogs().stream().noneMatch(line -> line.contains("WebSocket connection opened from"))
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(endpointLog.getInfoLogs(), hasItem(containsString("WebSocket connection opened from")));
    }

    @Test
    public void interrupt_producersSetAndNotInitialized_noExceptionThrown() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        configureProducerWithExamples(cFinder);
        configureConsumerJava(cFinder);
        Finder finder = new Finder(cFinder);
        finder.startKeyProducer();
        finder.startConsumer();
        finder.configureProducer();
        // act
        finder.interrupt();
        finder.shutdownAndAwaitTermination();
        // assert
    }

    @Test
    public void interrupt_consumerStarted_consumerNotStopped() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        configureProducerWithExamples(cFinder);

        // consumer java configuration
        configureConsumerJava(cFinder);

        Finder finder = new Finder(cFinder);
        finder.startConsumer();
        // act
        finder.interrupt();
        finder.shutdownAndAwaitTermination();
        // assert
    }

    /**
     * A {@code Ctrl+C} while the consumer loads its database is the common case: that load is the
     * long step of the startup. The interrupt frees the key producers, and the startup that resumes
     * afterwards must not report their absence as a configuration error.
     */
    @Test
    public void configureProducer_interruptedWhileConsumerStarted_doesNotReportUnknownKeyProducer() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        String keyProducerId = "exampleId";
        final CProducerJava cProducerJava = new CProducerJava();
        cProducerJava.keyProducerId = keyProducerId;
        cFinder.producerJava.add(cProducerJava);
        configureKeyProducerJavaRandom(keyProducerId, cFinder);
        configureConsumerJava(cFinder);

        Finder finder = new Finder(cFinder);
        finder.startKeyProducer();
        finder.startConsumer();
        finder.interrupt();

        // act
        assertDoesNotThrow(finder::configureProducer);

        // assert
        assertThat(finder.getAllProducers(), is(empty()));
        finder.shutdownAndAwaitTermination();
    }

    /**
     * An interrupt that lands before the consumer started must keep the consumer from starting: its
     * database load is the longest step of the startup, and nothing would ever use the result.
     */
    @Test
    public void startConsumer_interruptedBefore_consumerNotStarted() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        configureConsumerJava(cFinder);
        Finder finder = new Finder(cFinder);
        finder.startKeyProducer();
        finder.interrupt();

        // act
        finder.startConsumer();

        // assert
        assertThat(finder.getAllConsumers(), is(empty()));
        finder.shutdownAndAwaitTermination();
    }

    /**
     * A cached thread pool that counts the tasks submitted to it, runs a hook before each submit and,
     * when told to, reports the wait for its termination as interrupted, the way a thread interrupt
     * cuts that wait short.
     */
    private static final class ObservableExecutorService extends ForwardingExecutorService {
        private final ExecutorService delegate = Executors.newCachedThreadPool();
        private final AtomicInteger submitted = new AtomicInteger();
        private volatile Runnable beforeSubmit = () -> {};
        private volatile boolean interruptAwaitTermination;

        @Override
        protected ExecutorService delegate() {
            return delegate;
        }

        @Override
        public Future<?> submit(Runnable task) {
            beforeSubmit.run();
            submitted.incrementAndGet();
            return super.submit(task);
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            if (interruptAwaitTermination) {
                throw new InterruptedException("interrupted while awaiting the producers");
            }
            return super.awaitTermination(timeout, unit);
        }
    }

    /** A producer whose initialisation runs a hook first, so a test can act while the finder is inside it. */
    private static final class HookedInitProducer extends AbstractProducerTestImpl {
        private volatile Runnable beforeInit = () -> {};

        private HookedInitProducer(
                CProducer cProducer,
                MockConsumer consumer,
                KeyUtility keyUtility,
                KeyProducer keyProducer,
                BitHelper bitHelper,
                RuntimeStatistics runtimeStatistics) {
            super(cProducer, consumer, keyUtility, keyProducer, bitHelper, runtimeStatistics);
        }

        @Override
        public void initProducer() throws Exception {
            beforeInit.run();
            super.initProducer();
        }
    }

    /**
     * Builds a fake producer that ends after one batch, bound to a mock consumer and key producer.
     *
     * @return the producer, not registered with any finder
     */
    private HookedInitProducer newHookedInitProducer() {
        final CProducerJava cProducerJava = new CProducerJava();
        cProducerJava.runOnce = true;
        return new HookedInitProducer(
                cProducerJava,
                new MockConsumer(),
                keyUtility,
                new MockKeyProducer(keyUtility, new Random(1)),
                bitHelper,
                new RuntimeStatistics());
    }

    /**
     * Calls {@link Finder#interrupt()} from another thread, the way the JVM shutdown hook does after a
     * {@code Ctrl+C}, and returns once that thread is blocked (on the finder's lock, which the caller
     * holds) or has finished.
     *
     * @param finder the finder to interrupt
     * @return the started thread, for the caller to join
     */
    private static Thread interruptFromAnotherThread(Finder finder) {
        Thread shutdownHook = new Thread(finder::interrupt, "shutdown-hook");
        shutdownHook.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            while (shutdownHook.isAlive()
                    && shutdownHook.getState() != Thread.State.BLOCKED
                    && System.nanoTime() < deadline) {
                shutdownHook.join(10);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return shutdownHook;
    }

    /**
     * A {@code Ctrl+C} can land while the producers are being built: after the hook's interrupt took
     * its snapshot of the producer lists and before a producer joined them. Such a producer must not
     * be registered, because nothing releases it afterwards (the hook has walked the lists already):
     * it would be initialised and started with its run flag set, and the run would end only through
     * the hook's halt. The old code registered it into the plain list, and the next steps initialised
     * and submitted it. The producer lists after the interrupted one are not looked at either: their
     * key producer lookup would report the key producer the interrupt freed as unknown, the error of
     * F124, instead of the clean end of an interrupted start.
     */
    @Test
    public void configureProducer_interruptedBeforeAProducerIsRegistered_producerNeitherRegisteredNorStarted()
            throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        String keyProducerId = "exampleId";
        final CProducerJava cProducerJava = new CProducerJava();
        cProducerJava.keyProducerId = keyProducerId;
        cFinder.producerJava.add(cProducerJava);
        // a producer of the next list, whose key producer lookup follows the interrupt
        final CProducerJavaSecretsFiles cProducerJavaSecretsFiles = new CProducerJavaSecretsFiles();
        cProducerJavaSecretsFiles.keyProducerId = keyProducerId;
        cFinder.producerJavaSecretsFiles.add(cProducerJavaSecretsFiles);
        configureKeyProducerJavaRandom(keyProducerId, cFinder);
        configureConsumerJava(cFinder);

        ObservableExecutorService executor = new ObservableExecutorService();
        Finder finder = new Finder(cFinder, executor);
        final AtomicReference<Producer> overtaken = new AtomicReference<>();
        finder.setBeforeProducerRegistered(producer -> {
            overtaken.set(producer);
            // the shutdown hook's interrupt, landing right before the registration
            finder.interrupt();
        });
        try {
            finder.startKeyProducer();
            finder.startConsumer();

            // act
            assertDoesNotThrow(finder::configureProducer);
            finder.initProducer();
            finder.startProducer();

            // pre-assert
            Producer producer = overtaken.get();
            assertThat(producer, is(notNullValue()));

            // assert
            assertThat(finder.getAllProducers(), is(empty()));
            assertThat(producer.getState(), is(equalTo(ProducerState.UNINITIALIZED)));
            assertThat(executor.submitted.get(), is(equalTo(0)));
        } finally {
            finder.abortStart();
            finder.shutdownAndAwaitTermination();
        }
    }

    /**
     * The same {@code Ctrl+C} while the producers are being initialised. The hook's interrupt must
     * wait for the initialisation in progress and no producer may be initialised after it ran: the
     * producer would build on released state (an OpenCL producer creates its context there) with
     * nothing left to release it. The old code initialised every registered producer without a look
     * at the flag, so the second producer was initialised after the interrupt had released it.
     */
    @Test
    public void initProducer_interruptedDuringTheFirstInit_secondProducerNotInitialized() throws Exception {
        // arrange
        HookedInitProducer first = newHookedInitProducer();
        HookedInitProducer second = newHookedInitProducer();
        ObservableExecutorService executor = new ObservableExecutorService();
        Finder finder = new Finder(new CFinder(), executor) {
            @Override
            public List<Producer> getAllProducers() {
                return List.of(first, second);
            }
        };
        final AtomicReference<Thread> shutdownHook = new AtomicReference<>();
        first.beforeInit = () -> shutdownHook.set(interruptFromAnotherThread(finder));
        try {
            // act
            finder.initProducer();

            // pre-assert
            Thread hook = shutdownHook.get();
            assertThat(hook, is(notNullValue()));
            hook.join(5_000);

            // assert
            assertThat(hook.isAlive(), is(false));
            assertThat(first.getState(), is(equalTo(ProducerState.INITIALIZED)));
            assertThat(second.getState(), is(equalTo(ProducerState.UNINITIALIZED)));
        } finally {
            executor.shutdown();
        }
    }

    /**
     * The same {@code Ctrl+C} while the producers are being submitted to the executor. A producer
     * submitted after the hook's interrupt ran starts with its run flag set and nothing stops it. The
     * old code submitted every registered producer without a look at the flag, so the second producer
     * was started after the interrupt had released it.
     */
    @Test
    public void startProducer_interruptedDuringTheFirstSubmit_secondProducerNotSubmitted() throws Exception {
        // arrange
        HookedInitProducer first = newHookedInitProducer();
        HookedInitProducer second = newHookedInitProducer();
        ObservableExecutorService executor = new ObservableExecutorService();
        Finder finder = new Finder(new CFinder(), executor) {
            @Override
            public List<Producer> getAllProducers() {
                return List.of(first, second);
            }
        };
        finder.initProducer();
        final AtomicReference<Thread> shutdownHook = new AtomicReference<>();
        executor.beforeSubmit = () -> {
            if (shutdownHook.get() == null) {
                shutdownHook.set(interruptFromAnotherThread(finder));
            }
        };
        try {
            // act
            finder.startProducer();

            // pre-assert
            Thread hook = shutdownHook.get();
            assertThat(hook, is(notNullValue()));
            hook.join(5_000);

            // assert
            assertThat(hook.isAlive(), is(false));
            assertThat(executor.submitted.get(), is(equalTo(1)));
        } finally {
            finder.shutdownAndAwaitTermination();
        }
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="shutdownAndAwaitTermination">
    @Test
    public void shutdownAndAwaitTermination_noProducersSet_shutdownCalled() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        ExecutorService injectedExecutor = Executors.newCachedThreadPool();
        Finder finder = new Finder(cFinder, injectedExecutor);
        // pre-assert
        assertThat(injectedExecutor.isTerminated(), is(equalTo(Boolean.FALSE)));
        // act
        finder.shutdownAndAwaitTermination();
        // assert
        assertThat(injectedExecutor.isTerminated(), is(equalTo(Boolean.TRUE)));
    }

    @Test
    public void shutdownAndAwaitTermination_producersSetAndNotInitialized_shutdownCalled() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        configureProducerWithExamples(cFinder);
        configureConsumerJava(cFinder);
        ExecutorService injectedExecutor = Executors.newCachedThreadPool();
        Finder finder = new Finder(cFinder, injectedExecutor);
        finder.startKeyProducer();
        finder.startConsumer();
        finder.configureProducer();
        // act
        finder.shutdownAndAwaitTermination();
        // assert
        assertThat(injectedExecutor.isTerminated(), is(equalTo(Boolean.TRUE)));
    }

    /**
     * A thread interrupt during the wait for the producers must not skip the teardown. The wait sat
     * before the {@code try}, so the exception left the consumer running and the broadcasters open;
     * their non-daemon threads (the consumer pool, a result server's accept and writer threads, the
     * WebSocket selector) then kept the JVM alive, and the caller's {@link Finder#interrupt()} closes
     * neither of them. The exception still propagates: the caller owns the interrupt.
     */
    @Test
    public void shutdownAndAwaitTermination_interruptedWhileAwaitingTheProducers_consumerReleasedAndBroadcastersClosed()
            throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        configureConsumerJava(cFinder);
        ObservableExecutorService executor = new ObservableExecutorService();
        executor.interruptAwaitTermination = true;
        Finder finder = new Finder(cFinder, executor);
        final AtomicBoolean broadcastersClosed = new AtomicBoolean();
        finder.setBeforeResultBroadcastersClosed(() -> broadcastersClosed.set(true));
        try {
            finder.startConsumer();

            // act
            assertThrows(InterruptedException.class, finder::shutdownAndAwaitTermination);

            // assert
            assertThat(finder.isConsumerRunning(), is(false));
            assertThat(broadcastersClosed.get(), is(true));
        } finally {
            finder.abortStart();
        }
    }

    @AwaitTimeTest
    @Test
    public void shutdownAndAwaitTermination_producersSetAndInitialized_shutdownCalledAndAwaitTermination()
            throws Exception {
        // Attention: During the long duration, this test produce a lot of debug and warn output, prevent it by set the
        // log details
        new LogLevelChange().turnOff();

        // arrange
        CFinder cFinder = new CFinder();
        // Shorten the await-terminate timeout from the production default (100k years) so the
        // test's wait-then-time-out branch fires in seconds; injected via config, no static
        // mutation, no test-order coupling.
        cFinder.awaitTerminateSeconds = AwaitTimeTests.AWAIT_DURATION.toSeconds();
        String keyProducerId = "exampleId";
        final CProducerJava cProducerJava = new CProducerJava();
        cProducerJava.keyProducerId = keyProducerId;
        cProducerJava.runOnce = false;
        cFinder.producerJava.add(cProducerJava);
        configureKeyProducerJavaRandom(keyProducerId, cFinder);

        configureConsumerJava(cFinder);
        Finder finder = new Finder(cFinder);
        finder.startKeyProducer();
        finder.startConsumer();
        finder.configureProducer();
        finder.initProducer();
        finder.startProducer();

        // act
        long beforeAct = System.currentTimeMillis();
        finder.shutdownAndAwaitTermination();

        // assert
        long afterAct = System.currentTimeMillis();
        Duration waitTime = Duration.ofMillis(afterAct - beforeAct);

        // assert the waiting time is over, substract imprecision
        assertThat(waitTime, is(greaterThan(AwaitTimeTests.AWAIT_DURATION.minus(AwaitTimeTests.IMPRECISION))));
    }
    /**
     * A completed run must leave nothing of the finder's own running.
     *
     * <p>This is the unit-level guard for a reproduced defect: after a producer exhausted its key
     * range the process logged {@code Main#run end.} and then never exited. The threads holding it
     * open were ones the finder had started and never released - a producer's result-reader pool and
     * the key producers' reader threads, all non-daemon. Releasing them happened only in
     * {@link Finder#interrupt()}, which on the ordinary completion path ran solely from the JVM
     * shutdown hook; and a shutdown hook cannot run until every non-daemon thread has already ended,
     * so the release that would have ended them was unreachable.
     *
     * <p>The two collections asserted here are emptied by exactly that release step, which makes them
     * the observable proxy for "the JVM can now exit" in a test that must not depend on a GPU or on
     * counting live threads.
     */
    /**
     * The result of every checked batch must reach the broadcasters before they close: the last
     * batches of a finite run are the completion signal a client waits for. The consumer is slowed
     * down by a listener, so it is still draining its queue when the producers are done.
     */
    @Test
    public void shutdownAndAwaitTermination_consumerStillDraining_everyBatchIsReportedBeforeTheBroadcastersClose()
            throws Exception {
        // arrange
        final int producers = 4;
        CFinder cFinder = new CFinder();
        String keyProducerId = "exampleId";
        for (int i = 0; i < producers; i++) {
            final CProducerJava cProducerJava = new CProducerJava();
            cProducerJava.keyProducerId = keyProducerId;
            // One batch per producer, then the producer ends by itself.
            cProducerJava.runOnce = true;
            cFinder.producerJava.add(cProducerJava);
        }
        configureKeyProducerJavaRandom(keyProducerId, cFinder);
        configureConsumerJava(cFinder);
        Objects.requireNonNull(cFinder.consumerJava).threads = 1;

        Finder finder = new Finder(cFinder);
        final AtomicInteger reported = new AtomicInteger();
        final AtomicInteger reportedWhenClosing = new AtomicInteger(-1);
        finder.addResultListener(batchResult -> {
            try {
                Thread.sleep(SLOW_LISTENER_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            reported.incrementAndGet();
        });
        finder.setBeforeResultBroadcastersClosed(() -> reportedWhenClosing.compareAndSet(-1, reported.get()));
        finder.startKeyProducer();
        finder.startConsumer();
        finder.configureProducer();
        finder.initProducer();
        finder.startProducer();

        // act
        finder.shutdownAndAwaitTermination();

        // assert
        assertThat(reported.get(), is(equalTo(producers)));
        assertThat(reportedWhenClosing.get(), is(equalTo(producers)));
    }

    /**
     * The same guarantee after a {@code Ctrl+C}: the JVM shutdown hook calls {@link Finder#interrupt()}
     * while the main thread is still in {@link Finder#shutdownAndAwaitTermination()}, letting the
     * consumer check what is queued. The interrupt stops the sources at once, but the broadcasters must
     * stay open until that drain has reported every batch.
     */
    @Test
    public void interrupt_whileConsumerStillDraining_everyBatchIsReportedBeforeTheBroadcastersClose() throws Exception {
        // arrange
        final int producers = 4;
        CFinder cFinder = new CFinder();
        String keyProducerId = "exampleId";
        for (int i = 0; i < producers; i++) {
            final CProducerJava cProducerJava = new CProducerJava();
            cProducerJava.keyProducerId = keyProducerId;
            cProducerJava.runOnce = true;
            cFinder.producerJava.add(cProducerJava);
        }
        configureKeyProducerJavaRandom(keyProducerId, cFinder);
        configureConsumerJava(cFinder);
        Objects.requireNonNull(cFinder.consumerJava).threads = 1;

        Finder finder = new Finder(cFinder);
        final AtomicInteger reported = new AtomicInteger();
        final AtomicInteger reportedWhenClosing = new AtomicInteger(-1);
        final CountDownLatch firstReported = new CountDownLatch(1);
        finder.addResultListener(batchResult -> {
            try {
                Thread.sleep(SLOW_LISTENER_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            reported.incrementAndGet();
            firstReported.countDown();
        });
        finder.setBeforeResultBroadcastersClosed(() -> reportedWhenClosing.compareAndSet(-1, reported.get()));
        finder.startKeyProducer();
        finder.startConsumer();
        finder.configureProducer();
        finder.initProducer();
        finder.startProducer();
        Thread shutdownHook = startShutdownHookAfter(firstReported, finder);

        // act
        finder.shutdownAndAwaitTermination();
        shutdownHook.join(10_000);

        // assert
        assertThat(reported.get(), is(equalTo(producers)));
        assertThat(reportedWhenClosing.get(), is(equalTo(producers)));
    }

    /**
     * The WebSocket transport of the same guarantee. Its server is the key producer's own endpoint, so
     * interrupting the key producer, which a {@code Ctrl+C} does first, must not stop it while the
     * consumer still reports on it.
     */
    @Test
    public void interrupt_whileConsumerStillDraining_webSocketClientReceivesEveryBatch() throws Exception {
        // arrange
        final int producers = 4;
        CFinder cFinder = new CFinder();
        CKeyProducerJavaWebSocket webSocket = new CKeyProducerJavaWebSocket();
        webSocket.port = KeyProducerJavaSocketTest.findFreePort();
        webSocket.timeoutMillis = KeyProducerJavaTest.TIMEOUT_FOR_TERMINATE;
        webSocket.keyProducerId = "ws";
        webSocket.broadcastResults = true;
        cFinder.keyProducerJavaWebSocket.add(webSocket);
        String keyProducerId = "random";
        for (int i = 0; i < producers; i++) {
            final CProducerJava cProducerJava = new CProducerJava();
            cProducerJava.keyProducerId = keyProducerId;
            cProducerJava.runOnce = true;
            cFinder.producerJava.add(cProducerJava);
        }
        configureKeyProducerJavaRandom(keyProducerId, cFinder);
        configureConsumerJava(cFinder);
        Objects.requireNonNull(cFinder.consumerJava).threads = 1;

        Finder finder = new Finder(cFinder);
        final CountDownLatch firstReported = new CountDownLatch(1);
        finder.addResultListener(batchResult -> {
            try {
                Thread.sleep(SLOW_LISTENER_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            firstReported.countDown();
        });
        RecordingWebSocketClient client = new RecordingWebSocketClient(URI.create("ws://127.0.0.1:" + webSocket.port));
        try {
            finder.startKeyProducer();
            finder.startConsumer();
            finder.configureProducer();
            ConnectionUtils.waitUntilTcpPortOpen("127.0.0.1", webSocket.port, 15_000);
            assertThat(client.connectBlocking(15, TimeUnit.SECONDS), is(true));
            finder.initProducer();
            finder.startProducer();
            Thread shutdownHook = startShutdownHookAfter(firstReported, finder);

            // act
            finder.shutdownAndAwaitTermination();
            shutdownHook.join(10_000);

            // assert
            int batchMessages = 0;
            ObjectMapper objectMapper = new ObjectMapper();
            String message;
            while (batchMessages < producers && (message = client.awaitMessage()) != null) {
                if ("batch".equals(objectMapper.readTree(message).get("type").asText())) {
                    batchMessages++;
                }
            }
            assertThat(batchMessages, is(equalTo(producers)));
        } finally {
            client.closeBlocking();
            // abortStart also closes the broadcasters, which stop the shared endpoint; interrupt()
            // alone leaves it running when the test fails before shutdownAndAwaitTermination
            finder.abortStart();
        }
    }

    /**
     * Calls {@link Finder#interrupt()} from another thread once the latch opens, the way the JVM
     * shutdown hook does after a {@code Ctrl+C}.
     *
     * @param latch  opens once the consumer reported its first batch
     * @param finder the finder to interrupt
     * @return the started thread
     */
    private static Thread startShutdownHookAfter(CountDownLatch latch, Finder finder) {
        Thread shutdownHook = new Thread(
                () -> {
                    try {
                        if (latch.await(15, TimeUnit.SECONDS)) {
                            finder.interrupt();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                },
                "shutdown-hook");
        shutdownHook.start();
        return shutdownHook;
    }

    /**
     * The same guarantee for the GPU producer, whose batches reach the consumer asynchronously: a
     * result reader thread reads the grid back and enqueues it after {@code processSecretBase}
     * returned. Before the producer waited for its readers, the finder released the consumer while a
     * reader was still busy and the last batch of a finite run was never checked or reported — lost in
     * 4 of 5 runs on pocl. Probabilistic in the red direction only: with the wait in place every batch
     * is reported, every time.
     */
    @Test
    @OpenCLTest
    public void shutdownAndAwaitTermination_openClProducerFinished_everyBatchIsReported() throws Exception {
        new OpenCLPlatformAssume().assumeOpenClLibraryAvailableAndOneOpenCL2_0OrGreaterDeviceAvailable();
        // arrange
        final int producers = 2;
        CFinder cFinder = new CFinder();
        String keyProducerId = "exampleId";
        for (int i = 0; i < producers; i++) {
            final CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
            cProducerOpenCL.keyProducerId = keyProducerId;
            cProducerOpenCL.runOnce = true;
            cProducerOpenCL.batchSizeInBits = OPENCL_GRID_BITS;
            cProducerOpenCL.transferAll = true;
            cFinder.producerOpenCL.add(cProducerOpenCL);
        }
        configureKeyProducerJavaRandom(keyProducerId, cFinder);
        configureConsumerJava(cFinder);
        Objects.requireNonNull(cFinder.consumerJava).threads = 1;

        Finder finder = new Finder(cFinder);
        final AtomicInteger reported = new AtomicInteger();
        finder.addResultListener(batchResult -> reported.incrementAndGet());
        finder.startKeyProducer();
        finder.startConsumer();
        finder.configureProducer();
        finder.initProducer();
        finder.startProducer();

        // act
        finder.shutdownAndAwaitTermination();

        // assert
        assertThat(reported.get(), is(equalTo(producers)));
    }

    /**
     * A result port held by another process is a start failure, as it is for the key producer's own
     * port (F157) and for a ZeroMQ publisher. The result server used to log it and run on without
     * reporting a single batch, ending with exit 0.
     */
    @Test
    public void startConsumer_resultPortHeldByAnotherProcess_failsTheStart() throws Exception {
        try (java.net.ServerSocket occupant = new java.net.ServerSocket(0)) {
            // arrange
            CFinder cFinder = new CFinder();
            CKeyProducerJavaSocket socket = new CKeyProducerJavaSocket();
            socket.mode = CKeyProducerJavaSocket.Mode.SERVER;
            socket.port = KeyProducerJavaSocketTest.findFreePort();
            socket.timeoutMillis = KeyProducerJavaTest.TIMEOUT_FOR_TERMINATE;
            socket.keyProducerId = "heldResultPortProducer";
            socket.broadcastResults = true;
            socket.resultPort = occupant.getLocalPort();
            cFinder.keyProducerJavaSocket.add(socket);
            configureConsumerJava(cFinder);
            Finder finder = new Finder(cFinder);
            try {
                finder.startKeyProducer();

                // act
                IOException e = assertThrows(IOException.class, finder::startConsumer);

                // assert
                assertThat(e.getMessage(), containsString("heldResultPortProducer"));
                assertThat(e.getMessage(), containsString(String.valueOf(occupant.getLocalPort())));
                assertThat(finder.isConsumerRunning(), is(false));
            } finally {
                finder.abortStart();
            }
        }
    }

    /** A start that fails after the consumer started must not leave its non-daemon threads running. */
    @Test
    public void abortStart_consumerStarted_consumerIsReleased() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        configureConsumerJava(cFinder);
        Finder finder = new Finder(cFinder);
        finder.startConsumer();

        // pre-assert
        assertThat(finder.isConsumerRunning(), is(true));

        // act
        finder.abortStart();

        // assert
        assertThat(finder.isConsumerRunning(), is(false));
    }

    /**
     * The teardown of the producers can fail (the producer releaser rethrows what a release threw).
     * The consumer must be released all the same, or its non-daemon threads keep the JVM alive after
     * the start error has been reported.
     */
    @Test
    public void abortStart_interruptThrows_consumerIsReleasedAnyway() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        configureConsumerJava(cFinder);
        final IllegalStateException teardownFailure = new IllegalStateException("teardown failed");
        Finder finder = new Finder(cFinder) {
            @Override
            public void interrupt() {
                super.interrupt();
                throw teardownFailure;
            }
        };
        finder.startConsumer();

        // act
        IllegalStateException thrown = assertThrows(IllegalStateException.class, finder::abortStart);

        // assert
        assertThat(thrown, is(sameInstance(teardownFailure)));
        assertThat(finder.isConsumerRunning(), is(false));
    }

    @Test
    public void shutdownAndAwaitTermination_producerFinished_producersAndKeyProducersReleased() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        String keyProducerId = "exampleId";
        final CProducerJava cProducerJava = new CProducerJava();
        cProducerJava.keyProducerId = keyProducerId;
        // One batch, then the producer ends by itself - the completion path under test.
        cProducerJava.runOnce = true;
        cFinder.producerJava.add(cProducerJava);
        configureKeyProducerJavaRandom(keyProducerId, cFinder);
        configureConsumerJava(cFinder);

        Finder finder = new Finder(cFinder);
        finder.startKeyProducer();
        finder.startConsumer();
        finder.configureProducer();
        finder.initProducer();
        finder.startProducer();

        // pre-assert
        assertThat(finder.getAllProducers(), is(not(empty())));
        assertThat(finder.getKeyProducers().values(), is(not(empty())));

        // act
        finder.shutdownAndAwaitTermination();

        // assert
        assertThat(finder.getAllProducers(), is(empty()));
        assertThat(finder.getKeyProducers().values(), is(empty()));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="getAllProducers">
    @Test
    public void getAllProducers_noProducersSet_returnEmptyList() throws IOException {
        // arrange
        CFinder cFinder = new CFinder();
        Finder finder = new Finder(cFinder);
        // act
        List<Producer> allProducers = finder.getAllProducers();
        // assert
        assertThat(allProducers, is(empty()));
    }

    @Test
    public void getAllProducers_producersSetAndNotInitialized_returnList() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        configureProducerWithExamples(cFinder);
        configureConsumerJava(cFinder);
        Finder finder = new Finder(cFinder);
        finder.startKeyProducer();
        finder.startConsumer();
        finder.configureProducer();
        // act
        List<Producer> allProducers = finder.getAllProducers();
        // assert
        assertThat(allProducers, hasSize(3));
        finder.interrupt();
        finder.shutdownAndAwaitTermination();
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="startKeyProducer">
    @Test
    public void startKeyProducer_keyProducerIdIsNull_ExceptionThrown() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        configureKeyProducerJavaRandom(null, cFinder);

        configureConsumerJava(cFinder);
        Finder finder = new Finder(cFinder);
        // act
        assertThrows(KeyProducerIdNullException.class, () -> finder.startKeyProducer());
    }

    @Test
    public void startKeyProducer_keyProducerIdIsNotUnique_ExceptionThrown() throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        String sameIdTwice = "123";
        configureKeyProducerJavaRandom(sameIdTwice, cFinder);
        configureKeyProducerJavaRandom(sameIdTwice, cFinder);

        configureConsumerJava(cFinder);
        Finder finder = new Finder(cFinder);
        // act
        assertThrows(KeyProducerIdIsNotUniqueException.class, () -> finder.startKeyProducer());
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="configureProducer">
    /**
     * The consumer's database load is the long step of the startup, so a producer that names no
     * configured key producer must fail before it, not after: {@code Main} starts the key producers,
     * then the consumer, then the producers.
     */
    @ParameterizedTest
    @EnumSource(ProducerList.class)
    public void startKeyProducer_producerKeyProducerIdIsNull_ExceptionThrown(ProducerList producerList)
            throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        final CProducer cProducer = producerList.addProducer(cFinder);
        // null is not valid or will find any other id
        cProducer.keyProducerId = null;
        configureKeyProducerJavaRandom("unknownId", cFinder);

        Finder finder = new Finder(cFinder);

        // act
        assertThrows(KeyProducerIdUnknownException.class, finder::startKeyProducer);
        finder.shutdownAndAwaitTermination();
    }

    @ParameterizedTest
    @EnumSource(ProducerList.class)
    public void startKeyProducer_producerKeyProducerIdHasATypo_ExceptionThrown(ProducerList producerList)
            throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        final CProducer cProducer = producerList.addProducer(cFinder);
        cProducer.keyProducerId = "exampleld";
        configureKeyProducerJavaRandom("exampleId", cFinder);

        Finder finder = new Finder(cFinder);

        // act
        assertThrows(KeyProducerIdUnknownException.class, finder::startKeyProducer);
        finder.shutdownAndAwaitTermination();
    }

    @ParameterizedTest
    @EnumSource(ProducerList.class)
    public void startKeyProducer_producerBatchSizeOutOfRange_ExceptionThrown(ProducerList producerList)
            throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        final CProducer cProducer = producerList.addProducer(cFinder);
        cProducer.keyProducerId = "exampleId";
        cProducer.batchSizeInBits = -1;
        configureKeyProducerJavaRandom("exampleId", cFinder);

        Finder finder = new Finder(cFinder);

        // act
        assertThrows(IllegalArgumentException.class, finder::startKeyProducer);
        finder.shutdownAndAwaitTermination();
    }

    /**
     * The producer lists of {@link CFinder}, each with its own configuration type. The early
     * validation of {@link Finder#startKeyProducer()} has to cover every one of them: a list it skips
     * fails only in {@link Finder#configureProducer()}, after the consumer's database load. No
     * producer is constructed before that, so the OpenCL list needs no device.
     */
    enum ProducerList {
        PRODUCER_JAVA {
            @Override
            CProducer addProducer(CFinder cFinder) {
                final CProducerJava cProducerJava = new CProducerJava();
                cFinder.producerJava.add(cProducerJava);
                return cProducerJava;
            }
        },
        PRODUCER_JAVA_SECRETS_FILES {
            @Override
            CProducer addProducer(CFinder cFinder) {
                final CProducerJavaSecretsFiles cProducerJavaSecretsFiles = new CProducerJavaSecretsFiles();
                cFinder.producerJavaSecretsFiles.add(cProducerJavaSecretsFiles);
                return cProducerJavaSecretsFiles;
            }
        },
        PRODUCER_OPENCL {
            @Override
            CProducer addProducer(CFinder cFinder) {
                final CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
                cFinder.producerOpenCL.add(cProducerOpenCL);
                return cProducerOpenCL;
            }
        };

        /**
         * Adds a default producer of this list's type to {@code cFinder}.
         *
         * @param cFinder the configuration to add it to
         * @return the added producer, to be configured further
         */
        abstract CProducer addProducer(CFinder cFinder);
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="testFullCycle">
    @ParameterizedTest
    @MethodSource(CommonDataProvider.DATA_PROVIDER_KEY_PRODUCER_TYPES)
    public void testFullCycle_keyProducerJavaSetAndInitialized_statesCorrect(
            CommonDataProvider.KeyProducerTypesLocal keyProducerType) throws Exception {
        // arrange
        CFinder cFinder = new CFinder();
        String keyProducerId = "exampleId";
        final CProducerJava cProducerJava = new CProducerJava();
        cProducerJava.keyProducerId = keyProducerId;
        cProducerJava.runOnce = false;
        cFinder.producerJava.add(cProducerJava);
        final Class keyProducerClass;
        switch (keyProducerType) {
            case KeyProducerJavaRandom:
                keyProducerClass = KeyProducerJavaRandom.class;
                configureKeyProducerJavaRandom(keyProducerId, cFinder);
                break;
            case KeyProducerJavaIncremental:
                keyProducerClass = KeyProducerJavaIncremental.class;
                configureKeyProducerJavaIncremental(keyProducerId, cFinder);
                break;
            case KeyProducerJavaBip39:
                keyProducerClass = KeyProducerJavaBip39.class;
                configureKeyProducerJavaBip39(keyProducerId, cFinder);
                break;
            case KeyProducerJavaSocket:
                keyProducerClass = KeyProducerJavaSocket.class;
                configureKeyProducerJavaSocket(keyProducerId, cFinder);
                break;
            case KeyProducerJavaWebSocket:
                keyProducerClass = KeyProducerJavaWebSocket.class;
                configureKeyProducerJavaWebSocket(keyProducerId, cFinder);
                break;
            case KeyProducerJavaZmq:
                keyProducerClass = KeyProducerJavaZmq.class;
                configureKeyProducerJavaZmq(keyProducerId, cFinder);
                break;
            default:
                throw new IllegalArgumentException("Unknown KeyProducerType: " + keyProducerType);
        }

        configureConsumerJava(cFinder);
        Finder finder = new Finder(cFinder);
        // act and assert the full cycle
        {
            // pre-assert
            assertThat(finder.getKeyProducers().keySet(), hasSize(0));
            // act
            finder.startKeyProducer();
            // assert
            assertThat(finder.getKeyProducers().keySet(), hasSize(1));
        }
        // assert the constructed producer is of the expected concrete class
        {
            KeyProducer keyProducer =
                    Objects.requireNonNull(finder.getKeyProducers().get(keyProducerId));
            assertThat(keyProducer.getClass().getCanonicalName(), is(keyProducerClass.getCanonicalName()));
        }
        {
            // pre-assert
            assertThat(finder.getAllConsumers(), hasSize(0));
            // act
            finder.startConsumer();
            // assert
            assertThat(finder.getAllConsumers(), hasSize(1));
        }

        {
            // pre-assert
            assertThat(finder.getAllProducers(), hasSize(0));
            // act
            finder.configureProducer();
            // assert
            assertThat(finder.getAllProducers(), hasSize(1));
            assertProducerState(finder.getAllProducers(), ProducerState.UNINITIALIZED);
        }

        {
            // act
            finder.initProducer();
            // assert
            assertProducerState(finder.getAllProducers(), ProducerState.INITIALIZED);
        }
        // catch the reference, it is not possible to get the reference afterwards the interrupt
        final List<Producer> allProducers = finder.getAllProducers();
        {
            // act
            finder.startProducer();
            // wait
            Thread.sleep(Duration.ofSeconds(1L));

            // assert
            assertProducerState(allProducers, ProducerState.RUNNING);
        }
        {
            // act
            finder.interrupt();
            // assert
            assertThat(finder.getAllProducers(), hasSize(0));
            assertProducerState(allProducers, ProducerState.NOT_RUNNING);
        }

        {
            // pre-assert
            assertThat(finder.getAllConsumers(), hasSize(1));
            // act
            finder.shutdownAndAwaitTermination();
            // assert
            assertThat(finder.getAllConsumers(), hasSize(0));
        }
    }
    // </editor-fold>

    @Test
    public void startKeyProducer_allConfiguredKeyProducerTypes_haveInstances() throws IOException {
        // Arrange
        CFinder cFinder = new CFinder();

        // Configure one instance for each KeyProducer type
        // 1. JavaRandom
        CKeyProducerJavaRandom javaRandom = new CKeyProducerJavaRandom();
        javaRandom.keyProducerId = "randomId";
        javaRandom.randomAlgorithm = CKeyProducerJavaRandomAlgorithm.RANDOM_CUSTOM_SEED;
        javaRandom.customSeed = 123L;
        cFinder.keyProducerJavaRandom.add(javaRandom);

        // 2. JavaBip39
        CKeyProducerJavaBip39 bip39 = new CKeyProducerJavaBip39();
        bip39.keyProducerId = "bip39Id";
        bip39.mnemonic = CKeyProducerJavaBip39.DEFAULT_MNEMONIC;
        cFinder.keyProducerJavaBip39.add(bip39);

        // 3. JavaIncremental
        CKeyProducerJavaIncremental incremental = new CKeyProducerJavaIncremental();
        incremental.keyProducerId = "incrementalId";
        cFinder.keyProducerJavaIncremental.add(incremental);

        // 4. JavaSocket
        CKeyProducerJavaSocket socket = new CKeyProducerJavaSocket();
        socket.keyProducerId = "socketId";
        socket.port = KeyProducerJavaSocketTest.findFreePort();
        cFinder.keyProducerJavaSocket.add(socket);

        // 5. JavaWebSocket
        CKeyProducerJavaWebSocket webSocket = new CKeyProducerJavaWebSocket();
        webSocket.keyProducerId = "webSocketId";
        webSocket.port = KeyProducerJavaSocketTest.findFreePort();
        cFinder.keyProducerJavaWebSocket.add(webSocket);

        // 6. JavaZmq — bind to a ZMQ ephemeral port ("*"), not a pre-picked one. The producer binds
        // in BIND mode (default); pre-picking a port via findFreePort() (open ServerSocket(0), close,
        // reuse the number) has a TOCTOU race — the port can be taken between the close and the ZMQ
        // bind, which intermittently failed CI with "ZMQ Errno 48" (EADDRINUSE). ZMQ resolves "*" to a
        // free port atomically at bind time. This test only asserts the producer instance exists, so it
        // never needs the concrete port.
        CKeyProducerJavaZmq zmq = new CKeyProducerJavaZmq();
        zmq.keyProducerId = "zmqId";
        zmq.address = "tcp://127.0.0.1:*";
        cFinder.keyProducerJavaZmq.add(zmq);

        Finder finder = new Finder(cFinder);

        // Act
        finder.startKeyProducer();

        // Assert
        assertThat(
                finder.getKeyProducers().keySet(),
                hasItems("randomId", "bip39Id", "incrementalId", "socketId", "webSocketId", "zmqId"));

        // Additionally assert each instance is of expected class type
        assertThat(finder.getKeyProducers().get("randomId"), instanceOf(KeyProducerJavaRandom.class));
        assertThat(finder.getKeyProducers().get("bip39Id"), instanceOf(KeyProducerJavaBip39.class));
        assertThat(finder.getKeyProducers().get("incrementalId"), instanceOf(KeyProducerJavaIncremental.class));
        assertThat(finder.getKeyProducers().get("socketId"), instanceOf(KeyProducerJavaSocket.class));
        assertThat(finder.getKeyProducers().get("webSocketId"), instanceOf(KeyProducerJavaWebSocket.class));
        assertThat(finder.getKeyProducers().get("zmqId"), instanceOf(KeyProducerJavaZmq.class));

        // Interrupt and free producers
        finder.interrupt();

        // Assert keyProducers map is empty after interrupt
        assertThat(finder.getKeyProducers().keySet(), is(empty()));
    }

    private void configureProducerWithExamples(CFinder cFinder) {
        String keyProducerId_producerJava = "exampleId_producerJava";
        String keyProducerId_producerJavaSecretsFiles = "exampleId_producerJavaSecretsFiles";
        String keyProducerId_producerOpenCL = "exampleId_producerOpenCL";
        CProducerJava cProducerJava = new CProducerJava();
        cProducerJava.keyProducerId = keyProducerId_producerJava;
        cFinder.producerJava.add(cProducerJava);
        CProducerJavaSecretsFiles cProducerJavaSecretsFiles = new CProducerJavaSecretsFiles();
        cProducerJavaSecretsFiles.keyProducerId = keyProducerId_producerJavaSecretsFiles;
        cFinder.producerJavaSecretsFiles.add(cProducerJavaSecretsFiles);
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.keyProducerId = keyProducerId_producerOpenCL;
        cFinder.producerOpenCL.add(cProducerOpenCL);
        configureKeyProducerJavaRandom(keyProducerId_producerJava, cFinder);
        configureKeyProducerJavaRandom(keyProducerId_producerJavaSecretsFiles, cFinder);
        configureKeyProducerJavaRandom(keyProducerId_producerOpenCL, cFinder);
    }

    private void configureKeyProducerJavaRandom(@Nullable String keyProducerId, CFinder cFinder) {
        CKeyProducerJavaRandom cKeyProducerJavaRandom = new CKeyProducerJavaRandom();
        cKeyProducerJavaRandom.keyProducerId = keyProducerId;
        cKeyProducerJavaRandom.randomAlgorithm = CKeyProducerJavaRandomAlgorithm.RANDOM_CUSTOM_SEED;
        cKeyProducerJavaRandom.customSeed = 0L;
        cFinder.keyProducerJavaRandom.add(cKeyProducerJavaRandom);
    }

    private void configureKeyProducerJavaIncremental(String keyProducerId, CFinder cFinder) {
        CKeyProducerJavaIncremental incremental = new CKeyProducerJavaIncremental();
        incremental.keyProducerId = keyProducerId;
        cFinder.keyProducerJavaIncremental.add(incremental);
    }

    private void configureKeyProducerJavaBip39(String keyProducerId, CFinder cFinder) {
        CKeyProducerJavaBip39 bip39 = new CKeyProducerJavaBip39();
        bip39.keyProducerId = keyProducerId;
        bip39.mnemonic = CKeyProducerJavaBip39.DEFAULT_MNEMONIC;
        cFinder.keyProducerJavaBip39.add(bip39);
    }

    private void configureKeyProducerJavaSocket(String keyProducerId, CFinder cFinder) {
        CKeyProducerJavaSocket socket = new CKeyProducerJavaSocket();
        socket.port = KeyProducerJavaSocketTest.findFreePort();
        socket.timeoutMillis = KeyProducerJavaTest.TIMEOUT_FOR_TERMINATE;
        socket.keyProducerId = keyProducerId;
        cFinder.keyProducerJavaSocket.add(socket);
    }

    private void configureKeyProducerJavaWebSocket(String keyProducerId, CFinder cFinder) {
        CKeyProducerJavaWebSocket socket = new CKeyProducerJavaWebSocket();
        socket.port = KeyProducerJavaSocketTest.findFreePort();
        socket.timeoutMillis = KeyProducerJavaTest.TIMEOUT_FOR_TERMINATE;
        socket.keyProducerId = keyProducerId;
        cFinder.keyProducerJavaWebSocket.add(socket);
    }

    private void configureKeyProducerJavaZmq(String keyProducerId, CFinder cFinder) {
        CKeyProducerJavaZmq zmq = new CKeyProducerJavaZmq();
        // Bind to a ZMQ ephemeral port ("*") rather than a pre-picked findFreePort() number, which has
        // a TOCTOU race (the port can be taken between the probe's ServerSocket close and the ZMQ bind
        // -> "ZMQ Errno 48" EADDRINUSE). ZMQ resolves "*" atomically at bind time; these tests only
        // exercise the producer lifecycle and never connect a client, so the concrete port is unneeded.
        zmq.address = "tcp://127.0.0.1:*";
        zmq.timeoutMillis = KeyProducerJavaTest.TIMEOUT_FOR_TERMINATE;
        zmq.keyProducerId = keyProducerId;
        cFinder.keyProducerJavaZmq.add(zmq);
    }

    private void configureConsumerJava(CFinder cFinder) throws IOException {
        boolean compressed = false;
        boolean useStaticAmount = true;
        TestAddressesLMDB testAddressesLMDB = new TestAddressesLMDB();

        TestAddressesFiles testAddresses = new TestAddressesFiles(compressed);
        File lmdbFolderPath = testAddressesLMDB.createTestLMDB(folder, testAddresses, useStaticAmount, false);

        CConsumerJava cConsumerJava = new CConsumerJava();
        cConsumerJava.lmdbConfigurationReadOnly = new CLMDBConfigurationReadOnly();
        cConsumerJava.lmdbConfigurationReadOnly.lmdbDirectory = lmdbFolderPath.getAbsolutePath();

        cFinder.consumerJava = cConsumerJava;
    }

    private static void assertProducerState(
            List<Producer> producerStateProviders, ProducerState expectedProducerState) {
        for (ProducerStateProvider producerStateProvider : producerStateProviders) {
            assertThat(producerStateProvider.getState(), is(equalTo(expectedProducerState)));
        }
    }

    // <editor-fold defaultstate="collapsed" desc="vanity forces transferAll (Step H)">
    @Test
    public void applyVanityFullTransferOverride_vanityEnabled_forcesTransferAllTrue() {
        // arrange
        CFinder cFinder = new CFinder();
        CConsumerJava cConsumerJava = new CConsumerJava();
        cConsumerJava.enableVanity = true;
        cFinder.consumerJava = cConsumerJava;
        CProducerOpenCL alreadyFull = new CProducerOpenCL();
        alreadyFull.transferAll = true;
        CProducerOpenCL compactByDefault = new CProducerOpenCL();
        cFinder.producerOpenCL = List.of(alreadyFull, compactByDefault);
        Finder finder = new Finder(cFinder);

        // act
        finder.applyVanityFullTransferOverride();

        // assert — both producers run full transfer; compact mode is disabled under vanity
        assertThat(alreadyFull.transferAll, is(true));
        assertThat(compactByDefault.transferAll, is(true));
    }

    @Test
    public void applyVanityFullTransferOverride_vanityDisabled_leavesTransferAllFalse() {
        // arrange
        CFinder cFinder = new CFinder();
        CConsumerJava cConsumerJava = new CConsumerJava();
        cConsumerJava.enableVanity = false;
        cFinder.consumerJava = cConsumerJava;
        CProducerOpenCL producer = new CProducerOpenCL();
        cFinder.producerOpenCL = List.of(producer);
        Finder finder = new Finder(cFinder);

        // act
        finder.applyVanityFullTransferOverride();

        // assert — without vanity the producer keeps its default (compact-capable) transferAll
        assertThat(producer.transferAll, is(false));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="P2SH-P2WPKH reaches the OpenCL kernel">
    @Test
    public void applyP2shP2wpkhToOpenClProducers_p2shP2wpkhEnabled_setsTheCheckAndKeepsCompactMode() {
        // arrange
        CFinder cFinder = new CFinder();
        CConsumerJava cConsumerJava = new CConsumerJava();
        cConsumerJava.enableP2shP2wpkh = true;
        cFinder.consumerJava = cConsumerJava;
        CProducerOpenCL compact = new CProducerOpenCL();
        compact.enableGpuFilter = true;
        CProducerOpenCL fullTransfer = new CProducerOpenCL();
        fullTransfer.transferAll = true;
        cFinder.producerOpenCL = List.of(compact, fullTransfer);
        Finder finder = new Finder(cFinder);

        // act
        finder.applyP2shP2wpkhToOpenClProducers();

        // assert — the kernel computes the third hash itself, so the GPU filter stays in use
        assertThat(compact.checkP2shP2wpkh, is(true));
        assertThat(compact.transferAll, is(false));
        assertThat(fullTransfer.checkP2shP2wpkh, is(true));
    }

    @Test
    public void applyP2shP2wpkhToOpenClProducers_p2shP2wpkhDisabled_turnsTheCheckOff() {
        // arrange
        CFinder cFinder = new CFinder();
        CConsumerJava cConsumerJava = new CConsumerJava();
        cConsumerJava.enableP2shP2wpkh = false;
        cFinder.consumerJava = cConsumerJava;
        CProducerOpenCL producer = new CProducerOpenCL();
        producer.checkP2shP2wpkh = true;
        cFinder.producerOpenCL = List.of(producer);
        Finder finder = new Finder(cFinder);

        // act
        finder.applyP2shP2wpkhToOpenClProducers();

        // assert — the consumer decides; a producer must not let keys through that nobody checks
        assertThat(producer.checkP2shP2wpkh, is(false));
    }
    // </editor-fold>
}
