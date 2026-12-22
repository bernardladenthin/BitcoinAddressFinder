// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.opencl;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.io.Resources;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import lombok.ToString;
import net.ladenthin.bitcoinaddressfinder.configuration.CProducerOpenCL;
import net.ladenthin.bitcoinaddressfinder.configuration.GpuFilterType;
import net.ladenthin.bitcoinaddressfinder.constants.OpenClKernelConstants;
import net.ladenthin.bitcoinaddressfinder.opencl.binding.ClApi;
import net.ladenthin.bitcoinaddressfinder.opencl.binding.ClBufferFlags;
import net.ladenthin.bitcoinaddressfinder.opencl.binding.ClCommandQueue;
import net.ladenthin.bitcoinaddressfinder.opencl.binding.ClContext;
import net.ladenthin.bitcoinaddressfinder.opencl.binding.ClKernel;
import net.ladenthin.bitcoinaddressfinder.opencl.binding.ClMem;
import net.ladenthin.bitcoinaddressfinder.opencl.binding.ClProgram;
import net.ladenthin.bitcoinaddressfinder.opencl.binding.OpenClBinding;
import net.ladenthin.bitcoinaddressfinder.util.BitHelper;
import net.ladenthin.bitcoinaddressfinder.util.ByteBufferUtility;
import net.ladenthin.bitcoinaddressfinder.util.MultilineLogger;
import net.ladenthin.bitcoinaddressfinder.util.PrivateKeyValidator;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opencl.CL10;
import org.lwjgl.opencl.CL11;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OpenCL context and kernel lifecycle wrapper used by the GPU producer.
 */
@ToString
public class OpenCLContext implements ReleaseCLObject {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpenCLContext.class);

    /**
     * The libjsig check shared by every context of this JVM, so its warning is logged once per process
     * rather than once per producer or tuner arm (see {@link SignalChainingCheck#warningOnce}).
     */
    private static final SignalChainingCheck SIGNAL_CHAINING_CHECK = new SignalChainingCheck();

    /**
     * Loads the OpenCL kernel sources from the classpath and strips {@code #include} directives.
     *
     * @return one source string per kernel source resource
     * @throws IOException if a resource cannot be read
     */
    public String[] getOpenCLPrograms() throws IOException {
        List<String> resourceNamesContent = getResourceNamesContent(getResourceNames());
        List<String> resourceNamesContentWithReplacements = new ArrayList<>(resourceNamesContent.size());
        for (String content : resourceNamesContent) {
            String contentWithReplacements = content;
            contentWithReplacements = contentWithReplacements.replaceAll("#include.*", "");
            resourceNamesContentWithReplacements.add(contentWithReplacements);
        }
        return resourceNamesContentWithReplacements.toArray(new String[0]);
    }

    private List<String> getResourceNames() {
        List<String> resourceNames = new ArrayList<>();
        resourceNames.add("inc_defines.h");
        resourceNames.add("copyfromhashcat/inc_vendor.h");
        resourceNames.add("copyfromhashcat/inc_types.h");
        resourceNames.add("copyfromhashcat/inc_platform.h");
        resourceNames.add("copyfromhashcat/inc_platform.cl");
        resourceNames.add("copyfromhashcat/inc_common.h");
        resourceNames.add("copyfromhashcat/inc_common.cl");
        resourceNames.add("copyfromhashcat/inc_hash_sha256.h");
        resourceNames.add("copyfromhashcat/inc_hash_sha256.cl");
        resourceNames.add("copyfromhashcat/inc_hash_ripemd160.h");
        resourceNames.add("copyfromhashcat/inc_hash_ripemd160.cl");

        resourceNames.add("copyfromhashcat/inc_ecc_secp256k1.h");
        resourceNames.add("copyfromhashcat/inc_ecc_secp256k1.cl");
        // Reduced-radix 2^26 field module (our own file; does not touch copyfromhashcat). Provides the
        // 10x26 multiply/square plus the u32[8] <-> 2^26 compatibility layer used by test_fe10x26 and
        // FieldMulBenchmark. Must come after inc_ecc_secp256k1.* (it reuses u32/u64/PRIVATE_AS) and
        // before the custom kernel file that references its symbols.
        resourceNames.add("inc_ecc_secp256k1_fe10x26.cl");
        resourceNames.add("inc_ecc_secp256k1custom.cl");
        return resourceNames;
    }

    private static final String KERNEL_NAME = "generateKeysKernel_grid";

    /** Placeholder used in log lines when the driver reports no {@code CL_DEVICE_VENDOR}. */
    private static final String UNKNOWN_VENDOR = "unknown";

    /** Global work size of the fixed-base precompute kernels, which are single-work-item by design. */
    private static final long SINGLE_WORK_ITEM = 1L;

    /**
     * {@code clBuildProgram} options string (Stage-0 quick win). Kept as a single constant so it is
     * trivial to A/B and revert.
     *
     * <ul>
     *   <li>{@code -cl-std=CL1.2} — pins the OpenCL C language version. The kernel only uses features
     *       available in OpenCL C 1.1/1.2: the compact-mode counter is the <b>extension</b>
     *       {@code atomic_add} on global {@code int} (core since OpenCL C 1.1, advertised by every
     *       target via {@code cl_khr_global_int32_base_atomics}); the hashcat {@code IS_OPENCL} path
     *       likewise uses the 1.1 {@code atomic_add}/{@code atomic_sub}/{@code atomic_or} (the C11
     *       {@code atomic_*_explicit} forms are {@code IS_METAL}-only). It deliberately does <b>not</b>
     *       force {@code CL2.0}: pocl's CPU device advertises only OpenCL C 1.2 (even on an OpenCL 3.0
     *       platform) and rejects {@code -cl-std=CL2.0} with {@code CL_BUILD_PROGRAM_FAILURE}
     *       ("device cpu doesn't support that OpenCL C version"), which broke the {@code test-opencl}
     *       (pocl) CI job. {@code CL1.2} is accepted by every OpenCL 1.2+ device (pocl CPU and the
     *       NVIDIA GPU alike). The compact-mode <em>device</em> version gate is separate and unchanged
     *       (see {@link #REQUIRED_COMPACT_MODE_VERSION} / {@link #assertCompactModeDeviceVersionSupported}).</li>
     *   <li>{@code -cl-mad-enable} — permits fused multiply-add contraction. This kernel is
     *       integer-only so the effect is expected to be marginal, but it is harmless and part of
     *       the documented quick-win set (see docs/performance.md, "Stage 0").</li>
     * </ul>
     *
     * <p>Deliberately omits {@code -cl-fast-relaxed-math}: it only affects floating-point math, of
     * which this kernel has none.
     */
    private static final String CL_BUILD_OPTIONS = "-cl-std=CL1.2 -cl-mad-enable";

    /**
     * Build define that makes {@code inv_mod} fall back to the legacy binary-GCD modular inverse.
     * Appended to the build options only when {@link CProducerOpenCL#useSafeGcdInverse} is
     * {@code false}; the kernel uses safegcd by default (see {@code inc_ecc_secp256k1.cl}).
     */
    @VisibleForTesting
    static final String LEGACY_BINARY_GCD_INV_MOD_BUILD_OPTION = "-D USE_LEGACY_BINARY_GCD_INV_MOD";

    /** Kernel define that skips the compressed hash160 chain (profiling: isolate one hash chain). */
    @VisibleForTesting
    static final String PROFILE_SKIP_SECOND_HASH160_BUILD_OPTION = "-D PROFILE_SKIP_SECOND_HASH160";

    /** Kernel define that skips both hash160 chains (profiling: isolate EC arithmetic). */
    @VisibleForTesting
    static final String PROFILE_SKIP_HASH160_BUILD_OPTION = "-D PROFILE_SKIP_HASH160";

    /**
     * Kernel define that makes compact mode also compute the nested SegWit (P2SH-P2WPKH) script hash of every
     * key and probe the GPU filter with it. Appended only when {@link CProducerOpenCL#checkP2shP2wpkh} is
     * set; without it the kernel is the one without the third hash.
     */
    @VisibleForTesting
    static final String CHECK_P2SH_P2WPKH_BUILD_OPTION = "-D CHECK_P2SH_P2WPKH";

    /** NVIDIA verbose-build flag; appended when {@link CProducerOpenCL#logGpuDiagnostics} is set. */
    @VisibleForTesting
    static final String NV_VERBOSE_BUILD_OPTION = "-cl-nv-verbose";

    /**
     * Build define that switches the scalar-walker hot loop to the reduced-radix 2²⁶ field
     * ({@code inc_ecc_secp256k1_fe10x26.cl}). Appended only when
     * {@link CProducerOpenCL#useReducedRadixField} is {@code true}; the default walk uses the vendored
     * radix-2³² field.
     */
    @VisibleForTesting
    static final String REDUCED_RADIX_FIELD_BUILD_OPTION = "-D USE_REDUCED_RADIX_FIELD";

    /**
     * Build define that forces the kernel's {@code DECLSPEC} helpers out-of-line
     * ({@code __attribute__((noinline))}). Appended when the <em>effective</em> noinline decision is
     * {@code true} (see {@link #resolveEffectiveNoInlineHelpers}); it slashes the AMD LLVM/comgr cold
     * compile time (≈ minutes → seconds) by partitioning the otherwise-megamerged kernel, at a heavy
     * runtime cost on other vendors (≈4.5× slower on NVIDIA). See {@code docs/performance.md}.
     */
    @VisibleForTesting
    static final String NO_INLINE_HELPERS_BUILD_OPTION = "-D FORCE_NO_INLINE";

    /**
     * Returns whether an OpenCL {@code CL_DEVICE_VENDOR} string denotes an AMD device. Case-insensitive
     * match on {@code "amd"} or {@code "advanced micro devices"} (the two forms AMD's OpenCL runtimes
     * report). {@code null}/blank → {@code false}.
     *
     * @param deviceVendor the device's {@code CL_DEVICE_VENDOR} string (may be {@code null})
     * @return {@code true} iff the vendor string identifies AMD
     */
    @VisibleForTesting
    static boolean isAmdVendor(@Nullable String deviceVendor) {
        if (deviceVendor == null) {
            return false;
        }
        final String v = deviceVendor.toLowerCase(Locale.ROOT);
        return v.contains("amd") || v.contains("advanced micro devices");
    }

    /**
     * Resolves the <b>effective</b> {@code noInlineHelpers} decision for the selected device and logs
     * the outcome with its reason. Honours the tri-state {@link CProducerOpenCL#noInlineHelpers}:
     * <ul>
     *   <li>{@code null} (auto) → {@code true} only when {@link #isAmdVendor(String)} matches the
     *       device vendor (the AMD multi-minute-compile fix), {@code false} on every other vendor.</li>
     *   <li>explicit {@link Boolean#TRUE}/{@link Boolean#FALSE} → used verbatim (vendor-detection
     *       skipped).</li>
     * </ul>
     *
     * <p>The <em>return value</em> is unchanged by this method; only the log level differs so the
     * tradeoff is never silent. Every effective path that is not both fast-to-compile <em>and</em>
     * full-speed logs a {@code WARN}: an <b>out-of-line</b> kernel warns it runs <b>~4× slower</b> (any
     * vendor); an <b>inlined</b> kernel on <b>AMD</b> warns its <b>first compile takes 8-16+ min</b>
     * (then comgr-cached). Only the already-optimal case (inline on non-AMD) logs at {@code INFO}.
     *
     * <p>Logged because the choice materially changes both compile time (minutes vs seconds on AMD) and
     * runtime throughput (≈4.5× on NVIDIA) — operators need an unambiguous record of which path ran and
     * why. See {@code docs/performance.md} §9–§10.
     *
     * @param deviceName   the selected device's {@code CL_DEVICE_NAME} (for the log line)
     * @param deviceVendor the selected device's {@code CL_DEVICE_VENDOR}
     * @return the effective decision: {@code true} to build with {@link #NO_INLINE_HELPERS_BUILD_OPTION}
     */
    @VisibleForTesting
    boolean resolveEffectiveNoInlineHelpers(String deviceName, @Nullable String deviceVendor) {
        final Boolean configured = producerOpenCL.noInlineHelpers;
        final boolean amd = isAmdVendor(deviceVendor);
        // A driver may report no vendor at all. Naming that explicitly beats logging a bare null,
        // and it keeps the log arguments non-null, which is what the nullness checker requires.
        final String vendorForLog = deviceVendor == null ? UNKNOWN_VENDOR : deviceVendor;
        // Effective decision (semantics unchanged): explicit true/false verbatim; null (auto) = out-of-line
        // on AMD only, inline elsewhere. Only the LOGGING differs — every path that is not already both
        // fast to compile AND fast at runtime now warns, so the tradeoff is never silent.
        final boolean effective = (configured != null) ? configured : amd;
        final String source = (configured == null) ? "auto" : "explicit configuration";

        if (effective) {
            // OUT-OF-LINE (-D FORCE_NO_INLINE): compiles fast (~3 s) but is ~4x slower at runtime.
            LOGGER.warn(
                    "noInlineHelpers -> OUT-OF-LINE kernel (-D FORCE_NO_INLINE) on device '{}' (vendor '{}', "
                            + "source: {}): the DECLSPEC helpers are out-of-lined, so the kernel compiles fast (~3 s) "
                            + "but runs ~4x SLOWER (measured ~3.6x on AMD RDNA3, ~4.5x on NVIDIA; see "
                            + "docs/performance.md sections 9-10). Set noInlineHelpers=false for the full-speed inlined "
                            + "kernel "
                            + "(one-time 8-16+ min compile on AMD, then comgr-cached).",
                    deviceName,
                    vendorForLog,
                    source);
        } else if (amd) {
            // INLINE on AMD: full runtime speed, but the first compile is slow (then comgr-cached).
            LOGGER.warn(
                    "noInlineHelpers -> INLINED kernel on AMD device '{}' (vendor '{}', source: {}): building for "
                            + "maximum throughput (~3.6x faster than out-of-line on RDNA3). The FIRST compile can take "
                            + "8-16+ minutes on AMD's LLVM/comgr back-end; it is then cached (comgr) so later starts "
                            + "are fast. Set noInlineHelpers=true for a fast ~3 s compile at ~4x lower runtime "
                            + "throughput.",
                    deviceName,
                    vendorForLog,
                    source);
        } else {
            // INLINE on non-AMD: fast to compile AND full runtime speed — nothing to warn about.
            LOGGER.info(
                    "noInlineHelpers -> INLINED kernel on non-AMD device '{}' (vendor '{}', source: {}) for full "
                            + "throughput; compiles quickly on this vendor.",
                    deviceName,
                    vendorForLog,
                    source);
        }
        return effective;
    }

    /**
     * Assembles the {@code clBuildProgram} options string for this context's producer configuration,
     * using {@code effectiveNoInlineHelpers} for the {@link #NO_INLINE_HELPERS_BUILD_OPTION} decision
     * (already resolved against the device vendor by {@link #resolveEffectiveNoInlineHelpers}). Includes
     * {@link #CL_BUILD_OPTIONS}, plus {@link #LEGACY_BINARY_GCD_INV_MOD_BUILD_OPTION} when
     * {@link CProducerOpenCL#useSafeGcdInverse} is {@code false}, the profiling define for a
     * non-{@code FULL} {@link CProducerOpenCL#kernelProfileStage}, {@link #CHECK_P2SH_P2WPKH_BUILD_OPTION} when
     * {@link CProducerOpenCL#checkP2shP2wpkh} is set, {@link #NV_VERBOSE_BUILD_OPTION} when
     * {@link CProducerOpenCL#logGpuDiagnostics} is set, and {@link #REDUCED_RADIX_FIELD_BUILD_OPTION}
     * when {@link CProducerOpenCL#useReducedRadixField} is set.
     *
     * @param effectiveNoInlineHelpers the resolved noinline decision (see
     *     {@link #resolveEffectiveNoInlineHelpers})
     * @return the build options string
     */
    @VisibleForTesting
    String buildOptions(boolean effectiveNoInlineHelpers) {
        final StringBuilder options = new StringBuilder(CL_BUILD_OPTIONS);
        if (!producerOpenCL.useSafeGcdInverse) {
            options.append(' ').append(LEGACY_BINARY_GCD_INV_MOD_BUILD_OPTION);
        }
        switch (producerOpenCL.kernelProfileStage) {
            case ONE_HASH160:
                options.append(' ').append(PROFILE_SKIP_SECOND_HASH160_BUILD_OPTION);
                break;
            case NO_HASH160:
                options.append(' ').append(PROFILE_SKIP_HASH160_BUILD_OPTION);
                break;
            case FULL:
            default:
                break;
        }
        if (producerOpenCL.checkP2shP2wpkh) {
            options.append(' ').append(CHECK_P2SH_P2WPKH_BUILD_OPTION);
        }
        if (producerOpenCL.logGpuDiagnostics) {
            options.append(' ').append(NV_VERBOSE_BUILD_OPTION);
        }
        if (producerOpenCL.useReducedRadixField) {
            options.append(' ').append(REDUCED_RADIX_FIELD_BUILD_OPTION);
        }
        if (effectiveNoInlineHelpers) {
            options.append(' ').append(NO_INLINE_HELPERS_BUILD_OPTION);
        }
        return options.toString();
    }

    /**
     * Config-only overload used where no device vendor is available (unit tests). Treats the tri-state
     * {@link CProducerOpenCL#noInlineHelpers} as {@code true} iff explicitly {@link Boolean#TRUE}
     * ({@code null} auto and {@link Boolean#FALSE} both omit the define); the vendor-aware auto path is
     * exercised through {@link #resolveEffectiveNoInlineHelpers} + {@link #buildOptions(boolean)}.
     *
     * @return the build options string for the configured (non-auto-resolved) flags
     */
    @VisibleForTesting
    String buildOptions() {
        return buildOptions(Boolean.TRUE.equals(producerOpenCL.noInlineHelpers));
    }

    private static final ComparableVersion REQUIRED_COMPACT_MODE_VERSION = new ComparableVersion("2.0");

    /**
     * Number of 4-bit windows ("positions") in the signed-digit comb: 64 windows covering the
     * 256-bit scalar, plus one extra position for the carry-out of the top window's signed recode
     * (it only ever holds magnitude 1 = {@code 2^256 * G}).
     */
    @VisibleForTesting
    static final int COMB_POSITIONS = 65;

    /**
     * Magnitude slots per position: {@code 1..8}, stored at slot index {@code mag-1}. The comb uses
     * signed digits {@code b in {-8..+7}}; negative digits reuse the magnitude-{@code |b|} entry
     * negated ({@code -P = (x, p - y)}), so only 8 points per position are stored (half the unsigned
     * {@code 0..15} layout).
     */
    @VisibleForTesting
    static final int COMB_MAGNITUDES = 8;

    private final CProducerOpenCL producerOpenCL;
    private final BitHelper bitHelper;

    /** Checks the alignment of each grid base before it is dispatched (see {@link #createKeys}). */
    @ToString.Exclude
    private final PrivateKeyValidator privateKeyValidator = new PrivateKeyValidator();

    @ToString.Exclude
    private final ClApi clApi;

    // Native-handle wrappers (ClContext / ClCommandQueue / ClProgram / ClKernel) —
    // toString is uninformative for any of them. openClTask is also excluded to avoid
    // recursive aggregation into this context's snapshot.
    @ToString.Exclude
    private @Nullable ClContext context;

    @ToString.Exclude
    private @Nullable ClCommandQueue commandQueue;

    @ToString.Exclude
    private @Nullable ClProgram program;

    @ToString.Exclude
    private @Nullable ClKernel kernel;

    @ToString.Exclude
    private @Nullable OpenClTask openClTask;

    /**
     * Launches the kernels this context runs itself (precompute, benchmark hooks) with the local work
     * size the key kernel gets too; set in {@link #init()}.
     */
    @ToString.Exclude
    private @Nullable OpenClKernelLauncher kernelLauncher;

    /**
     * GPU VRAM buffer holding the Binary Fuse 8 fingerprint slot array.
     *
     * <p>Always non-{@code null} between {@link #init()} and {@link #close()}: {@link #init()}
     * allocates a one-byte dummy placeholder so the kernel arguments are always bindable;
     * {@link #uploadGpuFilter} replaces it with the real filter. {@code null} before
     * {@code init()} and after {@code close()}.
     */
    @ToString.Exclude
    private @Nullable ClMem fuse8FingerprintsMem;

    /**
     * GPU VRAM buffer holding the 5-int Binary Fuse 8 metadata
     * {@code [seedLo, seedHi, segLen, segLenMask, segCountLen]}.
     *
     * <p>Always non-{@code null} between {@link #init()} and {@link #close()}: {@link #init()}
     * allocates a dummy zero-valued metadata block alongside the placeholder fingerprint buffer
     * so the kernel arguments are always bindable; {@link #uploadGpuFilter} replaces it with
     * the real metadata. {@code null} before {@code init()} and after {@code close()}.
     */
    @ToString.Exclude
    private @Nullable ClMem fuse8MetadataMem;

    /**
     * Which fingerprint width was actually uploaded, or {@code null} when only the placeholder is
     * bound.
     *
     * <p>Exists solely to make a width mismatch loud. The device cannot detect one: a Fuse-8 buffer
     * probed as {@code ushort*} reads two adjacent slots as one 16-bit fingerprint, which almost
     * never matches, so the filter rejects nearly everything — including funded addresses — while
     * the scan keeps running and reports nothing. That is indistinguishable from an honest empty
     * result, so it is checked on the host instead, where it can throw.
     */
    private @Nullable GpuFilterType uploadedFilterType;

    /**
     * Whether a real GPU filter has been uploaded via {@link #uploadGpuFilter}. {@code false}
     * means the buffers hold a dummy empty filter (allocated in {@link #init()} so the kernel
     * arguments are always bindable) and the kernel must run in full-transfer mode.
     */
    private boolean gpuFilterUploaded = false;

    /**
     * GPU VRAM buffer holding the precomputed {@code i·G} table used by the single-anchor affine
     * scalar walk (Stage 1). Entry {@code m-1} ({@code m = 1 .. keysPerWorkItem-1}) holds the
     * affine coordinates of {@code m·G} as {@code [x(8 words)][y(8 words)]} in device word order.
     *
     * <p>Built once and uploaded in {@link #init()} (the table is independent of the private key),
     * and released in {@link #close()}. When {@code keysPerWorkItem == 1} the walk never reads it,
     * so a one-byte placeholder is uploaded (zero-size device buffers are invalid) &mdash; mirroring
     * the empty-filter placeholder in {@link #allocateFilterBuffers}. {@code null} before
     * {@code init()} and after {@code close()}.
     */
    @ToString.Exclude
    private @Nullable ClMem igTableMem;

    /**
     * GPU VRAM buffer holding the fixed-base comb table used to compute the one-time anchor
     * {@code P0 = k0·G} (Stage 2). For {@code pos = 0 .. 63} and {@code digit = 0 .. 15} it holds the
     * affine point {@code (digit · 2^(4·pos))·G} as {@code [x(8 words)][y(8 words)]} in device word
     * order; entry {@code (pos, digit)} is at word offset {@code (pos*16 + digit)*16}. The
     * {@code digit == 0} slot is the point at infinity and is never read (left zero).
     *
     * <p>Built once and uploaded in {@link #init()} (independent of the private key), released in
     * {@link #close()}. ~64 KB. {@code null} before {@code init()} and after {@code close()}.
     */
    @ToString.Exclude
    private @Nullable ClMem combTableMem;

    private final ByteBufferUtility byteBufferUtility = new ByteBufferUtility(true);

    private boolean closed = false;

    /**
     * Creates a new OpenCL context.
     *
     * @param producerOpenCL the OpenCL producer configuration
     * @param bitHelper      the bit/batch-size helper
     */
    public OpenCLContext(CProducerOpenCL producerOpenCL, BitHelper bitHelper) {
        this(producerOpenCL, bitHelper, OpenClBinding.defaultClApi());
    }

    /**
     * Creates a new OpenCL context on an explicit OpenCL API, so tests can substitute it.
     *
     * @param producerOpenCL the OpenCL producer configuration
     * @param bitHelper      the bit/batch-size helper
     * @param clApi          the OpenCL API to work through
     */
    public OpenCLContext(CProducerOpenCL producerOpenCL, BitHelper bitHelper, ClApi clApi) {
        this.producerOpenCL = producerOpenCL;
        this.bitHelper = bitHelper;
        this.clApi = clApi;
    }

    /**
     * Initialises the OpenCL context, command queue, program and kernel.
     *
     * @throws IOException if loading the kernel sources fails
     */
    public void init() throws IOException {

        // #################### general ####################

        List<OpenCLPlatform> platforms = new OpenCLBuilder(clApi).build();

        OpenCLPlatformSelector platformSelector = new OpenCLPlatformSelector();
        OpenCLDeviceSelection selection = platformSelector.select(
                platforms, producerOpenCL.platformIndex, producerOpenCL.deviceType, producerOpenCL.deviceIndex);

        OpenCLDevice device = selection.device();
        // One record per line: the pretty device dump is a formatted block, and the log pattern's
        // CRLF guard would otherwise fold the whole property list onto one line separated by " | ".
        new MultilineLogger().info(LOGGER, "Selected OpenCL device:\n" + device.toStringPretty());
        // Fail fast on a big-endian device: the kernel canonicalises its output assuming a
        // little-endian device (see OpenClKernelConstants.GPU_NATIVE_WORD_ORDER), so running on
        // a big-endian device would produce silently corrupt results. Reject it cleanly instead.
        assertDeviceByteOrderSupported(device.getByteOrder(), device.deviceName());
        // Compact mode uses atomic_add on global memory, which requires OpenCL 2.0+.
        assertCompactModeDeviceVersionSupported(
                producerOpenCL.enableGpuFilter && !producerOpenCL.transferAll,
                device.getDeviceVersionAsComparableVersion(),
                device.deviceName());
        // Create a context for the selected device
        final ClContext localContext = clApi.createContext(selection.platform().platformId(), device.device());
        context = localContext;

        // Create a command-queue for the selected device. Opt-in device-side profiling is enabled
        // only when the diagnostic flag is set, so the production pipeline pays no profiling
        // overhead (see CProducerOpenCL.enableProfiling).
        commandQueue = clApi.createCommandQueue(localContext, device.device(), producerOpenCL.enableProfiling);

        // #################### kernel specifix ####################

        String[] openCLPrograms = getOpenCLPrograms();
        // Create the program from the source code
        final ClProgram localProgram = clApi.createProgramWithSource(localContext, openCLPrograms);
        program = localProgram;

        // Build the program with the Stage-0 quick-win options (see CL_BUILD_OPTIONS), plus the
        // per-config modular-inverse selector (see CProducerOpenCL.useSafeGcdInverse). The noinline
        // helper decision is resolved here against the selected device's vendor (auto-enabled for AMD
        // only; logged) — see resolveEffectiveNoInlineHelpers.
        final boolean effectiveNoInlineHelpers =
                resolveEffectiveNoInlineHelpers(device.deviceName(), device.deviceVendor());
        // The build is where an in-process LLVM takes over the JVM's signal handlers (see SignalChainingCheck).
        // One shared instance: init() runs once per producer and once per tuner arm, the warning is logged once.
        SIGNAL_CHAINING_CHECK
                .warningOnce(
                        System.getProperty("os.name", ""),
                        System.getenv("LD_PRELOAD"),
                        System.getProperty("java.home", ""))
                .ifPresent(LOGGER::warn);
        clApi.buildProgram(localProgram, device.device(), buildOptions(effectiveNoInlineHelpers));

        if (producerOpenCL.logGpuDiagnostics) {
            logProgramBuildLog(device);
        }

        // Create the kernel
        kernel = clApi.createKernel(localProgram, KERNEL_NAME);

        final long kernelWorkGroupSize = logKernelResourceUsage(device);
        final boolean poclCpuDevice = OpenClLocalWorkSize.isPoclCpuDevice(
                selection.platform().platformName(), device.deviceVersion(), device.deviceType());
        if (poclCpuDevice) {
            LOGGER.info(
                    "pocl CPU device: kernels are launched with a local work size of at most {} (driver"
                            + " default for the key kernel here: {}), because pocl's larger work-groups overflow"
                            + " its worker thread's stack and kill the JVM.",
                    OpenClLocalWorkSize.POCL_CPU_MAX_LOCAL_WORK_SIZE,
                    kernelWorkGroupSize);
        }

        openClTask = new OpenClTask(
                clApi, localContext, producerOpenCL, bitHelper, byteBufferUtility, kernelWorkGroupSize, poclCpuDevice);
        // The other kernels of the context (precompute below, benchmark hooks) get the same choice,
        // each for its own CL_KERNEL_WORK_GROUP_SIZE.
        kernelLauncher = new OpenClKernelLauncher(clApi, device.device(), poclCpuDevice);

        // Allocate a dummy empty filter so the kernel's fuse8 arguments are always bindable.
        // uploadGpuFilter() replaces it with the real filter; until then the kernel runs in
        // full-transfer mode (see createKeys()).
        allocateFilterBuffers(new byte[0], 0, 0, 2, 1, 0);
        gpuFilterUploaded = false;

        // Build and upload the i·G table for the single-anchor affine scalar walk. It depends only
        // on the curve and keysPerWorkItem (not on the private key), so it is built once here.
        uploadIGTable(producerOpenCL.keysPerWorkItem);

        // Build and upload the fixed-base comb table used to compute the one-time anchor P0 = k0·G.
        // Curve-only (key-independent), so built once here.
        uploadCombTable();
    }

    /**
     * Logs the built kernel's per-work-item resource usage (one INFO line at init). These standard
     * {@code clGetKernelWorkGroupInfo} values are the occupancy diagnostic used in {@code
     * docs/performance.md} ("Occupancy / register pressure"): {@code kernelMaxWorkGroupSize} below the
     * device's {@code CL_DEVICE_MAX_WORK_GROUP_SIZE} indicates the kernel is resource- (typically
     * register-) limited, and a non-zero {@code privateMemBytes} indicates register spilling to
     * device-local memory. {@code workGroupSizeMultiple} is the warp/wavefront size.
     *
     * @param device the selected OpenCL device the kernel was built for
     * @return the kernel's {@code CL_KERNEL_WORK_GROUP_SIZE} on the device
     */
    private long logKernelResourceUsage(OpenCLDevice device) {
        final ClKernel localKernel = Objects.requireNonNull(kernel);
        // Width matters: the two work-group sizes are size_t, the two memory sizes are cl_ulong.
        final long kernelMaxWorkGroupSize =
                clApi.getKernelWorkGroupInfoSize(localKernel, device.device(), CL10.CL_KERNEL_WORK_GROUP_SIZE);
        final long workGroupSizeMultiple = clApi.getKernelWorkGroupInfoSize(
                localKernel, device.device(), CL11.CL_KERNEL_PREFERRED_WORK_GROUP_SIZE_MULTIPLE);
        final long privateMemBytes =
                clApi.getKernelWorkGroupInfoUlong(localKernel, device.device(), CL11.CL_KERNEL_PRIVATE_MEM_SIZE);
        final long localMemBytes =
                clApi.getKernelWorkGroupInfoUlong(localKernel, device.device(), CL10.CL_KERNEL_LOCAL_MEM_SIZE);
        LOGGER.info(
                "Kernel resource usage: kernelMaxWorkGroupSize={} workGroupSizeMultiple={} privateMemBytes={} localMemBytes={}",
                kernelMaxWorkGroupSize,
                workGroupSizeMultiple,
                privateMemBytes,
                localMemBytes);
        // The heuristic starting-config suggestion lives in the device-info block
        // (OpenCLDevice.toStringPretty, logged above and shown by the OpenCLInfo command).
        return kernelMaxWorkGroupSize;
    }

    /**
     * Logs the full {@code clGetProgramBuildInfo} build log (enabled by {@link
     * CProducerOpenCL#logGpuDiagnostics}). On NVIDIA, building with {@link #NV_VERBOSE_BUILD_OPTION}
     * can surface ptxas register/spill stats here; the content is driver-dependent and may be empty.
     *
     * @param device the device the program was built for
     */
    private void logProgramBuildLog(OpenCLDevice device) {
        final ClProgram localProgram = Objects.requireNonNull(program);
        LOGGER.info("GPU program build log:\n{}", clApi.getProgramBuildLog(localProgram, device.device()));
    }

    /**
     * Fails fast when the selected OpenCL device does not match the byte order the kernel and
     * the host read path assume ({@link OpenClKernelConstants#GPU_NATIVE_WORD_ORDER}).
     *
     * <p>The kernel canonicalises its {@code u32} output (counts, indices, and the on-device
     * X / Y / hash160 byte-swaps) assuming a little-endian device. Running on a big-endian
     * device would corrupt those words silently, so this rejects it with a clear error rather
     * than producing wrong &mdash; and security-relevant &mdash; results. Extracted as a static
     * method so it can be unit-tested without a real device.
     *
     * @param deviceByteOrder the selected device's byte order (from {@code OpenCLDevice.getByteOrder()})
     * @param deviceName      the device name, for the error message
     * @throws UnsupportedOperationException if {@code deviceByteOrder} is not the supported order
     */
    @VisibleForTesting
    static void assertDeviceByteOrderSupported(ByteOrder deviceByteOrder, String deviceName) {
        if (!OpenClKernelConstants.GPU_NATIVE_WORD_ORDER.equals(deviceByteOrder)) {
            throw new UnsupportedOperationException("OpenCL device '" + deviceName + "' is " + deviceByteOrder
                    + "; only " + OpenClKernelConstants.GPU_NATIVE_WORD_ORDER
                    + " devices are supported (the kernel output is little-endian-canonicalised).");
        }
    }

    /**
     * Fails fast when the selected OpenCL device does not meet the minimum version required
     * for compact GPU filter mode.
     *
     * <p>Compact mode uses {@code atomic_add} on {@code __global uint*} memory, which requires
     * OpenCL 2.0 or later. When compact mode is not requested ({@code compactModeRequested ==
     * false}), this method is a no-op and does not inspect the device version.
     *
     * @param compactModeRequested {@code true} when {@code enableGpuFilter=true} and
     *     {@code transferAll=false}; {@code false} otherwise
     * @param deviceVersion        the selected device's version (from
     *     {@link OpenCLDevice#getDeviceVersionAsComparableVersion()})
     * @param deviceName           the device name, used in the error message
     * @throws UnsupportedOperationException if compact mode is requested but the device version
     *     is below 2.0
     */
    @VisibleForTesting
    static void assertCompactModeDeviceVersionSupported(
            boolean compactModeRequested, ComparableVersion deviceVersion, String deviceName) {
        if (!compactModeRequested) {
            return;
        }
        if (deviceVersion.compareTo(REQUIRED_COMPACT_MODE_VERSION) < 0) {
            throw new UnsupportedOperationException(
                    "Compact GPU filter mode (enableGpuFilter=true, transferAll=false) requires OpenCL 2.0+, "
                            + "but device '" + deviceName + "' reports version " + deviceVersion
                            + ". Set transferAll=true or upgrade to an OpenCL 2.0+ device.");
        }
    }

    /**
     * Returns the current OpenCL task, if one has been initialised.
     *
     * @return the active {@link OpenClTask}, or {@link Optional#empty()} before {@code init()}
     *     has run or after {@code close()}
     */
    public Optional<OpenClTask> getOpenClTask() {
        return Optional.ofNullable(openClTask);
    }

    /**
     * Returns whether this context has been initialised and not yet released.
     *
     * <p>{@code true} after {@link #init()} has created the OpenCL context and before
     * {@link #close()} releases it; {@code false} before {@code init()} and after
     * {@code close()}.
     *
     * @return {@code true} when the OpenCL context is live, {@code false} otherwise
     */
    public boolean isInitialized() {
        return context != null && !closed;
    }

    /**
     * Uploads a Binary Fuse 8 filter to GPU VRAM as two read-only device buffers.
     *
     * <p>The OpenCL layer accepts the filter as primitive arguments only &mdash; it never
     * depends on the persistence type that produced them. The caller (the
     * {@code ProducerOpenCL}, fed by the engine) decomposes the filter's public payload into
     * the fingerprint byte array and the five metadata integers before invoking this method.
     *
     * <p>Two {@code CL_MEM_READ_ONLY} buffers are allocated, filled through
     * {@code ClApi.writeBufferChunked} and retained for later kernel-argument binding: the fingerprint slot array and a 5-int metadata buffer
     * {@code [seedLo, seedHi, segLen, segLenMask, segCountLen]}. An empty filter
     * ({@code fingerprints.length == 0}, i.e. {@code segCountLen == 0}) still allocates a
     * one-byte placeholder fingerprint buffer (zero-size device buffers are invalid); the kernel
     * detects the empty filter via {@code segCountLen == 0} and never reports a hit.
     *
     * <p>Re-uploading releases any previously uploaded buffers first.
     *
     * @param fingerprints the fingerprint slot array
     * @param seedLo       low 32 bits of the construction seed
     * @param seedHi       high 32 bits of the construction seed
     * @param segLen       per-segment {@code reduce} length
     * @param segLenMask   {@code segLen - 1}
     * @param segCountLen  total fingerprint slot count ({@code fingerprints.length})
     * @throws IllegalStateException if the context has not been initialised
     */
    public void uploadGpuFilter(
            byte[] fingerprints, int seedLo, int seedHi, int segLen, int segLenMask, int segCountLen) {
        allocateFilterBuffers(fingerprints, seedLo, seedHi, segLen, segLenMask, segCountLen);
        gpuFilterUploaded = true;
        uploadedFilterType = GpuFilterType.FUSE_8;
    }

    /**
     * Uploads a Binary Fuse <b>16</b> filter to GPU VRAM, using the same two device buffers and the
     * same five-word metadata block as {@link #uploadGpuFilter(byte[], int, int, int, int, int)}.
     *
     * <p>The kernel takes a single {@code uchar*} fingerprint argument for both widths and casts it
     * to {@code ushort*} when {@code filter_type} says so. The 16-bit slots are uploaded as the
     * {@code short[]} directly (see {@code allocateFilterBuffersShort}); the device sees the array's
     * native <b>little-endian</b> bytes — a big-endian device is rejected outright in {@link #init()}
     * (see {@code assertDeviceByteOrderSupported}) — so it reads back exactly the values the CPU
     * filter holds, without a byte-array copy that would overflow at the Full DB tier.
     *
     * <p>Which width the kernel <em>probes</em> is decided separately, by
     * {@code producerOpenCL.gpuFilterType}. Uploading through this method and leaving that setting
     * at {@code FUSE_8} does not throw: it reinterprets 16-bit slots as 8-bit ones and silently
     * misses stored addresses. The two must be configured together.
     *
     * @param fingerprints the 16-bit fingerprint slot array
     * @param seedLo       low 32 bits of the construction seed
     * @param seedHi       high 32 bits of the construction seed
     * @param segLen       per-segment {@code reduce} length
     * @param segLenMask   {@code segLen - 1}
     * @param segCountLen  total fingerprint slot count ({@code fingerprints.length})
     * @throws IllegalStateException if the context has not been initialised
     */
    public void uploadGpuFilter16(
            short[] fingerprints, int seedLo, int seedHi, int segLen, int segLenMask, int segCountLen) {
        allocateFilterBuffersShort(fingerprints, seedLo, seedHi, segLen, segLenMask, segCountLen);
        gpuFilterUploaded = true;
        uploadedFilterType = GpuFilterType.FUSE_16;
    }

    /** Fuse-8 buffer upload: the {@code byte[]} slot array goes to the device as-is. */
    private void allocateFilterBuffers(
            byte[] fingerprints, int seedLo, int seedHi, int segLen, int segLenMask, int segCountLen) {
        allocateFilterBuffers(
                (long) fingerprints.length,
                (queue, mem) -> clApi.writeBufferChunked(queue, mem, fingerprints),
                seedLo,
                seedHi,
                segLen,
                segLenMask,
                segCountLen);
    }

    /**
     * Fuse-16 buffer upload: the {@code short[]} slot array goes to the device <b>directly</b> via
     * {@code Pointer.to(short[])}, never flattened into a {@code byte[]} first.
     *
     * <p>Flattening was wrong twice over at the Full DB tier: {@code slots * 2} overflowed a 32-bit
     * {@code int} to a negative length, and a Java {@code byte[]} cannot exceed
     * {@code Integer.MAX_VALUE} elements anyway, so a 3.1&nbsp;GB fuse-16 filter (1.55&nbsp;billion
     * 16-bit slots) could not be represented as bytes at all. Uploading the {@code short[]} directly
     * — exactly as the fuse-8 path uploads its {@code byte[]} and blocked bloom its {@code long[]} —
     * removes the byte-array limit; the device sees the array's native little-endian bytes, and a
     * big-endian device is rejected in {@link #init()}.
     */
    private void allocateFilterBuffersShort(
            short[] fingerprints, int seedLo, int seedHi, int segLen, int segLenMask, int segCountLen) {
        allocateFilterBuffers(
                (long) fingerprints.length * Short.BYTES,
                (queue, mem) -> clApi.writeBufferChunked(queue, mem, fingerprints),
                seedLo,
                seedHi,
                segLen,
                segLenMask,
                segCountLen);
    }

    /**
     * Allocates the two filter buffers and fills the fingerprint buffer through {@code upload}.
     *
     * <p>The payload is written in slices rather than allocated with a copy-host-pointer flag. The
     * binding cannot hand a Java array to the driver, so a single-shot upload would first need an
     * off-heap staging copy the size of the whole filter — several gigabytes at the Full-DB tier,
     * where the 16-bit filter's byte image does not even fit a Java {@code byte[]}.
     *
     * @param fingerprintByteSize size of the fingerprint payload in bytes
     * @param upload              writes the fingerprint payload into the allocated buffer
     * @param seedLo              low 32 bits of the construction seed
     * @param seedHi              high 32 bits of the construction seed
     * @param segLen              per-segment {@code reduce} length
     * @param segLenMask          {@code segLen - 1}
     * @param segCountLen         total fingerprint slot count
     */
    private void allocateFilterBuffers(
            long fingerprintByteSize,
            FilterUpload upload,
            int seedLo,
            int seedHi,
            int segLen,
            int segLenMask,
            int segCountLen) {
        final ClContext localContext = context;
        final ClCommandQueue localQueue = commandQueue;
        if (localContext == null || localQueue == null || closed) {
            throw new IllegalStateException("uploadGpuFilter called before init() or after close() (context="
                    + (localContext == null ? "null" : "set")
                    + ", closed="
                    + closed
                    + ", fingerprintByteSize="
                    + fingerprintByteSize
                    + ")");
        }

        // Release any previously uploaded filter so a re-upload does not leak device memory.
        releaseGpuFilter();

        // Zero-size device buffers are invalid; pad an empty filter to a single zero byte. The
        // kernel relies on segCountLen == 0 (not the buffer length) to detect the empty filter, so
        // the padding byte is never read.
        final boolean empty = fingerprintByteSize <= 0L;
        final long byteSize = empty ? 1L : fingerprintByteSize;
        final ClMem localFpMem = clApi.createBuffer(localContext, ClBufferFlags.READ_ONLY, byteSize);
        try {
            if (!empty) {
                upload.writeInto(localQueue, localFpMem);
            }
        } catch (RuntimeException e) {
            clApi.releaseMemObject(localFpMem);
            throw e;
        }

        final int[] metadata = new int[] {seedLo, seedHi, segLen, segLenMask, segCountLen};
        final ClMem localMetaMem;
        try {
            localMetaMem =
                    clApi.createBuffer(localContext, ClBufferFlags.READ_ONLY, (long) metadata.length * Integer.BYTES);
            clApi.writeBufferChunked(localQueue, localMetaMem, metadata);
        } catch (RuntimeException e) {
            // First buffer was allocated; free it before propagating so no VRAM is leaked.
            clApi.releaseMemObject(localFpMem);
            throw e;
        }
        fuse8FingerprintsMem = localFpMem;
        fuse8MetadataMem = localMetaMem;
    }

    /** Writes a filter payload into an already-allocated device buffer. */
    @FunctionalInterface
    private interface FilterUpload {

        /**
         * Writes the payload.
         *
         * @param commandQueue the queue to submit the writes to
         * @param mem          the destination device buffer
         */
        void writeInto(ClCommandQueue commandQueue, ClMem mem);
    }

    private void releaseGpuFilter() {
        uploadedFilterType = null;
        if (fuse8FingerprintsMem != null) {
            clApi.releaseMemObject(fuse8FingerprintsMem);
            fuse8FingerprintsMem = null;
        }
        if (fuse8MetadataMem != null) {
            clApi.releaseMemObject(fuse8MetadataMem);
            fuse8MetadataMem = null;
        }
    }

    private void uploadIGTable(int keysPerWorkItem) {
        final ClContext localContext = Objects.requireNonNull(context);
        // One entry per walked key (m = 1 .. keysPerWorkItem-1); at least one so the device buffer is
        // never zero-size. When keysPerWorkItem == 1 the walk reads no i*G entry, so the placeholder
        // (left unwritten by the kernel's count=0 run) is never consumed.
        final int entries = Math.max(keysPerWorkItem - 1, 1);
        if (producerOpenCL.useReducedRadixField) {
            // Refinement (b): store the i*G table in reduced-radix 2^26 form so the 2^26 scalar-walker
            // reads increment coordinates with no per-key fe10x26_from_u32x8 conversion. The vendored
            // precompute_ig_table emits only radix-2^32, so build into a scratch buffer and lower it
            // once with our own convert_ig_table_to_fe10x26 kernel (present only on the 2^26 build).
            final long radixBytes = (long) entries * OpenClKernelConstants.TWO_COORDINATES_NUM_BYTES;
            final ClMem radix32Table = clApi.createBuffer(localContext, ClBufferFlags.READ_WRITE, radixBytes);
            try {
                enqueuePrecomputeKernel(radix32Table, "precompute_ig_table", keysPerWorkItem - 1);
                final long bytes = (long) entries * OpenClKernelConstants.FE10X26_TWO_COORDINATES_NUM_BYTES;
                final ClMem localIgTable = clApi.createBuffer(localContext, ClBufferFlags.READ_WRITE, bytes);
                igTableMem = localIgTable;
                enqueueConvertIgTableToFe10x26(localIgTable, radix32Table, keysPerWorkItem - 1);
            } finally {
                clApi.releaseMemObject(radix32Table);
            }
        } else {
            final long bytes = (long) entries * OpenClKernelConstants.TWO_COORDINATES_NUM_BYTES;
            final ClMem localIgTable = clApi.createBuffer(localContext, ClBufferFlags.READ_WRITE, bytes);
            igTableMem = localIgTable;
            enqueuePrecomputeKernel(localIgTable, "precompute_ig_table", keysPerWorkItem - 1);
        }
    }

    /**
     * Lowers the radix-2³² i*G table {@code in} into the reduced-radix 2²⁶ layout {@code out} on the
     * device via the {@code convert_ig_table_to_fe10x26} kernel (single work item). Used only on the
     * 2²⁶ build path (see {@link #uploadIGTable}); that kernel exists only when the program was built
     * with {@link #REDUCED_RADIX_FIELD_BUILD_OPTION}.
     *
     * @param out   the destination 2²⁶ table buffer ({@code [x(10)][y(10)]} per entry)
     * @param in    the source radix-2³² table buffer ({@code [x(8)][y(8)]} per entry)
     * @param count number of entries to convert ({@code keysPerWorkItem - 1}; 0 is a valid no-op)
     */
    private void enqueueConvertIgTableToFe10x26(ClMem out, ClMem in, int count) {
        final ClProgram localProgram = Objects.requireNonNull(program);
        final ClCommandQueue localQueue = Objects.requireNonNull(commandQueue);
        final ClKernel convertKernel = clApi.createKernel(localProgram, "convert_ig_table_to_fe10x26");
        try {
            clApi.setKernelArg(convertKernel, 0, out);
            clApi.setKernelArg(convertKernel, 1, in);
            clApi.setKernelArgInt(convertKernel, 2, count);
            Objects.requireNonNull(kernelLauncher).launch(localQueue, convertKernel, SINGLE_WORK_ITEM);
            clApi.finish(localQueue);
        } finally {
            clApi.releaseKernel(convertKernel);
        }
    }

    /**
     * Runs a single-work-item fixed-base precompute kernel (see
     * {@code copyfromhashcat/inc_ecc_secp256k1.cl}) from the already-built program to populate
     * {@code out} on the device. Argument 0 is the output buffer; {@code countArg}, when non-{@code
     * null}, binds a trailing {@code const u32 count}.
     *
     * @param out        the device buffer to populate (kernel argument 0)
     * @param kernelName the precompute kernel name
     * @param countArg   value for a trailing {@code const u32 count} argument, or {@code null}
     */
    private void enqueuePrecomputeKernel(ClMem out, String kernelName, @Nullable Integer countArg) {
        final ClProgram localProgram = Objects.requireNonNull(program);
        final ClCommandQueue localQueue = Objects.requireNonNull(commandQueue);
        final ClKernel precomputeKernel = clApi.createKernel(localProgram, kernelName);
        try {
            clApi.setKernelArg(precomputeKernel, 0, out);
            if (countArg != null) {
                clApi.setKernelArgInt(precomputeKernel, 1, countArg);
            }
            Objects.requireNonNull(kernelLauncher).launch(localQueue, precomputeKernel, SINGLE_WORK_ITEM);
            clApi.finish(localQueue);
        } finally {
            clApi.releaseKernel(precomputeKernel);
        }
    }

    private void releaseIGTable() {
        if (igTableMem != null) {
            clApi.releaseMemObject(igTableMem);
            igTableMem = null;
        }
    }

    private void uploadCombTable() {
        final ClContext localContext = Objects.requireNonNull(context);
        final long bytes = (long) COMB_POSITIONS * COMB_MAGNITUDES * OpenClKernelConstants.TWO_COORDINATES_NUM_BYTES;
        final ClMem localCombTable = clApi.createBuffer(localContext, ClBufferFlags.READ_WRITE, bytes);
        combTableMem = localCombTable;
        enqueuePrecomputeKernel(localCombTable, "precompute_comb_table", null);
    }

    private void releaseCombTable() {
        if (combTableMem != null) {
            clApi.releaseMemObject(combTableMem);
            combTableMem = null;
        }
    }

    /**
     * Test hook: attempts to allocate a device buffer of {@code bytes}, <b>forces the driver to
     * actually back it</b>, and releases it. Its only purpose is to let a test observe, on a real
     * device, <b>how an over-large allocation actually fails</b>.
     *
     * <p><b>Why the fill/read step is required.</b> {@code clCreateBuffer} alone is not a reliable
     * probe: some drivers (NVIDIA, measured on an RTX 3070) allocate <em>lazily</em> and return
     * success from {@code clCreateBuffer} even for an absurd multi-exabyte request, deferring the
     * backing storage until first use. Only touching the buffer (a blocking 1-byte read here) forces
     * the driver to materialize it, which is where an impossible size is rejected. This is the same
     * reason the real RDNA3 failure appeared with an upload that pins host memory immediately, not
     * with a bare create.
     *
     * <p>The rejection surfaces as an
     * {@link net.ladenthin.bitcoinaddressfinder.opencl.binding.OpenClCallFailedException} — a
     * {@link RuntimeException} carrying a status such as {@code CL_MEM_OBJECT_ALLOCATION_FAILURE} /
     * {@code CL_OUT_OF_RESOURCES} / {@code CL_INVALID_BUFFER_SIZE} — and <b>never</b> an
     * {@link OutOfMemoryError}. That is the evidence behind {@code
     * TuneConfiguration.runArm}'s per-arm catch: the sweep probes {@code batchSizeInBits} up to {@link
     * net.ladenthin.bitcoinaddressfinder.constants.OpenClKernelConstants#BIT_COUNT_FOR_MAX_CHUNKS_ARRAY},
     * whose output buffer scales as {@code 2^bits} and can exceed what a smaller card allocates.
     * Because the device failure is a {@code CLException} (a {@code RuntimeException}), catching {@code
     * Exception} suffices to record that arm as unusable and continue (the catch also keeps {@code
     * OutOfMemoryError} for the independent case of a host-side readback buffer running out first). It
     * complements {@link OpenClConfigSuggestion}, which derives a <em>starting</em> batch from {@code
     * CL_DEVICE_MAX_MEM_ALLOC_SIZE} but is clamped well below the hard cap the tuner reaches.
     *
     * @param bytes requested buffer size; pass a value larger than the device's global memory to
     *     force the rejection path
     */
    @VisibleForTesting
    void allocateDeviceReadWriteBufferForTesting(long bytes) {
        final ClContext localContext = Objects.requireNonNull(context, "init() must run before allocating a buffer");
        final ClCommandQueue localQueue =
                Objects.requireNonNull(commandQueue, "init() must run before allocating a buffer");
        final ClMem mem = clApi.createBuffer(localContext, ClBufferFlags.READ_WRITE, bytes);
        try {
            // Force the (possibly lazy) driver to materialize the backing storage; this is where an
            // impossible size is rejected.
            final ByteBuffer probe = ByteBuffer.allocateDirect(1);
            clApi.enqueueReadBuffer(localQueue, mem, 0L, probe, false);
            clApi.finish(localQueue);
        } finally {
            clApi.releaseMemObject(mem);
        }
    }

    /**
     * Test hook: runs a single-work-item fixed-base precompute kernel from the already-built program
     * (e.g. {@code precompute_ig_table}, {@code precompute_comb_table} in
     * {@code copyfromhashcat/inc_ecc_secp256k1.cl}) into a fresh {@code CL_MEM_READ_WRITE} buffer and
     * returns the result bytes. This validates the on-device table generation against the bitcoinj
     * reference without changing the production (host-built) table path.
     *
     * @param kernelName  the precompute kernel to run (argument 0 is the output buffer)
     * @param outputBytes size of the output buffer in bytes
     * @param countArg    value for a trailing {@code const u32 count} argument, or {@code null} when
     *     the kernel takes only the output buffer
     * @return the kernel's output buffer contents
     */
    @VisibleForTesting
    byte[] runPrecomputeKernelForTesting(String kernelName, int outputBytes, @Nullable Integer countArg) {
        final ClContext localContext = Objects.requireNonNull(context);
        final ClCommandQueue localQueue = Objects.requireNonNull(commandQueue);

        final ClMem out = clApi.createBuffer(localContext, ClBufferFlags.READ_WRITE, outputBytes);
        try {
            enqueuePrecomputeKernel(out, kernelName, countArg);

            final ByteBuffer buf = ByteBuffer.allocateDirect(outputBytes);
            clApi.enqueueReadBuffer(localQueue, out, 0L, buf, false);
            clApi.finish(localQueue);

            final byte[] bytes = new byte[outputBytes];
            buf.position(0);
            buf.get(bytes);
            return bytes;
        } finally {
            clApi.releaseMemObject(out);
        }
    }

    /**
     * Benchmark hook: launches the {@code bench_inv_mod} microbenchmark kernel (see
     * {@code inc_ecc_secp256k1custom.cl}) over {@code globalWorkSize} work-items, each performing
     * {@code iterations} modular inverses with the build-selected {@code inv_mod}, and blocks until it
     * finishes. Used by {@code InvModBenchmark} to isolate the inverse cost; the work is fully on the
     * device (no result is read back). The output buffer and kernel are created and released per call.
     *
     * @param globalWorkSize     number of work-items (e.g. {@code 1 << gridSizeInBits})
     * @param iterations         inverses performed per work-item
     * @param inputHighLimbsZero {@code true} for ~160-bit operands (top three limbs zeroed),
     *     {@code false} for full ~256-bit operands
     */
    @VisibleForTesting
    public void runBenchInvMod(int globalWorkSize, int iterations, boolean inputHighLimbsZero) {
        final ClContext localContext = Objects.requireNonNull(context);
        final ClProgram localProgram = Objects.requireNonNull(program);
        final ClCommandQueue localQueue = Objects.requireNonNull(commandQueue);

        final ClKernel benchKernel = clApi.createKernel(localProgram, "bench_inv_mod");
        final ClMem out =
                clApi.createBuffer(localContext, ClBufferFlags.WRITE_ONLY, (long) globalWorkSize * Integer.BYTES);
        try {
            clApi.setKernelArg(benchKernel, 0, out);
            clApi.setKernelArgInt(benchKernel, 1, iterations);
            clApi.setKernelArgInt(benchKernel, 2, inputHighLimbsZero ? 1 : 0);
            Objects.requireNonNull(kernelLauncher).launch(localQueue, benchKernel, globalWorkSize);
            clApi.finish(localQueue);
        } finally {
            clApi.releaseMemObject(out);
            clApi.releaseKernel(benchKernel);
        }
    }

    // Filter-probe microbenchmark state. Held across calls on purpose: the filter reaches gigabytes
    // at production sizes, so uploading it per measured invocation would measure PCIe, not the probe.
    private @Nullable ClKernel benchFilterKernel;
    private @Nullable ClMem benchFilterMem;
    private @Nullable ClMem benchFilterMetaMem;
    private @Nullable ClMem benchFilterKeysMem;
    private @Nullable ClMem benchFilterHitsMem;
    private int benchFilterProbeCount;

    /**
     * Benchmark hook: uploads a Binary Fuse 8 filter and a probe-key array, and binds the
     * {@code benchmarkFilterFuse8} kernel. Pairs with {@link #runBenchFilterProbe()} and
     * {@link #releaseBenchFilterProbe()}.
     *
     * <p>Split into prepare/run/release so the multi-gigabyte upload happens once, outside the
     * timed region — measuring it per invocation would report PCIe bandwidth rather than probe cost.
     *
     * @param fingerprints the fuse fingerprint array
     * @param meta         {@code [seedLo, seedHi, segLen, segLenMask, segCountLen]}
     * @param probeKeys    the 64-bit keys to probe, one per work-item
     */
    @VisibleForTesting
    public void prepareBenchFilterProbeFuse8(byte[] fingerprints, int[] meta, long[] probeKeys) {
        prepareBenchFilterProbe(
                "benchmarkFilterFuse8",
                fingerprints.length,
                (queue, mem) -> clApi.writeBufferChunked(queue, mem, fingerprints),
                meta,
                probeKeys);
    }

    /**
     * Benchmark hook: uploads a Binary Fuse 16 filter and a probe-key array, and binds the
     * {@code benchmarkFilterFuse16} kernel. See
     * {@link #prepareBenchFilterProbeFuse8(byte[], int[], long[])} for the lifecycle.
     *
     * <p>The {@code short[]} slot array is uploaded directly (no byte-array flattening), exactly as
     * the production upload does, so this benchmark exercises the same path — including the Full-DB
     * case whose byte image would exceed {@code Integer.MAX_VALUE}.
     *
     * @param fingerprints the 16-bit fingerprint slot array
     * @param meta         {@code [seedLo, seedHi, segLen, segLenMask, segCountLen]}
     * @param probeKeys    the 64-bit keys to probe, one per work-item
     */
    public void prepareBenchFilterProbeFuse16(short[] fingerprints, int[] meta, long[] probeKeys) {
        // Upload the short[] directly (no byte[] flattening) so a Full-DB-sized filter, whose byte
        // image exceeds Integer.MAX_VALUE, still uploads. See allocateFilterBuffersShort.
        prepareBenchFilterProbe(
                "benchmarkFilterFuse16",
                (long) fingerprints.length * Short.BYTES,
                (queue, mem) -> clApi.writeBufferChunked(queue, mem, fingerprints),
                meta,
                probeKeys);
    }

    /**
     * Benchmark hook: uploads a blocked Bloom filter and a probe-key array, and binds the
     * {@code benchmarkFilterBlockedBloom} kernel. See
     * {@link #prepareBenchFilterProbeFuse8(byte[], int[], long[])} for the lifecycle.
     *
     * @param words     the blocked Bloom bit array
     * @param meta      {@code [logBlocks, k]}
     * @param probeKeys the 64-bit keys to probe, one per work-item
     */
    @VisibleForTesting
    public void prepareBenchFilterProbeBlockedBloom(long[] words, int[] meta, long[] probeKeys) {
        prepareBenchFilterProbe(
                "benchmarkFilterBlockedBloom",
                (long) words.length * Long.BYTES,
                (queue, mem) -> clApi.writeBufferChunked(queue, mem, words),
                meta,
                probeKeys);
    }

    private void prepareBenchFilterProbe(
            String kernelName, long filterBytes, FilterUpload filterUpload, int[] meta, long[] probeKeys) {
        final ClContext localContext = Objects.requireNonNull(context);
        final ClProgram localProgram = Objects.requireNonNull(program);
        final ClCommandQueue localQueue = Objects.requireNonNull(commandQueue);

        releaseBenchFilterProbe(); // idempotent: a second prepare must not leak the first upload
        benchFilterProbeCount = probeKeys.length;
        benchFilterKernel = clApi.createKernel(localProgram, kernelName);

        final ClMem localFilterMem = clApi.createBuffer(localContext, ClBufferFlags.READ_ONLY, filterBytes);
        filterUpload.writeInto(localQueue, localFilterMem);
        benchFilterMem = localFilterMem;

        final ClMem localMetaMem =
                clApi.createBuffer(localContext, ClBufferFlags.READ_ONLY, (long) meta.length * Integer.BYTES);
        clApi.writeBufferChunked(localQueue, localMetaMem, meta);
        benchFilterMetaMem = localMetaMem;

        final ClMem localKeysMem =
                clApi.createBuffer(localContext, ClBufferFlags.READ_ONLY, (long) probeKeys.length * Long.BYTES);
        clApi.writeBufferChunked(localQueue, localKeysMem, probeKeys);
        benchFilterKeysMem = localKeysMem;

        final ClMem localHitsMem = clApi.createBuffer(localContext, ClBufferFlags.WRITE_ONLY, benchFilterProbeCount);
        benchFilterHitsMem = localHitsMem;

        final ClKernel k = Objects.requireNonNull(benchFilterKernel);
        clApi.setKernelArg(k, 0, localFilterMem);
        clApi.setKernelArg(k, 1, localMetaMem);
        clApi.setKernelArg(k, 2, localKeysMem);
        clApi.setKernelArg(k, 3, localHitsMem);
        clApi.setKernelArgInt(k, 4, benchFilterProbeCount);
    }

    /**
     * Benchmark hook: probes every prepared key on the device and blocks until the kernel finishes.
     * This is the timed region of the filter A/B — no host transfer occurs, so it measures the probe.
     *
     * @return the number of work-items launched, so callers can normalise to a per-probe cost
     * @throws IllegalStateException if no filter probe has been prepared
     */
    @VisibleForTesting
    public int runBenchFilterProbe() {
        final ClCommandQueue localQueue = Objects.requireNonNull(commandQueue);
        final ClKernel k = benchFilterKernel;
        if (k == null) {
            throw new IllegalStateException(
                    "prepareBenchFilterProbe* must be called before runBenchFilterProbe() (benchFilterKernel=null, benchFilterProbeCount="
                            + benchFilterProbeCount
                            + ")");
        }
        Objects.requireNonNull(kernelLauncher).launch(localQueue, k, benchFilterProbeCount);
        clApi.finish(localQueue);
        return benchFilterProbeCount;
    }

    /** Releases the filter-probe benchmark buffers and kernel. Safe to call repeatedly. */
    @VisibleForTesting
    public void releaseBenchFilterProbe() {
        for (ClMem mem : new ClMem[] {benchFilterMem, benchFilterMetaMem, benchFilterKeysMem, benchFilterHitsMem}) {
            if (mem != null) {
                clApi.releaseMemObject(mem);
            }
        }
        benchFilterMem = null;
        benchFilterMetaMem = null;
        benchFilterKeysMem = null;
        benchFilterHitsMem = null;
        if (benchFilterKernel != null) {
            clApi.releaseKernel(benchFilterKernel);
            benchFilterKernel = null;
        }
        benchFilterProbeCount = 0;
    }

    /**
     * Benchmark hook: launches the {@code bench_fe_mul} microbenchmark kernel (see
     * {@code inc_ecc_secp256k1custom.cl}) over {@code globalWorkSize} work-items, each performing
     * {@code iterations} chained field multiplies, and blocks until it finishes. Used by
     * {@code FieldMulBenchmark} to compare the reduced-radix 2^26 field multiply against the vendored
     * radix-2^32 {@code mul_mod}. The work is fully on the device (no result is read back). The output
     * buffer and kernel are created and released per call.
     *
     * @param globalWorkSize  number of work-items (e.g. {@code 1 << gridSizeInBits})
     * @param iterations      chained multiplies performed per work-item
     * @param useReducedRadix {@code true} for the 2^26 field path, {@code false} for radix-2^32
     *     {@code mul_mod}
     */
    @VisibleForTesting
    public void runBenchFeMul(int globalWorkSize, int iterations, boolean useReducedRadix) {
        final ClContext localContext = Objects.requireNonNull(context);
        final ClProgram localProgram = Objects.requireNonNull(program);
        final ClCommandQueue localQueue = Objects.requireNonNull(commandQueue);

        final ClKernel benchKernel = clApi.createKernel(localProgram, "bench_fe_mul");
        final ClMem out =
                clApi.createBuffer(localContext, ClBufferFlags.WRITE_ONLY, (long) globalWorkSize * Integer.BYTES);
        try {
            clApi.setKernelArg(benchKernel, 0, out);
            clApi.setKernelArgInt(benchKernel, 1, iterations);
            clApi.setKernelArgInt(benchKernel, 2, useReducedRadix ? 1 : 0);
            Objects.requireNonNull(kernelLauncher).launch(localQueue, benchKernel, globalWorkSize);
            clApi.finish(localQueue);
        } finally {
            clApi.releaseMemObject(out);
            clApi.releaseKernel(benchKernel);
        }
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        if (!closed) {
            releaseGpuFilter();
            releaseIGTable();
            releaseCombTable();
            if (openClTask != null) {
                openClTask.close();
                openClTask = null;
            }
            kernelLauncher = null;
            if (kernel != null) {
                clApi.releaseKernel(kernel);
                kernel = null;
            }
            if (program != null) {
                clApi.releaseProgram(program);
                program = null;
            }
            if (commandQueue != null) {
                clApi.releaseCommandQueue(commandQueue);
                commandQueue = null;
            }
            if (context != null) {
                clApi.releaseContext(context);
                context = null;
            }
            closed = true;
        }
    }

    /**
     * Runs the kernel for the given private-key base and returns the result grid.
     *
     * @param privateKeyBase the base private key for the batch
     * @return the grid result containing the derived public-key bytes
     */
    public OpenCLGridResult createKeys(BigInteger privateKeyBase) {
        OpenClTask localOpenClTask = Objects.requireNonNull(openClTask);
        ClKernel localKernel = Objects.requireNonNull(kernel);
        ClCommandQueue localCommandQueue = Objects.requireNonNull(commandQueue);
        ClMem localFuse8FingerprintsMem = Objects.requireNonNull(fuse8FingerprintsMem);
        ClMem localFuse8MetadataMem = Objects.requireNonNull(fuse8MetadataMem);
        ClMem localIgTableMem = Objects.requireNonNull(igTableMem);
        ClMem localCombTableMem = Objects.requireNonNull(combTableMem);

        // Compact (filter) mode only when a real filter is uploaded AND the caller did not force
        // full transfer; otherwise run full transfer (no filter, or vanity forced transferAll).
        final int transferAll = (producerOpenCL.transferAll || !gpuFilterUploaded) ? 1 : 0;
        // Tells the kernel how wide the uploaded fingerprint slots are. This MUST agree with the
        // upload method that was actually used; the device cannot detect a mismatch and it surfaces
        // only as silently missed addresses, so it is asserted here rather than trusted.
        final GpuFilterType configuredType = producerOpenCL.gpuFilterType;
        if (transferAll == 0 && uploadedFilterType != configuredType) {
            throw new IllegalStateException("GPU filter width mismatch: kernel would probe as "
                    + configuredType + " but the uploaded payload is "
                    + (uploadedFilterType == null ? "absent" : uploadedFilterType.toString())
                    + ". This would silently drop funded addresses; refusing to dispatch.");
        }
        final int filterType = configuredType.getWireValue();
        // The kernel derives a work item's key as baseK0 | base_offset (an OR into the lowest word),
        // which is base + offset -- the key the host names for a hit -- only for an aligned base. An
        // unaligned one would compute other keys than the results report, silently. Checked once per
        // grid, before anything is dispatched; the producers always align (createSecretBase).
        if (!privateKeyValidator.isAlignedToBatchSize(privateKeyBase, producerOpenCL.batchSizeInBits)) {
            throw new IllegalArgumentException("secretBase " + privateKeyBase.toString(16)
                    + " is not aligned to 2^" + producerOpenCL.batchSizeInBits
                    + "; the kernel would compute other keys than it reports. Refusing to dispatch.");
        }

        localOpenClTask.setSrcPrivateKeyChunk(privateKeyBase);
        ByteBuffer dstByteBuffer = localOpenClTask.executeKernel(
                localKernel,
                localCommandQueue,
                localFuse8FingerprintsMem,
                localFuse8MetadataMem,
                transferAll,
                filterType,
                localIgTableMem,
                localCombTableMem);

        // The result owns the readback buffer until closed; close() returns it to the task's reuse
        // pool. The producer's result reader closes it after consuming (see ProducerOpenCL).
        return new OpenCLGridResult(
                privateKeyBase,
                producerOpenCL.getOverallWorkSize(),
                dstByteBuffer,
                () -> localOpenClTask.releaseHostBuffer(dstByteBuffer),
                // The kernel was built with CHECK_P2SH_P2WPKH (buildOptions) and wrote the script hash slot.
                producerOpenCL.checkP2shP2wpkh);
    }

    private static List<String> getResourceNamesContent(Collection<String> resourceNames) throws IOException {
        List<String> contents = new ArrayList<>(resourceNames.size());
        for (String resourceName : resourceNames) {
            URL url = Resources.getResource(resourceName);
            String content = Resources.toString(url, StandardCharsets.UTF_8);
            contents.add(content);
        }
        return contents;
    }
}
