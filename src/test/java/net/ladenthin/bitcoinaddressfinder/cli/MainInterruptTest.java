// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.cli;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

import net.ladenthin.bitcoinaddressfinder.configuration.CCommand;
import net.ladenthin.bitcoinaddressfinder.configuration.CConfiguration;
import net.ladenthin.bitcoinaddressfinder.configuration.CConsumerJava;
import net.ladenthin.bitcoinaddressfinder.configuration.CFinder;
import net.ladenthin.bitcoinaddressfinder.configuration.CKeyProducerJavaRandom;
import net.ladenthin.bitcoinaddressfinder.configuration.CProducerJava;
import org.junit.jupiter.api.Test;

/** Tests what {@link Main#run()} does with an interrupt of the thread it runs on. */
public class MainInterruptTest {

    private static final String KEY_PRODUCER_ID = "random";

    /**
     * {@code Finder.shutdownAndAwaitTermination} leaves it to its caller to restore the interrupt
     * status. {@code run()} turns the exception into an unchecked one, which says nothing about an
     * interrupt, so without restoring the status the request is lost to whoever embeds it.
     */
    @Test
    public void run_threadInterruptedDuringAFind_failsAndKeepsTheInterruptStatus() {
        // arrange
        final Main main = new Main(endlessFindWithoutDatabase());

        // act -- the wait for the producers, which never end by themselves, is the first to notice it
        Thread.currentThread().interrupt();
        final IllegalStateException thrown;
        final boolean interruptStatusKept;
        try {
            thrown = assertThrows(IllegalStateException.class, main::run);
        } finally {
            interruptStatusKept = Thread.interrupted();
        }

        // assert
        assertThat(thrown.getCause(), is(instanceOf(InterruptedException.class)));
        assertThat(interruptStatusKept, is(true));
    }

    private static CConfiguration endlessFindWithoutDatabase() {
        final CKeyProducerJavaRandom keyProducer = new CKeyProducerJavaRandom();
        keyProducer.keyProducerId = KEY_PRODUCER_ID;
        final CProducerJava producer = new CProducerJava();
        producer.keyProducerId = KEY_PRODUCER_ID;
        producer.batchSizeInBits = 1;
        final CConsumerJava consumer = new CConsumerJava();
        consumer.threads = 1;
        consumer.lmdbConfigurationReadOnly.disableAddressLookup = true;
        final CFinder finder = new CFinder();
        finder.keyProducerJavaRandom.add(keyProducer);
        finder.producerJava.add(producer);
        finder.consumerJava = consumer;
        final CConfiguration configuration = new CConfiguration();
        configuration.command = CCommand.Find;
        configuration.finder = finder;
        return configuration;
    }
}
