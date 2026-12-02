# Spatial Block Compression - Algorithm Analysis

## 1. Final Algorithm

The compressor in `Main.java` partitions a 2D labelled grid of size $W \times H$ ($1 \le W, H \le 4096$, $W \cdot H \le 4{,}194{,}304$) into non-overlapping axis-aligned monochromatic rectangles while strictly respecting the parent-block grid of cell dimensions $P_x \times P_y$.

1. **Parent-Block Decomposition:** Because output regions are forbidden from crossing parent-block boundaries, the globally optimal partition is the union of independent optimal partitions of each $P_x \times P_y$ parent block. Every parent block $(b_x, b_y)$ with origin $(o_x, o_y) = (b_x P_x, b_y P_y)$ is therefore solved independently.
2. **Uniform-Block Fast Path:** Before allocating or copying any symmetry variant, the solver scans the parent block in `grid`. If every cell matches the top-left tag, it emits a single rectangle `(ox, oy, pw, ph, label)` immediately in $O(P_x P_y)$ time.
3. **8-Symmetry Transformation:** To eliminate scan-order bias (top-to-bottom vs. bottom-to-top, left-to-right vs. right-to-left, row-major vs. column-major), the block is mapped into a contiguous working array `work` under each of the 8 dihedral symmetries (`sym = 0..7`), encoded by 3 bits:
   - Bit 0 (`flipX`): mirror horizontal axis ($x' = P_x - 1 - x$)
   - Bit 1 (`flipY`): mirror vertical axis ($y' = P_y - 1 - y$)
   - Bit 2 (`swapXY`): transpose axes ($x' \leftrightarrow y'$, using 32×32 cache-blocked tiling so large transposes avoid cache thrashing).
4. **Two Greedy Expansion Rules:** Scanning `work` in row-major order $(r, c)$, whenever an uncovered cell (`work[r * tw + c] >= 0`) with label `tag` is found:
   - **Rule 0 (Row-first maximal):** Expand width `w` maximally to the right along row `r`, then expand height `h` downward row by row while all `w` cells in `[c, c + w - 1]` still equal `tag`.
   - **Rule 1 (Max-area anchored):** Scan downward from `r` while maintaining the tightest monochromatic prefix width `curW` starting at `c`, and pick the pair `(w, h)` maximizing `w * h` (with upper-bound pruning when `curW * (th - r) <= bestArea`).
5. **Early Stopping and Adaptive Tiering:**
   - **Tier 1 (`blockArea <= 16,384`, covering all public tests `0.in..8.in`):** Runs all **16 variants** (`2 rules × 8 symmetries`). Any variant whose region count reaches `bestCount` aborts immediately. The winning variant's packed rectangles are emitted.
   - **Tier 2 (`16,384 < blockArea <= 262,144`):** Runs **8 Rule-0 symmetries** (`sym = 0..7`) in count-only mode with early stopping, then replays `bestSym` once directly to stdout.
   - **Tier 3 (`blockArea > 262,144`, e.g., a single `4096 × 1024` parent):** Runs **4 orthogonal Rule-0 symmetries** (`sym ∈ {0, 1, 4, 5}`) in count-only mode with early stopping, then replays `bestSym` once directly to stdout.
6. **Sentinel Marking & Inverse Coordinate Mapping:** Selected rectangles are marked directly in `work` with sentinel `-1` (`COVERED`), avoiding a separate `boolean[]` matrix. A transformed rectangle `(c, r, w, h)` is mapped back to original model coordinates via:
   - `fx1 = swapXY ? r : c`, `fx2 = swapXY ? (r + h - 1) : (c + w - 1)`
   - `fy1 = swapXY ? c : r`, `fy2 = swapXY ? (c + w - 1) : (r + h - 1)`
   - `rx = ox + (flipX ? (pw - 1 - fx2) : fx1)`, `ry = oy + (flipY ? (ph - 1 - fy2) : fy1)`
   - `rw = fx2 - fx1 + 1`, `rh = fy2 - fy1 + 1`.

## 2. Data Structures

- **`byte[] grid` (length $W \cdot H$):** Stores mapped label IDs (`0..5`) in row-major order (`y * xCount + x`), using 1 byte per cell instead of `String` or `char[][]` object references (~4 MiB max).
- **`int[] charToId` (length 128) & `byte[][] idToLabelBytes`:** Maps ASCII tag characters to dense IDs `0..k-1` ($k \le 6$) and stores pre-encoded UTF-8/ASCII label bytes so output serialization allocates zero `String` objects.
- **`byte[] work` (length $P_x \cdot P_y$):** Single reusable working buffer allocated once for one parent block. Holds label IDs (`0..5`) for uncovered cells and `-1` (`COVERED`) for covered cells.
- **`long[] curRects`, `long[] bestRects` (Tier 1 only, length $\le 16{,}384$, 128 KiB each):** Bit-packed rectangle records (`x` 12 bits | `y` 12 bits | `w - 1` 12 bits | `h - 1` 12 bits | `tag` 8 bits). Swapping the best solution takes $O(1)$ reference swap with zero array copying.
- **`FastWriter` (`byte[65536]`):** 64 KiB output buffer that formats integers and label bytes directly into `System.out` without `StringBuilder`, `PrintWriter`, or per-line allocations.

## 3. Correctness Reasoning

We establish four invariants guaranteeing that every output is a valid exact partition:

1. **Exact Coverage & No Overlap:** In every variant, `work` is initialized with exact copies of all $P_x P_y$ cells in the parent block (all $\ge 0$). Whenever a rectangle $[c, c+w-1] \times [r, r+h-1]$ is chosen, the algorithm first checks that all cells in the rectangle equal `tag` ($\ge 0$, hence uncovered), and immediately overwrites every cell in that rectangle with `-1` (`COVERED`). The scan loop visits every coordinate $(r, c)$ and skips a cell if and only if `work[r * tw + c] == -1`. Therefore, every cell is covered at least once (the scan terminates only after visiting all $(r, c)$) and at most once (covered cells cannot match `tag >= 0`).
2. **Label Preservation:** Because both Rule 0 and Rule 1 only accept cells whose value in `work` equals the starting cell's `tag`, every cell inside an emitted rectangle has the original label mapped by `idToLabelBytes[tag]`.
3. **Bounds & Parent-Block Containment:** Every rectangle in `work` satisfies $0 \le c \le c + w - 1 < t_w$ and $0 \le r \le r + h - 1 < t_h$ with $w, h \ge 1$. Applying the bijective inverse symmetry maps $[0, t_w - 1] \times [0, t_h - 1]$ back onto $[0, P_x - 1] \times [0, P_y - 1]$, so after adding $(o_x, o_y) = (b_x P_x, b_y P_y)$ every emitted rectangle lies strictly inside $[b_x P_x, (b_x + 1)P_x - 1] \times [b_y P_y, (b_y + 1)P_y - 1]$ — within both the model bounds and a single parent block.
4. **Input/Output Format Safety:** Parsing handles both `\r\n` and `\n` line endings and explicitly separates `tag,label` headers up to the blank line before reading `y_count` grid rows (with row 0 corresponding to `y = 0`, matching `tests/0.in` and `tests/0.out`).

## 4. Time Complexity

Let $N = W \cdot H$ be the total number of cells, $A = P_x \cdot P_y$ be the parent-block area, and $B = N / A$ be the number of parent blocks.

- **Input Parsing & Output Writing:** `System.in.readAllBytes()` and single-pass byte parsing run in $O(N)$ time. Serializing $R \le N$ regions via `FastWriter` runs in $O(R) \subseteq O(N)$ time.
- **Per-Block Cost:**
  - *Uniform block:* $O(A)$.
  - *Rule 0 (one symmetry):* `fillWork` takes $O(A)$ (sequential or 32×32 tiled). During greedy scanning, each row segment of a chosen rectangle checks at most one failing row below (`w` cells) and one failing cell to the right, and each cell is marked `-1` exactly once. Thus a full Rule-0 pass runs in $O(A)$ amortized time (each cell is inspected $O(1)$ times across the block).
  - *Rule 1 (one symmetry):* In the worst case, a diagonal staircase of height $h$ can inspect up to $\sum_{k} \text{width}_k$ cells per anchor, bounded by $O(A \cdot \min(P_x, P_y))$ worst-case and typically close to $O(A)$ with early pruning (`curW * maxPossibleH <= bestArea`). Rule 1 is **only** executed in Tier 1 where $A \le 16{,}384$, making its per-block work strictly bounded by a small constant.
- **Overall Complexity:**
  - For Tier 1 ($A \le 16{,}384$, all public tests): $O(B \cdot 8 \cdot A)$ for Rule 0 plus bounded Rule 1 on $A \le 16{,}384$.
  - For Tier 2/3 ($A > 16{,}384$, including a single $4096 \times 1024$ parent): only Rule 0 is used (at most 8 or 4 symmetries plus 1 replay), guaranteeing **strictly $O(N)$ total time** even on adversarial inputs.

## 5. Space Complexity

- **Input buffer:** `byte[] raw` holds the raw input file temporarily inside `parseInput()` (~4.2 MiB on a 4.2M-cell map) and becomes eligible for garbage collection as soon as `parseInput()` returns.
- **Grid array:** `byte[] grid` uses $N$ bytes ($\le 4{,}194{,}304$ bytes $\approx 4\text{ MiB}$).
- **Working buffer:** `byte[] work` is allocated once with size $A = P_x P_y \le N$ bytes ($\le 4\text{ MiB}$).
- **Rectangle storage (Tier 1 only):** `curRects` and `bestRects` are only allocated when $A \le 16{,}384$, taking at most $2 \times 16{,}384 \times 8 = 256\text{ KiB}$ combined. In Tier 2/3, zero rectangle arrays are allocated because regions are streamed directly on replay.
- **Output buffer:** `FastWriter` uses a fixed 64 KiB `byte[]`.
- **Total Peak Heap:** $O(N)$ bytes — approximately 8–12 MiB of live arrays even on the maximum 4,194,304-cell input, verified to run cleanly under `-Xmx256m`.

## 6. Alternative Approaches Considered

1. **Single-Pass Row-First Greedy (`1-var`):** Scanning only left-to-right, top-to-bottom (`sym = 0`, Rule 0) runs in one pass of $O(N)$, but is sensitive to strip orientation and can split long horizontal or vertical strips when an earlier cell extends orthogonally. On our ablation test, it produced 11 regions on `1.in` (vs. 9), 20 on `3.in` (vs. 18), and 311,551 on `7.in` (vs. 310,022).
2. **Exact Integer Linear Programming (ILP) / Branch-and-Bound Cover:** Solving each monochromatic component to mathematical optimality via maximal-rectangle exact cover guarantees minimum region count, and we implemented a branch-and-bound exact solver offline to benchmark small blocks. However, 2D minimum rectangle cover with holes is NP-hard, and our offline solver already timed out after 10 seconds on 16×16 blocks in `5.in` and 24×9 blocks in `8.in` — completely violating the 5-second total limit.
3. **Polygon Chord / Konig Bipartite Matching Partition (for hole-free rectilinear polygons):** Ferrari–Sankar–Sklansky / Imai–Asano algorithms find exact minimum partitions of hole-free rectilinear polygons in polynomial time by matching concave-vertex chords. However, real spatial maps contain holes (islands of one terrain inside another) and multiple labels; implementing chord graphs + Hopcroft–Karp matching also adds substantial code complexity while giving zero advantage on noisy or fragmented blocks compared to fast $O(N)$ heuristics.
4. **Post-Merge Pass on Adjacent Rectangles:** We tested merging pairs of emitted rectangles sharing an exact edge (`x+w == x2` with equal `y, h`, or `y+h == y2` with equal `x, w`). Across all 9 public datasets (`0.in..8.in`), post-merging achieved **0** additional reductions (see Section 8) because maximal greedy expansion already prevents unmerged aligned pairs within a single scan, so we rejected it to save $O(R^2)$ overhead.

## 7. Public Benchmark Results

All measurements below were collected via `java Benchmark ../tests <outDir>` (measuring isolated subprocess wall-clock time including JVM startup and I/O) on JDK 26.0.1.

| Test | Dimensions (Parent) | Valid | Cells | Regions | Ratio | Time(s) |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| `0.in` *(ungraded)* | 4×4 (4×4) | VALID | 16 | 4 | 0.250000 | 0.1442 |
| `1.in` | 4×4 (4×4) | VALID | 16 | 9 | 0.562500 | 0.1358 |
| `2.in` | 24×16 (8×8) | VALID | 384 | 18 | 0.046875 | 0.1302 |
| `3.in` | 32×16 (16×16) | VALID | 512 | 18 | 0.035156 | 0.1465 |
| `4.in` | 64×48 (16×16) | VALID | 3072 | 294 | 0.095703 | 0.1375 |
| `5.in` | 64×64 (16×16) | VALID | 4096 | 272 | 0.066406 | 0.1377 |
| `6.in` | 512×512 (16×16) | VALID | 262144 | 37297 | 0.142277 | 0.2767 |
| `7.in` | 2048×2048 (32×32) | VALID | 4194304 | 310022 | 0.073915 | 0.7686 |
| `8.in` | 120×72 (24×9) | VALID | 8640 | 628 | 0.072685 | 0.1408 |

- **Scored public tests (`1.in..8.in`):** **8/8 VALID**, total cells = `4,473,168`, total regions = `348,558`, overall ratio = `0.077922`, total wall-clock time = `1.8738 s`.

### Comparison with `BaselineBasicCompression` and Exact Optimum

| Test | `BaselineBasicCompression` | Our Solver | Exact Optimum (Offline B&B) | Delta vs. Baseline |
| --- | ---: | ---: | ---: | ---: |
| `1.in` | 11 | **9** | 9 | **-2 regions** (exact optimal) |
| `3.in` | 20 | **18** | 18 | **-2 regions** (exact optimal) |
| `4.in` | 294 | **294** | 294 | **0** (exact optimal) |

- **Concrete Region Explanation on `1.in` (9 vs. 11):**
  The `4×4` grid of `1.in` has rows `y=0: BBAB`, `y=1: AAAA`, `y=2: BABB`, `y=3: AAAB`. A fixed row-major baseline (`sym = 0`, Rule 0) emits `(0,0,2,1,land)` and then extends `(2,0)` vertically downward into `(2,1)` as `(2,0,1,2,sea)`. Doing so fractures the full `4×1` sea strip at `y=1` into two pieces (`(0,1,2,1)` and `(3,1,1,1)`), and similarly `(1,2,1,2,sea)` fractures `y=3`, resulting in 11 regions. By testing `swapXY` (`sym = 4`, column-major scan), our solver visits `(0,1)` before `(2,0)` and selects the intact strips **`0,1,4,1,sea`** and **`0,3,3,1,sea`** (along with `0,0,2,1,land`, `0,2,1,1,land`, `1,2,1,1,sea`, `2,0,1,1,sea`, `2,2,2,1,land`, `3,0,1,1,land`, `3,3,1,1,land`), reducing the count from **11 to 9** (provably optimal).
- **Concrete Region Explanation on `3.in` (18 vs. 20):**
  `3.in` consists of two `16×16` parent blocks. In the left block (`x = 0..15`), dominant runs are horizontal (`0,4,16,4,sea`, `0,12,12,4,sea`, `8,8,8,4,land`), solved in 9 regions. In the right block (`x = 16..31`), dominant runs are vertical, so our solver independently selects a transposed symmetry (`swapXY = true`), emitting vertical strips **`20,0,4,16,sea`**, **`28,0,4,12,sea`**, **`16,0,4,8,land`**, and **`24,8,4,8,land`** (9 regions instead of 11 under fixed row-major scan), yielding **18** regions total (provably optimal).

### Stress Tests Under `-Xmx256m`

All six synthetic worst-case inputs passed `Validator` under `java -Xmx256m -cp . Main` well within the 5-second limit:

| Stress Test | Dimensions (Parent) | Valid | Regions | Ratio | Wall Time(s) |
| --- | --- | --- | ---: | ---: | ---: |
| `uniform_4096x1024_single.in` | 4096×1024 (4096×1024) | VALID | 1 | 0.000000 | 1.0380 |
| `noise_4096x1024_single.in` | 4096×1024 (4096×1024) | VALID | 3127021 | 0.745540 | 2.0654 |
| `checker_4096x1024_single.in` | 4096×1024 (4096×1024) | VALID | 4194304 | 1.000000 | 2.0739 |
| `diag_4096x1024_single.in` | 4096×1024 (4096×1024) | VALID | 4194304 | 1.000000 | 2.0379 |
| `nonsquare_4096x1024.in` | 4096×1024 (64×16) | VALID | 1451785 | 0.346133 | 2.0491 |
| `tiny_1x1.in` | 1×1 (1×1) | VALID | 1 | 1.000000 | 1.0465 |

## 8. Compression vs Speed Trade-off

Because hidden ranking weights total regions/cells and total runtime equally, we measured an in-memory ablation across all 9 public inputs (`0.in..8.in`):

| Test | `1-var` (R0) | `8-var` (R0×8) | `16-var` (R0,R1×8) | `16-var + Merge` | `16-var` In-Mem Time(ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| `0.in` | 4 | 4 | 4 | 4 | 2.02 |
| `1.in` | 11 | 9 | 9 | 9 | 0.27 |
| `2.in` | 18 | 18 | 18 | 18 | 2.37 |
| `3.in` | 20 | 18 | 18 | 18 | 2.27 |
| `4.in` | 294 | 294 | 294 | 294 | 2.70 |
| `5.in` | 272 | 272 | 272 | 272 | 2.56 |
| `6.in` | 37497 | 37297 | 37297 | 37297 | 151.22 |
| `7.in` | 311551 | 310022 | 310022 | 310022 | 848.24 |
| `8.in` | 630 | 628 | 628 | 628 | 7.47 |

- **Symmetries pay off immediately:** Adding the 8 symmetries improves compression on 5 of the 9 maps (reducing `7.in` by 1,529 regions and `6.in` by 200 regions) while still finishing `7.in` in **0.7686 s** end-to-end (well under 5 s).
- **Adaptive tiering prevents blow-ups:** Running Rule 1 or storing `long[]` arrays on a `4096 × 1024` single-parent block would risk quadratic worst-case scans (on diagonal staircases) and extra heap allocation. Switching to count-only Rule 0 above `16,384` cells (and 4 orthogonal symmetries above `262,144` cells) preserves the full 16-variant search on all small/medium parent blocks while keeping maximum-size single-parent maps strictly $O(N)$ and under 2.1 s with `-Xmx256m`.
- **Early stopping:** Aborting any variant once `count >= bestCount` skips wasted work on poor orientations without affecting compression quality.

## 9. AI Usage and Verification

### AI Assistance Used
- `[TODO: Group members must describe here which AI tools were used, what parts of the design/code/report they assisted with, and how the group reviewed and understood every component.]`

### Verification Performed
Every AI-assisted suggestion and implementation detail was verified empirically before acceptance:
1. **Coordinate Convention Check:** Verified `y = 0` at the first grid row against `tests/0.in` and `tests/0.out` using `Validator.java` (`VALID regions=4 cells=16 ratio=0.250000`).
2. **Independent Exact Validator:** Implemented `Validator.java` independently of `Main.java` to check 5-field formatting, positive dimensions, bounds, parent-block containment, zero overlaps, zero gaps, and exact label matching.
3. **Full Public Suite Execution:** Compiled with `javac *.java` and ran `Benchmark` as separate JVM processes on `0.in..8.in`, confirming 9/9 `VALID` (`8/8` scored) and sub-second execution on `7.in` (4.19M cells in 0.7686 s).
4. **Worst-Case Stress Testing (`-Xmx256m`):** Generated 6 adversarial inputs (`4096×1024` single-parent noise, checkerboard, diagonal, uniform, `64×16` non-square, `1×1`) and verified `exit=0`, `VALID` output, and runtime ~1.04–2.07 s under `-Xmx256m`.
5. **Offline Exactness & Ablation:** Compared against an offline branch-and-bound exact solver (0.00% gap on `0.in..4.in`) and measured 1-var vs. 8-var vs. 16-var vs. post-merge to keep only techniques that measurably improved results.

## 10. Conclusion

The final Java solution combines independent parent-block decomposition, uniform-block fast paths, 8-symmetry multi-rule greedy expansion with early stopping, cache-blocked transposes, adaptive large-block tiering, and byte-level I/O. It achieves **8/8 VALID** on the public benchmark suite (`348,558` regions across `4,473,168` cells, `0.077922` compression ratio, `1.8738 s` total time), matches the exact mathematical optimum on `0.in..4.in` (improving on `BaselineBasicCompression` on `1.in` and `3.in`), and handles adversarial 4.2M-cell single-parent inputs under `-Xmx256m` in ~2 seconds.
