// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.opencl;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import net.ladenthin.bitcoinaddressfinder.OpenCLPlatformAssume;
import net.ladenthin.bitcoinaddressfinder.OpenCLTest;
import net.ladenthin.bitcoinaddressfinder.configuration.CProducerOpenCL;
import net.ladenthin.bitcoinaddressfinder.configuration.KernelProfileStage;
import net.ladenthin.bitcoinaddressfinder.persistence.AddressIterable;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BinaryFuse8AddressPresence;
import net.ladenthin.bitcoinaddressfinder.persistence.inmemory.BinaryFuse8GpuFilterData;
import net.ladenthin.bitcoinaddressfinder.util.BitHelper;
import nl.altindag.log.LogCaptor;
import nl.altindag.log.model.LogEvent;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

public class OpenCLContextTest {

    private final BitHelper bitHelper = new BitHelper();

    @Test
    public void signalChainingCheck_oneInstanceSharedByEveryContext() {
        // init() runs once per producer and once per tuner arm; the libjsig warning gate (warningOnce)
        // only says it once per JVM if every context asks the same instance. init() itself needs a
        // device, so the wiring is pinned by its declaration.
        final List<Field> sharedChecks = new ArrayList<>();
        for (Field field : OpenCLContext.class.getDeclaredFields()) {
            final int modifiers = field.getModifiers();
            if (field.getType() == SignalChainingCheck.class
                    && Modifier.isStatic(modifiers)
                    && Modifier.isFinal(modifiers)) {
                sharedChecks.add(field);
            }
        }

        assertThat(sharedChecks, hasSize(1));
    }

    /** Minimal in-memory {@link AddressIterable} of 20-byte hash160 snapshots for filter builds. */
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

    private static AddressIterable fiveEntryFilterSource() {
        List<byte[]> entries = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            byte[] h = new byte[20];
            h[0] = (byte) i;
            h[4] = (byte) (i * 7);
            entries.add(h);
        }
        return iterableOf(entries);
    }

    private static void uploadPayload(OpenCLContext context, BinaryFuse8GpuFilterData data) {
        long seed = data.seed();
        context.uploadGpuFilter(
                data.fingerprints(),
                (int) seed,
                (int) (seed >>> 32),
                data.segmentLength(),
                data.segmentLengthMask(),
                data.segmentCountLength());
    }

    // <editor-fold defaultstate="collapsed" desc="constructor">
    @Test
    public void constructor_defaultConstructor_noExceptionThrown() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();

        // act
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // assert
        assertThat(openCLContext, is(notNullValue()));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="buildOptions">
    @Test
    public void buildOptions_useSafeGcdInverseTrue_omitsLegacyDefine() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.useSafeGcdInverse = true;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, not(containsString(OpenCLContext.LEGACY_BINARY_GCD_INV_MOD_BUILD_OPTION)));
    }

    @Test
    public void buildOptions_useSafeGcdInverseFalse_appendsLegacyDefine() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.useSafeGcdInverse = false;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, containsString(OpenCLContext.LEGACY_BINARY_GCD_INV_MOD_BUILD_OPTION));
    }

    @Test
    public void buildOptions_defaultConfiguration_usesSafeGcd() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, not(containsString(OpenCLContext.LEGACY_BINARY_GCD_INV_MOD_BUILD_OPTION)));
    }

    @Test
    public void buildOptions_checkP2shP2wpkhTrue_appendsP2shP2wpkhDefine() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.checkP2shP2wpkh = true;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, containsString(OpenCLContext.CHECK_P2SH_P2WPKH_BUILD_OPTION));
    }

    @Test
    public void buildOptions_defaultConfiguration_omitsP2shP2wpkhDefine() {
        // arrange — off by default, so the production kernel is the one without the third hash
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, not(containsString(OpenCLContext.CHECK_P2SH_P2WPKH_BUILD_OPTION)));
    }

    @Test
    public void buildOptions_kernelProfileStageFull_omitsProfileDefines() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.kernelProfileStage = KernelProfileStage.FULL;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, not(containsString(OpenCLContext.PROFILE_SKIP_SECOND_HASH160_BUILD_OPTION)));
        assertThat(options, not(containsString(OpenCLContext.PROFILE_SKIP_HASH160_BUILD_OPTION)));
    }

    @Test
    public void buildOptions_kernelProfileStageOneHash160_appendsSkipSecondHashDefine() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.kernelProfileStage = KernelProfileStage.ONE_HASH160;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert: the single-chain define is present; the both-chains define is not (it is not a
        // substring of "-D PROFILE_SKIP_SECOND_HASH160").
        assertThat(options, containsString(OpenCLContext.PROFILE_SKIP_SECOND_HASH160_BUILD_OPTION));
        assertThat(options, not(containsString(OpenCLContext.PROFILE_SKIP_HASH160_BUILD_OPTION)));
    }

    @Test
    public void buildOptions_kernelProfileStageNoHash160_appendsSkipHashDefine() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.kernelProfileStage = KernelProfileStage.NO_HASH160;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, containsString(OpenCLContext.PROFILE_SKIP_HASH160_BUILD_OPTION));
    }

    @Test
    public void buildOptions_logGpuDiagnosticsFalse_omitsNvVerbose() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.logGpuDiagnostics = false;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, not(containsString(OpenCLContext.NV_VERBOSE_BUILD_OPTION)));
    }

    @Test
    public void buildOptions_logGpuDiagnosticsTrue_appendsNvVerbose() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.logGpuDiagnostics = true;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, containsString(OpenCLContext.NV_VERBOSE_BUILD_OPTION));
    }

    @Test
    public void buildOptions_useReducedRadixFieldFalse_omitsReducedRadixDefine() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.useReducedRadixField = false;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, not(containsString(OpenCLContext.REDUCED_RADIX_FIELD_BUILD_OPTION)));
    }

    @Test
    public void buildOptions_useReducedRadixFieldTrue_appendsReducedRadixDefine() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.useReducedRadixField = true;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, containsString(OpenCLContext.REDUCED_RADIX_FIELD_BUILD_OPTION));
    }

    @Test
    public void buildOptions_noInlineHelpersExplicitFalse_omitsNoInlineDefine() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.noInlineHelpers = Boolean.FALSE;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, not(containsString(OpenCLContext.NO_INLINE_HELPERS_BUILD_OPTION)));
    }

    @Test
    public void buildOptions_noInlineHelpersExplicitTrue_appendsNoInlineDefine() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.noInlineHelpers = Boolean.TRUE;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, containsString(OpenCLContext.NO_INLINE_HELPERS_BUILD_OPTION));
    }

    @Test
    public void buildOptions_noInlineHelpersNullAuto_omitsNoInlineDefine() {
        // arrange: null (auto) must NOT append the define via the config-only overload; the AMD
        // vendor-detect lives in resolveEffectiveNoInlineHelpers + buildOptions(boolean) instead.
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.noInlineHelpers = null;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        // act
        String options = openCLContext.buildOptions();

        // assert
        assertThat(options, not(containsString(OpenCLContext.NO_INLINE_HELPERS_BUILD_OPTION)));
    }

    @Test
    public void buildOptionsBoolean_true_appendsNoInlineDefine() {
        // arrange
        OpenCLContext openCLContext = new OpenCLContext(new CProducerOpenCL(), bitHelper);

        // act + assert
        assertThat(openCLContext.buildOptions(true), containsString(OpenCLContext.NO_INLINE_HELPERS_BUILD_OPTION));
        assertThat(
                openCLContext.buildOptions(false), not(containsString(OpenCLContext.NO_INLINE_HELPERS_BUILD_OPTION)));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="noInlineHelpers vendor auto-detect">
    @Test
    public void isAmdVendor_recognisesAmdReportsRejectsOthers() {
        // AMD's OpenCL runtimes report either form; match is case-insensitive.
        assertThat(OpenCLContext.isAmdVendor("Advanced Micro Devices, Inc."), is(true));
        assertThat(OpenCLContext.isAmdVendor("AMD"), is(true));
        assertThat(OpenCLContext.isAmdVendor("amd"), is(true));
        // non-AMD vendors.
        assertThat(OpenCLContext.isAmdVendor("NVIDIA Corporation"), is(false));
        assertThat(OpenCLContext.isAmdVendor("Intel(R) Corporation"), is(false));
        assertThat(OpenCLContext.isAmdVendor("The pocl project"), is(false));
        // defensive: null/blank.
        assertThat(OpenCLContext.isAmdVendor(null), is(false));
        assertThat(OpenCLContext.isAmdVendor(""), is(false));
    }

    @Test
    public void resolveEffectiveNoInlineHelpers_autoOnAmd_outOfLineWithSlowRuntimeWarning() {
        // arrange: null = auto -> out-of-line on AMD (unchanged), now WARNs about the ~4x runtime cost.
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.noInlineHelpers = null;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        try (LogCaptor logCaptor = LogCaptor.forClass(OpenCLContext.class)) {
            // act
            boolean effective = openCLContext.resolveEffectiveNoInlineHelpers(
                    "AMD Radeon RX 7900 XTX", "Advanced Micro Devices, Inc.");

            // assert: still out-of-line (true), but a ~4x-slower warning is logged.
            assertThat(effective, is(true));
            assertThat(
                    logCaptor.getWarnLogs().stream()
                            .anyMatch(m -> m.contains("OUT-OF-LINE")
                                    && m.contains("~4x SLOWER")
                                    && m.contains("source: auto")),
                    is(true));
        }
    }

    @Test
    public void resolveEffectiveNoInlineHelpers_autoOnNonAmd_inlinesAndLogsReason() {
        // arrange: null = auto -> inline on non-AMD (already optimal: fast compile + full speed), INFO.
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.noInlineHelpers = null;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        try (LogCaptor logCaptor = LogCaptor.forClass(OpenCLContext.class)) {
            // act
            boolean effective = openCLContext.resolveEffectiveNoInlineHelpers(
                    "NVIDIA GeForce RTX 3070 Laptop GPU", "NVIDIA Corporation");

            // assert
            assertThat(effective, is(false));
            assertThat(
                    logCaptor.getInfoLogs().stream()
                            .anyMatch(m -> m.contains("INLINED")
                                    && m.contains("non-AMD device")
                                    && m.contains("source: auto")),
                    is(true));
            // and no warning on the already-optimal path
            assertThat(logCaptor.getWarnLogs().isEmpty(), is(true));
        }
    }

    @Test
    public void resolveEffectiveNoInlineHelpers_explicitTrue_outOfLineWithSlowRuntimeWarning() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.noInlineHelpers = Boolean.TRUE;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        try (LogCaptor logCaptor = LogCaptor.forClass(OpenCLContext.class)) {
            // act: forced out-of-line even on a non-AMD device.
            boolean effective =
                    openCLContext.resolveEffectiveNoInlineHelpers("NVIDIA GeForce RTX 3070", "NVIDIA Corporation");

            // assert: honoured, and a ~4x-slower runtime warning is logged.
            assertThat(effective, is(true));
            assertThat(
                    logCaptor.getWarnLogs().stream()
                            .anyMatch(m -> m.contains("OUT-OF-LINE")
                                    && m.contains("~4x SLOWER")
                                    && m.contains("source: explicit configuration")),
                    is(true));
        }
    }

    @Test
    public void resolveEffectiveNoInlineHelpers_explicitFalseOnAmd_inlinesWithSlowCompileWarning() {
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.noInlineHelpers = Boolean.FALSE;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        try (LogCaptor logCaptor = LogCaptor.forClass(OpenCLContext.class)) {
            // act: forced inline on AMD (the full-speed path).
            boolean effective = openCLContext.resolveEffectiveNoInlineHelpers(
                    "AMD Radeon RX 7900 XTX", "Advanced Micro Devices, Inc.");

            // assert: honoured (inline), with a slow-first-compile warning.
            assertThat(effective, is(false));
            assertThat(
                    logCaptor.getWarnLogs().stream()
                            .anyMatch(m ->
                                    m.contains("INLINED") && m.contains("AMD device") && m.contains("8-16+ minutes")),
                    is(true));
        }
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="kernelProfileStage builds and runs">
    /**
     * Every {@link KernelProfileStage} must compile and run on the device — this guards the
     * {@code #ifdef PROFILE_*} guards in the kernel so the profiling suite (GpuFuse8FilterBenchmark
     * {@code -p kernelProfileStage=...}) never breaks. Timing/correctness is not asserted here (the
     * non-FULL modes intentionally emit incorrect hashes); only that the kernel builds and a launch
     * completes and returns a result buffer.
     *
     * @param stage the kernel profiling stage under test
     */
    @ParameterizedTest
    @EnumSource(KernelProfileStage.class)
    @OpenCLTest
    public void kernelProfileStage_buildsAndRuns(KernelProfileStage stage) throws IOException {
        new OpenCLPlatformAssume().assumeOpenClLibraryAvailableAndOneOpenCL2_0OrGreaterDeviceAvailable();
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        cProducerOpenCL.batchSizeInBits = 8;
        cProducerOpenCL.keysPerWorkItem = 1;
        cProducerOpenCL.kernelProfileStage = stage;
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);
        try {
            openCLContext.init();

            // act
            try (OpenCLGridResult result = openCLContext.createKeys(BigInteger.valueOf(0x1234_5600L))) {
                // assert: a launch completed and produced a readable result buffer
                assertThat(result.getResult().capacity(), is(greaterThan(0)));
            }
        } finally {
            openCLContext.close();
        }
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="init">
    @OpenCLTest
    @Test
    public void init_defaultConfiguration_logsSelectedDeviceInfo() throws IOException {
        new OpenCLPlatformAssume().assumeOpenClLibraryAvailableAndOneOpenCL2_0OrGreaterDeviceAvailable();
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);

        try (LogCaptor logCaptor = LogCaptor.forClass(OpenCLContext.class)) {
            // act
            openCLContext.init();

            // assert — the device dump is emitted one record per line (see MultilineLogger), so the
            // header and the property block are separate events rather than one multi-line message
            List<String> infoMessages = logCaptor.getLogEvents().stream()
                    .filter(e -> "INFO".equals(e.getLevel()))
                    .map(LogEvent::getFormattedMessage)
                    .toList();
            assertThat(infoMessages, hasItem(equalTo("Selected OpenCL device:")));
            assertThat(infoMessages, hasItem(containsString("--- Info for OpenCL device:")));
            // no record may carry a line break of its own: that is the property the split preserves
            assertThat(infoMessages.stream().anyMatch(m -> m.indexOf('\n') >= 0 || m.indexOf('\r') >= 0), is(false));
        } finally {
            openCLContext.close();
        }
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="device byte-order guard">
    @Test
    public void assertDeviceByteOrderSupported_littleEndian_doesNotThrow() {
        // little-endian matches GPU_NATIVE_WORD_ORDER -> no exception
        OpenCLContext.assertDeviceByteOrderSupported(java.nio.ByteOrder.LITTLE_ENDIAN, "test-le-device");
    }

    @Test
    public void assertDeviceByteOrderSupported_bigEndian_throws() {
        UnsupportedOperationException ex = assertThrows(
                UnsupportedOperationException.class,
                () -> OpenCLContext.assertDeviceByteOrderSupported(java.nio.ByteOrder.BIG_ENDIAN, "test-be-device"));
        assertThat(ex.getMessage(), containsString("test-be-device"));
        assertThat(ex.getMessage(), containsString("BIG_ENDIAN"));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="compact-mode version guard">
    @Test
    public void assertCompactModeDeviceVersionSupported_notRequested_doesNotThrow() {
        // compact mode not requested -> version is irrelevant
        OpenCLContext.assertCompactModeDeviceVersionSupported(false, new ComparableVersion("1.2"), "test-old-device");
    }

    @Test
    public void assertCompactModeDeviceVersionSupported_requested_version2dot0_doesNotThrow() {
        OpenCLContext.assertCompactModeDeviceVersionSupported(true, new ComparableVersion("2.0"), "test-device");
    }

    @Test
    public void assertCompactModeDeviceVersionSupported_requested_version3dot0_doesNotThrow() {
        // 3.0 is a superset of 2.0 — should also pass
        OpenCLContext.assertCompactModeDeviceVersionSupported(true, new ComparableVersion("3.0"), "test-device");
    }

    @Test
    public void assertCompactModeDeviceVersionSupported_requested_version1dot2_throws() {
        UnsupportedOperationException ex = assertThrows(
                UnsupportedOperationException.class,
                () -> OpenCLContext.assertCompactModeDeviceVersionSupported(
                        true, new ComparableVersion("1.2"), "test-old-device"));
        assertThat(ex.getMessage(), containsString("test-old-device"));
        assertThat(ex.getMessage(), containsString("2.0"));
    }
    // </editor-fold>

    // <editor-fold defaultstate="collapsed" desc="uploadGpuFilter / isInitialized (Step D)">
    @OpenCLTest
    @Test
    public void uploadGpuFilter_andClose_doesNotThrow() throws IOException {
        new OpenCLPlatformAssume().assumeOpenClLibraryAvailableAndOneOpenCL2_0OrGreaterDeviceAvailable();
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);
        BinaryFuse8GpuFilterData data =
                BinaryFuse8AddressPresence.populateFrom(fiveEntryFilterSource()).toGpuFilterData();

        // act + assert (no exception)
        openCLContext.init();
        uploadPayload(openCLContext, data);
        openCLContext.close();
    }

    @OpenCLTest
    @Test
    public void isInitialized_falseBeforeInit_trueAfterInit_falseAfterRelease() throws IOException {
        new OpenCLPlatformAssume().assumeOpenClLibraryAvailableAndOneOpenCL2_0OrGreaterDeviceAvailable();
        // arrange
        CProducerOpenCL cProducerOpenCL = new CProducerOpenCL();
        OpenCLContext openCLContext = new OpenCLContext(cProducerOpenCL, bitHelper);
        BinaryFuse8GpuFilterData data =
                BinaryFuse8AddressPresence.populateFrom(fiveEntryFilterSource()).toGpuFilterData();

        // assert: false before init
        assertThat(openCLContext.isInitialized(), is(false));

        // act: init + upload
        openCLContext.init();
        assertThat(openCLContext.isInitialized(), is(true));
        uploadPayload(openCLContext, data);
        assertThat(openCLContext.isInitialized(), is(true));

        // act: release
        openCLContext.close();
        assertThat(openCLContext.isInitialized(), is(false));
    }
    // </editor-fold>
}
