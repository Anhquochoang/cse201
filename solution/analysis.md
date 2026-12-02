# Spatial Block Compression - Algorithm Analysis

## 1. Final Algorithm

Our final compressor in `Main.java` (`CHORD_MIS_BEST`) partitions each parent region independently, because no output rectangle is allowed to cross a parent boundary. Processing parent regions independently shrinks the active working set from up to $4{,}194{,}304$ cells to a single parent block of size $W \times H$ (`parent_x` $\times$ `parent_y`), eliminates global coordination overhead, and guarantees that every emitted rectangle satisfies parent containment by construction.

For each parent block with bottom-left origin `(px0, py0)` and dimensions $W \times H$, the compressor applies a three-tier strategy:

1. **Uniform-parent fast path**: Scan the $W \times H$ cells against the bottom-left cell. If every cell shares the same label, emit a single rectangle `(px0, py0, W, H, label)` immediately and move to the next parent.
2. **1D-parent fast path**: If $W = 1$ or $H = 1$, run exact 1D run-length encoding along the non-unit axis, which is provably minimum.
3. **Cogrid-Chord Maximum Independent Set (`CHORD_MIS_BEST`)**:
   - **Natural boundary cuts**: Initialize `hCut` and `vCut` boolean arrays along every internal grid edge separating two cells of different labels.
   - **Concave vertex detection**: Scan every interior grid vertex `(gx, gy)` ($1 \le gx < W$, $1 \le gy < H$) and examine its four incident cells `(bl, br, tl, tr)`. A vertex is concave for label $L$ if and only if exactly 3 of the 4 cells have label $L$ and 1 cell differs (creating a $270^\circ$ interior corner). No vertex can be concave for more than one label, and diagonal checkerboard contacts (2-vs-2) already have all four incident edges cut.
   - **Cogrid-chord construction (Ferrari–Sankar–Sklansky)**: For each label $L$ with concave vertices, cast rays inward along grid lines from each concave vertex. Whenever an axis-aligned segment connects two concave vertices of $L$ strictly through cells of label $L$ on both sides, record a horizontal cogrid chord `(x1, x2, gy)` or vertical cogrid chord `(gx, y1, y2)`.
   - **Exact Maximum Independent Set via Hopcroft–Karp + König's Theorem**: Because horizontal chords of $L$ are pairwise vertex-disjoint and vertical chords of $L$ are pairwise vertex-disjoint, their intersection graph (including shared endpoints) is bipartite. We build this bipartite graph, compute a maximum cardinality matching with Hopcroft–Karp, and extract the dual maximum independent set (MIS) via an alternating-path BFS from unmatched horizontal chords (König's theorem). Cutting every selected MIS chord resolves two concave vertices per cut.
   - **Unresolved-ray resolution & dual orientation selection**: Each remaining unresolved concave vertex shoots a single ray until it hits the parent boundary or an existing full perpendicular cut. Because some hole-rich blocks can favor horizontal rays over vertical rays (or vice versa), `CHORD_MIS_BEST` evaluates vertical unresolved rays (`bufA`) and, only when unresolved vertices actually exist, also evaluates horizontal unresolved rays (`bufB`) and cross-checks `ROW_RLE` / `COL_RLE` when more than 4 rectangles are produced, emitting whichever valid partition has the fewest rectangles.
   - **Safety & deadline fallback**: Any parent larger than `65,536` cells (e.g. a $2048 \times 2048$ single parent), any partition failing the extraction invariant check, or any parent reached after $2.8\,\text{s}$ of wall-clock elapsed time automatically falls back to `DUAL_RLE` (the smaller of row-wise and column-wise 2D run-length merging), guaranteeing well under the $5\,\text{s}$ limit.

## 2. Data Structures

All performance-critical paths use flat primitive arrays and pre-allocated reusable buffers to avoid object-per-cell or per-parent garbage collection:

- **Input grid (`byte[] grid`)**: A single row-major `byte[]` of length `x_count * y_count` (`4 MiB` at the $4{,}194{,}304$-cell limit), indexed by `y * x_count + x` where `y = 0` is the bottom row. Each ASCII tag is mapped in $O(1)$ via a `byte[128] tagToId` lookup table to compact label IDs `0..numLabels-1`, and output names are stored once as UTF-8 `byte[][] idToLabelBytes`.
- **Fast byte I/O (`FastReader`, `FastWriter`)**: 1 MiB `byte[]` buffers read directly from `System.in` and write directly to `System.out` using custom ASCII integer formatting and `System.arraycopy`, avoiding `Scanner`, `BufferedReader.readLine()` per grid row, and `String` concatenation.
- **Cut grids (`boolean[] hCut`, `boolean[] vCut`, `boolean[] cellVisited`)**: Flat arrays of size $(H+1)W$, $H(W+1)$, and $WH$ allocated once in `Main`'s constructor when $WH \le 65{,}536$, plus base copies `hCutBase`/`vCutBase` so the second unresolved-ray orientation resets in a single `System.arraycopy`.
- **Concave vertex linked lists (`labelHead[]`, `cvGx[]`, `cvGy[]`, `cvMissing[]`, `cvNext[]`)**: Primitive linked lists grouped by label ID so iterating concave vertices per label touches only actual concave vertices rather than rescanning the whole block.
- **Bipartite graph & Hopcroft–Karp (`hChordAt[]`, `csrHead[]`, `csrTo[]`, `csrNext[]`, `matchH[]`, `matchV[]`, `distH[]`, `bfsQueue[]`, `visH[]`, `visV[]`)**: Horizontal chords are painted onto `hChordAt` (cleared incrementally after use) so vertical chords discover all intersections in $O(\sum \text{chord lengths})$ without $O(H \cdot V)$ quadratic pair checks. Adjacency is stored in primitive linked-list CSR arrays.
- **Rectangle output buffers (`RectBuffer`: `int[] x, y, w, h`, `byte[] lbl`)**: Reusable struct-of-arrays buffers (`bufA`, `bufB`) holding candidate partitions for comparison before emitting the smallest buffer.

## 3. Correctness Reasoning

1. **Input orientation and coordinate system**: Verified against `tests/0.in` and `tests/0.out`, the first grid row in the input corresponds to `y = 0` (bottom row) and rows advance upward to `y = y_count - 1`. Columns run left-to-right from `x = 0` to `x = x_count - 1`. Every emitted rectangle `(px0 + x, py0 + y, w, h, label)` uses zero-based minimum coordinates directly matching this layout.
2. **Parent-region containment**: Every parent block covers $[px_0, px_0 + W) \times [py_0, py_0 + H)$ where $W = \text{parent\_x}$ and $H = \text{parent\_y}$ divide `x_count` and `y_count`. Because every algorithm runs strictly within local coordinates $[0, W) \times [0, H)$ and translates by `(px0, py0)`, no rectangle can ever cross a parent boundary or exceed map bounds.
3. **Exact cover and label preservation**:
   - In the uniform fast path, all $W \times H$ cells were verified equal to `first`.
   - In `ROW_RLE` / `COL_RLE`, each row (or column) is partitioned into maximal contiguous same-label intervals covering every cell once; vertical (or horizontal) merging only extends an active rectangle when its start coordinate, span length, and label match identically.
   - In `CHORD_MIS_BEST`, `hCut` and `vCut` initially mark every cell boundary separating differing labels, so no two cells of different labels can lie in the same cut-bounded component. Adding chords and rays only adds cuts (refining the partition) and never removes a natural boundary cut. During rectangle extraction, each unvisited cell `(x, y)` expands greedily right until `!vCut` fails and up until `hCut` blocks any column in `[x, x + w)`. Before emitting `(px0 + x, py0 + y, w, h, lbl)`, the extractor asserts `!cellVisited` and `grid[...] == lbl` for every cell in the rectangle, and verifies `covered == W * H` at the end. If any invariant fails, it falls back cleanly to `DUAL_RLE`.
4. **Independent verification**: Every output across `0.in`–`8.in` and all 12 synthetic stress/edge-case maps was checked by our standalone `Validator.java`, which independently verifies record syntax, bounds, parent containment, label equality, non-overlap, and full coverage.

## 4. Time Complexity

Let $N = x\_count \times y\_count \le 4{,}194{,}304$ be the total number of cells, and let a parent block have size $P = W \times H$ ($P \le 65{,}536$ when `CHORD_MIS_BEST` runs; otherwise `DUAL_RLE` runs directly in $O(P)$).

- **I/O and uniform fast path**: Reading the input grid takes $O(N)$ byte operations. Checking uniformity scans each cell at most once, taking $O(N)$ across all parents.
- **`DUAL_RLE` fallback**: Row and column sweeps each visit every cell in the parent a constant number of times, taking $O(P)$ per parent and $O(N)$ overall.
- **`CHORD_MIS_BEST` per non-uniform parent**:
  - Natural boundary initialization and concave-vertex scanning take $O(P)$.
  - Let $c \le P$ be the number of concave vertices for a label, $k \le c$ the number of cogrid chords, and $E$ the number of horizontal–vertical chord intersections. Chord discovery scans each cell along horizontal/vertical chord candidates at most once per direction, taking $O(P)$.
  - Painting `hChordAt` and building the bipartite graph takes $O(\text{total chord length}) = O(P)$.
  - Hopcroft–Karp runs in $O(E \sqrt{k})$ worst-case time, and König's BFS takes $O(k + E)$. Because $W, H$ are bounded on typical parents (e.g. $16 \times 16$ or $32 \times 32$ in the public tests, so $k$ is small) and $E$ is bounded by $k^2$, this completes in microseconds per parent.
  - Unresolved ray shooting and rectangle extraction visit each cell in the parent $O(1)$ times (every cell is marked visited once, and each cell's horizontal/vertical cut segment is traversed $O(1)$ times), taking $O(P)$.
- **Overall time**: Under typical parent sizes ($P \le 4096$) or with the $2.8\,\text{s}$ deadline guard, runtime scales near-linearly as $O(N + \sum_{\text{parents}} E \sqrt{k})$, empirically completing 4,194,304-cell maps (including `7.in` and 4M-cell random/checkerboard stress tests) in $0.27\text{--}0.74\,\text{s}$ including JVM startup and I/O.

## 5. Space Complexity

- **Global grid and I/O buffers**: `byte[] grid` uses $N$ bytes ($\le 4\text{ MiB}$ for $N = 4{,}194{,}304$). `FastReader` and `FastWriter` each allocate a $1\text{ MiB}$ `byte[]` buffer.
- **Per-parent reusable workspace**: Allocated once in `Main` rather than per parent. For `CHORD_MIS_BEST` ($P_{\text{cap}} = \min(WH, 65{,}536)$), `hCut`, `hCutBase`, `vCut`, `vCutBase`, `cellVisited`, `vertLabel`, `vertMissing`, `vertResolved`, `hChordAt`, concave vertex lists, and Hopcroft–Karp arrays use $O(P_{\text{cap}} + E_{\text{max}})$ primitive words (under $5\text{ MiB}$ even at $P_{\text{cap}} = 65{,}536$). For `ROW_RLE`/`COL_RLE`, active-row arrays use $O(\max(W, H))$ space.
- **Candidate output buffers (`bufA`, `bufB`)**: Sized to the maximum number of rectangles within a single parent block, $O(P)$ (`<= 4M` only if a single giant parent uses `DUAL_RLE`, still fitting comfortably inside default JVM heap).
- **Total space**: $O(N + P_{\text{cap}})$, well within default JVM heap limits even on 4,194,304-cell inputs.

## 6. Alternative Approaches Considered

We implemented and benchmarked five concrete algorithmic variants inside `Main.java` (selectable via `--algo=...` and tested with `java Benchmark --compare` using clean subprocesses validated by `Validator.java`):

1. **`ROW_RLE` (Row-wise 1D RLE + vertical merge)**: Fast ($47\text{--}102\text{ ms}$) and simple, but strongly orientation-biased; on `3.in` it misses full-height vertical columns (`20` vs `18` regions) and on `5.in` it produces `304` vs `272` regions.
2. **`DUAL_RLE` (Best of `ROW_RLE` and `COL_RLE` per parent)**: Eliminates single-axis bias with almost zero overhead ($46\text{--}117\text{ ms}$), immediately matching `18` on `3.in` and `272` on `5.in`, and cutting `8.in` from `693` down to `640`. However, on irregular multi-label layouts (`6.in`, `7.in`, `8.in`) it still splits across rows/columns where orthogonal cogrid chords would avoid extra cuts.
3. **`GREEDY` (Repeated largest-area monochromatic rectangle extraction via histogram + monotonic stack)**: Extracts the largest rectangle per iteration. On `6.in` (`38,016` vs `37,129`) and `7.in` (`396,428` vs `307,876`), greedy area maximization fragments remaining space into many tiny leftover rectangles and takes $2{,}849\text{ ms}$ on `7.in` ($10\times$ slower than `CHORD_MIS_BEST`).
4. **`CHORD_MIS` (Cogrid-chord MIS with fixed vertical unresolved rays)**: Captures optimal cuts on hole-free orthogonal components, beating `DUAL_RLE` on `6.in` (`37,129` vs `37,635`), `7.in` (`307,876` vs `312,721`), and `8.in` (`628` vs `640`).
5. **`CHORD_MIS_BEST` (Final choice)**: Extends `CHORD_MIS` by also testing horizontal unresolved rays and `ROW_RLE`/`COL_RLE` only when unresolved concave vertices remain. We also experimentally tested an $O(n^2)$ post-extraction `mergeAdjacent` pass; while it produced identical counts on `0.in`–`8.in` and synthetic noise maps, it slowed `4096x1024` / `2048x2048` random-noise 4M-cell stress tests from `~0.55 s` to `~2.65 s`, so we removed `mergeAdjacent`.

Measured comparison (`regions / runtime ms` across `0.in`–`8.in`, all `PASS`):

| Test | `ROW_RLE` | `DUAL_RLE` | `GREEDY` | `CHORD_MIS` | `CHORD_MIS_BEST` |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `0.in` | 4 / 55 ms | 4 / 49 ms | 4 / 48 ms | 4 / 48 ms | **4 / 49 ms** |
| `1.in` | 9 / 47 ms | 9 / 47 ms | 9 / 47 ms | 9 / 53 ms | **9 / 47 ms** |
| `2.in` | 18 / 48 ms | 18 / 46 ms | 18 / 47 ms | 18 / 47 ms | **18 / 47 ms** |
| `3.in` | 20 / 48 ms | 18 / 47 ms | 18 / 48 ms | 18 / 48 ms | **18 / 48 ms** |
| `4.in` | 294 / 47 ms | 294 / 48 ms | 294 / 51 ms | 294 / 48 ms | **294 / 54 ms** |
| `5.in` | 304 / 47 ms | 272 / 47 ms | 272 / 50 ms | 272 / 48 ms | **272 / 49 ms** |
| `6.in` | 37,793 / 55 ms | 37,635 / 59 ms | 38,016 / 189 ms | 37,129 / 84 ms | **37,129 / 83 ms** |
| `7.in` | 313,835 / 102 ms | 312,721 / 117 ms | 396,428 / 2,849 ms | 307,876 / 421 ms | **307,876 / 280 ms** |
| `8.in` | 693 / 50 ms | 640 / 48 ms | 660 / 52 ms | 628 / 49 ms | **628 / 50 ms** |

## 7. Public Benchmark Results

Measured using `java Benchmark` (clean `java Main` subprocesses validated by `Validator.java` on OpenJDK `25.0.4.1 LTS`, default heap):

| Test | Dimensions | Parent | Cells | Correct? | Regions | Ratio (`regions/cells`) | Runtime (ms) |
| :--- | :--- | :--- | ---: | :---: | ---: | ---: | ---: |
| `0.in` *(example)* | 4×4 | 4×4 | 16 | PASS | 4 | 0.250000 | 48.6 |
| `1.in` | 4×4 | 4×4 | 16 | PASS | 9 | 0.562500 | 44.7 |
| `2.in` | 24×16 | 8×8 | 384 | PASS | 18 | 0.046875 | 43.8 |
| `3.in` | 32×16 | 16×16 | 512 | PASS | 18 | 0.035156 | 43.6 |
| `4.in` | 64×48 | 16×16 | 3,072 | PASS | 294 | 0.095703 | 44.6 |
| `5.in` | 64×64 | 16×16 | 4,096 | PASS | 272 | 0.066406 | 53.8 |
| `6.in` | 512×512 | 16×16 | 262,144 | PASS | 37,129 | 0.141636 | 86.0 |
| `7.in` | 2048×2048 | 32×32 | 4,194,304 | PASS | 307,876 | 0.073403 | 290.1 |
| `8.in` | 120×72 | 24×9 | 8,640 | PASS | 628 | 0.072685 | 49.2 |

### Comparison with `BaselineBasicCompression`

| Dataset | `BaselineBasicCompression` | Our `Main` (`CHORD_MIS_BEST`) | Difference |
| :--- | ---: | ---: | :--- |
| `1.in` | 11 | **9** | **-2** (`18.2%` fewer) |
| `3.in` | 20 | **18** | **-2** (`10.0%` fewer) |
| `4.in` | 294 | **294** | **0** (tie) |

**Explanation of concrete region differences (`1.in` and `3.in`)**:
- On **`1.in`** (`4×4`, single parent), the grid from `y = 0` to `y = 3` is `BBAB`, `AAAA`, `BABB`, `AAAB`. Our algorithm emits the following **9** rectangles:
  `0,0,2,1,land`, `2,0,1,1,sea`, `3,0,1,1,land`, `0,1,4,1,sea`, `0,2,1,1,land`, `1,2,1,1,sea`, `2,2,1,1,land`, `3,2,1,2,land`, `0,3,3,1,sea`.
  In particular, merging the bottom-most full-width sea strip `0,1,4,1,sea`, the top-left strip `0,3,3,1,sea`, and the two vertically adjacent `land` cells at `x=3, y=2..3` into `3,2,1,2,land` brings the partition down to 9 regions (versus 11 for `BaselineBasicCompression`).
- On **`3.in`** (`32×16`, two `16×16` parents), `ROW_RLE` produces **20** rectangles (matching `BaselineBasicCompression`), whereas `CHORD_MIS_BEST` produces **18** rectangles. In the right parent (`x = 16..31`, `y = 0..15`), row-wise sweeping cuts horizontally at `y = 4`, `y = 8`, and `y = 12` because neighboring `land`/`sea` blocks change width at those rows, splitting the continuous vertical `sea` strip at `x = 20..23` into multiple pieces (`20,0,4,4,sea`, `20,4,12,4,sea`, `16,8,8,4,sea`, `20,12,4,4,sea`). By selecting vertical cogrid cuts along `x = 20`, `x = 24`, and `x = 28`, `CHORD_MIS_BEST` emits the full-height column `20,0,4,16,sea` along with `28,0,4,12,sea` and `24,8,4,8,land`, reducing the right parent from 11 rectangles (`ROW_RLE`) to 9 (`18` total).
- On **`4.in`** (`64×48`, twelve `16×16` parents), both algorithms tie at **294** regions because the non-trivial parents are composed of thin 1-cell stripes and 5×5 `E` blocks containing isolated 1×1 `F` holes (`EEFEE`), where each hole's 4 concave corners force 4 cuts around the hole regardless of cut orientation.

## 8. Compression vs Speed Trade-off

- **Fast-path savings**: Uniform parent detection skips graph construction completely on `185 / 1,024` parents in `6.in` and `613 / 4,096` parents in `7.in`, emitting one rectangle in a single scan.
- **Chord MIS vs Greedy vs RLE**: `DUAL_RLE` is fastest on `7.in` (`117 ms`), while `GREEDY` is both slowest (`2,849 ms`) and worst in compression (`396,428` regions). `CHORD_MIS_BEST` achieves the lowest region counts (`37,129` on `6.in`, `307,876` on `7.in`, `628` on `8.in`) in `290.1 ms` on the full 4.19M-cell `7.in` dataset—only `~173 ms` slower than `DUAL_RLE` and over $17\times$ faster than the `5,000 ms` limit.
- **Worst-case stress verification (`java Benchmark --stress`)**: Even on synthetic 4,194,304-cell worst cases (`4096x1024` random 2-label noise: `738.5 ms`, `4096x1024` random 6-label noise: `585.3 ms`, `2048x2048` random 2-label noise: `718.0 ms`, `2048x2048` checkerboard producing `4,194,304` rectangles: `273.8 ms`, `2048x2048` giant parent: `277.2 ms`), every map finishes in under `0.74 s`, aided by the `65,536`-cell parent threshold and `2.8 s` wall-clock fallback to `DUAL_RLE`.

## 9. AI Usage and Verification

- **AI Assistance**: Antigravity (AI coding assistant) was used to design the cogrid-chord MIS + König dual implementation in `Main.java`, the byte-buffered I/O layer, the standalone `Validator.java`, the `Benchmark.java` comparison/stress harness, and the structure of `analysis.md` / `README.md`.
- **Verification Process**:
  1. **Manual small-case audit**: Inspected `tests/0.in`, `tests/0.out`, and `tests/1.in`–`tests/8.in` directly to verify bottom-left origin, `y`-row ordering (`y = 0` first), CRLF handling, and parent divisibility. Hand-checked `Main`'s output on `0.in` (4 regions) and `1.in` (9 regions) cell-by-cell.
  2. **Standalone validator check**: Verified `Validator.java` against the supplied `tests/0.in` and `tests/0.out` (`PASS | regions=4 | cells=16 | ratio=0.250000`) and against every output produced by `java Main < ../tests/N.in` for `N = 0..8`.
  3. **Ablation and stress testing**: Ran `java Benchmark --compare` across all 5 algorithmic variants and `java Benchmark --stress` across 12 synthetic stress and edge-case maps (`1x1`, `1x4096`, `4096x1`, `4096x1024` noise, `2048x2048` checkerboard, giant parents, `1x1`/`2x2` parents, LF-only without trailing newline, trailing spaces, and unusual label characters); all passed `Validator` well under the 5-second budget.
  4. **Submission check**: Verified clean compilation via `javac *.java` from `solution/`, standalone `java Main < ../tests/N.in` execution, and combined Java source size (`75,852` bytes, `7.23%` of the 1 MiB limit).

## 10. Conclusion

Combining parent-level fast paths, Ferrari–Sankar–Sklansky cogrid-chord Maximum Independent Set partitioning (`Hopcroft–Karp` + `König`), dual unresolved-ray orientation selection, and fast byte-level I/O delivers both strong compression and high throughput. On the public suite, `CHORD_MIS_BEST` passes all tests (`0.in`–`8.in`), beats `BaselineBasicCompression` on `1.in` (`9` vs `11`) and `3.in` (`18` vs `20`), ties on `4.in` (`294`), improves over `ROW_RLE` and `DUAL_RLE` on `5.in`–`8.in`, and completes 4,194,304-cell maps in `0.28–0.74 s`—well within the 5-second runtime and 1 MiB source-size limits.
