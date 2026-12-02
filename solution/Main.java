import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Spatial Block Compression (2D).
 *
 * Partitions each parent block independently into axis-aligned monochromatic
 * rectangles using multi-symmetry greedy expansion (2 greedy rules x 8 symmetries)
 * with early stopping and adaptive scaling for very large parent blocks.
 */
public class Main {

    /** Block area thresholds for adaptive strategy selection. */
    private static final int TIER1_MAX_AREA = 16_384;   // 16 variants (2 rules x 8 symmetries)
    private static final int TIER2_MAX_AREA = 262_144;  // 8 variants (Rule 0 x 8 symmetries)
    private static final int[] TIER3_SYMS = {0, 1, 4, 5}; // 4 orthogonal scan orders

    private static final byte COVERED = (byte) -1;

    /** Parsed 2D grid model. */
    private static final class Model {
        final int xCount;
        final int yCount;
        final int parentX;
        final int parentY;
        final byte[][] idToLabelBytes;
        final byte[] grid;

        Model(int xCount, int yCount, int parentX, int parentY,
              byte[][] idToLabelBytes, byte[] grid) {
            this.xCount = xCount;
            this.yCount = yCount;
            this.parentX = parentX;
            this.parentY = parentY;
            this.idToLabelBytes = idToLabelBytes;
            this.grid = grid;
        }
    }

    /** Fast buffered byte writer to avoid per-region String allocations. */
    private static final class FastWriter {
        private final byte[] buf = new byte[1 << 16]; // 64 KiB buffer
        private int pos = 0;

        void writeRect(int x, int y, int w, int h, byte[] labelBytes) throws IOException {
            if (pos > buf.length - 64 - labelBytes.length) {
                flush();
            }
            writeInt(x);
            buf[pos++] = ',';
            writeInt(y);
            buf[pos++] = ',';
            writeInt(w);
            buf[pos++] = ',';
            writeInt(h);
            buf[pos++] = ',';
            System.arraycopy(labelBytes, 0, buf, pos, labelBytes.length);
            pos += labelBytes.length;
            buf[pos++] = '\n';
        }

        private void writeInt(int v) {
            if (v == 0) {
                buf[pos++] = '0';
                return;
            }
            // Max dimension is 4096 (4 digits), fast inline conversion.
            int start = pos;
            while (v > 0) {
                int q = v / 10;
                buf[pos++] = (byte) ('0' + (v - q * 10));
                v = q;
            }
            int l = start;
            int r = pos - 1;
            while (l < r) {
                byte tmp = buf[l];
                buf[l++] = buf[r];
                buf[r--] = tmp;
            }
        }

        void flush() throws IOException {
            if (pos > 0) {
                System.out.write(buf, 0, pos);
                pos = 0;
            }
        }
    }

    public static void main(String[] args) throws IOException {
        Model model = parseInput();
        solve(model);
    }

    /** Reads stdin once as raw bytes and parses into compact byte arrays. */
    private static Model parseInput() throws IOException {
        byte[] raw = System.in.readAllBytes();
        int len = raw.length;
        int pos = 0;

        int[] header = new int[6];
        for (int i = 0; i < 6; i++) {
            while (pos < len && (raw[pos] == ' ' || raw[pos] == ',' || raw[pos] == '\r' || raw[pos] == '\n')) {
                pos++;
            }
            int val = 0;
            while (pos < len && raw[pos] >= '0' && raw[pos] <= '9') {
                val = val * 10 + (raw[pos++] - '0');
            }
            header[i] = val;
        }
        // Advance past end of header line.
        while (pos < len && raw[pos] != '\n') {
            pos++;
        }
        if (pos < len && raw[pos] == '\n') {
            pos++;
        }

        int xCount = header[0];
        int yCount = header[1];
        int parentX = header[3];
        int parentY = header[4];

        int[] charToId = new int[128];
        Arrays.fill(charToId, -1);
        byte[][] labels = new byte[16][];
        int labelCount = 0;

        // Parse "tag,label" lines until the blank separator line.
        while (pos < len) {
            int lineStart = pos;
            while (pos < len && raw[pos] != '\n') {
                pos++;
            }
            int lineEnd = pos;
            if (pos < len && raw[pos] == '\n') {
                pos++;
            }
            if (lineEnd > lineStart && raw[lineEnd - 1] == '\r') {
                lineEnd--;
            }
            if (lineEnd == lineStart) {
                break; // Blank line marks start of grid rows.
            }
            byte tagByte = raw[lineStart];
            // Format is "<tag>,<label>"
            int comma = lineStart + 1;
            while (comma < lineEnd && raw[comma] != ',') {
                comma++;
            }
            int labelStart = comma + 1;
            int labelLen = lineEnd - labelStart;
            if (charToId[tagByte & 0x7F] == -1) {
                if (labelCount == labels.length) {
                    labels = Arrays.copyOf(labels, labels.length * 2);
                }
                byte[] lb = new byte[labelLen];
                System.arraycopy(raw, labelStart, lb, 0, labelLen);
                charToId[tagByte & 0x7F] = labelCount;
                labels[labelCount] = lb;
                labelCount++;
            }
        }

        byte[][] idToLabelBytes = Arrays.copyOf(labels, labelCount);
        byte[] grid = new byte[xCount * yCount];

        // Parse yCount grid rows (row 0 in text is y = 0).
        for (int y = 0; y < yCount; y++) {
            while (pos < len && (raw[pos] == '\r' || raw[pos] == '\n')) {
                pos++;
            }
            int rowOffset = y * xCount;
            for (int x = 0; x < xCount; x++) {
                grid[rowOffset + x] = (byte) charToId[raw[pos++] & 0x7F];
            }
        }

        return new Model(xCount, yCount, parentX, parentY, idToLabelBytes, grid);
    }

    /** Processes each parent block independently and writes compressed regions to stdout. */
    private static void solve(Model model) throws IOException {
        int xCount = model.xCount;
        int yCount = model.yCount;
        int pw = model.parentX;
        int ph = model.parentY;
        int blockArea = pw * ph;
        byte[] grid = model.grid;
        byte[][] idToLabelBytes = model.idToLabelBytes;

        FastWriter writer = new FastWriter();
        byte[] work = new byte[blockArea];

        // Buffers used only in Tier 1 (max 16384 * 8 bytes = 128 KiB each).
        long[] curRects = (blockArea <= TIER1_MAX_AREA) ? new long[blockArea] : null;
        long[] bestRects = (blockArea <= TIER1_MAX_AREA) ? new long[blockArea] : null;

        int blocksX = xCount / pw;
        int blocksY = yCount / ph;

        for (int by = 0; by < blocksY; by++) {
            int oy = by * ph;
            for (int bx = 0; bx < blocksX; bx++) {
                int ox = bx * pw;

                // Fast path: uniform parent block emits 1 rectangle directly.
                byte firstTag = grid[oy * xCount + ox];
                if (isUniform(grid, xCount, ox, oy, pw, ph, firstTag)) {
                    writer.writeRect(ox, oy, pw, ph, idToLabelBytes[firstTag]);
                    continue;
                }

                if (blockArea <= TIER1_MAX_AREA) {
                    int bestCount = Integer.MAX_VALUE;
                    for (int rule = 0; rule < 2; rule++) {
                        for (int sym = 0; sym < 8; sym++) {
                            fillWork(grid, xCount, ox, oy, pw, ph, sym, work);
                            int count = runGreedyStored(
                                    work, ox, oy, pw, ph, sym, rule, bestCount, curRects);
                            if (count < bestCount) {
                                bestCount = count;
                                long[] tmp = bestRects;
                                bestRects = curRects;
                                curRects = tmp;
                            }
                        }
                    }
                    for (int i = 0; i < bestCount; i++) {
                        long packed = bestRects[i];
                        int rx = (int) (packed & 0xFFFL);
                        int ry = (int) ((packed >>> 12) & 0xFFFL);
                        int rw = (int) ((packed >>> 24) & 0xFFFL) + 1;
                        int rh = (int) ((packed >>> 36) & 0xFFFL) + 1;
                        int tag = (int) ((packed >>> 48) & 0xFFL);
                        writer.writeRect(rx, ry, rw, rh, idToLabelBytes[tag]);
                    }
                } else {
                    // Tier 2 / Tier 3: count-only search across symmetries, then replay best once.
                    int[] syms = (blockArea <= TIER2_MAX_AREA)
                            ? new int[]{0, 1, 2, 3, 4, 5, 6, 7}
                            : TIER3_SYMS;
                    int bestCount = Integer.MAX_VALUE;
                    int bestSym = 0;
                    for (int sym : syms) {
                        fillWork(grid, xCount, ox, oy, pw, ph, sym, work);
                        int count = runGreedyRule0Stream(
                                work, ox, oy, pw, ph, sym, bestCount, null, null);
                        if (count < bestCount) {
                            bestCount = count;
                            bestSym = sym;
                        }
                    }
                    fillWork(grid, xCount, ox, oy, pw, ph, bestSym, work);
                    runGreedyRule0Stream(
                            work, ox, oy, pw, ph, bestSym, Integer.MAX_VALUE, writer, idToLabelBytes);
                }
            }
        }

        writer.flush();
        System.out.flush();
    }

    private static boolean isUniform(byte[] grid, int xCount, int ox, int oy, int pw, int ph, byte tag) {
        for (int ly = 0; ly < ph; ly++) {
            int row = (oy + ly) * xCount + ox;
            for (int lx = 0; lx < pw; lx++) {
                if (grid[row + lx] != tag) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Copies a parent block into {@code work} under symmetry {@code sym} (0..7).
     * Bit 0: flipX, Bit 1: flipY, Bit 2: swapXY.
     */
    private static void fillWork(byte[] grid, int xCount, int ox, int oy,
                                 int pw, int ph, int sym, byte[] work) {
        boolean flipX = (sym & 1) != 0;
        boolean flipY = (sym & 2) != 0;
        boolean swapXY = (sym & 4) != 0;

        if (!swapXY) {
            for (int ly = 0; ly < ph; ly++) {
                int srcRow = (oy + ly) * xCount + ox;
                int ty = flipY ? (ph - 1 - ly) : ly;
                int dstRow = ty * pw;
                if (!flipX) {
                    System.arraycopy(grid, srcRow, work, dstRow, pw);
                } else {
                    for (int lx = 0; lx < pw; lx++) {
                        work[dstRow + (pw - 1 - lx)] = grid[srcRow + lx];
                    }
                }
            }
        } else {
            // Cache-blocked transpose (32x32 tiles) to avoid cache thrashing on large blocks.
            int tw = ph;
            final int TILE = 32;
            for (int ly0 = 0; ly0 < ph; ly0 += TILE) {
                int lyEnd = Math.min(ph, ly0 + TILE);
                for (int lx0 = 0; lx0 < pw; lx0 += TILE) {
                    int lxEnd = Math.min(pw, lx0 + TILE);
                    for (int ly = ly0; ly < lyEnd; ly++) {
                        int srcRow = (oy + ly) * xCount + ox;
                        int tx = flipY ? (ph - 1 - ly) : ly;
                        for (int lx = lx0; lx < lxEnd; lx++) {
                            int ty = flipX ? (pw - 1 - lx) : lx;
                            work[ty * tw + tx] = grid[srcRow + lx];
                        }
                    }
                }
            }
        }
    }

    /** Packs a rectangle into 64 bits: x(12) | y(12) | (w-1)(12) | (h-1)(12) | tag(8). */
    private static long packRect(int rx, int ry, int rw, int rh, int tag) {
        return (rx & 0xFFFL)
                | ((ry & 0xFFFL) << 12)
                | (((rw - 1L) & 0xFFFL) << 24)
                | (((rh - 1L) & 0xFFFL) << 36)
                | ((tag & 0xFFL) << 48);
    }

    /**
     * Runs greedy decomposition (Rule 0 or Rule 1) on {@code work} and stores packed
     * rectangles into {@code outRects}. Stops early if region count reaches {@code limit}.
     */
    private static int runGreedyStored(byte[] work, int ox, int oy, int pw, int ph,
                                       int sym, int rule, int limit, long[] outRects) {
        boolean flipX = (sym & 1) != 0;
        boolean flipY = (sym & 2) != 0;
        boolean swapXY = (sym & 4) != 0;
        int tw = swapXY ? ph : pw;
        int th = swapXY ? pw : ph;

        int count = 0;
        for (int r = 0; r < th; r++) {
            int rowBase = r * tw;
            for (int c = 0; c < tw; c++) {
                byte tag = work[rowBase + c];
                if (tag == COVERED) {
                    continue;
                }

                int w;
                int h;
                if (rule == 0) {
                    // Rule 0: expand right maximally, then down while full width matches.
                    w = 1;
                    while (c + w < tw && work[rowBase + c + w] == tag) {
                        w++;
                    }
                    h = 1;
                    outer:
                    while (r + h < th) {
                        int nextRow = (r + h) * tw + c;
                        for (int dx = 0; dx < w; dx++) {
                            if (work[nextRow + dx] != tag) {
                                break outer;
                            }
                        }
                        h++;
                    }
                } else {
                    // Rule 1: among all monochromatic rectangles anchored at (c, r), pick max area.
                    int curW = 1;
                    while (c + curW < tw && work[rowBase + c + curW] == tag) {
                        curW++;
                    }
                    w = curW;
                    h = 1;
                    int bestArea = curW;
                    int maxPossibleH = th - r;
                    for (int dh = 2; dh <= maxPossibleH; dh++) {
                        int nextRow = (r + dh - 1) * tw + c;
                        int rowW = 0;
                        while (rowW < curW && work[nextRow + rowW] == tag) {
                            rowW++;
                        }
                        if (rowW == 0) {
                            break;
                        }
                        curW = rowW;
                        int area = curW * dh;
                        if (area > bestArea) {
                            bestArea = area;
                            w = curW;
                            h = dh;
                        }
                        if (curW * maxPossibleH <= bestArea) {
                            break; // Exact upper-bound pruning.
                        }
                    }
                }

                // Mark rectangle cells covered in work buffer.
                for (int dy = 0; dy < h; dy++) {
                    int fillStart = (r + dy) * tw + c;
                    Arrays.fill(work, fillStart, fillStart + w, COVERED);
                }

                // Map transformed (c, r, w, h) back to original model coordinates.
                int fx1 = swapXY ? r : c;
                int fx2 = swapXY ? (r + h - 1) : (c + w - 1);
                int fy1 = swapXY ? c : r;
                int fy2 = swapXY ? (c + w - 1) : (r + h - 1);
                int rw = fx2 - fx1 + 1;
                int rh = fy2 - fy1 + 1;
                int rx = ox + (flipX ? (pw - 1 - fx2) : fx1);
                int ry = oy + (flipY ? (ph - 1 - fy2) : fy1);

                outRects[count++] = packRect(rx, ry, rw, rh, tag);
                if (count >= limit) {
                    return count;
                }
            }
        }
        return count;
    }

    /**
     * Runs Rule 0 greedy on {@code work}. When {@code writer} is null, only counts regions
     * with early stopping at {@code limit}; otherwise streams directly to {@code writer}.
     */
    private static int runGreedyRule0Stream(byte[] work, int ox, int oy, int pw, int ph,
                                            int sym, int limit, FastWriter writer,
                                            byte[][] idToLabelBytes) throws IOException {
        boolean flipX = (sym & 1) != 0;
        boolean flipY = (sym & 2) != 0;
        boolean swapXY = (sym & 4) != 0;
        int tw = swapXY ? ph : pw;
        int th = swapXY ? pw : ph;

        int count = 0;
        for (int r = 0; r < th; r++) {
            int rowBase = r * tw;
            for (int c = 0; c < tw; c++) {
                byte tag = work[rowBase + c];
                if (tag == COVERED) {
                    continue;
                }

                int w = 1;
                while (c + w < tw && work[rowBase + c + w] == tag) {
                    w++;
                }
                int h = 1;
                outer:
                while (r + h < th) {
                    int nextRow = (r + h) * tw + c;
                    for (int dx = 0; dx < w; dx++) {
                        if (work[nextRow + dx] != tag) {
                            break outer;
                        }
                    }
                    h++;
                }

                for (int dy = 0; dy < h; dy++) {
                    int fillStart = (r + dy) * tw + c;
                    Arrays.fill(work, fillStart, fillStart + w, COVERED);
                }

                count++;
                if (writer != null) {
                    int fx1 = swapXY ? r : c;
                    int fx2 = swapXY ? (r + h - 1) : (c + w - 1);
                    int fy1 = swapXY ? c : r;
                    int fy2 = swapXY ? (c + w - 1) : (r + h - 1);
                    int rw = fx2 - fx1 + 1;
                    int rh = fy2 - fy1 + 1;
                    int rx = ox + (flipX ? (pw - 1 - fx2) : fx1);
                    int ry = oy + (flipY ? (ph - 1 - fy2) : fy1);
                    writer.writeRect(rx, ry, rw, rh, idToLabelBytes[tag]);
                } else if (count >= limit) {
                    return count;
                }
            }
        }
        return count;
    }
}
