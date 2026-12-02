import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Standalone validator for the CSE201 Spatial Block Compression Challenge.
 *
 * Checks:
 *  1. Well-formed 5-field records: x,y,width,height,label
 *  2. Positive dimensions and map bounds containment
 *  3. Single parent-region containment (no crossing parent boundaries)
 *  4. Exact label preservation against the input grid
 *  5. Disjointness (no overlapping rectangles)
 *  6. Completeness (every cell covered exactly once)
 *
 * Uses flat byte[] arrays and byte-buffered I/O to validate 4,194,304-cell maps
 * quickly with minimal heap allocation.
 */
public class Validator {

    private static final int IO_BUFFER_SIZE = 1 << 20; // 1 MiB

    /** Parsed input map representation. */
    static final class GridMap {
        final int xCount;
        final int yCount;
        final int parentX;
        final int parentY;
        final String[] idToLabel;
        final Map<String, Integer> labelToId;
        final byte[] grid; // row-major: idx = y * xCount + x (y=0 is bottom row)

        GridMap(int xCount, int yCount, int parentX, int parentY,
                String[] idToLabel, Map<String, Integer> labelToId, byte[] grid) {
            this.xCount = xCount;
            this.yCount = yCount;
            this.parentX = parentX;
            this.parentY = parentY;
            this.idToLabel = idToLabel;
            this.labelToId = labelToId;
            this.grid = grid;
        }
    }

    /** Validation result returned to CLI or Benchmark. */
    public static final class Result {
        public final boolean passed;
        public final long regions;
        public final long cells;
        public final double ratio;
        public final String failureDetail;

        Result(boolean passed, long regions, long cells, String failureDetail) {
            this.passed = passed;
            this.regions = regions;
            this.cells = cells;
            this.ratio = cells > 0 ? (double) regions / (double) cells : 0.0;
            this.failureDetail = failureDetail;
        }
    }

    /** Lightweight buffered byte reader supporting LF, CRLF, and missing final newline. */
    private static final class FastLineReader {
        private final InputStream in;
        private final byte[] buf = new byte[IO_BUFFER_SIZE];
        private int pos = 0;
        private int len = 0;
        private byte[] lineBuf = new byte[8192];

        FastLineReader(InputStream in) {
            this.in = in;
        }

        private int readByte() throws IOException {
            if (pos >= len) {
                len = in.read(buf);
                pos = 0;
                if (len <= 0) {
                    return -1;
                }
            }
            return buf[pos++] & 0xFF;
        }

        /** Reads next line stripped of trailing '\r', or null at EOF. */
        String nextLine() throws IOException {
            int count = 0;
            while (true) {
                if (pos >= len) {
                    len = in.read(buf);
                    pos = 0;
                    if (len <= 0) {
                        if (count == 0) {
                            return null;
                        }
                        break;
                    }
                }
                int start = pos;
                while (pos < len && buf[pos] != '\n') {
                    pos++;
                }
                int chunk = pos - start;
                if (count + chunk > lineBuf.length) {
                    lineBuf = Arrays.copyOf(lineBuf, Math.max(lineBuf.length * 2, count + chunk));
                }
                System.arraycopy(buf, start, lineBuf, count, chunk);
                count += chunk;
                if (pos < len && buf[pos] == '\n') {
                    pos++; // consume '\n'
                    break;
                }
            }
            if (count > 0 && lineBuf[count - 1] == '\r') {
                count--;
            }
            return new String(lineBuf, 0, count, StandardCharsets.UTF_8);
        }

        /**
         * Reads exactly xCount non-CR grid tag bytes directly into grid[offset .. offset + xCount - 1],
         * tolerating trailing whitespace on the row and missing final newline.
         */
        void readGridRow(byte[] tagToId, byte[] grid, int offset, int xCount, int rowIndex) throws IOException {
            int col = 0;
            while (true) {
                int b = readByte();
                if (b == -1) {
                    if (col == xCount) {
                        return;
                    }
                    throw new IOException("Unexpected EOF at grid row y=" + rowIndex
                            + " (read " + col + " of " + xCount + " cells)");
                }
                if (b == '\n') {
                    if (col == xCount) {
                        return;
                    }
                    // Skip leading blank lines only if nothing read yet? No, grid starts immediately after blank line.
                    throw new IOException("Short grid row at y=" + rowIndex
                            + " (expected " + xCount + ", got " + col + ")");
                }
                if (b == '\r') {
                    continue;
                }
                if (col < xCount) {
                    byte id = (b < 128) ? tagToId[b] : -1;
                    if (id < 0) {
                        throw new IOException("Unknown cell tag '" + (char) b + "' (byte " + b
                                + ") at cell (" + col + "," + rowIndex + ")");
                    }
                    grid[offset + col] = id;
                    col++;
                } else {
                    if (b != ' ' && b != '\t') {
                        throw new IOException("Extra non-whitespace character '" + (char) b
                                + "' in grid row y=" + rowIndex);
                    }
                }
            }
        }
    }

    static GridMap parseInput(Path inputPath) throws IOException {
        try (InputStream fis = new BufferedInputStream(Files.newInputStream(inputPath), IO_BUFFER_SIZE)) {
            FastLineReader reader = new FastLineReader(fis);
            String header = reader.nextLine();
            if (header == null) {
                throw new IOException("Empty input file");
            }
            String[] hdrParts = header.trim().split(",");
            if (hdrParts.length != 6) {
                throw new IOException("Invalid header line: " + header);
            }
            int xCount = Integer.parseInt(hdrParts[0].trim());
            int yCount = Integer.parseInt(hdrParts[1].trim());
            int zCount = Integer.parseInt(hdrParts[2].trim());
            int parentX = Integer.parseInt(hdrParts[3].trim());
            int parentY = Integer.parseInt(hdrParts[4].trim());
            int parentZ = Integer.parseInt(hdrParts[5].trim());

            if (zCount != 1 || parentZ != 1) {
                throw new IOException("Only 2D inputs (z_count=1, parent_z=1) are supported");
            }
            if (xCount <= 0 || yCount <= 0 || parentX <= 0 || parentY <= 0
                    || xCount % parentX != 0 || yCount % parentY != 0) {
                throw new IOException("Invalid dimensions or parent divisors: " + header);
            }

            byte[] tagToId = new byte[128];
            Arrays.fill(tagToId, (byte) -1);
            String[] idToLabel = new String[64];
            Map<String, Integer> labelToId = new HashMap<>();
            int numLabels = 0;

            while (true) {
                String line = reader.nextLine();
                if (line == null) {
                    throw new IOException("Unexpected EOF before blank line separating tags and grid");
                }
                if (line.trim().isEmpty()) {
                    break;
                }
                int comma = line.indexOf(',');
                if (comma < 0) {
                    throw new IOException("Malformed tag,label line: " + line);
                }
                String tagStr = line.substring(0, comma).trim();
                String label = trimTrailingWhitespace(line.substring(comma + 1));
                if (tagStr.length() != 1 || tagStr.charAt(0) >= 128) {
                    throw new IOException("Tag must be a single ASCII character: " + tagStr);
                }
                if (label.isEmpty()) {
                    throw new IOException("Empty label for tag: " + tagStr);
                }
                char tagChar = tagStr.charAt(0);
                Integer existingId = labelToId.get(label);
                int id;
                if (existingId != null) {
                    id = existingId;
                } else {
                    if (numLabels >= idToLabel.length) {
                        idToLabel = Arrays.copyOf(idToLabel, idToLabel.length * 2);
                    }
                    id = numLabels++;
                    idToLabel[id] = label;
                    labelToId.put(label, id);
                }
                tagToId[tagChar] = (byte) id;
            }

            long totalCellsLong = (long) xCount * (long) yCount;
            if (totalCellsLong > Integer.MAX_VALUE) {
                throw new IOException("Grid too large for byte[]: " + totalCellsLong);
            }
            byte[] grid = new byte[(int) totalCellsLong];
            for (int y = 0; y < yCount; y++) {
                reader.readGridRow(tagToId, grid, y * xCount, xCount, y);
            }
            return new GridMap(xCount, yCount, parentX, parentY,
                    Arrays.copyOf(idToLabel, numLabels), labelToId, grid);
        }
    }

    private static String trimTrailingWhitespace(String s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    /** Fast ASCII line-oriented output parser and checker using buffered byte reading. */
    public static Result validate(Path inputPath, Path outputPath) throws IOException {
        GridMap map = parseInput(inputPath);
        int xCount = map.xCount;
        int yCount = map.yCount;
        int parentX = map.parentX;
        int parentY = map.parentY;
        long totalCells = (long) xCount * (long) yCount;

        byte[] covered = new byte[(int) totalCells];
        long regions = 0;
        long totalCovered = 0;

        try (InputStream outIn = new BufferedInputStream(Files.newInputStream(outputPath), IO_BUFFER_SIZE)) {
            byte[] buf = new byte[IO_BUFFER_SIZE];
            int pos = 0;
            int len = 0;
            byte[] lineBytes = new byte[1024];
            int lineLen = 0;
            long lineNo = 0;

            while (true) {
                if (pos >= len) {
                    len = outIn.read(buf);
                    pos = 0;
                    if (len <= 0) {
                        int trimmedLen = trimAsciiEnd(lineBytes, lineLen);
                        if (trimmedLen == 0) {
                            break;
                        }
                        // Process final line without trailing newline
                        Result err = processRecord(lineBytes, trimmedLen, ++lineNo, map, covered);
                        if (err != null) {
                            return err;
                        }
                        regions++;
                        totalCovered += lastArea;
                        break;
                    }
                }
                int start = pos;
                while (pos < len && buf[pos] != '\n') {
                    pos++;
                }
                int chunk = pos - start;
                if (lineLen + chunk > lineBytes.length) {
                    lineBytes = Arrays.copyOf(lineBytes, Math.max(lineBytes.length * 2, lineLen + chunk));
                }
                System.arraycopy(buf, start, lineBytes, lineLen, chunk);
                lineLen += chunk;
                if (pos < len && buf[pos] == '\n') {
                    pos++;
                    // Trim trailing '\r' and trailing spaces
                    int trimmedLen = trimAsciiEnd(lineBytes, lineLen);
                    lineNo++;
                    if (trimmedLen > 0) {
                        Result err = processRecord(lineBytes, trimmedLen, lineNo, map, covered);
                        if (err != null) {
                            return err;
                        }
                        regions++;
                        totalCovered += lastArea;
                    }
                    lineLen = 0;
                }
            }
        }

        if (totalCovered != totalCells) {
            for (int y = 0; y < yCount; y++) {
                int rowOff = y * xCount;
                for (int x = 0; x < xCount; x++) {
                    if (covered[rowOff + x] == 0) {
                        return new Result(false, regions, totalCells,
                                "Uncovered cell at (" + x + "," + y + ") expected label '"
                                        + map.idToLabel[map.grid[rowOff + x] & 0xFF]
                                        + "' (covered " + totalCovered + "/" + totalCells + " cells)");
                    }
                }
            }
        }
        return new Result(true, regions, totalCells, null);
    }

    // Stored by processRecord on success so validate() avoids extra object allocations per line.
    private static long lastArea;

    private static int trimAsciiEnd(byte[] b, int len) {
        while (len > 0 && (b[len - 1] == '\r' || b[len - 1] == ' ' || b[len - 1] == '\t')) {
            len--;
        }
        return len;
    }

    private static int parseIntSlice(byte[] b, int start, int end) throws NumberFormatException {
        while (start < end && (b[start] == ' ' || b[start] == '\t')) {
            start++;
        }
        while (end > start && (b[end - 1] == ' ' || b[end - 1] == '\t')) {
            end--;
        }
        if (start >= end) {
            throw new NumberFormatException("empty int");
        }
        boolean neg = false;
        if (b[start] == '-') {
            neg = true;
            start++;
        }
        if (start >= end) {
            throw new NumberFormatException("lone minus");
        }
        int val = 0;
        for (int i = start; i < end; i++) {
            int d = b[i] - '0';
            if (d < 0 || d > 9) {
                throw new NumberFormatException("non-digit");
            }
            val = val * 10 + d;
        }
        return neg ? -val : val;
    }

    private static Result processRecord(byte[] line, int len, long lineNo, GridMap map, byte[] covered) {
        len = trimAsciiEnd(line, len);
        if (len == 0) {
            return null;
        }
        String rawLine = new String(line, 0, len, StandardCharsets.UTF_8);
        long totalCells = (long) map.xCount * (long) map.yCount;

        // Locate the first 4 commas so labels containing unusual characters still work.
        int c1 = indexOfByte(line, 0, len, (byte) ',');
        int c2 = c1 >= 0 ? indexOfByte(line, c1 + 1, len, (byte) ',') : -1;
        int c3 = c2 >= 0 ? indexOfByte(line, c2 + 1, len, (byte) ',') : -1;
        int c4 = c3 >= 0 ? indexOfByte(line, c3 + 1, len, (byte) ',') : -1;
        if (c1 < 0 || c2 < 0 || c3 < 0 || c4 < 0) {
            return new Result(false, lineNo - 1, totalCells,
                    "Line " + lineNo + " malformed record (expected x,y,width,height,label): " + rawLine);
        }

        int x, y, w, h;
        try {
            x = parseIntSlice(line, 0, c1);
            y = parseIntSlice(line, c1 + 1, c2);
            w = parseIntSlice(line, c2 + 1, c3);
            h = parseIntSlice(line, c3 + 1, c4);
        } catch (NumberFormatException e) {
            return new Result(false, lineNo - 1, totalCells,
                    "Line " + lineNo + " invalid integer in record: " + rawLine);
        }

        String label = new String(line, c4 + 1, len - (c4 + 1), StandardCharsets.UTF_8);
        Integer labelObj = map.labelToId.get(label);
        if (labelObj == null) {
            return new Result(false, lineNo - 1, totalCells,
                    "Line " + lineNo + " unknown label '" + label + "' in record: " + rawLine);
        }
        byte labelId = (byte) labelObj.intValue();

        if (w <= 0 || h <= 0) {
            return new Result(false, lineNo - 1, totalCells,
                    "Line " + lineNo + " non-positive dimensions in record: " + rawLine);
        }
        if (x < 0 || y < 0 || (long) x + w > map.xCount || (long) y + h > map.yCount) {
            return new Result(false, lineNo - 1, totalCells,
                    "Line " + lineNo + " out of map bounds (" + map.xCount + "x" + map.yCount + "): " + rawLine);
        }
        if (x / map.parentX != (x + w - 1) / map.parentX
                || y / map.parentY != (y + h - 1) / map.parentY) {
            return new Result(false, lineNo - 1, totalCells,
                    "Line " + lineNo + " crosses parent region boundary ("
                            + map.parentX + "x" + map.parentY + "): " + rawLine);
        }

        int xCount = map.xCount;
        byte[] grid = map.grid;
        for (int cy = y; cy < y + h; cy++) {
            int rowOff = cy * xCount;
            for (int cx = x; cx < x + w; cx++) {
                int idx = rowOff + cx;
                if (grid[idx] != labelId) {
                    return new Result(false, lineNo - 1, totalCells,
                            "Line " + lineNo + " label mismatch at cell (" + cx + "," + cy
                                    + "): expected '" + map.idToLabel[grid[idx] & 0xFF]
                                    + "', got '" + label + "' in record: " + rawLine);
                }
                if (covered[idx] != 0) {
                    return new Result(false, lineNo - 1, totalCells,
                            "Line " + lineNo + " overlaps already-covered cell (" + cx + "," + cy
                                    + ") in record: " + rawLine);
                }
                covered[idx] = 1;
            }
        }
        lastArea = (long) w * (long) h;
        return null;
    }

    private static int indexOfByte(byte[] arr, int from, int end, byte target) {
        for (int i = from; i < end; i++) {
            if (arr[i] == target) {
                return i;
            }
        }
        return -1;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("Usage: java Validator <inputFile> <outputFile>");
            System.exit(2);
        }
        Path inPath = Paths.get(args[0]);
        Path outPath = Paths.get(args[1]);
        Result r = validate(inPath, outPath);
        if (r.passed) {
            System.out.printf(Locale.ROOT,
                    "PASS | regions=%d | cells=%d | ratio=%.6f%n",
                    r.regions, r.cells, r.ratio);
        } else {
            System.out.printf(Locale.ROOT,
                    "FAIL | regions=%d | cells=%d | ratio=%.6f | %s%n",
                    r.regions, r.cells, r.ratio, r.failureDetail);
            System.exit(1);
        }
    }
}
