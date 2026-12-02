import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Runs Main as an isolated subprocess on every .in file in a test directory,
 * validates each output using Validator, and prints a Markdown summary table.
 *
 * Usage: java Benchmark <testsDir> <outDir>
 */
public class Benchmark {

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length != 2) {
            System.err.println("Usage: java Benchmark <testsDir> <outDir>");
            System.exit(1);
        }

        Path testsDir = Path.of(args[0]);
        Path outDir = Path.of(args[1]);
        Files.createDirectories(outDir);

        List<Path> inputs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(testsDir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".in"))
                    .forEach(inputs::add);
        }
        inputs.sort(Comparator.comparing(p -> sortKey(p.getFileName().toString())));

        String javaExe = resolveJavaExecutable();

        System.out.println("| Test | Valid | Cells | Regions | Ratio | Time(s) |");
        System.out.println("| --- | --- | ---: | ---: | ---: | ---: |");

        int totalTests = 0;
        int totalPassed = 0;
        long totalCells = 0;
        long totalRegions = 0;
        double totalTime = 0.0;

        int scoredTests = 0;
        int scoredPassed = 0;
        long scoredCells = 0;
        long scoredRegions = 0;
        double scoredTime = 0.0;

        for (Path inFile : inputs) {
            String name = inFile.getFileName().toString();
            String stem = name.substring(0, name.length() - 3);
            Path outFile = outDir.resolve(stem + ".out");
            Path errFile = outDir.resolve(stem + ".err");

            ProcessBuilder pb = new ProcessBuilder(javaExe, "-cp", ".", "Main");
            pb.redirectInput(inFile.toFile());
            pb.redirectOutput(outFile.toFile());
            pb.redirectError(errFile.toFile());

            long t0 = System.nanoTime();
            Process proc = pb.start();
            int exitCode = proc.waitFor();
            long t1 = System.nanoTime();
            double elapsedSec = (t1 - t0) / 1_000_000_000.0;

            boolean valid = false;
            long cells = 0;
            int regions = 0;
            double ratio = 0.0;
            String errMsg = null;

            if (exitCode != 0) {
                errMsg = "Main exited with code " + exitCode;
                if (Files.exists(errFile)) {
                    String stderr = Files.readString(errFile).trim();
                    if (!stderr.isEmpty()) {
                        errMsg += ": " + stderr;
                    }
                }
            } else {
                Validator.Result res = Validator.validate(inFile, outFile);
                valid = res.valid;
                cells = res.cells;
                regions = res.regions;
                ratio = res.ratio;
                errMsg = res.error;
            }
            Files.deleteIfExists(errFile);

            String validStr = valid ? "VALID" : ("INVALID (" + errMsg + ")");
            System.out.printf(Locale.ROOT,
                    "| %s | %s | %d | %d | %.6f | %.4f |%n",
                    name, validStr, cells, regions, ratio, elapsedSec);

            totalTests++;
            if (valid) {
                totalPassed++;
            }
            totalCells += cells;
            totalRegions += regions;
            totalTime += elapsedSec;

            // Public scored suite is 1.in .. 8.in (0.in is an ungraded worked example).
            if (!"0".equals(stem)) {
                scoredTests++;
                if (valid) {
                    scoredPassed++;
                }
                scoredCells += cells;
                scoredRegions += regions;
                scoredTime += elapsedSec;
            }
        }

        System.out.println();
        System.out.printf(Locale.ROOT,
                "All tests (%d/%d VALID): totalCells=%d totalRegions=%d overallRatio=%.6f totalTime=%.4fs%n",
                totalPassed, totalTests, totalCells, totalRegions,
                totalCells > 0 ? (double) totalRegions / totalCells : 0.0, totalTime);
        if (scoredTests > 0) {
            System.out.printf(Locale.ROOT,
                    "Scored public tests 1..8 (%d/%d VALID): totalCells=%d totalRegions=%d overallRatio=%.6f totalTime=%.4fs%n",
                    scoredPassed, scoredTests, scoredCells, scoredRegions,
                    scoredCells > 0 ? (double) scoredRegions / scoredCells : 0.0, scoredTime);
        }
    }

    private static String resolveJavaExecutable() {
        String javaHome = System.getProperty("java.home");
        boolean isWin = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        Path exe = Path.of(javaHome, "bin", isWin ? "java.exe" : "java");
        return Files.exists(exe) ? exe.toString() : "java";
    }

    private static String sortKey(String filename) {
        String stem = filename.substring(0, filename.length() - 3);
        try {
            return String.format("%06d_%s", Integer.parseInt(stem), filename);
        } catch (NumberFormatException e) {
            return "999999_" + filename;
        }
    }
}
