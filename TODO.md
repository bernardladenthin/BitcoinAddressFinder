# TODO — BitcoinAddressFinder

Open work items for this repo. Cross-cutting tracking lives in
[`../workspace/crossrepostatus.md`](../workspace/crossrepostatus.md);
items here are BAF-specific or are this repo's slice of a
cross-cutting initiative.

**Completed work is not recorded here.** It lives in git history and in
`crossrepostatus.md`; a finished item is deleted from this file rather than annotated,
so everything below is genuinely still open.

## Open — BAF-specific

### Fat jar license texts — the owner's open points (from the review of 2026-10-25)

`third-party-notices/` supplies the texts the bundled jars lack (`SOURCES.tsv` names each source).
Not settled by it:

- **`lwjgl-opencl`**: the Khronos headers it is generated from carry the old Khronos MIT variant;
  whether `MIT-Khronos-old` or plain `MIT` is the right SPDX id is not confirmed.
- **Native runtimes inside the bundled jars**: the `jffi` natives `lmdbjava` pulls in are built with
  MinGW (Windows) and for musl (Linux); whether runtime code of those toolchains is linked in and
  needs a notice was not reviewed.
- **`jsr305` and `listenablefuture`**: the license comes from the POM only (no text in the jar, and
  `listenablefuture` 9999.0 is an empty placeholder); the texts in `third-party-notices/` are the
  POM's declared license, not a file the project ships.

### Open points from the bug hunt of 2026-10-16 … 20 (details: `BUGHUNT-FOUND.md`)

Everything the bug hunt left open, so nothing is lost when the session ends. The ledger entry
named in each item holds the analysis, the history and the reproduction; delete an item here when
it is done, as for every other item in this file.

**Decided by the owner, recorded** (no change, kept so the reasoning is not lost):

- **Grid mode on the GPU, top of the key space — decided 2026-10-19: no change.** The last aligned
  grid `alignDown(n−1)` always contains n (for `batchSizeInBits` ≥ 2). `OpenClTask.setSrcPrivateKeyChunk`
  rejects it, `ProducerOpenCL.processSecretBase` logs that once (a warning since F171), the producer goes on, and
  an incremental scan ends after it as usual: that grid never reaches OpenCL, so the GPU never computes
  past n. The owner's reasoning: the region is a few keys right at the bound, irrelevant for scanning,
  and computing it would cost every grid a check in the kernel. The lower bound needs nothing either:
  key 0 occurs once (grid base 0) and is handled since F129 (kernel) and by `INVALID_KEY_ONE` (host).
  For the record, a pocl probe of computing that grid anyway: every key below n correct except n−1,
  which the batched inversion (`KEYS_BATCH_INV` 16) poisons together with n unless it is a work-item
  anchor; the CPU grid handles the same grid correctly (F45). Grid mode at the ends of a range is fine
  as it is: the base is aligned down, so the grids reach past `startPrivateKey`/`endPrivateKey`, and
  those are real keys that are checked. Re-examined 2026-10-19 (owner: "cap the grid once before it
  starts instead?"): not possible without a kernel change. The kernel derives a work item's key as
  `k[0] = baseK0 | base_offset`, a bitwise OR into the lowest word, which is only correct for an
  aligned base; a top grid capped to `n − 2^bits` is unaligned and would yield wrong keys. Computing
  the grid and discarding the keys past n fails too (the batched inversion above). The one host check
  per grid in `setSrcPrivateKeyChunk` is already the "guard once before the grid". Since F171 it
  has a second half, the kernel's precondition: `OpenCLContext.createKeys` refuses an unaligned base
  before the kernel runs, and the skipped top grid is one WARN instead of an ERROR with a stack trace.

**Still open (review of PR #395, 2026-10-22):**

- **`TuneConfiguration` and the shutdown hook's wait.** Since F273 the hook's wait for a `Find` run
  covers the consumer's queue drain (`awaitQueueEmptySeconds`, 60 s by default) plus the broadcaster
  close bounds plus the 30 s margin. The tuner's `finally` runs the same drain (60 s in
  `examples/config_TuneConfiguration.json`) while the hook still waits the 30 s margin alone for that
  command. Nothing promised is lost there -- the tuner's lookup is `NEVER_PRESENT` and it broadcasts no
  result -- so a halt mid-drain only cuts the tuner's own cleanup short. Give `TuneConfiguration` the same
  budget if its cleanup ever matters (a `Finder.shutdownBudgetSeconds`-like reading of its consumer).

### Nested SegWit: measure on a GPU what the third hash and the 128-byte entry cost

Raised by [discussion #433](https://github.com/bernardladenthin/BitcoinAddressFinder/discussions/433).
The lookup of `3…` addresses (P2SH-P2WPKH) is implemented on the CPU and in the OpenCL kernel: the
kernel computes the script hash, probes the GPU filter with it in compact mode and transfers it in a
slot of its own, so the output entry grew from 108 to 128 bytes and the largest grid from
`batchSizeInBits` 24 to 23. It always runs, there is no setting for it. Measured so far on a CPU only: 23 % more
kernel time on pocl, no measurable cost for a CPU producer. Not measured yet:
- **GPU compact mode:** keys/s against the last version without the third hash. Derived from the stage attribution
  (RTX 3070 Laptop): about 19 % more kernel time. The README's throughput table still shows two-hash figures.
- **Stage attribution:** `docs/performance.md` splits a two-chain kernel; repeat it with three.
- **The alignment of the output entries** (the header takes 128 bytes, so an entry lies in one 128-byte cache
  line instead of two): whether a GPU writes them faster, above all in full-transfer mode.
- **The 128-byte entry itself:** +18.5 % readback per entry in full-transfer mode, and the best grid on
  the cards of the README's tuner table now that `batchSizeInBits = 24` (their measured winner) is gone.
  With the 108-byte entry the best arm at 23 was 2-3 % (RTX 3070 Laptop, RTX 500 Ada) and 7-8 % (RX 7900 XTX,
  out-of-line) below the best at 24.

Then decide whether the default stays `false`, and say in the README what it costs.

### Persistence backends (genuinely open work)

Implementation of `BLOOM` / `HASHSET` / `TRUNCATED_LONG_64` /
`BINARY_FUSE_8` / `BINARY_FUSE_16` / `BLOCKED_BLOOM` is DONE
(see "Done" history below). The remaining open items in the
pluggable-persistence design plan:

- **Prefetch/readahead the LMDB scan during filter construction (I/O-latency bound, measured).** Every
  in-RAM backend is populated by a single-threaded cursor walk over the LMDB mmap, and on a database
  larger than free RAM that walk — not the filter work — is what dominates the build. Measured while
  building `BLOCKED_BLOOM` over the 1.377 B-entry Full DB (61 GB) with ~27 GB of the file warm in page
  cache, per 10 % segment:

  | segment | 0→9 % | 9→19 % | 19→29 % | 29→39 % | 39→49 % | 49→59 % | 59→69 % |
  |---|--:|--:|--:|--:|--:|--:|--:|
  | time | 48 s | 48 s | 47 s | 55 s | 110 s | 330 s | **325 s** |
  | rate | 2.85 M/s | 2.87 M/s | 2.96 M/s | 2.49 M/s | 1.25 M/s | 0.42 M/s | **0.42 M/s** |

  Two regimes, not an open-ended decline: ~2.9 M/s while pages are cached, then a ~7× drop that
  **plateaus at a steady ~0.42 M/s** once the walk is fully in cold territory (the last two segments
  match to within 2 %). The insert work per key is constant, so the entire curve is the cost of
  *reaching* the next key.

  **The dominant variable is free RAM, not cache warmth** — an earlier reading of these numbers had
  that causality backwards. The 1 869 s build above began with RAM already contended (~2 GB free
  after a 12 GB-heap JMH run), so pages were evicted before reuse and re-read. A later build of the
  *same* database starting from a deliberately emptied cache but **58 GB free** took **1 043 s** —
  nearly 2× faster despite being colder, because file pages could accumulate instead of evicting one
  another. Cache warmth helps only the prefix; headroom helps the whole pass. The process sat
  **Root cause is read amplification, not an idle disk.** Measured in the cold regime on the NVMe
  backing the database: **332 MB/s, 8 279 reads/s, 86 % disk-busy, queue depth 1**, with free RAM down
  to 2.3 GB and the JVM working set at 54 GB. Useful entry throughput at that moment was only
  0.43 M/s × ~44 B/entry ≈ **19 MB/s** — so roughly **17× more data is read than consumed**. Over the
  39 %→89 % span the disk moved ~460 GB for ~30 GB of file content, against a 61 GB file: pages are
  read, evicted before use, and re-read.

  Mechanism: the database is built by inserting *random* hash160 keys, so LMDB B-tree pages in **key
  order** are scattered in **file order**. A key-ordered cursor walk therefore jumps across the 61 GB
  file, and the OS's ~40 KB readahead (332 MB ÷ 8 279 reads) drags in neighbours that are evicted
  before their turn arrives. Once RAM is exhausted this degenerates into thrashing.

  Fix candidates, cheapest first:
  1. **`EnvFlags.MDB_NORDAHEAD` — implemented, but STILL UNVALIDATED (Windows no-op).** Available as
     the opt-in `CLMDBConfigurationReadOnly#useNoReadAhead`, default `false`. **LMDB does not
     implement this flag on Windows** — lmdbjava's javadoc: *"Don't do readahead (no effect on
     Windows) … The option is not implemented on Windows."* It is a POSIX-only lever.

     A cold-cache A/B was run on Windows before that was checked (each arm preceded by a 46 GiB
     `PageCacheBuster` pass): baseline 1 042.8 s vs `MDB_NORDAHEAD` 965.8 s. **That 7.4 % gap is
     run-to-run variance, not an effect** — both arms executed identical code paths, and FPR
     (0.004847) plus retained size (2052.1 MiB) were bit-identical. Useful byproduct: it calibrates
     the **noise floor of the full-DB build measurement at ~7-8 % for n = 1**, so smaller effects
     need repeats to be credible.

     **To settle it:** run the same A/B on Linux, where the flag actually does something, with
     alternating arm order, matched free RAM, and enough repeats to beat that ~8 % noise floor. Note
     CI already runs Ubuntu, so a Linux measurement is reachable. Lesson recorded: check a flag's
     platform support *before* spending measurement time on it.
  2. Raise the effective queue depth — the disk sat at **QD 1**, so it is latency-serialized even
     while 86 % busy; overlapping reads could recover throughput.
  3. Rebuild/compact the database in key order so the logical walk becomes physically sequential
     (largest win, but a one-off offline cost on a 61 GB store).

  Note this supersedes an earlier reading of these numbers as "the SSD is idle at 4 K IOPS, add
  readahead" — that sample was taken while the page cache was still warm and the working set growing.
  The disk is *not* idle, and adding more readahead would make the amplification worse. None of this
  touches filter logic and it benefits *every* backend (`HASHSET` and `TRUNCATED_LONG_64` walk the
  same cursor — the latter twice). Re-measure with `FilterMeasurementMain` (see
  `docs/performance.md` §6); the per-10 % progress lines make the curve directly visible.

- **Add open-addressing primitive hash table backend** (fastutil `Long2LongOpenHashMap` or hand-rolled over `long[]`) — would offer O(1) average vs. the sorted array's O(log n) per lookup with similar cache profile. Deferred because `TRUNCATED_LONG_64` is already the fastest backend in practice and the marginal speedup would not change the recommended default.

- **Add standalone `BloomFilterPersistence`** (Bloom-only / probabilistic mode without a backing `AddressLookup`). The current `BloomFilterAccelerator` returns `requiresBackend()==true`; a pure-Bloom variant would return `false` and accept `getAmount` semantics of "unsupported / always `Coin.ZERO`". Not yet needed by any caller; ship only when someone asks for it.

### Self-contained jar — zero-download first run (configs + demo DB + launchers)

> **Status: idea / not yet investigated to implementation depth.** Goal: a newcomer
> runs BitcoinAddressFinder with **nothing to download but the jar** (and Java) — no
> hand-copied config, no `logbackConfiguration.xml`, no multi-GB LMDB download before
> the first run. Three independently shippable phases; each needs its own design pass
> before coding. Captured here so the idea isn't lost.

#### Phase 1 — Ship example configs *inside* the jar + classpath resolution + parse guard

- **Idea:** package `examples/config_*.json` (9 files today) into the jar and let the CLI
  accept a bare *name* that resolves *local file if it exists, else jar/classpath* (no silent
  shadowing of an edited local file).
- **Investigate first:**
  - `cli/Main.java` is filesystem-only today: `main()` → `loadConfiguration(Path)` (line ~177)
    → `readString` (`Files.readString`, line ~110) → `fromJson`/`fromYaml` (extension picks the
    parser, `.json/.js` vs `.yaml/.yml`). Refactor so a `(String content, String nameForExtension)`
    path shares the parser branch; **keep `loadConfiguration(Path)` intact** (used by `MainTest`).
  - The repo already loads classpath resources cleanly — mirror, don't invent: `getResourceAsStream`
    (`secret/BIP39Wordlist.java`) and Guava `Resources.getResource` (`opencl/OpenCLContext.java`).
  - Decide canonical home: move configs to `src/main/resources/config/` (packaged at `/config/...`),
    or copy at build time. `pom.xml` already copies `src/main/resources` into both the normal and
    `assembly` fat jar.
  - **Guard test:** add/extend a `ConfigFixturesParseTest` that loads each bundled config *from the
    classpath* and asserts it deserialises to a `CConfiguration` with the expected `command`/`finder`
    shape — this is what stops the shipped configs rotting.
  - **REUSE/CI:** `REUSE.toml` currently lists `examples/config_*.json`. Moving them means updating
    those annotation paths; every committed file needs SPDX metadata.
- **Tests to run:** `mvn test -Dtest='ConfigFixturesParseTest,MainTest'`.

#### Phase 2 — Embedded ~1000-address demo LMDB, built at `mvn` time, auto-fallback at runtime

- **Idea:** embed a tiny (~1000-address) demo LMDB so a first `Find` run works end-to-end with no DB
  download. **Decisions already taken:** demo DB is *generated during the build* (no binary committed
  to git), and it activates as an *auto-fallback when the configured `lmdbDirectory` is missing* —
  **plus a loud WARN every time** it is used (this tool scans for real balances; it must never
  silently use the tiny set).
- **Investigate first:**
  - LMDB is memory-mapped and **cannot** be opened from inside a jar: `persistence/lmdb/LMDBPersistence`
    `initReadOnly()` opens `new File(lmdbDirectory)` with `MDB_RDONLY_ENV | MDB_NOLOCK` → only `data.mdb`
    must be extracted to a temp dir (no `lock.mdb` needed). Need a new resource→temp extractor (Guava
    `Resources` + `Files.copy`, `deleteOnExit`) — none exists today.
  - Runtime seam for the fallback: `consumer/ConsumerJava.initLMDB()` (line ~301-303,
    `new LMDBPersistence(cfg, persistenceUtils); lmdb.init();`). Branch: if `lmdbDirectory` is
    empty / has no `data.mdb`, extract the embedded demo DB to temp, WARN, open read-only; else open
    the configured dir exactly as today. Build a read-only `CLMDBConfigurationReadOnly` for the temp dir.
  - Build a DB from keys: `command/AddressFilesToLMDB` writes hash160→coin via `putNewAmount(...)`;
    test path `LMDBBase.createAndFillAndOpenLMDB` → `TestAddressesLMDB.createTestLMDB`. Derivation via
    `model/PublicKeyBytes` + `Hash160`. A demo DB built from private keys `1..N` yields real **hits**
    when an incremental producer scans from `1`.
  - Build wiring: bind `exec-maven-plugin` (already present for JMH) to `process-classes` (after main
    compile, before `test`) to run a `demo/DemoLmdbGenerator` `main` writing into
    `target/classes/demo/lmdb/` → on the test classpath *and* packaged into the jar. `exec:java` runs
    in-process so it inherits `.mvn/jvm.config`'s lmdbjava `--add-opens`. Build outputs under `target/`
    are **not** REUSE-checked → a build-time demo DB needs **no** REUSE entry.
  - NullAway is error-level — annotate every new `@Nullable`/`@NonNull`.
  - **Smoke test idea:** with no `lmdb/` present, run a tiny incremental-from-1 `Find` config and assert
    the demo fallback activates and a hit is produced; add `config_Find_Demo.json`.
- **Tests to run:** `mvn test -Dtest='DemoDatabaseSmokeTest,ConsumerJavaTest'`, then `mvn package -P assembly`
  + `unzip -l target/*-jar-with-dependencies.jar | grep demo/lmdb` to confirm packaging.

#### Phase 3 — Zero/low-friction launchers (jar + a JDK only)

- **Idea:** with configs + demo DB in the jar, launchers need only deliver the **jar** and a **JDK 21**;
  first run needs no other download.
- **Investigate first:**
  - `examples/baf.sh` / `baf.ps1` / `baf.cmd`: local jar first → else download the pinned fat jar from
    Maven Central + verify SHA-256 → enforce Java 21 → run with the two required runtime `--add-opens`
    (`java.base/java.nio`, `java.base/sun.nio.ch`) and `-Dlogback.configurationFile=...`.
  - JBang quickstart (`quickstart.sh` / `.ps1` + `jbang-catalog.json`): JBang brings JDK 21 and runs the
    GAV `net.ladenthin:bitcoinaddressfinder:<version>` directly.
  - **Version-pin upkeep:** pin the current release (now **1.6.0**) + its fat-jar SHA-256 in `baf.*`,
    the GAV in catalog/quickstart, and the README; add a release version-bump checklist. Central vs
    GitHub-Release bytes are separate uploads — pin the checksum of whichever mirror the script fetches.
  - **Verification:** `shellcheck examples/*.sh`; PSScriptAnalyzer on `.ps1`; fresh-dir run downloads the
    jar once then runs offline.

#### Out of scope / notes
- Sandbox caveat: this environment may block external installs (JBang/Central/light-DB download) and the
  GPU/OpenCL path — the demo (CPU incremental + tiny LMDB) is fully exercisable offline; live fetches must
  be validated in CI or on a dev box.
- Optional niceties (not required): a `lmdbDirectory: "classpath:demo"` sentinel to *force* the demo even
  when a real dir exists; a `--extract-config <name>` to drop a bundled config to disk for editing.
- Snapshot resolution (timestamped metadata) is out — Release + pinned checksum only.

### GPU acceleration (three connected designs)

#### CPU-side filter (Part 1) vs GPU-side filter (Part 2)

All three GPU-acceleration TODOs below connect to a single architectural choice: **where does the address-presence filter live?**

| | **Part 1 — CPU-side filter** (current) | **Part 2 — GPU-side filter** (goal) |
|---|---|---|
| **Filter lives in** | CPU RAM | GPU VRAM |
| **Filter checked by** | CPU, after kernel returns | GPU, inside the kernel |
| **What crosses PCIe per batch** | every hash160 (all N work-items × 104 B) | only candidates that passed the filter (~0.4 % with Fuse-8) |
| **CPU-side lookup cost** | ~25–108 ns per candidate (depends on backend) | ~0 — only LMDB verification on the tiny trickle |
| **GPU VRAM consumed by filter** | 0 | ~149 MB (Light DB) / ~1.5 GB (Full DB) with Fuse-8 |
| **Kernel complexity** | unchanged | +1 hash call + 3 array reads + 1 XOR per work-item |
| **GPU needed for filter** | no — CPU-only configs work identically | yes — filter must be uploaded to VRAM at startup |
| **When it wins** | always (no extra GPU work) | when PCIe bandwidth or CPU filter throughput is the bottleneck |
| **When it regresses** | never | when GPU was already at ~100 % ALU occupancy on ECC |

**How "copy only on hit" works in the GPU-side filter (Part 2):**
There is no per-result "copy" flag. Instead the kernel uses an **atomic counter + compact output buffer**:

```opencl
__global volatile uint* hit_count   // initialised to 0 before kernel launch
__global uchar*         hit_results // pre-allocated for MAX_HITS entries

// Inside each work-item, after computing hash160 and running the Fuse-8 check:
if (fuse_hit) {
    uint idx = atomic_add(hit_count, 1u);  // claim the next output slot
    if (idx < MAX_HITS) {
        hit_results[idx * 20 .. idx*20+19] = my_hash160;
    }
}
// Work-items that did NOT hit write nothing — they have no slot in hit_results.
```

After the kernel finishes:
1. CPU reads `hit_count` (4 bytes PCIe transfer) → learns K hits.
2. CPU reads only the first K entries from `hit_results` (K × 20 bytes).
3. CPU calls LMDB for those K candidates. Everything else was silently discarded on the GPU.

At 0.4 % FPR with a batch of 2048 work-items: K ≈ 8 hits per batch. PCIe transfer shrinks from 2048 × 104 B = 212 KB to 4 B + 8 × 20 B = 164 B — a >1000× reduction in bus traffic. The CPU never sees or processes the 2040 non-hit results.

The current "flags byte per work-item" approach described in the GPU-side-filter TODO below is a softer version that keeps all N results on the PCIe bus but lets the CPU skip LMDB for non-flagged entries. The compact-buffer approach above is stricter: non-hits never cross the bus at all. The compact-buffer design requires changing `OpenCLGridResult` from a fixed-stride layout (offset = `work_item_index × CHUNK_SIZE`) to a variable-length layout (offset = `atomic_slot × 20`), which is a larger refactor but eliminates the PCIe bandwidth entirely.

**Critical constraint — vanity scanning always requires all results on the CPU side.**
The existing `ConsumerJava.processBatch()` runs **two independent checks** per work-item:
1. `containsAddress(hash160)` — the database filter (fast, CPU-side, subject to Part 2 optimization).
2. `vanityPattern.matcher(base58Address).matches()` — a Java regex against the base58-encoded address (`enableVanity = true`).

The vanity check runs on **every** work-item unconditionally — it has nothing to do with whether the address is in the database. A result could be a vanity match but a database miss, or a database hit but not a vanity match. Therefore:
- With `enableVanity = false` (pure database scanning): the compact-output-buffer approach works perfectly — non-hits never need to reach the CPU.
- With `enableVanity = true` (vanity scanning): **all results must still cross PCIe**, because the GPU has no base58 encoder or regex engine. The compact-buffer optimization cannot be applied to the vanity path.

This means the Part 2 GPU-side filter and the compact-output-buffer approach apply **only** to the `enableVanity = false` configuration. For vanity scanning the result struct stays full-width and every work-item still crosses the bus. A future vanity-on-GPU implementation would need an OpenCL base58 encoder + pattern matcher — tractable for simple prefix patterns (`1Abc...`), impractical for arbitrary Java regex.

---

- **Pre-compute the `HASHSET`-backend lookup hash on the GPU.** Targets the `HASHSET` backend (`AddressLookupBackend.HASHSET` → `persistence/inmemory/HashSetAddressPresence.java`), which today wraps each derived hash160 in a thread-local `ByteBuffer` (`ConsumerJava.java:367-371`) and then calls `Set<ByteBuffer>.contains(...)` (`HashSetAddressPresence.java:74-78`). The dominant cost inside `contains(...)` is recomputing `ByteBuffer.hashCode()` per candidate — for a 20-byte hash160 this is 20 multiply-adds (`h = 31*h + b`) plus the `HashMap` spread (`(h ^ (h >>> 16))`). The same arithmetic can be computed once on the GPU, returned alongside the hash160, and consumed CPU-side without re-hashing. Per README §"Lookup latency" the HASHSET path is ~85 ns/op; the JDK hash + spread is ~20–25 ns of that, so the headroom is ~25 % of the HASHSET lookup time per candidate.
  - **Extend the kernel output struct.** Today the kernel writes the layout described in `PublicKeyBytes.java:240-242` (X, Y, hash160 uncompressed, hash160 compressed = 104 B/work-item). Add a 4-byte `int hashCodeUncompressed` and a 4-byte `int hashCodeCompressed` field per work-item (112 B/work-item, +7.7 % per-candidate PCIe bandwidth). Reuse the existing `CHUNK_SIZE_*` offset machinery in `OpenCLGridResult.java:118-122` to lay the fields out without churn.
  - **Reproduce `java.nio.HeapByteBuffer.hashCode()` byte-for-byte in OpenCL C.** OpenJDK's implementation for a heap buffer with position 0 and limit 20 is:
    ```
    int h = 1; for (int i = 19; i >= 0; i--) h = 31 * h + (int)(byte)get(i);
    return h;
    ```
    Two correctness traps: (a) the cast is `(int)(byte)` — the byte is sign-extended (e.g. `0xFF` ⇒ `-1`, not `255`); (b) the loop runs **back-to-front** (last byte first). A JMH benchmark must verify byte-equality against `ByteBuffer.wrap(hash160).hashCode()` over a randomised corpus before the GPU value is trusted in a `Set.contains` path.
  - **Add a new persistence implementation that accepts a precomputed hash.** `HashSet<ByteBuffer>.contains(o)` unconditionally calls `o.hashCode()` — there is no JDK hook to pass in an external hash. So the optimization requires bypassing `java.util.HashSet` entirely. Add `HashSetPrecomputedHashAddressPresence` next to `HashSetAddressPresence` (`persistence/inmemory/`) with a custom open-addressing hash table keyed by the precomputed int hash (collisions resolved by `Arrays.equals(byte[], byte[])` against the stored hash160). Expose a new API `boolean containsAddress(byte[] hash160, int precomputedHash)` on `AddressPresence` (or a sibling interface) so `ConsumerJava` can forward the GPU-precomputed value without rewrapping in a `ByteBuffer`. Document in the class Javadoc that the int hash is reproduced from a frozen OpenJDK formula and a future JDK change would silently corrupt lookups — pin a JMH equality test that fails the build if the JDK ever drifts.
  - **Wire the configuration toggle.** Add `HASHSET_GPU_HASH` to `AddressLookupBackend` (preserve `HASHSET` as the JDK-`HashSet<ByteBuffer>` path) so both implementations live side-by-side and the JMH harness can A/B them on the same workload. Default stays `TRUNCATED_LONG_64` per the README recommendation; this is opt-in for HASHSET deployments only.
  - **Cost breakdown of one `Set<ByteBuffer>.contains(buf)` call**:

    | Step inside `contains(...)` | Approximate cost (warm L3 table) | GPU pre-compute helps? |
    |---|---|---|
    | `ByteBuffer.hashCode()` — 20 sign-extending multiply-adds (`h = 31*h + (int)(byte)b`) | **~20 ns** — long dependency chain, ILP-limited | ✅ **eliminated** |
    | `HashMap.spread(h)` — `h ^ (h >>> 16)` | ~1 ns | ✅ eliminated |
    | Bucket index `(n-1) & h` + array load `tab[i]` | ~5–80 ns (cache-state-dependent) | ❌ no — pre-computed hash doesn't fix cache miss |
    | Walk node chain (low load factor ⇒ usually 1 step) | ~3–10 ns | ❌ no |
    | `ByteBuffer.equals(other)` — content compare on hit (or first chain node) | ~15–25 ns (another byte loop) | ❌ no |
    | **Total per call (warm table)** | **~50–85 ns**, matches the README's "85 ns HASHSET" | **~25 % is the hash chain** |

    At Full-DB scale the bucket-array load becomes an L3/DRAM miss (50–100 ns), and total per-call cost rises to 130–180 ns; the hash chain's *fraction* of total time drops but its absolute cost (~20 ns) stays constant.

  - **Throughput math when 32 cores are saturated on `.contains()` (the real-world scenario).** `ConsumerJava` issues **two** `.contains()` calls per candidate (compressed + uncompressed hash160), so the per-candidate CPU cost is **2 × 85 ns = 170 ns** on the warm-table path.

    | Configuration | Per-candidate CPU time | Throughput on 32 saturated cores |
    |---|---|---|
    | Without GPU hash (today) | 170 ns | ~188 M candidates/sec |
    | With GPU pre-computed hash | 130 ns | ~246 M candidates/sec |
    | **Delta** | **−40 ns (~23 % faster per call)** | **+~30 % throughput, or equivalently ~7 of 32 cores freed** |

    That is not a marginal improvement when cores are saturated. Under CPU-bound saturation the +7.7 % PCIe-bandwidth cost is also not a real concern.

  - **Realistic ceiling — where this TODO sits relative to bigger wins.**

    | Optimization | Expected throughput gain when 32 cores are saturated on `.contains()` |
    |---|---|
    | **GPU pre-computed hash (this TODO)** | **~30 %** — frees ~7 of 32 cores; ship-worthy on its own |
    | **Pack hash160 into `(long, long, int)` and key the table on `long`** (i.e. use the existing `TRUNCATED_LONG_64` approach, not `HashSet<ByteBuffer>`) | **~2-3×** — eliminates both the hash loop and the 20-byte equality byte loop. Already implemented as a separate backend; the cheapest "fix" is to stop using HASHSET. |
    | **GPU-side presence check** (the "Push the `TRUNCATED_LONG_64` presence check into OpenCL" TODO below) | **~10–100× on the CPU lookup step in isolation**, but **end-to-end pipeline gain is GPU-headroom-dependent** — the kernel grows by 256 phases of cooperative tile loading plus per-phase binary searches; if the GPU is already near saturation on ECC the kernel slows enough that net throughput can regress. See the throughput-trade-off sub-bullet under that TODO for the measurement plan. |
    | **Batched lookups with software prefetch** (issue 8 candidate hashes, `__builtin_prefetch` their bucket addresses, then check) | **~2×** on cold tables; smaller on warm. Orthogonal to GPU-hash precompute. |

    Honest read: if `.contains()` saturation is the bottleneck *today*, this TODO is worth shipping for the 30 % it gives; **but** for the same investigation cycle it's worth measuring whether simply switching the active backend from HASHSET to TRUNCATED_LONG_64 (2-3×) or doing the GPU-presence-check work (10-100×) gives more and supersedes the need for this TODO at all.

  - **What pre-computed hash does *not* help.** Cache misses on the bucket array at scale (the table is 8× L3 at Light DB and out-of-cache entirely at Full DB); `ByteBuffer.equals(other)` byte compare on the matched node (~15-25 ns); GC pressure if `ConsumerJava.java:367-371`'s "thread-local reusable ByteBuffer" turns out to allocate per call rather than reuse (verify before benchmarking — at 188 M ops/sec a per-call `ByteBuffer.wrap()` would be ~9 GB/sec of allocation pressure).
  - **What needs to be designed first** (before any kernel changes): the canonical reference of `HeapByteBuffer.hashCode()` semantics that the JMH guard will pin against (capture the bytecode of `java.nio.HeapByteBuffer#hashCode` for the running JDK and assert it matches a known-good copy at build time, so a JDK upgrade can't silently corrupt the GPU formula); whether `ConsumerJava` carries the precomputed hash through `AbstractProducer`/`AbstractKeyProducerQueueBuffered` as a parallel `int[]`/`IntBuffer` next to the existing hash160 buffers, or extends the per-candidate result struct in place; whether the `HashSet_PrecomputedHash` map should fall back to JDK `HashSet<ByteBuffer>` semantics on CPU-only paths (e.g. `ProducerJava` producers that don't go through OpenCL) by computing the same hash on the CPU side using the same reference formula — yes, for consistency across producers.

- **GPU-side no-false-negatives address filter with per-variant flag bitmask.** Today the GPU kernel returns raw hash160 bytes for every candidate key and the CPU calls `lookup.containsAddress(...)` twice per candidate (once for the uncompressed address, once for compressed). For large workgroup sizes this serialises the most expensive part of the pipeline on a single CPU thread. The goal is to move the address-presence filter onto the GPU so that the CPU only receives — and only queries LMDB for — the tiny subset of candidates that the GPU marked as "possibly found". The filter must satisfy the **no-false-negatives invariant**: if an address IS in the database, the GPU must always set its flag bit. False positives are acceptable — the CPU verifies any flagged candidate against LMDB and discards false positives there. This is exactly the bloom-filter contract: zero false negatives, bounded false positives.
  - **Status: superseded in its core, keep only as a design record.** What shipped is not this design: the kernel probes a **Binary Fuse** filter (`FUSE_8` or `FUSE_16`, `producerOpenCL.gpuFilterType`; key = the first 8 bytes of the hash160) and, in compact mode (`enableGpuFilter: true`, `transferAll: false`), emits only the survivors; the host builds the filter once from LMDB in `ConsumerJava.initLMDB()` and uploads it once per session (Fuse-8 kernel `62f831d`, Fuse-16 kernel `2bb0a0b`, decoupled from the CPU backend in `5323c04`). The `TRUNCATED_LONG_64` snapshot was never uploaded to the GPU, and the per-variant flags byte below was not built either (the kernel ORs the two lookups). The open GPU-filter work is the tuner gap under "`TuneConfiguration` sweeps under `FUSE_8` and recommends `FUSE_16` with the `FUSE_8` winner arm" below.
  - **Upload the snapshot once at startup.** Right after `TruncatedLong64SortedArrayPresence.populateFrom(lmdb)` builds the 256 sorted `long[]` buckets in host RAM, copy each bucket into device global memory (`cl_mem` buffer per bucket, plus a small offset/length index). At ~8 B/entry this fits comfortably in modern GPU VRAM for any practical database size (~1.1 GB for the Light DB, ~11 GB for the Full DB; the latter may need streaming on smaller cards).
  - **Filter semantics and VRAM trade-offs.** The TRUNCATED_LONG_64 snapshot (sorted 64-bit truncated values, binary search per work-item) gives a near-zero false-positive rate (N/2⁷², ~3 × 10⁻¹³ per query for the Full DB) and satisfies no-FN by construction — no entry is ever omitted. This is stronger than the filter contract strictly requires. For VRAM-constrained GPUs (8 GB cards with Full DB), alternative probabilistic structures use less memory at the cost of a higher but still acceptable FP rate:
    - **Bloom filter on GPU**: hash160 is already a strong 160-bit uniform hash, so different bit-window slices of the hash160 serve directly as the k independent probe positions — no separate hash computation. For 132 M entries (Light DB) a 512 MB filter gives ~32 bits/element and FP ≈ 10⁻⁹; for 1.4 B entries (Full DB) the same 512 MB gives ~3 bits/element and FP ≈ 10 % — unacceptable, requiring ~4–8 GB for a useful FP rate. GPU bloom filters are well-studied; the access pattern (k random bit reads) suits global memory with reasonable L2 hit rates for small-to-medium filters.
    - **Binary Fuse filter (XOR filter family)**: uses ~1.23 × log₂(1/ε) bits/element (vs ~1.44 for bloom). Lookup is 3 array accesses + XOR of 8-bit or 16-bit fingerprints derived from the hash160. For 132 M entries at FP ≈ 10⁻⁹: ~370 MB. For 1.4 B entries at the same rate: ~3.9 GB. Construction is offline (once, before upload); GPU-side lookup is simple and branch-free. Worth evaluating if VRAM is tight.
    - **Decision (taken differently)**: the first GPU implementation used a Binary Fuse filter instead of TRUNCATED_LONG_64 — ~1.1–2.3 B/entry instead of 8, so the Full DB fits an 8 GB card, with 3 reads instead of a binary search; the false positives are verified on the CPU. See `GpuFilterType` and `docs/filter-selection.md`.
  - **Output a flags byte, not raw hashes.** The kernel's per-work-item result struct gains a `uint8_t flags` field. The GPU runs the filter lookup **twice** — once for the uncompressed hash160 and once for the compressed hash160 — and encodes both results into separate bits:
    ```
    bit 0 (0x01): uncompressed hash160 lookup positive — no false negatives guaranteed
    bit 1 (0x02): compressed   hash160 lookup positive — no false negatives guaranteed
    bits 2–7:     reserved for future address-type variants (P2SH, bech32, …)
    ```
    CPU-side `ConsumerJava` iterates the result batch and only forwards work-items where `flags != 0` to the LMDB verification step. Work-items with `flags == 0` are discarded without any LMDB access. For a well-calibrated GPU filter (TRUNCATED_LONG_64 or a low-FP binary fuse filter) the number of LMDB queries per batch collapses from `batch_size × 2` to essentially zero except on real hits. The no-FN invariant ensures real hits are never discarded.

    Updated per-work-item result layout (extends the existing `PublicKeyBytes.java:240-242` struct):
    ```
    [0–31]   X coordinate (32 bytes, unchanged)
    [32–63]  Y coordinate (32 bytes, unchanged)
    [64–83]  hash160 uncompressed (20 bytes, unchanged)
    [84–103] hash160 compressed   (20 bytes, unchanged)
    [104]    flags (uint8_t)
    [105–107] padding to 4-byte alignment
    = 108 bytes/work-item (+4 bytes vs today's 104, +3.8 % PCIe bandwidth)
    ```
    `OpenCLGridResult` offset constants (`CHUNK_SIZE_*`) are updated accordingly; no other Java change is needed for `ConsumerJava` to read the new field.
  - **Phased bucket processing inside the workgroup.** OpenCL local (shared) memory per workgroup is constrained (typically 32-64 KB); a full bucket (~43 MB at Full DB scale) does not fit. So the workgroup processes its candidates in **256 phases**, one per first-byte bucket, in lockstep across all workgroups:
    1. Each thread in the workgroup derives its candidate hash160 once and stores `(firstByte, longKey)` to private memory.
    2. For each phase `b` ∈ [0, 255]: cooperatively load bucket `b` from global memory in tiles that DO fit into local memory; every thread whose `firstByte == b` runs a branchless binary search of its `longKey` against the loaded tile; tiles are streamed through local memory until the bucket is exhausted; threads whose `firstByte != b` participate in the cooperative load (memory bandwidth) but skip the search.
    3. After phase 255 every thread has its `flags` bit set or cleared and the result struct is written to global memory.
    Alternative phase boundary: if the per-thread `firstByte` distribution is too skewed within a workgroup, sort candidates within the workgroup by `firstByte` first (one parallel radix pass over 256 keys) so the per-phase active-thread mask is large enough to be worth the cooperative load.
  - **What this buys — and the throughput trade-off that has to be measured first.** The naive framing is "the slow path (~108 ns/op CPU per `containsAddress`) collapses into the GPU's existing parallelism budget; the CPU only sees and follow-up-verifies the small set of 'probably present' candidates." That is only true if the GPU has *spare* compute and bandwidth headroom — adding work-per-thread is **not free**. Failure modes that can turn this from a win into a regression:
    - **Compute saturation.** The current kernel is dominated by secp256k1 scalar multiplication (compute-bound on the ECC inner loop). Each work-item that *also* runs 256 phases of cooperative tile loading + per-phase binary search lengthens the work-item; if the GPU was already at ~100 % ALU occupancy on ECC, the presence check serialises behind that and the wall-clock per work-item grows almost linearly with the added work.
    - **Memory-bandwidth competition.** ECC is compute-bound; the presence-check phase is memory-bound (~1.1 GB Light DB or ~11 GB Full DB streamed through global memory each scan). On a GPU whose global-memory bandwidth is already a constraint (compact consumer cards in particular), the presence-check phase steals bandwidth from kernels that may need it later, and the cooperative-load tile fills can stall warps that ECC was not stalling.
    - **VRAM displacement.** The 1.1–11 GB snapshot competes for VRAM with the workgroup's own state and any other kernel resources. On 8 GB cards the Full DB snapshot doesn't fit; on 12–16 GB cards it fits but leaves little headroom for batch growth.
    - **The crossover question** that decides whether this TODO is worth doing at all:

      | Scenario | CPU `.contains()` saturated? | Adding presence check to GPU is… |
      |---|---|---|
      | CPU has spare cores (consumer feed is the bottleneck) | No | **Likely a regression** — GPU slows, CPU lookups remain easy. Don't ship. |
      | CPU saturated, GPU has headroom | Yes | **Likely a clear win** — even a 10–30 % per-work-item slowdown on the GPU is dominated by the relief on the CPU side. |
      | CPU saturated and GPU near-saturated on ECC | Yes | **Maybe a wash** — the kernel gets slower in proportion to the CPU relief. Needs measurement. |

      Decide on **end-to-end pipeline throughput** (candidates verified per second, end-to-end), **not** on CPU `containsAddress` latency in isolation. The README's 108 ns/op figure is the right input for the CPU-side ceiling, but the GPU-side cost has to be measured directly because it depends on the specific GPU model, the snapshot size, and the workgroup configuration.
    - **The measurement plan that has to precede any kernel changes:**
      1. **Baseline today** — record candidates/sec, GPU kernel time per launch, and CPU `containsAddress` time per call at the configurations of interest (Light DB + TRUNCATED_LONG_64; Full DB + TRUNCATED_LONG_64; both with `keysPerWorkItem` matching production).
      2. **CPU headroom probe** — saturate the CPU `containsAddress` path artificially (run more producer threads than `containsAddress` can handle) to verify the CPU side actually can become the bottleneck under realistic load. If it never saturates, this TODO targets a non-bottleneck and should be deprioritised.
      3. **Kernel-cost simulation** — without writing the full presence-check kernel, ship a stub that adds a deterministic, comparable-cost workload to each work-item (e.g. a fixed number of dummy reads from a 1 GB device buffer) so the kernel-slowdown side of the trade-off is quantified before the real implementation.
      4. **Decision threshold** — proceed with the real implementation only if step 2 confirms the CPU is the bottleneck *and* step 3 shows kernel slowdown ≤ the CPU relief at the workgroup size of interest. If either condition fails, the right answer is to fix the CPU side (switch backend, batch-prefetch, or do the smaller "GPU pre-computed hash" TODO above) instead.
    - **What this buys when the trade-off is favourable.** With the CPU saturated and the GPU having ≥ 20–30 % compute headroom: the slow path (~108 ns/op CPU) effectively disappears from the pipeline and the bottleneck shifts elsewhere (typically PCIe upload of the producer keystream or LMDB verification of the now-tiny "probably present" subset). For a typical workgroup of 256 threads at 10 M candidates/s under those conditions, the difference is ~100 ms/s of CPU lookup overhead vs ~negligible. Under the *unfavourable* trade-off, expect **net regression** — kernel time grows by more than the CPU saves, throughput drops, and the only thing gained is a more complex pipeline.
  - **What needs to be designed first** (before any OpenCL code is written): the cooperative-load tile size (function of GPU local memory + bucket size + workgroup size); how the 108-byte result struct (with the new `flags` byte) flows through the existing `OpenClTask` + `OpenCLGridResult` types — specifically the `CHUNK_SIZE_*` offset constants and the Java-side extraction loop; the upload path (one-shot at `OpenCLContext.init()` or per-kernel-launch); whether the snapshot is rebuilt on the GPU after each LMDB update or kept immutable for the run (current expectation: immutable per scan session, matches the CPU `populateFrom` contract); and the filter-choice gate in configuration (new `addressLookupBackend` value `GPU_TRUNCATED_LONG_64`, with `GPU_BINARY_FUSE` reserved for the alternative filter path).

- **Long-term vision: end-to-end address scan on the GPU; CPU is a thin verifier only.** The "GPU-side no-false-negatives filter" TODO above is the first concrete step; this entry captures the broader end-state it leads to. **North star**: a single scan invocation is one GPU pipeline that emits only the small set of "possibly found" candidates back to the CPU; the CPU's only remaining job is to verify those few candidates against LMDB. Everything currently sitting between GPU output and LMDB (`BLOOM`, `HASHSET`, `TRUNCATED_LONG_64` on the CPU path) becomes optional / disable-able because the GPU's own filter has already done the work.
  - **Two-phase per-launch pipeline on the GPU:**
    1. *Address generation phase* (already exists): every thread derives both hash160 variants (uncompressed + compressed) and stores them to private memory.
    2. *Address lookup phase* (new): the workgroups consult the pre-loaded snapshot, run the filter for both hash160 variants, and write back a `{flags, hash160_uncompressed, hash160_compressed}` record per thread. `flags` bit 0 = uncompressed possibly found; bit 1 = compressed possibly found. The CPU only acts on records where `flags != 0`.
  - **Snapshot lives in GPU global memory and is loaded once per session.** At startup the JVM builds the `TRUNCATED_LONG_64` snapshot (256 sorted `long[]` buckets, ~1.1 GB at Light DB scale, ~11 GB at Full DB) and uploads it to device global memory. Modern consumer GPUs have 8-24 GB of VRAM; the Light DB fits comfortably, the Full DB needs higher-end cards or out-of-core streaming. The upload is one-shot — the snapshot does not change during a scan session.
  - **Per-workgroup local-memory tiles.** Workgroup local (shared) memory is typically 32-64 KB on consumer GPUs and 96-100 KB on workstation cards — far smaller than even a single full bucket at Full DB scale (~43 MB). The lookup phase streams each bucket through local memory in tiles sized to the workgroup's local-memory budget; threads cooperatively load each tile, then every thread whose `firstByte` matches the bucket index runs a branchless binary search against the loaded tile before the workgroup advances to the next tile.
  - **All workgroups process the same bucket at the same time.** The 256 phases (one per first-byte bucket) advance in lockstep across all workgroups so that the streamed bucket data is read once from global memory per phase rather than per workgroup. Threads whose `firstByte` does not match the active bucket participate in the cooperative load (memory-bandwidth contribution) but skip the search.
  - **The "looser-but-larger candidate set is OK" trade-off.** A GPU-side filter does not need to be as exact as the CPU-side TRUNCATED_LONG_64. As long as the rate of "probably present" flags reaching the CPU stays low enough that CPU-side LMDB verification keeps up with the GPU's throughput, a coarser GPU filter is acceptable. Example: a smaller stored value per entry (4 bytes / 32 bits instead of 8) cuts VRAM cost in half and the corresponding ~N/2^32 false-positive rate is still low enough that the CPU handles the resulting "hits" without becoming the bottleneck.
  - **Configuration shift implied.** Today `addressLookupBackend` selects the in-RAM CPU accelerator. After this work it should add a value like `GPU_ONLY` (or be replaced by a richer `consumerJava.lookupChain: [...]` config) where the operator declares "the GPU filter is the front-line; the CPU pipeline only verifies the flagged candidates against LMDB". `BLOOM` / `HASHSET` / `TRUNCATED_LONG_64` remain available for CPU-only setups or as a fallback while the GPU pipeline is still being commissioned.
  - **Why this is the right end-state.** The CPU's address-check budget today (~108 ns/op for `TRUNCATED_LONG_64`) is the only synchronisation point between the GPU's parallelism and the verification path. Moving that check to the GPU collapses the CPU contribution to "follow up on the small flagged subset" — at typical false-positive rates this is a few candidates per million derivations, well below any conceivable CPU bottleneck. The CPU then truly becomes the orchestrator (start kernels, read flagged results, verify against LMDB, log hits) rather than the rate-limiting step.

### Standalone consumer (checker) service — network-fed key checking

Today BAF couples key generation and address checking in one process. The idea here is the **inverse**: a dedicated checker service that owns the LMDB database, exposes a network endpoint (socket / WebSocket / ZeroMQ), and receives batches of raw private keys (or hash160 values) from external producers — which may run on a different machine, a cluster of GPUs, or a completely separate codebase.

This is architecturally the mirror image of the existing `KeyProducerJavaSocket` / `KeyProducerJavaWebSocket` / `KeyProducerJavaZmq` inputs, which let external sources feed keys *into* BAF. What is missing is a mode where BAF acts purely as a **checking endpoint** — no key generation at all, just receive → derive addresses → LMDB lookup → report hits.

**Why it makes sense:**
- Separation of concerns: key generation (GPU-heavy) and address checking (DB-heavy) have different hardware profiles. Running them on separate machines lets each be optimised independently.
- Horizontal scaling: multiple GPU nodes can feed a single checker, or a single GPU node can fan out to multiple checker replicas with sharded databases.
- Interoperability: third-party key generators (hashcat, custom FPGA tooling, cloud spot instances) can contribute to a scan without being aware of BAF internals — they just push key bytes to a socket.

**Sketch of the design:**
- New `CCommand` value `CheckerService` (or `ConsumerService`) that starts a `ConsumerJava` wired to a network-facing key receiver instead of a local producer queue.
- The network receiver implements `Producer` (or a new `KeySource` abstraction) and enqueues received key batches into the existing `LinkedBlockingQueue<byte[]>`. From `ConsumerJava`'s perspective nothing changes.
- Protocol: raw binary frames of packed private keys (same layout as the existing queue entries) over TCP/WebSocket/ZMQ — no new serialisation format needed.
- Hit reporting: existing log output is sufficient for a first version; a structured hit-callback endpoint (HTTP POST, ZMQ PUB) can be added later.
- Configuration: `CProducerCheckerService` (mirrors `CProducerJavaSocket` shape); the checker service is just another producer config entry with `listenAddress` + `listenPort` + protocol selector.

**What this is NOT:** this is not the GPU-side presence-check optimisation (pushing `TRUNCATED_LONG_64` into the OpenCL kernel). That optimisation keeps everything in one process and moves the lookup to the GPU. The checker service idea moves the lookup to a *separate process/machine*, which is the opposite trade-off — more network overhead, but full decoupling of key generation hardware from database hardware.

**Prerequisite before implementing:** define the wire format for key batches (size, byte order, compressed vs uncompressed flag) so that non-BAF producers can implement it without reading BAF source. Document it in `docs/wire-protocol.md`.

### Decouple "producing" from "finding" — a proper network API (finding service + result feedback + web UI)

**Vision.** Split the project's two concerns — **producing candidate keys** and **finding** (derive address → check DB → report) — into cleanly separated, independently runnable parts, *within this existing project*. Today they are coupled in one `Finder` process. Shrink and separate them so the **finding** side becomes a self-contained service reachable over the network that **accepts keys, key ranges, or hash160s** from any source; so a **lot more producers** can be added (in-process or fully external) without touching the finder; and so operation/monitoring can move to a **web UI**. This is the umbrella the **Standalone consumer (checker) service** entry above is the first slice of, and it feeds the **Cross-platform GUI** entry below.

#### Current state (researched) — what the "raw sockets" actually are

Three network key-input transports already exist, all **inbound ingestion only**, all feeding the shared `LinkedBlockingQueue<byte[]>` through `AbstractKeyProducerQueueBuffered`:

| Transport | Class | Mode(s) | Framing today |
|---|---|---|---|
| TCP | `KeyProducerJavaSocket` | SERVER (accept) / CLIENT (connect) | reads **fixed 32-byte frames** back-to-back, no delimiter/header |
| WebSocket | `KeyProducerJavaWebSocket` | embedded server | one **binary message == 32 bytes** per key (else rejected/logged) |
| ZeroMQ | `KeyProducerJavaZmq` | PULL, BIND / CONNECT | one **message == 32 bytes** per key |

The "wire format" is therefore implicit and minimal: **the unit is exactly 32 bytes = one raw big-endian *unsigned private key*** (decoded by `keyUtility.bigIntegerFromUnsignedByteArray`; length must equal `PRIVATE_KEY_MAX_NUM_BYTES`). What is **missing** (the gap to fill):
- No protocol **version / handshake**, no **message types**, no **batch header** (one key per message on WS/ZMQ is very chatty).
- **No key-range submission.** Only the local `KeyProducerJavaIncremental` enumerates ranges; the network path cannot say "scan start..start+N". (Earlier drafts of this TODO wrongly implied ranges over sockets — they do not exist.)
- No way to submit **hash160s directly** (needed for the pure checker mode).
- No **acknowledgements / errors** back to the sender (it can't tell if keys were accepted, invalid, or dropped).
- No **result feedback** at all — hits/vanity are `ConsumerJava` **log-only** (`HIT_PREFIX` / `VANITY_HIT_PREFIX`); a remote sender gets nothing and cannot correlate a hit to what it sent.
- No **backpressure** (the queue is unbounded → memory risk under a fast sender), no **auth/TLS** (it moves private keys in the clear).

#### Proposed "very good API" — one transport-agnostic protocol, offered over the best-fit transports

**Topology + ownership (confirmed).** The **server** (e.g. one PC with a GPU) runs with **its own configured settings** and owns them — clients never configure it. In the normal case the two client roles are *different machines*: a **key-sender** client feeds keys to be checked (→ server's *receiver*), and a **completely separate result-listener** client only subscribes to events (→ server's *sender/publisher*). A **web UI is the special case** that does both. Every event is **broadcast to all subscribers** and is **self-describing** (carries its key/address), so a listener that did not submit still knows what each event refers to — no per-client correlation required.

**Define one small, versioned, typed, framed message schema** (document it in `docs/wire-protocol.md` + a machine schema), split by direction:

*Client → server (ingestion / `receiver`):*
- `HELLO` / capability + version negotiation (key formats, compression, max batch, supported coins).
- `SUBMIT_KEYS` — a **batch** of N×32-byte keys in one frame. The minimal baseline is "just a private key to check"; batching kills the one-message-per-key overhead.
- `SUBMIT_RANGE` — `{startKey:32, count, increment}` (+ optional compressed/coin flags). Orders of magnitude less bandwidth than enumerating keys; the finder expands it (reuse `KeyProducerJavaIncremental`). **The single highest-value ingestion capability.** *(optional extension)*
- `SUBMIT_HASH160` — pre-derived 20-byte hashes for the pure checker mode (skip EC derivation). *(optional extension)*
- `ACK` / `ERROR` — accepted count, or rejection with a code (bad length, out-of-range, backpressure, unknown type).

*Server → subscribers (notification / `sender`) — queue/job granularity + configured hits ONLY:*
- `CONFIG` — sent **once on connect**: a snapshot of the server's running configuration so a new subscriber knows the setup (device, backend, coins, vanity pattern, …).
- `KEY_QUEUED` — "the service received a key/range to scan; it is now on the queue." Emitted per **submitted** unit (sender-controlled volume).
- `GENERATION_STARTED` — emitted per key/key-range **taken** from the queue (scanning/generation began for that unit).
- `VANITY_HIT` — a configured vanity-pattern match.
- `HIT` — a database/GPU **found**: secret + address + variant (uncompressed/compressed/coin).
- `PROGRESS` *(optional)* — periodic **aggregate** for a range scan (position, keys/sec, ETA) for the UI.
- `PING` / `PONG`, `BYE`.
- **Hard non-goal:** never emit an event per *produced* key — only the **configured results of interest** (vanity hits / DB founds) plus the queue-lifecycle events above. Streaming every generated key would be orders of magnitude too slow and defeats the purpose.

**Flow control:** **credit-based backpressure** on ingestion (server advertises how many it can accept) replacing the unbounded queue; on the notification side, bounded per-subscriber queues with explicit drop (for lossy `PROGRESS`) rather than silent loss, while founds stay on the durable log sink.

**Transport recommendation (honest trade-offs):**
- **WebSocket = primary.** Already a dependency (`Java-WebSocket`); bidirectional and **self-framing** (message boundaries built in — no manual length-prefix); carries **binary** (bulk keys) *and* **text/JSON** (control); and is **browser-native**, so the *same* endpoint feeds the web UI (ingest + feedback + monitoring over one connection). Best single choice for "a very good network API + the planned UI."
- **gRPC (bidirectional streaming) = optional, for typed multi-language producers.** Protobuf gives a language-neutral contract with codegen (hashcat/FPGA/cloud producers in any language), built-in flow control and deadlines. Cost: adds `grpc-java` (heavier; friction with the repo's `dependencyConvergence` + `bannedDependencies`), and needs grpc-web for browsers. (Note: protobuf is already a transitive dep via bitcoinj, so the schema language is familiar.)
- **ZeroMQ = optional, for scale fan-out.** Great for many-producers→one-finder or one-producer→many-checkers, but no built-in request/response correlation and not browser-friendly. Keep for the horizontal-scaling story.
- **Raw TCP = keep as a minimal/low-overhead option, but versioned + length-prefixed** (the current "read 32 bytes forever" is fragile and un-versioned).

Recommendation: implement the schema once, ship **WebSocket first** (covers the API *and* the UI), add gRPC/ZMQ later only if a concrete scale/interop need appears.

#### Async notifications + n-to-n (the "secondary results channel" question)

The current transports are **one-directional and not n-to-n**: TCP `KeyProducerJavaSocket` in SERVER mode calls `serverSocket.accept()` exactly **once** and then reads 32-byte frames from that *single* client forever (one connection per producer instance — not even n-to-1); WebSocket's server is multi-client but only ingests; ZMQ uses a single PULL socket. None of them ever send anything back. So "async notification of results/progress" is genuinely new wiring, and the natural shape is **two logical channels with opposite fan patterns**:

- **Ingestion channel — fan-in (n producers → 1 finder):** n key producers submit keys/ranges/hash160s.
- **Notification channel — fan-out (1 finder → n listeners):** the finder publishes `RESULT` / `VANITY_HIT` / `PROGRESS` to all subscribers.

**Is a separate (secondary) results socket good? — Yes, as the default, with a single-socket option per transport.** Trade-off:

- **Separate results channel (recommended baseline).** Keys and results have *different* fan patterns (fan-in vs fan-out) and *different* audiences — a **pure monitoring listener (e.g. the web UI) is not a key producer and should not need submit rights**; independent lifecycle, auth scope, and backpressure; idiomatic for ZMQ. **No mapping / no correlation by design:** every event is **broadcast to every subscriber** and is **self-describing** (carries its key/address), so the server keeps no per-client routing state and a listener that never submitted still sees everything. Cost is just two endpoints to configure.
- **Single bidirectional connection (per-transport option).** For **WebSocket / gRPC streaming** the client can submit and subscribe on the *same* connection (one endpoint) — convenient for the web-UI special case. It still **broadcasts all events to all subscribers** (no per-connection filtering), and a pure listener that never submitted still needs the subscribe role + the shared subscriber registry.

**Recommended model: two roles, not two hard-coded sockets.** A client may take a **submit** role, a **subscribe** role, or both. Each transport maps the roles idiomatically:

| Transport | Ingestion (fan-in) | Notification (fan-out) |
|---|---|---|
| ZeroMQ | `PULL` (bind; n `PUSH` connect) | **separate `PUB`** socket (n `SUB` connect) — the idiomatic "secondary socket" |
| WebSocket | one server, many clients in *submit* role | same server broadcasts to all clients in *subscribe* role (role negotiated per connection or via path `/submit` vs `/events`) |
| Raw TCP | accept-**loop** many clients (fix the single-`accept()` limitation) + a connection registry | either a **second port** for events, or write events back on each subscriber's socket from the registry |

**Concrete answer — "one server, many subscribers, broadcast status to all":** this maps directly onto **WebSocket** and is the recommended primary. `WebSocketServer` already accepts many clients on one port, tracks them (`getConnections()`), and has built-in `broadcast(...)`; reuse the *same* server — `onMessage` ingests keys, an outbound `broadcast(status)` fans results/progress out to every connected subscriber (optionally a dedicated events-only server on its own port). Note it is **not** a literal "same class, send instead of listen" for the other transports: raw TCP needs a *new* broadcaster (accept-**loop** + connection registry + length-prefixed framing + per-client write isolation, because the existing class accepts a single client and only reads fixed 32-byte frames), and ZMQ uses a **separate `PUB` socket** (socket types are fixed — a `PULL` cannot send). Distinguish *submit* vs *subscribe* roles per connection (HELLO message or `/submit` vs `/events` path) with separate auth scopes — a pure status listener must not be able to submit keys.

**Backpressure + QoS (important for fan-out):** a slow listener must **never** stall the finding hot path. Split QoS by event kind:
- `PROGRESS` is **lossy-OK** — best-effort broadcast, drop for slow subscribers (ZMQ `PUB` with a send HWM does this natively; WebSocket: bounded per-subscriber queue, drop-oldest).
- `RESULT` (founds) is **precious** — keep the existing durable log/file sink as the source of truth so a found key is *never* lost to a dropped notification, and optionally offer an at-least-once acked delivery for subscribers that need it.

**Implementation seam — a `connection` package with two sub-packages (named from the server's perspective):**
- `connection.receiver` — accepts incoming private keys (a `KeySource` that feeds the existing queue). Today's socket key producers are this role.
- `connection.sender` — publishes `CONFIG`-on-connect + the event stream to all subscribers (a `ResultSink`/event-bus the consumer publishes to, plus a subscriber registry and per-subscriber bounded queues).

Each transport provides the impls it needs in each sub-package (see the adapter matrix below). The consumer publishes to the transport-agnostic `ResultSink`; producers and listeners are independent clients — a listener need not be a producer and vice versa.

**Adapter matrix (transport × direction) — do we implement a sender per receiver?** Conceptually yes: each transport can have an **ingestion adapter** (`KeySource`, today's receiver key producers already are this) *and* a **notification adapter** (`ResultSink`). But these are two different *roles*, not a receiver subclassed into a sender, and the directions are **not symmetric per transport** — so it is not 6 mandatory classes:

| Transport | Ingestion (`KeySource`) | Notification (`ResultSink`) | Notes |
|---|---|---|---|
| WebSocket | `onMessage` | `broadcast(...)` | a **single dual-role class** can do both (bidirectional, multi-client, broadcast built-in) |
| ZeroMQ | `PULL` adapter | **separate `PUB`** adapter | two thin adapters — socket types are fixed |
| Raw TCP | existing single-accept reader | **new** broadcaster (accept-loop + registry + length-prefixed framing + per-client write isolation) | sender is much heavier than the receiver; not a flip |

Fill the matrix by **value, not parity**: WebSocket both (API + web UI) first; ZMQ both (`PULL`+`PUB`) for cluster scale; raw TCP `KeySource` now, `ResultSink` optional/last (most work, least unique benefit). What makes the senders cheap is a **shared protocol codec** + the shared `ResultSink` event model, so each transport adapter is thin byte-moving plumbing.

#### Statistics publisher (thread-independent, change-fired) — feeds `connection.sender`

**Current state (researched).** Runtime metrics live in two places, both written from many threads:
- `RuntimeStatistics` (shared; created by `Finder`, injected into producers + consumer): `batchesByProducer` (per-producer label → `AtomicLong`, **incremented by each producer** on every dispatched batch) and a late-bound `runningProducersGauge` (computed from producer `RUNNING` states).
- `ConsumerJava` `AtomicLong` counters, mutated on the **consumer hot path**: `checkedKeys` (per address check), `checkedKeysSumOfTimeToCheckContains`, `hits`, `vanityHits`, `consumerReadyCount`, `producerBlockedCount`; plus derived `keysQueue.size()`, `runningConsumerCount()`, `startTime`.
- These are surfaced **pull/poll-only**: `ConsumerJava.startStatisticsTimer()` runs a `ScheduledExecutorService` every `printStatisticsEveryNSeconds` (default 60s), reads everything, renders a string via `Statistics.createStatisticsMessage(...)`, and `LOGGER.info`s it. **The log is the only sink.**

**Proposed.** Add a **thread-independent `StatisticsPublisher`** that pushes updates to subscribers via the `ResultSink` (`connection.sender`), without touching the hot path:
- Extract the per-tick aggregation into an immutable **`StatisticsSnapshot`** (uptime, keys, keys/sec, avg contains-time, batches-by-producer, producers running, consumers running, ready, blocked, queue size, hits, vanity hits). Feed the *same* snapshot to **both** the existing log line and the publisher — one source of truth, log behaviour unchanged.
- The publisher **owns its own thread/scheduler**, reads the lock-free atomics, and broadcasts. Producers/consumer keep doing **only atomic increments** as today; a slow subscriber can never stall them (bounded per-subscriber queues, drop the lossy snapshot).

**Critical: "fire on every change" must be coalesced, not literal.** `checkedKeys` increments millions of times/sec — publishing per-increment is the same firehose the per-produced-key non-goal forbids. So split by rate:
- **Discrete, low-rate changes** → fire **immediately** on change: a `HIT`, a `VANITY_HIT`, a producer started/stopped, `KEY_QUEUED`, `GENERATION_STARTED`. (These are exactly the discrete events in the schema above.)
- **High-frequency aggregate counters** (`checkedKeys`/keys-per-sec, queue size, avg-time) → publish a **coalesced `StatisticsSnapshot` on a tick** (the configured cadence, or faster — e.g. 1 s — for a responsive UI), never per-increment. A `dirty` flag skips ticks where nothing changed (idle); optionally emit only the fields that changed.

So the publisher's two outputs map onto the existing event set: discrete changes = `HIT`/`VANITY_HIT`/`KEY_QUEUED`/`GENERATION_STARTED`; the coalesced snapshot = `PROGRESS`/`STATS`. (The separate address-file-import path has its own `ReadStatistic` progress, which could publish the same way if a UI ever drives imports.)

#### Deliverables (ordered)

1. **Finding service that accepts keys / ranges / hash160s (do first).** New run mode (`CCommand`, e.g. `FindService`) wiring the consumer to a network *key source* instead of an in-process producer queue. Introduce a `KeySource` abstraction feeding the existing queue; producers (`ProducerJava`, `ProducerOpenCL`, third-party) become **clients** of the protocol. Add `SUBMIT_RANGE` (reuse the incremental expander) and `SUBMIT_HASH160` (checker mode).
2. **Notification / result feedback channel (second) — `connection.sender`.** A structured **outbound** event stream published from the consumer via a transport-agnostic `ResultSink`/event-emitter: `CONFIG` on connect, then `KEY_QUEUED`, `GENERATION_STARTED`, `VANITY_HIT`, `HIT` (founds), and optional aggregate `PROGRESS` — **configured results of interest only, never per produced key**. Optional and **backpressure-safe (never blocks the finding hot path)**. Broadcast to all subscribers over WebSocket / ZMQ `PUB` / TCP. This is what lets a separate listener or web UI watch a scan live instead of tailing logs.
3. **Web UI (third; ties into the Cross-platform GUI entry below).** Configure/start/stop a scan and **monitor** it (live keys/sec, range progress, hits, vanity) by subscribing to the Deliverable-2 stream over the same WebSocket. JSON config stays as the headless interface.

#### Guardrails

- Preserve the layered architecture: the network *source* and *feedback emitter* are new edges — introduce them as their own small packages/interfaces (`KeySource` → existing `LinkedBlockingQueue`; `ResultSink` ← consumer events), not by threading sockets through `ConsumerJava`.
- The feedback channel publishes events; UI / CLI / remote producer are just subscribers — finding must not depend on any UI.
- **Security first:** ingestion and feedback move **private keys and hits**. Bind to localhost by default; require auth (token / mTLS) and TLS before any remote-exposed default; document the exposure model in `docs/wire-protocol.md`. Add bounded queues so a hostile/fast sender cannot OOM the finder.

### Cross-platform GUI (desktop + mobile) — beginner-friendly launcher

BAF is currently a CLI + JSON-config tool. Adding a minimal GUI would make it accessible to users who are not comfortable with JSON configuration files. The target experience: download one file, double-click, pick a GPU or CPU, point at the Light DB, click Start — and see a live counter of keys/second and any hits.

**Scope for a first version (desktop only):**
- 1-GPU or 1-CPU random key generator (single `producerOpenCL` or `producerJava` with `keyProducerJavaRandom`)
- Light DB read-only check (`TRUNCATED_LONG_64` or `BLOOM` backend)
- Live statistics panel: keys/sec, total scanned, uptime, hits
- Start / Pause / Stop controls
- No LMDB import/export UI — the CLI covers that; the GUI is scan-only

**Cross-platform UI framework investigation (must settle this before implementing):**

The choice of UI toolkit determines whether the same codebase can later reach Android.

| Framework | Desktop (Win/Mac/Linux) | Android | Notes |
|---|:---:|:---:|---|
| **JavaFX (OpenJFX)** | ✅ | ❌ (not natively) | Standard Java desktop toolkit; good styling via CSS; ships as Maven dep (`org.openjfx`); well-documented |
| **JavaFX + Gluon Mobile** | ✅ | ✅ | Gluon's `client-maven-plugin` cross-compiles JavaFX to Android/iOS via GraalVM Native Image; complex build matrix but same Java/JavaFX codebase throughout |
| **Compose Multiplatform (JetBrains)** | ✅ | ✅ | Kotlin-first; supports Desktop + Android + iOS + Web from one codebase; modern declarative UI; BAF's Java core would be called from a Kotlin UI module — interop is clean |
| **Swing** | ✅ | ❌ | Still works; ugly by default; no path to mobile; not recommended for new work |
| **SWT** | ✅ | ❌ | Eclipse toolkit; native widgets; no mobile path |

**Recommended investigation order:**
1. **JavaFX (desktop only first)** — lowest friction: pure Java, Maven dep, no Kotlin, no native build. Delivers the desktop goal immediately. Prototype this first.
2. **Compose Multiplatform** — if Android is a real goal, evaluate whether the Kotlin UI layer calling the Java BAF core (via a thin adapter module) is maintainable. The BAF library itself stays Java 21; only the UI module is Kotlin. This is the cleanest path to a single-source desktop + Android app.
3. **Gluon Mobile** — only investigate if JavaFX is chosen for desktop and Android is required without rewriting the UI in Kotlin. The GraalVM Native Image build for Android is heavyweight to maintain.

**Android considerations:**
- BAF uses Java 21 features (records, sealed types, text blocks, pattern matching) which are not available on all Android versions via `d8`/`r8`. The GPU pipeline (JOCL) has no Android equivalent — the Android version would be CPU-only (`KeyProducerJavaRandom` + `ConsumerJava` with `TRUNCATED_LONG_64`).
- A pragmatic split: ship the desktop GUI as a standalone JavaFX module; ship the Android app as a separate Kotlin + Compose module that uses a stripped-down BAF core (CPU-only, no JOCL dependency, Java 8–compatible subset or a dedicated `baf-core-android` artifact).
- The checker-service TODO above would let the Android app act as a *remote viewer* — the heavy scanning runs on a desktop/server and the Android app displays live stats and hits over a WebSocket, without running the scan itself.

**Module layout when implemented:**
```
BitcoinAddressFinder/
├── baf-core/          # existing library code (producer/consumer/persistence/…)
├── baf-cli/           # existing Main.java entry point
├── baf-gui-desktop/   # JavaFX desktop app (new)
└── baf-gui-android/   # Android / Compose module (new, later)
```

Until the investigation settles on a toolkit, no UI code should be added to the existing modules. Record the toolkit decision and its rationale in `docs/gui-toolkit-decision.md` before starting implementation.

### `TuneConfiguration` sweeps under `FUSE_8` and recommends `FUSE_16` with the `FUSE_8` winner arm

Found while explaining why the RTX 4090 looked "not saturated" in the rented-GPU benchmark of
2026-10-15. The card was fine: under `gpuFilterType = FUSE_8` ~0.78 % of all candidates survive the
GPU filter, and a rented host's CPU absorbs only ~7–25 M of them per second, which caps any card at
~0.5–0.7 G keys/s. With `FUSE_16` the 4090 runs at 1.03 G keys/s (97 % of its device-timed kernel
rate), the 5090 at 1.90 G (README "Performance Benchmarks", raw data in
[`docs/measurements/tuner_vast_fuse16_2026-10-15.csv`](docs/measurements/tuner_vast_fuse16_2026-10-15.csv)).
Ruled out along the way: provider throttling, filter size vs L2, register spills (126–128 registers,
no spill, 1.5 KB stack on sm_86/89/120), a different EC/hash mix on Ada, wrong statistics, kernel build
options (`KEYS_BATCH_INV`, `-cl-nv-maxrregcount`: within ±1.3 %).

What is left is a tuner design gap:
- **Every arm is measured with the template's `gpuFilterType`** — `FUSE_8` unless configured
  (`CProducerOpenCL` default). Only after the sweep does `resolveFilterType` / `deriveFilterType` pick
  the width to recommend, from `probe + fpr × verificationCost`.
- **The cost model has no host-throughput term.** It weighs a false positive by one LMDB verification,
  not by the CPU that has to receive, parse and queue every survivor — the binding limit on fast cards.
  It already prefers `FUSE_16`, but by ~13 % instead of the real +73 % (4090) / +190 % (5090).
- **The recommended arm is the `FUSE_8` winner, emitted with `FUSE_16`.** On the 4090 the `FUSE_8`
  sweep picks 22/256; under `FUSE_16` the best arm is 24/512, so the paste-ready config loses ~18 %.

Options: (a) resolve the filter type **before** the sweep and measure the arms with it — cheapest,
fixes the arm; (b) add a host term to the cost model (`survivors/s = candidates/s × 2 × fpr` against
a measured host capacity); (c) default `CProducerOpenCL.gpuFilterType` to `FUSE_16` where
`CL_DEVICE_MAX_MEM_ALLOC_SIZE` allows (its Javadoc already says to prefer it).

Also correct `docs/performance.md`: its "≈255 registers with spilling" reading of
`kernelMaxWorkGroupSize = 256` is wrong — the driver's PTX assembles to 126–128 registers with no
spill, and the 256 cap stays even at `-cl-nv-maxrregcount=96`.

### GPU OpenCL drivers and the JVM's signal handlers: what replacing them breaks

Measured (B7 in `BUGHUNT-MEASUREMENTS.md` at `feb6157`; README "OpenCL on Linux: signal chaining"):
pocl 5.0 and AMD ROCm 7.14 replace the JVM's handlers once a kernel is built, NVIDIA 580 does not. The
`libjsig` preload in the launchers and the `SignalChainingCheck` warning stay on for every Linux start.

**Both replace the same set** (`-Xcheck:jni`, pocl measured locally 2026-10-19): `SIGSEGV`, `SIGBUS`,
`SIGFPE`, `SIGILL`, and also `SIGUSR2` (HotSpot's suspend/resume), `SIGHUP`, `SIGINT`, `SIGTERM`,
`SIGQUIT`, `SIGTRAP`; only `SIGPIPE` stays with the JVM. What that breaks, measured on pocl with a probe
that builds the kernel, registers a shutdown hook and waits (`SigProbe4`, the brief has the source):

| Signal / action | pocl, no `libjsig` | pocl with `libjsig` | without OpenCL |
|---|---|---|---|
| `SIGTERM` / `SIGINT` / `SIGHUP` | hook runs, exit 143 / 0¹ / 129 | same | same |
| `SIGQUIT` (`kill -3`) | **no thread dump** | thread dump | thread dump |
| `jcmd <pid> VM.version` (attach) | works | works | works |
| JFR method sampling | samples (2767) | samples | samples |
| 8 hot threads + 2000 safepoints | **crash 5 of 5** (B7) | no crash | no crash |

¹ Not a measurement of `SIGINT`: the probe inherited it as ignored (see the `signal-matrix.sh` item
below), so it slept out its timeout and exited 0. With default signals ROCm and the Intel CPU runtime
give 130; pocl was not re-measured that way.

So on pocl the shutdown path survives (LLVM's handler passes these signals on), the thread dump does
not. **Measured since (B9, `BUGHUNT-MEASUREMENTS.md`, 2026-10-19), now in the README table:** AMD ROCm
7.14 (MI325X) and 10.1 (Radeon PRO V710) replace the same set with no observable consequence (dump,
hooks, `jcmd`, JFR, probe 0/5); Intel's CPU runtime 2026.2 replaces it at context creation and crashes
5/5 without `libjsig` (0/5 with it), `kill -3` still dumps behind a spurious LLVM line.

Still open:

- **Intel GPU (compute-runtime/NEO, `libigc`)** — unmeasured, no Intel GPU was reachable (the only
  rentable candidate, a Vultr E-2388G bare-metal box, has the iGPU disabled in the BIOS). Any Linux
  machine with a Gen12+ iGPU will do: `intel-opencl-icd` instead of the oneAPI CPU runtime, then the
  B9.2 steps. The README row says "not measured" until then.
- **`signal-matrix.sh` cannot measure `SIGINT`/`SIGHUP`** as written (the script is in the brief, not
  in the repository): it starts the probe with `&` from a non-interactive bash (and under `nohup`), so
  both signals arrive as ignored (`SigIgn: 0000000000000003`) and the rows only time out. Before it is
  used again, start the probe with `env --default-signal=HUP,INT` (coreutils ≥ 8.31) and record a
  `TIMEOUT` column, as the B9 repeat did; then re-measure pocl's `SIGINT` row above.

### OpenCL backend abstraction & multi-device coverage (migrated from GitHub issues)

- **Add a test exercising two OpenCL devices simultaneously** (migrated from GitHub issue #6). Current OpenCL coverage drives a **single** device (`ProbeAddressesOpenCLTest`, gated by `OpenCLPlatformAssume`). Add a test that runs **two `producerOpenCL` instances concurrently** (the multi-device path the project supports via multiple `producerOpenCL` entries) and asserts both produce and feed the consumer correctly at the same time.
  - **Scope: two _physical_ OpenCL devices** — e.g. a machine with two GPUs, or one GPU plus a CPU that exposes an OpenCL device. (Not two logical handles to the same device.) Each `producerOpenCL` targets a distinct `(platformIndex, deviceIndex)`.
  - Availability gate: the test must self-skip unless **≥ 2 distinct physical OpenCL devices** are enumerated (extend the `OpenCLPlatformAssume` pattern). Most CI has 0–1 device, so it will usually skip, like the existing OpenCL tests; it is meant to run on a real dual-device host.

### The OpenCL sources copied from hashcat: a port to the release after v8.1.0

`src/main/resources/copyfromhashcat/` holds twelve files of hashcat `2d71af37` (2025-11-20), ten unchanged,
`inc_ecc_secp256k1.cl` and `inc_vendor.h` with changes of this project. v8.1.0 (2026-11-30) changed eleven of them,
`inc_common.cl` by some 36,000 diff lines, SHA-256 and RIPEMD-160 by about a thousand each. Looked at on 2026-12-25 and
left for a later release:
- the secp256k1 fixes of v8.1.0 (zero scalar, zero input) are in our copy already;
- master changed the same files again after v8.1.0: the byte swap NVIDIA had before 8.1.0 is back (`de0d2b6e`), AMD
  compiler crashes on RDNA1/2 are worked around (`eea1c95b`), secp256k1 multiplication is faster on NVIDIA
  (`a1c07b9c`). The next release has them, v8.1.0 does not.

A port needs the OpenCL tests, a GPU benchmark before and after (`GpuFuse8FilterBenchmark`, the key-generation table of
the README) and the notices of the new version (`third-party-notices/hashcat-2d71af37/`, `REUSE.toml`, `pom.xml`).

### jeromq 0.6.0 poller registration race (upstream bug, fix submitted, test guards in two tests, no product workaround)

- **Upstream fix submitted: [zeromq/jeromq#1022](https://github.com/zeromq/jeromq/pull/1022)** ("Poller:
  flush cancelled keys before registering handles (connect hand-off race)", one commit, open as of
  2026-10-21, in no release; its description names #912/#624 as likely duplicates and #849/#669 as
  plausible ones). Drop the test guards when a jeromq release carries it. `zmq.poll.Poller.run`
  registers new handles in one "retired" pass per loop iteration: for each handle it looks up
  `handle.fd.keyFor(selector)`, registers the channel when the key is `null`, and updates
  `interestOps` when the key is valid. A key that is *cancelled but not yet deregistered* (that
  happens on the next `select`) hits neither branch. That is exactly the state after a connect
  completes: `TcpConnecter.connectEvent` retires its handle and hands the channel to a new
  `StreamEngine`, whose `plug` adds a handle for the **same channel** — when both land in the same
  pass, the engine's handle keeps `ops` but never gets a selector key, `retired` is reset, and the
  engine never sends its ZMTP greeting. The only built-in recovery is the handshake timer
  (`ZMQ_HANDSHAKE_IVL`, default 30 s), after which jeromq reconnects and the second attempt
  practically always succeeds. Measured with a standalone PUB/SUB reproducer (fresh JVM, bind,
  connect, subscribe, publish every 100 ms): about 1 in 100 connections, every stall showing the
  subscriber's engine handle in the poller's table with `keyFor == null` and no pending commands,
  and every one healed by any later command on that IO thread (a `disconnect`/`connect`) or by
  the handshake timer. Only the **connecting** side is affected; the accept path registers a fresh
  channel and never races.
  - `ZmqResultBroadcasterTest` caps the subscriber's handshake at 1 s
    (`HANDSHAKE_IVL_MILLIS`, set **before** `connect` — later calls do not reach the engine), so a
    stalled connection reconnects inside the 15 s budget. Before the cap the class failed about
    once in twenty local runs on Linux (2/25 and 2/50 fresh Maven forks) and red the ubuntu
    `test` / `test-opencl` jobs of run 35511514278 (2026-09-20) and a run on 2026-08-26, always
    with nothing received in the full budget. The race is platform-independent (pure NIO
    bookkeeping), so the other OS jobs were lucky, not immune.
  - `KeyProducerJavaZmqTest` (F218) caps the handshake of every test-side socket that connects,
    gives every test its own `@Timeout` with a thread dump, and lets a bound test sender send only
    after a completed handshake where the producer connects.
  - **Decided 2026-10-21 (owner): wait for the jeromq release that carries #1022; no fix and no
    workaround in this repository.** `KeyProducerJavaZmq` in `CONNECT` mode can lose a message (F218's
    side finding), and that stays as measured until then. The stall delays the first key by up to 30 s,
    until the handshake timer drops the connection and the producer reconnects; but jeromq 0.6.0
    creates the bound peer's pipe when it accepts the connection, so a client whose `PUSH` binds can
    queue a message on the stalled connection before its handshake, and the dropped connection takes
    the message with it. The fix belongs upstream, where the owner submitted it, so there is no
    client-side measure and no production `setHandshakeIvl` (which would only shorten the stall, not
    keep the message). The test guards above are not a product workaround: they keep CI
    deterministic and stay until the undo list at the end of this section.
  - **`JeromqPollerHandOffRaceTest` is the deterministic, socket-free reproduction and the
    complete write-up** (mechanism, the real connecter-to-engine path, evidence, the shape of the
    fix, the verification plan). It asserts the bug is *present* (20/20 stalls on 0.6.0) with a
    control (same hand-off across two passes works) and the healing path (any later pass
    registers the stuck handle — why the handshake cap works). It goes red on a fixed jeromq.
  - The fix (retire → flush → register in `jeromq-core/src/main/java/zmq/poll/Poller.java`) was
    validated in a local copy (50/50 deterministic, 300 fresh JVMs / 900 real connections with zero
    stalls) and is what #1022 submits. Open detail for the upstream discussion: what makes the mailbox
    readable in the same select as the connect completion is not established (the signaler's
    write-then-count order was tested and is not it).
  - **When a jeromq release carries the fix:** raise `jeromq.version` in `pom.xml` (0.6.0 today);
    `JeromqPollerHandOffRaceTest` then goes red, because it asserts the bug is present — invert it
    into a regression test or delete it; delete `HANDSHAKE_IVL_MILLIS` and the `connectSubscriber`
    rationale in `ZmqResultBroadcasterTest`; in `KeyProducerJavaZmqTest` drop the handshake cap of
    `connectSender` and the handshake monitor (`monitorHandshakes`/`awaitHandshake`) and keep the
    `@Timeout`s as a plain time limit (they bound any hang, not just this one), noting that decision
    in the class comment; re-run `ZmqResultBroadcasterTest` and `KeyProducerJavaZmqTest` in a loop
    (≥ 100 fresh forks each, under load) before calling it fixed — a single green run proves nothing
    at a 5 % rate; and re-check the `CONNECT`-mode loss above against the fixed release (it should be gone).

### Flaky CI tests seen on PR #389 (docs-only change, 2026-10-15)

PR #389 changed only README/CSV/`TODO.md`, so its failures were unrelated to it. The
`SocketResultBroadcasterTest` timeout is fixed (F191 in `BUGHUNT-FOUND.md`: the tests' port probe was
counted as a client), the `KeyProducerJavaZmqTest` hang is guarded (F218).

- **`Test (windows-latest)`: "There was a timeout in the fork" in `KeyProducerJavaZmqTest`** — guarded
  since F218 (per-test `@Timeout` with a thread dump, handshake cap, send after the handshake), measured
  on Linux under load only (10 of 10 green). Open: confirm on the Windows CI job that a stall now ends
  as a failure of one test or heals, not as a fork timeout. The cause is the jeromq poller race above;
  its fix is [zeromq/jeromq#1022](https://github.com/zeromq/jeromq/pull/1022).
- **`claude-review` (`claude-code-review.yml`) fails on every PR** — the same in all four
  repositories; tracked once in [`../workspace/crossrepostatus.md`](../workspace/crossrepostatus.md)
  ("Open cross-repo items"). Still red on 2026-10-28.

## Open — cross-cutting (slice for this repo)

- **jqwik pin policy** — see [`../workspace/policies/jqwik-prompt-injection.md`](../workspace/policies/jqwik-prompt-injection.md). `jqwik.version ≤ 1.9.3` is mandatory.

- **`@VisibleForTesting` audit — outdated, re-audit.** The design-fit review once left 10 legitimate sites (down from 19); on 2026-10-28 `src/main/java` carries **80** annotated sites (imports not counted), so the earlier verdict no longer describes the code. Re-run the review of [`../workspace/policies/code-quality-todos.md`](../workspace/policies/code-quality-todos.md) on the current sites.

- **Null-safety further refinement.** JSpecify + NullAway are enforced at compile time in **strict JSpecify mode** with the extra options `CheckOptionalEmptiness`, `AcknowledgeRestrictiveAnnotations`, `AcknowledgeAndroidRecent`, `AssertsEnabled` (see `pom.xml`). Every package carries an explicit `@NullMarked` via `package-info.java` so the convention is visible to non-NullAway tools (IDEs, Kotlin, Checker Framework). The 50 `@Nullable` sites currently in the codebase are all legitimate. `OpenCLContext.getOpenClTask()` returns `Optional<OpenClTask>` rather than `@Nullable OpenClTask` to surface the lifecycle state in the type. Open follow-up: review any future-added public API surfaces for places where `@Nullable` would be more precise than the implicit non-null default; consider whether further `@Nullable T` returns should migrate to `Optional<T>` on a case-by-case basis (the project's established convention is `@Nullable`; Optional is used selectively for lifecycle-shaped APIs).

- **Mutation-testing threshold expansion** — the gate covers a verified-100% **16-class** list (`pom.xml`, `targetClasses`: `util.BitHelper` + `util.PrivateKeyTooLargeException` + `model.PublicKeyBytes`/`AddressToCoin`/`AddressType`/`Hash160` + the 7 custom exceptions + `statistics.Statistics`/`ReadStatistic` + `configuration.CKeyProducerJavaIncremental`; checked 2026-10-28). Still open (optional): config getters covered only by producer/keyproducer integration tests, and the larger orchestration classes (producer / consumer / engine / opencl) which need heavier fixtures.

- **Cross-repo code-quality TODOs** — see [`../workspace/policies/code-quality-todos.md`](../workspace/policies/code-quality-todos.md) for the canonical `@VisibleForTesting` design-fit review (BAF site-by-site audit captured in [`../workspace/crossrepostatus.md`](../workspace/crossrepostatus.md)), package hierarchy review, and class/method naming review.

- **Drop the catch-rethrow `THROWS_METHOD_THROWS_RUNTIMEEXCEPTION`
  suppression in `spotbugs-exclude.xml`** once a SpotBugs release fixes
  [spotbugs/spotbugs#3918](https://github.com/spotbugs/spotbugs/issues/3918) (still open). The
  fix this item waited for, [PR #4087](https://github.com/spotbugs/spotbugs/pull/4087) (match the
  exception-handler ASTORE register against the local variable being thrown), was closed unmerged
  on 2026-06-23, so the catch-then-rethrow-of-the-same-RuntimeException pattern on
  `AbstractProducer.produceKeys` and `LMDBPersistence.addresses` keeps firing until another fix
  lands. `spotbugs-exclude.xml` still names the PR; point it at the issue when touching it.
  Verification when removing the suppression: run `mvn spotbugs:check`
  and confirm zero `THROWS_METHOD_THROWS_RUNTIMEEXCEPTION` findings on
  those two methods.

- **(Unblocked, optional) Drop the project-wide `OPM_OVERLY_PERMISSIVE_METHOD`
  suppression in `spotbugs-exclude.xml`.** The package-architecture refactor it
  was waiting on has now landed (the single root package was split into the
  layered packages), so cross-layer call sites are
  now stable and OPM findings would be actionable signals rather than
  correct-but-unstable noise. Re-enabling is **optional**: visibility
  minimisation is not a project goal (the original tightening pressure was
  fb-contrib noise, not a requirement). If re-enabled, delete the project-wide
  `<Match>` and triage the resulting findings (snapshot at suppression time:
  ~33 sites — Main CLI internal helpers, test-only public surface,
  abstract/concrete constructors, internal helpers, one `enum.valueOf` false
  positive).
