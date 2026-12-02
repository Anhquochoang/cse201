import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/**
 * Validates that a Spatial Block Compression output file is an exact,
 * non-overlapping, in-bounds, parent-respecting partition of the input 2D map.
 *
 * Usage: java Validator <input> <output>
 */
public class Validator {

    /** Validation result returned to both CLI and Benchmark. */
    public static final class Result {
        public final boolean valid;
        public final String error;
        public final long cells;
        public final int regions;
        public final double ratio;

        public Result(boolean valid, String error, long cells, int regions, double ratio) {
            this.valid = valid;
            this.error = error;
            this.cells = cells;
            this.regions = regions;
            this.ratio = ratio;
        }
    }

    /** Parsed input model representation for validation. */
    private static final class MapModel {
        final int xCount;
        final int yCount;
        final int parentX;
        final int parentY;
        final String[] idToLabel;
        final byte[] grid; // row-major: y * xCount + x, value = label id 0..5

        MapModel(int xCount, int yCount, int parentX, int parentY, String[] idToLabel, byte[] grid) {
            this.xCount = xCount;
            this.yCount = yCount;
            this.parentX = parentX;
            this.parentY = parentY;
            this.idToLabel = idToLabel;
            this.grid = grid;
        }
    }

    public static void main(String[] args) {
        if (args.length != 2) {
            System.out.println("INVALID: Usage: java Validator <input> <output>");
            System.exit(1);
        }
        Result res = validate(Path.of(args[0]), Path.of(args[1]));
        if (res.valid) {
            System.out.printf(Locale.ROOT,
                    "VALID regions=%d cells=%d ratio=%.6f%n",
                    res.regions, res.cells, res.ratio);
            System.exit(0);
        } else {
            System.out.println("INVALID: " + res.error);
            System.exit(1);
        }
    }

    /** Validates outputPath against inputPath without exiting the JVM. */
    public static Result validate(Path inputPath, Path outputPath) {
        MapModel model;
        try {
            model = parseInput(inputPath);
        } catch (Exception e) {
            return new Result(false, "Failed to parse input: " + e.getMessage(), 0, 0, 0.0);
        }

        long totalCells = (long) model.xCount * model.yCount;
        if (totalCells > Integer.MAX_VALUE) {
            return new Result(false, "Map too large: " + totalCells, totalCells, 0, 0.0);
        }

        boolean[] covered = new boolean[(int) totalCells];
        long coveredCount = 0;
        int regions = 0;

        try (BufferedReader br = Files.newBufferedReader(outputPath, StandardCharsets.UTF_8)) {
            String line;
            int lineNum = 0;
            while ((line = br.readLine()) != null) {
                lineNum++;
                if (line.isEmpty()) {
                    return new Result(false, "Empty line at output line " + lineNum,
                            totalCells, regions, 0.0);
                }
                String[] parts = line.split(",", -1);
                if (parts.length != 5) {
                    return new Result(false,
                            "Line " + lineNum + " expected 5 fields, got " + parts.length,
                            totalCells, regions, 0.0);
                }

                int x, y, w, h;
                try {
                    x = Integer.parseInt(parts[0].trim());
                    y = Integer.parseInt(parts[1].trim());
                    w = Integer.parseInt(parts[2].trim());
                    h = Integer.parseInt(parts[3].trim());
                } catch (NumberFormatException nfe) {
                    return new Result(false,
                            "Line " + lineNum + " invalid integer coordinate/size",
                            totalCells, regions, 0.0);
                }
                String label = parts[4];

                if (w <= 0 || h <= 0) {
                    return new Result(false,
                            "Line " + lineNum + " non-positive dimensions: " + w + "x" + h,
                            totalCells, regions, 0.0);
                }
                if (x < 0 || y < 0 || (long) x + w > model.xCount || (long) y + h > model.yCount) {
                    return new Result(false,
                            "Line " + lineNum + " out of model bounds: (" + x + "," + y + "," + w + "," + h + ")",
                            totalCells, regions, 0.0);
                }
                // Check that the rectangle lies inside a single parent block.
                int px1 = x / model.parentX;
                int px2 = (x + w - 1) / model.parentX;
                int py1 = y / model.parentY;
                int py2 = (y + h - 1) / model.parentY;
                if (px1 != px2 || py1 != py2) {
                    return new Result(false,
                            "Line " + lineNum + " crosses parent block boundary: (" + x + "," + y + "," + w + "," + h + ")",
                            totalCells, regions, 0.0);
                }

                // Cover all cells in [x, x+w-1] x [y, y+h-1] and check overlaps & labels.
                for (int cy = y; cy < y + h; cy++) {
                    int rowOffset = cy * model.xCount;
                    for (int cx = x; cx < x + w; cx++) {
                        int idx = rowOffset + cx;
                        if (covered[idx]) {
                            return new Result(false,
                                    "Overlap at cell (" + cx + "," + cy + ") on output line " + lineNum,
                                    totalCells, regions, 0.0);
                        }
                        String expectedLabel = model.idToLabel[model.grid[idx]];
                        if (!expectedLabel.equals(label)) {
                            return new Result(false,
                                    "Label mismatch at cell (" + cx + "," + cy + ") on output line " + lineNum
                                            + ": expected '" + expectedLabel + "', got '" + label + "'",
                                    totalCells, regions, 0.0);
                        }
                        covered[idx] = true;
                        coveredCount++;
                    }
                }
                regions++;
            }
        } catch (IOException e) {
            return new Result(false, "Failed to read output: " + e.getMessage(),
                    totalCells, regions, 0.0);
        }

        if (coveredCount != totalCells) {
            // Find first uncovered cell for a helpful error message.
            for (int cy = 0; cy < model.yCount; cy++) {
                int rowOffset = cy * model.xCount;
                for (int cx = 0; cx < model.xCount; cx++) {
                    if (!covered[rowOffset + cx]) {
                        return new Result(false,
                                "Uncovered cell(s): covered " + coveredCount + "/" + totalCells
                                        + ", first gap at (" + cx + "," + cy + ")",
                                totalCells, regions, 0.0);
                    }
                }
            }
        }

        double ratio = (double) regions / (double) totalCells;
        return new Result(true, null, totalCells, regions, ratio);
    }

    private static MapModel parseInput(Path inputPath) throws IOException {
        try (BufferedReader br = Files.newBufferedReader(inputPath, StandardCharsets.UTF_8)) {
            String header = br.readLine();
            if (header == null) {
                throw new IllegalArgumentException("Missing header line");
            }
            String[] hParts = header.trim().split(",");
            if (hParts.length != 6) {
                throw new IllegalArgumentException("Expected 6 header values, got " + hParts.length);
            }
            int xCount = Integer.parseInt(hParts[0].trim());
            int yCount = Integer.parseInt(hParts[1].trim());
            int zCount = Integer.parseInt(hParts[2].trim());
            int parentX = Integer.parseInt(hParts[3].trim());
            int parentY = Integer.parseInt(hParts[4].trim());
            int parentZ = Integer.parseInt(hParts[5].trim());

            if (zCount != 1 || parentZ != 1) {
                throw new IllegalArgumentException("Expected 2D input (z=1, parent_z=1)");
            }
            if (xCount <= 0 || yCount <= 0 || parentX <= 0 || parentY <= 0
                    || xCount % parentX != 0 || yCount % parentY != 0) {
                throw new IllegalArgumentException("Invalid dimensions or parent sizes");
            }

            int[] charToId = new int[128];
            Arrays.fill(charToId, -1);
            String[] labels = new String[16];
            int labelCount = 0;

            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) {
                    break;
                }
                int comma = line.indexOf(',');
                if (comma != 1 || comma + 1 >= line.length()) {
                    throw new IllegalArgumentException("Invalid tag,label line: " + line);
                }
                char tag = line.charAt(0);
                if (tag >= 128) {
                    throw new IllegalArgumentException("Non-ASCII tag character: " + tag);
                }
                String label = line.substring(comma + 1);
                if (charToId[tag] == -1) {
                    if (labelCount == labels.length) {
                        labels = Arrays.copyOf(labels, labels.length * 2);
                    }
                    charToId[tag] = labelCount;
                    labels[labelCount] = label;
                    labelCount++;
                }
            }
            if (labelCount == 0) {
                throw new IllegalArgumentException("No label mappings found");
            }
            String[] idToLabel = Arrays.copyOf(labels, labelCount);

            byte[] grid = new byte[xCount * yCount];
            for (int y = 0; y < yCount; y++) {
                String row = br.readLine();
                if (row == null) {
                    throw new IllegalArgumentException("Unexpected EOF at grid row " + y);
                }
                if (row.length() != xCount) {
                    throw new IllegalArgumentException(
                            "Row " + y + " length " + row.length() + " != " + xCount);
                }
                int rowOffset = y * xCount;
                for (int x = 0; x < xCount; x++) {
                    char ch = row.charAt(x);
                    int id = (ch < 128) ? charToId[ch] : -1;
                    if (id < 0) {
                        throw new IllegalArgumentException(
                                "Unknown tag '" + ch + "' at (" + x + "," + y + ")");
                    }
                    grid[rowOffset + x] = (byte) id;
                }
            }
            return new MapModel(xCount, yCount, parentX, parentY, idToLabel, grid);
        }
    }
}
