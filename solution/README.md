# Spatial Block Compression (CSE201)

## Group Members
- `<FILL IN MEMBER NAMES>`

## Repository / Directory Layout
- `Main.java` — Spatial block compressor (reads one 2D map from `stdin`, writes `x,y,width,height,label` records to `stdout`).
- `Validator.java` — Standalone exact-cover, bounds, parent-containment, and label-preservation checker.
- `Benchmark.java` — Automated test runner (`0.in`–`8.in`), ablation comparator (`--compare`), and synthetic 4M-cell / edge-case stress suite (`--stress`).
- `analysis.md` — Algorithm design, complexity proofs, experimental comparisons, and benchmark report.
- `README.md` — Build, run, and verification instructions.

## Requirements & Configuration
- **Java**: Standard JDK 11+ (tested on OpenJDK Temurin `25.0.4.1 LTS`, default JVM heap settings).
- **Dependencies**: Java standard library only; no external packages and no `package` declarations.
- **Limits**: Compiles from `solution/` via `javac *.java` and executes via `java Main` within the 5-second per-map limit and 1 MiB source-size limit (`75,852` bytes combined across all `.java` files).

## Build
Run from inside the `solution/` directory:
```bash
javac *.java
```

## Run Compressor
Reads one map from standard input and writes compressed rectangles to standard output:
```bash
java Main < ../tests/0.in
```
To save output to a file:
```bash
java Main < ../tests/7.in > out_7.txt
```
Optional ablation mode flag (defaults to `CHORD_MIS_BEST` when omitted):
```bash
java Main --algo=ROW_RLE < ../tests/3.in
java Main --algo=DUAL_RLE < ../tests/3.in
java Main --algo=GREEDY < ../tests/3.in
java Main --algo=CHORD_MIS < ../tests/3.in
java Main --algo=CHORD_MIS_BEST < ../tests/3.in
```

## Run Validator
Checks exact cell coverage, zero overlap, label preservation, map bounds, and parent-region containment:
```bash
java Validator ../tests/0.in ../tests/0.out
```
Or validate compressor output directly:
```bash
java Main < ../tests/4.in > out_4.txt
java Validator ../tests/4.in out_4.txt
```

## Run Benchmark & Stress Suite
Run the full public suite (`0.in`–`8.in`) using clean `java Main` subprocesses + `Validator`:
```bash
java Benchmark
```
Compare all five algorithmic variants (`ROW_RLE`, `DUAL_RLE`, `GREEDY`, `CHORD_MIS`, `CHORD_MIS_BEST`):
```bash
java Benchmark --compare
```
Generate and validate synthetic 4,194,304-cell worst-case and edge-case maps (`1x1`, `1x4096`, `4096x1`, checkerboards, random noise, giant/tiny parents, CRLF/LF without trailing newline, unusual label characters):
```bash
java Benchmark --stress
```
