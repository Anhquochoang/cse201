import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.Random;

/**
 * Benchmark, ablation-comparison, and stress-test runner for Main and Validator.
 *
 * Modes:
 *   java Benchmark            -> runs clean "java Main" subprocess on 0.in..8.in
 *   java Benchmark --compare  -> compares ROW_RLE, DUAL_RLE, GREEDY, CHORD_MIS, CHORD_MIS_BEST
 *   java Benchmark --stress   -> generates and validates 4M-cell worst cases & edge cases
 */
public class Benchmark {

    private static final String[] ALGOS = {
        "ROW_RLE", "DUAL_RLE", "GREEDY", "CHORD_MIS", "CHORD_MIS_BEST"
    };

    private static final class RunResult {
        final boolean passed;
        final long regions;
        final long cells;
        final double ratio;
        final double runtimeMs;
        final String detail;

        RunResult(boolean passed, long regions, long cells, double ratio, double runtimeMs, String detail) {
            this.passed = passed;
            this.regions = regions;
            this.cells = cells;
            this.ratio = ratio;
            this.runtimeMs = runtimeMs;
            this.detail = detail;
        }
    }

    private static String javaCmd() {
        String home = System.getProperty("java.home");
        if (home != null && !home.isEmpty()) {
            Path bin = Paths.get(home, "bin", "java");
            Path binExe = Paths.get(home, "bin", "java.exe");
            if (Files.isRegularFile(binExe)) {
                return binExe.toString();
            }
            if (Files.isRegularFile(bin)) {
                return bin.toString();
            }
        }
        return "java";
    }

    private static RunResult runSubprocess(Path inputPath, String algoFlag) throws Exception {
        Path outFile = Files.createTempFile("cse201_bench_", ".out");
        try {
            String javaExe = javaCmd();
            ProcessBuilder pb = (algoFlag == null)
                    ? new ProcessBuilder(javaExe, "Main")
                    : new ProcessBuilder(javaExe, "Main", "--algo=" + algoFlag);
            pb.redirectInput(inputPath.toFile());
            pb.redirectOutput(outFile.toFile());
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);

            long t0 = System.nanoTime();
            Process proc = pb.start();
            int exit = proc.waitFor();
            long t1 = System.nanoTime();
            double ms = (t1 - t0) / 1_000_000.0;

            if (exit != 0) {
                return new RunResult(false, 0, 0, 0.0, ms, "Main exited with code " + exit);
            }
            Validator.Result vr = Validator.validate(inputPath, outFile);
            return new RunResult(vr.passed, vr.regions, vr.cells, vr.ratio, ms, vr.failureDetail);
        } finally {
            Files.deleteIfExists(outFile);
        }
    }

    private static Path resolveTestsDir() {
        Path rel = Paths.get("..", "tests");
        if (Files.isDirectory(rel)) {
            return rel;
        }
        Path cur = Paths.get("tests");
        if (Files.isDirectory(cur)) {
            return cur;
        }
        throw new IllegalStateException("Cannot find tests/ directory from current working directory");
    }

    private static void runDefaultSuite(Path testsDir) throws Exception {
        System.out.printf("%-8s | %-8s | %10s | %10s | %10s%n",
                "test", "correct?", "regions", "ratio", "runtime ms");
        System.out.println("---------+----------+------------+------------+-----------");
        boolean allPass = true;
        for (int i = 0; i <= 8; i++) {
            String name = i + ".in";
            Path inFile = testsDir.resolve(name);
            RunResult r = runSubprocess(inFile, null);
            if (!r.passed) {
                allPass = false;
            }
            System.out.printf(Locale.ROOT, "%-8s | %-8s | %10d | %10.6f | %10.1f%n",
                    name, r.passed ? "PASS" : "FAIL", r.regions, r.ratio, r.runtimeMs);
            if (!r.passed) {
                System.out.println("  ERROR: " + r.detail);
            }
        }
        if (!allPass) {
            System.exit(1);
        }
    }

    private static void runCompareSuite(Path testsDir) throws Exception {
        System.out.printf("%-6s |", "test");
        for (String a : ALGOS) {
            System.out.printf(" %-18s |", a + " (reg/ms)");
        }
        System.out.println();
        System.out.println("-------+--------------------+--------------------+--------------------+--------------------+--------------------");
        for (int i = 0; i <= 8; i++) {
            String name = i + ".in";
            Path inFile = testsDir.resolve(name);
            System.out.printf("%-6s |", name);
            for (String a : ALGOS) {
                RunResult r = runSubprocess(inFile, a);
                String status = r.passed ? String.format(Locale.ROOT, "%7d / %5.0fms", r.regions, r.runtimeMs)
                        : "FAIL";
                System.out.printf(" %-18s |", status);
            }
            System.out.println();
        }
    }

    private static void writeGeneratedMap(Path path, int xc, int yc, int px, int py,
            String[] tags, String[] labels, byte[] cellTagBytes,
            boolean crlf, boolean trailingSpaces, boolean finalNewline) throws IOException {
        String nl = crlf ? "\r\n" : "\n";
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(path), 1 << 20)) {
            StringBuilder hdr = new StringBuilder();
            hdr.append(xc).append(',').append(yc).append(",1,")
               .append(px).append(',').append(py).append(",1").append(nl);
            for (int i = 0; i < tags.length; i++) {
                hdr.append(tags[i]).append(',').append(labels[i]).append(nl);
            }
            hdr.append(nl);
            out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));

            byte[] nlBytes = nl.getBytes(StandardCharsets.UTF_8);
            byte[] spBytes = "  ".getBytes(StandardCharsets.UTF_8);
            for (int y = 0; y < yc; y++) {
                out.write(cellTagBytes, y * xc, xc);
                if (trailingSpaces) {
                    out.write(spBytes);
                }
                if (y < yc - 1 || finalNewline) {
                    out.write(nlBytes);
                }
            }
        }
    }

    private static void runStressSuite() throws Exception {
        System.out.printf("%-34s | %-6s | %10s | %10s | %10s%n",
                "stress case", "status", "regions", "ratio", "runtime ms");
        System.out.println("-----------------------------------+--------+------------+------------+-----------");
        Random rng = new Random(20260201L);
        boolean allPass = true;

        allPass &= runStressCase("4096x1024_rand2_p32", 4096, 1024, 32, 32, 2, "rand", rng, true, false, true);
        allPass &= runStressCase("4096x1024_rand6_p64", 4096, 1024, 64, 64, 6, "rand", rng, true, false, true);
        allPass &= runStressCase("2048x2048_rand2_p32", 2048, 2048, 32, 32, 2, "rand", rng, true, false, true);
        allPass &= runStressCase("2048x2048_rand2_giantParent", 2048, 2048, 2048, 2048, 2, "rand", rng, true, false, true);
        allPass &= runStressCase("2048x2048_checkerboard_p32", 2048, 2048, 32, 32, 2, "checker", rng, true, false, true);
        allPass &= runStressCase("2048x2048_uniform_giant", 2048, 2048, 2048, 2048, 2, "uniform", rng, true, false, true);
        allPass &= runStressCase("1024x1024_tinyParent_1x1", 1024, 1024, 1, 1, 4, "rand", rng, true, false, true);
        allPass &= runStressCase("1024x1024_tinyParent_2x2", 1024, 1024, 2, 2, 4, "rand", rng, true, false, true);
        allPass &= runStressCase("1x1_edge", 1, 1, 1, 1, 1, "uniform", rng, false, true, false);
        allPass &= runStressCase("1x4096_vertical_edge", 1, 4096, 1, 512, 6, "rand", rng, false, true, false);
        allPass &= runStressCase("4096x1_horizontal_edge", 4096, 1, 512, 1, 6, "rand", rng, false, true, false);
        allPass &= runStressCase("128x96_weirdLabels_noNL_LF", 128, 96, 32, 24, 6, "blobs", rng, false, true, false);

        if (!allPass) {
            System.exit(1);
        }
    }

    private static boolean runStressCase(String name, int xc, int yc, int px, int py, int numLbl,
            String mode, Random rng, boolean crlf, boolean trailingSpaces, boolean finalNewline) throws Exception {
        String[] tags = new String[numLbl];
        String[] labels = new String[numLbl];
        byte[] tagBytes = new byte[numLbl];
        String[] sampleWeird = {"sea-zone 1", "land/high", "forest_A+B", "sand:dune", "rock#99", "ice*cap"};
        for (int i = 0; i < numLbl; i++) {
            char ch = (char) ('A' + i);
            tags[i] = String.valueOf(ch);
            labels[i] = sampleWeird[i];
            tagBytes[i] = (byte) ch;
        }

        byte[] cells = new byte[xc * yc];
        if ("uniform".equals(mode)) {
            byte b = tagBytes[0];
            for (int i = 0; i < cells.length; i++) {
                cells[i] = b;
            }
        } else if ("checker".equals(mode)) {
            for (int y = 0; y < yc; y++) {
                int row = y * xc;
                for (int x = 0; x < xc; x++) {
                    cells[row + x] = tagBytes[(x + y) & 1];
                }
            }
        } else if ("blobs".equals(mode)) {
            for (int y = 0; y < yc; y++) {
                int row = y * xc;
                for (int x = 0; x < xc; x++) {
                    int bx = x / 4;
                    int by = y / 4;
                    int idx = ((bx * 7 + by * 13) + (rng.nextInt(10) == 0 ? 1 : 0)) % numLbl;
                    cells[row + x] = tagBytes[idx];
                }
            }
        } else {
            for (int i = 0; i < cells.length; i++) {
                cells[i] = tagBytes[rng.nextInt(numLbl)];
            }
        }

        Path tmpIn = Files.createTempFile("cse201_stress_", ".in");
        try {
            writeGeneratedMap(tmpIn, xc, yc, px, py, tags, labels, cells, crlf, trailingSpaces, finalNewline);
            RunResult r = runSubprocess(tmpIn, null);
            boolean ok = r.passed && r.runtimeMs < 5000.0;
            System.out.printf(Locale.ROOT, "%-34s | %-6s | %10d | %10.6f | %10.1f%n",
                    name, r.passed ? "PASS" : "FAIL", r.regions, r.ratio, r.runtimeMs);
            if (!r.passed) {
                System.out.println("  ERROR: " + r.detail);
            } else if (r.runtimeMs >= 5000.0) {
                System.out.println("  WARNING: exceeded 5000 ms limit!");
            }
            return ok;
        } finally {
            Files.deleteIfExists(tmpIn);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "--compare".equals(args[0])) {
            runCompareSuite(resolveTestsDir());
        } else if (args.length > 0 && "--stress".equals(args[0])) {
            runStressSuite();
        } else {
            runDefaultSuite(resolveTestsDir());
        }
    }
}
