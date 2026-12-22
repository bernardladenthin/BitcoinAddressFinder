// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.statistics;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

public class StatisticsTest {

    // <editor-fold defaultstate="collapsed" desc="createStatisticsMessage">
    /**
     * The GPU-filtered case: the producers generate far more candidates than reach LMDB, because the
     * GPU pre-filter discards almost all of them. The line must show <b>both</b> ends — the generated
     * rate (the GPU's real output) and the LMDB-lookup rate (what survives) — plus how much was
     * pre-filtered. Before this, only the (tiny) lookup rate was shown, which made a busy GPU look
     * idle.
     */
    @Test
    public void createStatisticsMessage_gpuFiltered_showsGeneratedAndReachingLmdb() {
        // arrange
        Statistics statistics = new Statistics();
        // TreeMap so the rendered per-producer breakdown is deterministic (sorted by label)
        Map<String, Long> generatedKeysByProducer = new TreeMap<>();
        generatedKeysByProducer.put("exampleRandom (Random, CPU)", 900_000_000L);
        generatedKeysByProducer.put("exampleOpenCL (Random, GPU)", 3_000_000_000L);

        // act — 130 M candidates/s generated, only 2 M hash160 lookups/s reach LMDB
        String result = statistics.createStatisticsMessage(
                180_000L, // uptime -> 3 min
                53_000_000L, // lookups against LMDB (lifetime)
                2_000_000.0, // lookup rate/s (post-filter)
                3_900_000_000L, // candidates generated (lifetime)
                130_000_000.0, // generation rate/s (pre-filter)
                2, // hash160 lookups per candidate
                60L,
                159_000_000L, // sum of contains time -> avg 3 ms
                generatedKeysByProducer,
                2L,
                4L,
                4567L,
                1234L,
                5678L,
                6789L);

        // assert
        assertThat(
                result,
                is(equalTo("Statistics: [uptime 3 min] [Generated 130.0 M/s (3900 M total)]"
                        + " [-> LMDB 2.000 M/s (53 M lookups total), 99.23% pre-filtered] [rate window 60s]"
                        + " [Keys per producer: exampleOpenCL (Random, GPU)=3.000 G (76.9%),"
                        + " exampleRandom (Random, CPU)=900.0 M (23.1%)]"
                        + " [Producers running: 2] [Consumers running: 4]"
                        + " [Consumer ready for work (queue empty): 4567]"
                        + " [Producer blocked (queue full): 1234] [Average contains time: 3 ns]"
                        + " [keys queue size: 5678] [Hits: 6789]")));
    }

    /**
     * Full-transfer (no GPU pre-filter): every generated candidate reaches LMDB as two hash160
     * lookups, so there is nothing to pre-filter and the {@code % pre-filtered} clause is omitted
     * rather than printed as {@code 0.00%}.
     */
    @Test
    public void createStatisticsMessage_fullTransfer_omitsPreFilterClause() {
        // arrange
        Statistics statistics = new Statistics();

        // act — 100 M candidates/s -> 200 M lookups/s (both variants of every candidate)
        String result = statistics.createStatisticsMessage(
                180_000L,
                400_000_000L,
                200_000_000.0,
                200_000_000L,
                100_000_000.0,
                2, // hash160 lookups per candidate
                60L,
                0L,
                new TreeMap<>(),
                0L,
                0L,
                0L,
                0L,
                0L,
                0L);

        // assert
        assertThat(
                result,
                is(equalTo("Statistics: [uptime 3 min] [Generated 100.0 M/s (200 M total)]"
                        + " [-> LMDB 200.0 M/s (400 M lookups total)] [rate window 60s]"
                        + " [Keys per producer: none] [Producers running: 0] [Consumers running: 0]"
                        + " [Consumer ready for work (queue empty): 0] [Producer blocked (queue full): 0]"
                        + " [Average contains time: 0 ns] [keys queue size: 0] [Hits: 0]")));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="formatRate">
    @Test
    public void formatRate_autoScalesAcrossTheWholeRange() {
        assertThat(Statistics.formatRate(412.0), is(equalTo("412/s")));
        assertThat(Statistics.formatRate(2_013_000.0), is(equalTo("2.013 M/s")));
        assertThat(Statistics.formatRate(130_000_000.0), is(equalTo("130.0 M/s")));
        assertThat(Statistics.formatRate(1_500_000_000.0), is(equalTo("1.500 G/s")));
        assertThat(Statistics.formatRate(3_000.0), is(equalTo("3.000 k/s")));
        // Exact scale boundaries: pin the >= comparisons in formatRate (a > mutant would drop each
        // value into the next-smaller unit, e.g. 1_000_000_000 -> "1000.0 M/s" instead of "1.000 G/s").
        assertThat(Statistics.formatRate(1_000_000_000.0), is(equalTo("1.000 G/s")));
        assertThat(Statistics.formatRate(1_000_000.0), is(equalTo("1.000 M/s")));
        assertThat(Statistics.formatRate(1_000.0), is(equalTo("1.000 k/s")));
    }

    /**
     * The regression this scale exists to prevent: rounding the scaled value to a whole number made
     * every rate in the first half of a decade collapse into one bucket, so a GPU at 1.0 G/s and one
     * at 1.4 G/s both printed {@code "1 G/s"} — reported from the field as making tuned runs
     * impossible to compare once they crossed 1 G/s. Distinct rates must stay distinguishable, and
     * that has to hold at every unit boundary, not only at G/s.
     */
    @Test
    public void formatRate_ratesWithinTheSameDecade_stayDistinguishable() {
        assertThat(Statistics.formatRate(1_000_000_000.0), is(not(equalTo(Statistics.formatRate(1_400_000_000.0)))));
        assertThat(Statistics.formatRate(1_000_000.0), is(not(equalTo(Statistics.formatRate(1_400_000.0)))));
        assertThat(Statistics.formatRate(1_000.0), is(not(equalTo(Statistics.formatRate(1_400.0)))));
        // and the specific pair from the report
        assertThat(Statistics.formatRate(1_400_000_000.0), is(equalTo("1.400 G/s")));
    }

    /**
     * A value that rounds up to a thousand of its unit is shown in the next unit: the rounding to
     * {@code SIGNIFICANT_DIGITS} decides the unit, not the unrounded magnitude. Below the carry the
     * value keeps its unit.
     */
    @Test
    public void formatRate_valueRoundingUpToAThousandOfItsUnit_carriesIntoTheNextUnit() {
        assertThat(Statistics.formatRate(999_999.9), is(equalTo("1.000 M/s")));
        assertThat(Statistics.formatRate(999_999_999.0), is(equalTo("1.000 G/s")));
        assertThat(Statistics.formatRate(999_950.0), is(equalTo("1.000 M/s")));
        assertThat(Statistics.formatRate(999.96), is(equalTo("1.000 k/s")));
        assertThat(Statistics.formatRate(999.5), is(equalTo("1.000 k/s")));
    }

    @Test
    public void formatRate_valueBelowTheCarry_keepsItsUnit() {
        assertThat(Statistics.formatRate(999.4), is(equalTo("999/s")));
        assertThat(Statistics.formatRate(999_949.0), is(equalTo("999.9 k/s")));
        assertThat(Statistics.formatRate(999_949_999.0), is(equalTo("999.9 M/s")));
    }

    /**
     * The precision of the rounding follows the value: its integer digits below a thousand, four from a
     * thousand on. A value with exactly four integer digits is the case that tells the two apart (a
     * precision one short renders {@code 1234.5} as {@code "1.200 k/s"}); a value that is not a number
     * renders as zero, an infinite one says so (it passes the rounding unchanged, and a rounding that
     * replaced it with zero would render {@code Long.MAX_VALUE}), and a negative or fractional one as
     * its whole number, as before.
     */
    @Test
    public void formatRate_precisionFollowsTheIntegerDigits() {
        assertThat(Statistics.formatRate(1_234.5), is(equalTo("1.235 k/s")));
        assertThat(Statistics.formatRate(12.5), is(equalTo("13/s")));
        assertThat(Statistics.formatRate(0.4), is(equalTo("0/s")));
        assertThat(Statistics.formatRate(Double.NaN), is(equalTo("0/s")));
        assertThat(Statistics.formatRate(Double.POSITIVE_INFINITY), is(equalTo("Infinity G/s")));
        assertThat(Statistics.formatRate(-2_500.4), is(equalTo("-2500/s")));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="describeProducerShares">
    /**
     * The reason this group counts candidates instead of dispatched batches: two GPUs at
     * {@code batchSizeInBits} 24 and 21 running 1156 and 595 batches look like a 2:1 split, while
     * the candidates they actually produced are a 20:1 split. The rendered shares must show the
     * latter.
     */
    @Test
    public void describeProducerShares_producersWithDifferentGridSizes_showsTheWorkSplitNotTheBatchSplit() {
        Map<String, Long> generatedKeysByProducer = new TreeMap<>();
        generatedKeysByProducer.put("gpu0 (Incremental, GPU)", 1156L * 16_777_216L); // 2^24 grid
        generatedKeysByProducer.put("gpu1 (Random, GPU)", 595L * 2_097_152L); // 2^21 grid

        String result = Statistics.describeProducerShares(generatedKeysByProducer);

        assertThat(result, is(equalTo("gpu0 (Incremental, GPU)=19.39 G (94.0%), gpu1 (Random, GPU)=1.248 G (6.0%)")));
    }

    @Test
    public void describeProducerShares_noProducers_isNone() {
        assertThat(Statistics.describeProducerShares(new TreeMap<>()), is(equalTo("none")));
    }

    /**
     * A producer can be registered before it has generated anything (its first batch is still in
     * flight). Dividing by a zero total would yield {@code NaN%}; the share is omitted instead.
     */
    @Test
    public void describeProducerShares_registeredButNothingGenerated_omitsTheShare() {
        Map<String, Long> generatedKeysByProducer = new TreeMap<>();
        generatedKeysByProducer.put("gpu0 (Incremental, GPU)", 0L);

        String result = Statistics.describeProducerShares(generatedKeysByProducer);

        assertThat(result, is(equalTo("gpu0 (Incremental, GPU)=0")));
    }

    @Test
    public void describeProducerShares_singleProducer_isTheWholeHundredPercent() {
        Map<String, Long> generatedKeysByProducer = new TreeMap<>();
        generatedKeysByProducer.put("gpu0 (Random, GPU)", 79_455L * 4_194_304L);

        String result = Statistics.describeProducerShares(generatedKeysByProducer);

        assertThat(result, is(equalTo("gpu0 (Random, GPU)=333.3 G (100.0%)")));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="formatCount">
    @Test
    public void formatCount_autoScalesAcrossTheWholeRange() {
        assertThat(Statistics.formatCount(412L), is(equalTo("412")));
        assertThat(Statistics.formatCount(3_000L), is(equalTo("3.000 k")));
        assertThat(Statistics.formatCount(130_000_000L), is(equalTo("130.0 M")));
        assertThat(Statistics.formatCount(19_398_263_296L), is(equalTo("19.40 G")));
        // Exact scale boundaries: pin the >= comparisons (a > mutant would drop each value into the
        // next-smaller unit, e.g. 1_000_000_000 -> "1000 M" instead of "1 G").
        assertThat(Statistics.formatCount(1_000_000_000L), is(equalTo("1.000 G")));
        assertThat(Statistics.formatCount(1_000_000L), is(equalTo("1.000 M")));
        assertThat(Statistics.formatCount(1_000L), is(equalTo("1.000 k")));
        assertThat(Statistics.formatCount(0L), is(equalTo("0")));
    }

    @Test
    public void formatCount_valueRoundingUpToAThousandOfItsUnit_carriesIntoTheNextUnit() {
        assertThat(Statistics.formatCount(999_999_999L), is(equalTo("1.000 G")));
        assertThat(Statistics.formatCount(999_950L), is(equalTo("1.000 M")));
        assertThat(Statistics.formatCount(999_949L), is(equalTo("999.9 k")));
        assertThat(Statistics.formatCount(1_234L), is(equalTo("1.234 k")));
        assertThat(Statistics.formatCount(999L), is(equalTo("999")));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="lookupsPerCandidate">
    /**
     * With {@code enableP2shP2wpkh} every candidate stands for three lookups, not two: 100 M candidates/s are
     * 300 M potential lookups/s, so 3 M/s reaching LMDB are 99 % pre-filtered. Reckoned with two per candidate the
     * line would say 98.50 %.
     */
    @Test
    public void createStatisticsMessage_threeLookupsPerCandidate_reckonsThePreFilterShareWithThree() {
        // act
        String result = createMessage(3, 3_000_000.0, 100_000_000.0);

        // assert
        assertThat(result, containsString(", 99.00% pre-filtered]"));
    }

    /** Full transfer with three lookups per candidate: nothing is filtered, so nothing is claimed. */
    @Test
    public void createStatisticsMessage_threeLookupsPerCandidateFullTransfer_omitsPreFilterClause() {
        // act
        String result = createMessage(3, 300_000_000.0, 100_000_000.0);

        // assert
        assertThat(result, not(containsString("pre-filtered")));
    }

    /** Two of three possible lookups arriving is a third filtered away, which two per candidate would hide. */
    @Test
    public void createStatisticsMessage_threeLookupsPerCandidateTwoArrive_showsThePreFilterClause() {
        // act
        String result = createMessage(3, 200_000_000.0, 100_000_000.0);

        // assert
        assertThat(result, containsString(", 33.33% pre-filtered]"));
    }

    private static String createMessage(int lookupsPerCandidate, double lookupRate, double generatedRate) {
        return new Statistics()
                .createStatisticsMessage(
                        180_000L,
                        400_000_000L,
                        lookupRate,
                        200_000_000L,
                        generatedRate,
                        lookupsPerCandidate,
                        60L,
                        0L,
                        new TreeMap<>(),
                        0L,
                        0L,
                        0L,
                        0L,
                        0L,
                        0L);
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="describeFilterEffect boundary">
    /**
     * Boundary guard for the pre-filter clause: when the LMDB-lookup rate is exactly zero (nothing
     * has reached the consumer yet) the clause must be omitted, not printed as {@code 100.00%
     * pre-filtered}. This pins the {@code lookupsPerSecond <= 0.0} boundary in describeFilterEffect.
     */
    @Test
    public void createStatisticsMessage_zeroLookupRate_omitsPreFilterClause() {
        Statistics statistics = new Statistics();

        String result = statistics.createStatisticsMessage(
                180_000L,
                0L, // lookups lifetime
                0.0, // lookup rate/s -> exactly the boundary
                200_000_000L, // generated lifetime
                100_000_000.0, // generation rate/s (> 0, so potentialLookups > 0)
                2, // hash160 lookups per candidate
                60L,
                0L,
                new TreeMap<>(),
                0L,
                0L,
                0L,
                0L,
                0L,
                0L);

        assertThat(result, containsString("[-> LMDB 0/s (0 M lookups total)] [rate window 60s]"));
    }
    // </editor-fold>
}
