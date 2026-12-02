# Spatial Block Compression (CSE201)

## Group Members

| No. | Full Name | Student ID | Contribution |
| --- | --- | --- | --- |
| 1 | `[TODO: Member 1 Name]` | `[TODO: ID]` | `[TODO: Role / Contribution]` |
| 2 | `[TODO: Member 2 Name]` | `[TODO: ID]` | `[TODO: Role / Contribution]` |
| 3 | `[TODO: Member 3 Name]` | `[TODO: ID]` | `[TODO: Role / Contribution]` |

**Test Machine Specs (for benchmark reproduction):** `[TODO: e.g., CPU, RAM, OS, JDK version]`

## Files in `solution/`

- `Main.java` — Standalone 2D spatial block compressor (`stdin` -> `stdout`).
- `Validator.java` — Independent partition validator (`java Validator <input> <output>`).
- `Benchmark.java` — Automated subprocess test runner, validator, and Markdown reporter.
- `analysis.md` — Algorithm analysis, complexity proofs, experiments, and benchmark results.
- `README.md` — Build, usage instructions, and project overview.

## Build Instructions

From the `solution/` directory (requires standard JDK, no external libraries):

```bash
javac *.java
```

## Run Commands

### 1. Run Compressor (`Main`)
Reads a single 2D map from standard input (`stdin`) and writes region records to standard output (`stdout`).

- **Linux / macOS / Git Bash:**
  ```bash
  java Main < ../tests/0.in > 0.out
  ```
- **Windows PowerShell:**
  ```powershell
  Get-Content -Raw ..\tests\0.in | java Main > 0.out
  ```
  *(Or using `cmd /c "java Main < ..\tests\0.in > 0.out"`, which preserves raw CRLF/bytes directly.)*

### 2. Run Validator (`Validator`)
Checks formatting, positive dimensions, map bounds, parent-block boundaries, zero overlaps, zero gaps, and exact label reconstruction:

```bash
java Validator ../tests/0.in ../tests/0.out
```

Expected output on success (exit code `0`):
```text
VALID regions=4 cells=16 ratio=0.250000
```
On failure, prints `INVALID: <reason>` and exits with code `1`.

### 3. Run Benchmark (`Benchmark`)
Runs `java -cp . Main` as a separate JVM process for every `*.in` file in a directory, validates every output, and prints a Markdown summary table:

```bash
java Benchmark ../tests out
```

*(Note: remove temporary `out/` and `*.class` artifacts if packaging a clean source submission, or keep only required files per course submission rules.)*

## Coordinate & Y-Axis Convention Note

Confirmed directly against `tests/0.in` and `tests/0.out`:
- Coordinates `(x, y)` are zero-based integers (`0 <= x < x_count`, `0 <= y < y_count`).
- The **first grid text row** in the input file corresponds to **`y = 0`**, the second row to `y = 1`, and the `k`-th grid row to `y = k - 1`.
- Each output line `x,y,width,height,label` covers `x .. x + width - 1` horizontally and `y .. y + height - 1` vertically, using the mapped label name (e.g., `sea`, not `A`).
