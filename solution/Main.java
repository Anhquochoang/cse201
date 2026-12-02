import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * CSE201 Spatial Block Compression Challenge — Main Compressor.
 *
 * Reads a 2D labelled spatial model from stdin and writes axis-aligned
 * rectangles (x,y,width,height,label) to stdout.
 *
 * Architecture:
 *  - Byte-buffered stdin reader and stdout writer (1 MiB buffers) with zero
 *    per-cell object allocation.
 *  - Independent processing per parent region (since no rectangle may cross a
 *    parent boundary), with O(W*H) uniform-block and 1D fast paths.
 *  - Default strategy (CHORD_MIS_BEST): Ferrari-Sankar-Sklansky cogrid-chord
 *    minimum-independent-set partitioning via Hopcroft-Karp + Konig's theorem,
 *    selecting the better unresolved-ray orientation (vertical vs horizontal)
 *    per non-trivial parent block, with a wall-clock safety budget and
 *    DUAL_RLE fallback.
 *  - Optional --algo=<NAME> CLI flag (ROW_RLE, DUAL_RLE, GREEDY, CHORD_MIS,
 *    CHORD_MIS_BEST) for reproducible ablation benchmarking. Plain "java Main"
 *    with no arguments runs CHORD_MIS_BEST.
 */
public class Main {

    private static final int IO_BUF_SIZE = 1 << 20; // 1 MiB
    private static final int CHORD_MAX_CELLS = 65536; // 256x256 per parent
    private static final int GREEDY_MAX_CELLS = 16384; // 128x128 per parent
    private static final long TIME_BUDGET_NANOS = 2_800_000_000L; // 2.8s safety cutoff for 5s limit

    enum Algo {
        ROW_RLE,
        DUAL_RLE,
        GREEDY,
        CHORD_MIS,
        CHORD_MIS_BEST
    }

    // -------------------------------------------------------------------------
    // Fast Byte-Level Input Reader & Output Writer
    // -------------------------------------------------------------------------

    private static final class FastReader {
        private final InputStream in;
        private final byte[] buf = new byte[IO_BUF_SIZE];
        private int pos = 0;
        private int len = 0;
        private byte[] lineBuf = new byte[8192];

        FastReader(InputStream in) {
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
                    pos++;
                    break;
                }
            }
            if (count > 0 && lineBuf[count - 1] == '\r') {
                count--;
            }
            return new String(lineBuf, 0, count, StandardCharsets.UTF_8);
        }

        void readGridRow(byte[] tagToId, byte[] grid, int offset, int xCount, int rowY) throws IOException {
            int col = 0;
            while (true) {
                if (pos >= len) {
                    len = in.read(buf);
                    pos = 0;
                    if (len <= 0) {
                        if (col == xCount) {
                            return;
                        }
                        throw new IOException("Unexpected EOF at grid row y=" + rowY);
                    }
                }
                // Fast tight loop inside current buffer chunk while reading grid columns.
                while (pos < len && col < xCount) {
                    int b = buf[pos++] & 0xFF;
                    if (b == '\r' || b == '\n') {
                        if (b == '\n') {
                            throw new IOException("Short grid row at y=" + rowY + " col=" + col);
                        }
                        continue;
                    }
                    grid[offset + col] = tagToId[b & 0x7F];
                    col++;
                }
                if (col == xCount) {
                    // Consume trailing spaces / '\r' up to '\n' or EOF.
                    while (true) {
                        int b = readByte();
                        if (b == -1 || b == '\n') {
                            return;
                        }
                    }
                }
            }
        }
    }

    private static final class FastWriter {
        private final byte[] buf = new byte[IO_BUF_SIZE];
        private int pos = 0;
        private final byte[] tmpDigits = new byte[12];

        void writeRect(int x, int y, int w, int h, byte[] labelBytes) throws IOException {
            // Worst case line length: 4 ints (4*11) + 4 commas + label + '\n'
            if (pos + 64 + labelBytes.length > buf.length) {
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
            int d = 0;
            while (v > 0) {
                int q = v / 10;
                tmpDigits[d++] = (byte) ('0' + (v - q * 10));
                v = q;
            }
            for (int i = d - 1; i >= 0; i--) {
                buf[pos++] = tmpDigits[i];
            }
        }

        void flush() throws IOException {
            if (pos > 0) {
                System.out.write(buf, 0, pos);
                pos = 0;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Reusable Primitive Rectangle Buffer
    // -------------------------------------------------------------------------

    private static final class RectBuffer {
        int[] x = new int[256];
        int[] y = new int[256];
        int[] w = new int[256];
        int[] h = new int[256];
        byte[] lbl = new byte[256];
        int size = 0;

        void clear() {
            size = 0;
        }

        void add(int rx, int ry, int rw, int rh, byte rLbl) {
            if (size == x.length) {
                int newCap = x.length << 1;
                x = Arrays.copyOf(x, newCap);
                y = Arrays.copyOf(y, newCap);
                w = Arrays.copyOf(w, newCap);
                h = Arrays.copyOf(h, newCap);
                lbl = Arrays.copyOf(lbl, newCap);
            }
            x[size] = rx;
            y[size] = ry;
            w[size] = rw;
            h[size] = rh;
            lbl[size] = rLbl;
            size++;
        }

        void emitAll(FastWriter out, byte[][] idToLabelBytes) throws IOException {
            for (int i = 0; i < size; i++) {
                out.writeRect(x[i], y[i], w[i], h[i], idToLabelBytes[lbl[i] & 0xFF]);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Compressor State & Reusable Scratch Buffers (Zero Per-Parent Allocation)
    // -------------------------------------------------------------------------

    private final byte[] grid;
    private final int xCount;
    private final int yCount;
    private final int parentX;
    private final int parentY;
    private final int numLabels;
    private final byte[][] idToLabelBytes;
    private final long deadlineNanos;

    // Scratch for ROW_RLE / COL_RLE
    private final int[] prevX, prevY, prevW, prevH;
    private final byte[] prevLbl;
    private final boolean[] prevMatched;
    private final int[] currX, currY, currW, currH;
    private final byte[] currLbl;
    private final int[] prevAtCoord;

    // Two reusable rectangle buffers for comparing alternatives
    private final RectBuffer bufA = new RectBuffer();
    private final RectBuffer bufB = new RectBuffer();

    // Scratch for GREEDY
    private boolean[] greedyUsed;
    private int[] greedyHeight;
    private int[] greedyStIdx;
    private int[] greedyStLeft;
    private int[] greedyLabelCounts;

    // Scratch for CHORD_MIS
    private boolean[] hCut;
    private boolean[] hCutBase;
    private boolean[] vCut;
    private boolean[] vCutBase;
    private boolean[] cellVisited;
    private byte[] vertLabel;
    private byte[] vertMissing;
    private boolean[] vertResolved;
    private int[] hChordAt;

    // Concave vertex lists grouped by label
    private int[] labelHead;
    private int[] cvGx, cvGy, cvNext;
    private byte[] cvMissing;

    // Per-label chord lists and bipartite Hopcroft-Karp scratch
    private int[] hC_x1, hC_x2, hC_y;
    private int[] vC_x, vC_y1, vC_y2;
    private int[] csrHead, csrTo, csrNext;
    private int[] matchH, matchV, distH, bfsQueue;
    private boolean[] visH, visV;

    Main(byte[] grid, int xCount, int yCount, int parentX, int parentY,
            int numLabels, byte[][] idToLabelBytes, long startNanos) {
        this.grid = grid;
        this.xCount = xCount;
        this.yCount = yCount;
        this.parentX = parentX;
        this.parentY = parentY;
        this.numLabels = numLabels;
        this.idToLabelBytes = idToLabelBytes;
        this.deadlineNanos = startNanos + TIME_BUDGET_NANOS;

        int maxAxis = Math.max(parentX, parentY);
        this.prevX = new int[maxAxis];
        this.prevY = new int[maxAxis];
        this.prevW = new int[maxAxis];
        this.prevH = new int[maxAxis];
        this.prevLbl = new byte[maxAxis];
        this.prevMatched = new boolean[maxAxis];
        this.currX = new int[maxAxis];
        this.currY = new int[maxAxis];
        this.currW = new int[maxAxis];
        this.currH = new int[maxAxis];
        this.currLbl = new byte[maxAxis];
        this.prevAtCoord = new int[maxAxis];
        Arrays.fill(this.prevAtCoord, -1);

        int parentCells = parentX * parentY;
        if (parentCells <= GREEDY_MAX_CELLS) {
            this.greedyUsed = new boolean[parentCells];
            this.greedyHeight = new int[parentX];
            this.greedyStIdx = new int[parentX + 1];
            this.greedyStLeft = new int[parentX + 1];
            this.greedyLabelCounts = new int[numLabels];
        }

        if (parentCells <= CHORD_MAX_CELLS && parentX >= 2 && parentY >= 2) {
            int hCutLen = (parentY + 1) * parentX;
            int vCutLen = parentY * (parentX + 1);
            int vertLen = (parentY + 1) * (parentX + 1);
            this.hCut = new boolean[hCutLen];
            this.hCutBase = new boolean[hCutLen];
            this.vCut = new boolean[vCutLen];
            this.vCutBase = new boolean[vCutLen];
            this.cellVisited = new boolean[parentCells];
            this.vertLabel = new byte[vertLen];
            this.vertMissing = new byte[vertLen];
            this.vertResolved = new boolean[vertLen];
            this.hChordAt = new int[vertLen];
            Arrays.fill(this.hChordAt, -1);

            this.labelHead = new int[numLabels];
            int maxCv = parentCells + 16;
            this.cvGx = new int[maxCv];
            this.cvGy = new int[maxCv];
            this.cvMissing = new byte[maxCv];
            this.cvNext = new int[maxCv];

            int maxChords = maxCv;
            this.hC_x1 = new int[maxChords];
            this.hC_x2 = new int[maxChords];
            this.hC_y = new int[maxChords];
            this.vC_x = new int[maxChords];
            this.vC_y1 = new int[maxChords];
            this.vC_y2 = new int[maxChords];
            this.csrHead = new int[maxChords];
            this.csrTo = new int[maxChords * 4];
            this.csrNext = new int[maxChords * 4];
            this.matchH = new int[maxChords];
            this.matchV = new int[maxChords];
            this.distH = new int[maxChords];
            this.bfsQueue = new int[maxChords];
            this.visH = new boolean[maxChords];
            this.visV = new boolean[maxChords];
        }
    }

    // -------------------------------------------------------------------------
    // Top-Level Parent Loop
    // -------------------------------------------------------------------------

    void compressAll(Algo algo, FastWriter out) throws IOException {
        int nx = xCount / parentX;
        int ny = yCount / parentY;

        for (int pyi = 0; pyi < ny; pyi++) {
            int py0 = pyi * parentY;
            for (int pxi = 0; pxi < nx; pxi++) {
                int px0 = pxi * parentX;

                // 1. Uniform parent fast-path: emit 1 rectangle immediately.
                byte first = grid[py0 * xCount + px0];
                if (isUniformParent(px0, py0, first)) {
                    out.writeRect(px0, py0, parentX, parentY, idToLabelBytes[first & 0xFF]);
                    continue;
                }

                // 2. 1D parent fast-path: exact optimal 1D RLE.
                if (parentY == 1) {
                    emitRow1D(px0, py0, out);
                    continue;
                }
                if (parentX == 1) {
                    emitCol1D(px0, py0, out);
                    continue;
                }

                // 3. Non-trivial 2D parent block.
                RectBuffer chosen;
                if (algo == Algo.ROW_RLE) {
                    runRowRLE(px0, py0, bufA);
                    chosen = bufA;
                } else if (algo == Algo.DUAL_RLE) {
                    chosen = runDualRLE(px0, py0);
                } else if (algo == Algo.GREEDY) {
                    if (greedyUsed != null && System.nanoTime() < deadlineNanos) {
                        runGreedy(px0, py0, bufA);
                        chosen = bufA;
                    } else {
                        chosen = runDualRLE(px0, py0);
                    }
                } else {
                    boolean tryBoth = (algo == Algo.CHORD_MIS_BEST);
                    if (hCut != null && System.nanoTime() < deadlineNanos) {
                        chosen = runChordMISWithFallback(px0, py0, tryBoth);
                    } else {
                        chosen = runDualRLE(px0, py0);
                    }
                }
                chosen.emitAll(out, idToLabelBytes);
            }
        }
    }

    private boolean isUniformParent(int px0, int py0, byte first) {
        for (int dy = 0; dy < parentY; dy++) {
            int rowOff = (py0 + dy) * xCount + px0;
            for (int dx = 0; dx < parentX; dx++) {
                if (grid[rowOff + dx] != first) {
                    return false;
                }
            }
        }
        return true;
    }

    private void emitRow1D(int px0, int py0, FastWriter out) throws IOException {
        int rowOff = py0 * xCount + px0;
        int dx = 0;
        while (dx < parentX) {
            byte lbl = grid[rowOff + dx];
            int w = 1;
            while (dx + w < parentX && grid[rowOff + dx + w] == lbl) {
                w++;
            }
            out.writeRect(px0 + dx, py0, w, 1, idToLabelBytes[lbl & 0xFF]);
            dx += w;
        }
    }

    private void emitCol1D(int px0, int py0, FastWriter out) throws IOException {
        int dy = 0;
        while (dy < parentY) {
            byte lbl = grid[(py0 + dy) * xCount + px0];
            int h = 1;
            while (dy + h < parentY && grid[(py0 + dy + h) * xCount + px0] == lbl) {
                h++;
            }
            out.writeRect(px0, py0 + dy, 1, h, idToLabelBytes[lbl & 0xFF]);
            dy += h;
        }
    }

    // -------------------------------------------------------------------------
    // Stage 1 & 2a: Row-wise and Column-wise RLE + Vertical/Horizontal Merging
    // -------------------------------------------------------------------------

    private void runRowRLE(int px0, int py0, RectBuffer out) {
        out.clear();
        int prevN = 0;

        for (int dy = 0; dy < parentY; dy++) {
            int rowOff = (py0 + dy) * xCount + px0;
            int currN = 0;
            int dx = 0;
            while (dx < parentX) {
                byte lbl = grid[rowOff + dx];
                int w = 1;
                while (dx + w < parentX && grid[rowOff + dx + w] == lbl) {
                    w++;
                }
                int pi = prevAtCoord[dx];
                if (pi >= 0 && prevW[pi] == w && prevLbl[pi] == lbl) {
                    currX[currN] = prevX[pi];
                    currY[currN] = prevY[pi];
                    currW[currN] = w;
                    currH[currN] = prevH[pi] + 1;
                    currLbl[currN] = lbl;
                    prevMatched[pi] = true;
                } else {
                    currX[currN] = px0 + dx;
                    currY[currN] = py0 + dy;
                    currW[currN] = w;
                    currH[currN] = 1;
                    currLbl[currN] = lbl;
                }
                currN++;
                dx += w;
            }

            // Emit closed rectangles from previous row and clear prevAtCoord.
            for (int i = 0; i < prevN; i++) {
                prevAtCoord[prevX[i] - px0] = -1;
                if (!prevMatched[i]) {
                    out.add(prevX[i], prevY[i], prevW[i], prevH[i], prevLbl[i]);
                }
            }

            // Copy curr -> prev and populate prevAtCoord.
            for (int i = 0; i < currN; i++) {
                prevX[i] = currX[i];
                prevY[i] = currY[i];
                prevW[i] = currW[i];
                prevH[i] = currH[i];
                prevLbl[i] = currLbl[i];
                prevMatched[i] = false;
                prevAtCoord[currX[i] - px0] = i;
            }
            prevN = currN;
        }

        for (int i = 0; i < prevN; i++) {
            prevAtCoord[prevX[i] - px0] = -1;
            out.add(prevX[i], prevY[i], prevW[i], prevH[i], prevLbl[i]);
        }
    }

    private void runColRLE(int px0, int py0, RectBuffer out) {
        out.clear();
        int prevN = 0;

        for (int dx = 0; dx < parentX; dx++) {
            int colOff = px0 + dx;
            int currN = 0;
            int dy = 0;
            while (dy < parentY) {
                byte lbl = grid[(py0 + dy) * xCount + colOff];
                int h = 1;
                while (dy + h < parentY && grid[(py0 + dy + h) * xCount + colOff] == lbl) {
                    h++;
                }
                int pi = prevAtCoord[dy];
                if (pi >= 0 && prevH[pi] == h && prevLbl[pi] == lbl) {
                    currX[currN] = prevX[pi];
                    currY[currN] = prevY[pi];
                    currW[currN] = prevW[pi] + 1;
                    currH[currN] = h;
                    currLbl[currN] = lbl;
                    prevMatched[pi] = true;
                } else {
                    currX[currN] = px0 + dx;
                    currY[currN] = py0 + dy;
                    currW[currN] = 1;
                    currH[currN] = h;
                    currLbl[currN] = lbl;
                }
                currN++;
                dy += h;
            }

            for (int i = 0; i < prevN; i++) {
                prevAtCoord[prevY[i] - py0] = -1;
                if (!prevMatched[i]) {
                    out.add(prevX[i], prevY[i], prevW[i], prevH[i], prevLbl[i]);
                }
            }

            for (int i = 0; i < currN; i++) {
                prevX[i] = currX[i];
                prevY[i] = currY[i];
                prevW[i] = currW[i];
                prevH[i] = currH[i];
                prevLbl[i] = currLbl[i];
                prevMatched[i] = false;
                prevAtCoord[currY[i] - py0] = i;
            }
            prevN = currN;
        }

        for (int i = 0; i < prevN; i++) {
            prevAtCoord[prevY[i] - py0] = -1;
            out.add(prevX[i], prevY[i], prevW[i], prevH[i], prevLbl[i]);
        }
    }

    private RectBuffer runDualRLE(int px0, int py0) {
        runRowRLE(px0, py0, bufA);
        runColRLE(px0, py0, bufB);
        return (bufA.size <= bufB.size) ? bufA : bufB;
    }

    // -------------------------------------------------------------------------
    // Stage 2b: Greedy Largest-Area Monochromatic Rectangle Extraction
    // -------------------------------------------------------------------------

    private void runGreedy(int px0, int py0, RectBuffer out) {
        out.clear();
        int W = parentX;
        int H = parentY;
        int total = W * H;
        Arrays.fill(greedyUsed, 0, total, false);
        Arrays.fill(greedyLabelCounts, 0, numLabels, 0);

        for (int dy = 0; dy < H; dy++) {
            int rowOff = (py0 + dy) * xCount + px0;
            for (int dx = 0; dx < W; dx++) {
                greedyLabelCounts[grid[rowOff + dx] & 0xFF]++;
            }
        }

        int remaining = total;
        while (remaining > 0) {
            int bestArea = 0;
            int bestX = 0, bestY = 0, bestW = 0, bestH = 0;
            byte bestLbl = 0;

            for (int lbl = 0; lbl < numLabels; lbl++) {
                if (greedyLabelCounts[lbl] <= bestArea) {
                    continue;
                }
                Arrays.fill(greedyHeight, 0, W, 0);
                for (int dy = 0; dy < H; dy++) {
                    int rowOff = (py0 + dy) * xCount + px0;
                    int usedOff = dy * W;
                    int sp = 0;
                    for (int dx = 0; dx <= W; dx++) {
                        int curH;
                        if (dx < W && !greedyUsed[usedOff + dx] && (grid[rowOff + dx] & 0xFF) == lbl) {
                            curH = greedyHeight[dx] + 1;
                            greedyHeight[dx] = curH;
                        } else {
                            if (dx < W) {
                                greedyHeight[dx] = 0;
                            }
                            curH = 0;
                        }
                        int startX = dx;
                        while (sp > 0 && greedyStIdx[sp - 1] > curH) {
                            sp--;
                            int h = greedyStIdx[sp];
                            int left = greedyStLeft[sp];
                            int w = dx - left;
                            int area = w * h;
                            if (area > bestArea) {
                                bestArea = area;
                                bestX = left;
                                bestY = dy - h + 1;
                                bestW = w;
                                bestH = h;
                                bestLbl = (byte) lbl;
                            }
                            startX = left;
                        }
                        if (curH > 0 && (sp == 0 || greedyStIdx[sp - 1] < curH)) {
                            greedyStIdx[sp] = curH;
                            greedyStLeft[sp] = startX;
                            sp++;
                        }
                    }
                }
            }

            out.add(px0 + bestX, py0 + bestY, bestW, bestH, bestLbl);
            for (int dy = bestY; dy < bestY + bestH; dy++) {
                int usedOff = dy * W;
                for (int dx = bestX; dx < bestX + bestW; dx++) {
                    greedyUsed[usedOff + dx] = true;
                }
            }
            remaining -= bestArea;
            greedyLabelCounts[bestLbl & 0xFF] -= bestArea;
        }
    }

    // -------------------------------------------------------------------------
    // Stage 2c: Cogrid-Chord MIS (Ferrari-Sankar-Sklansky + Hopcroft-Karp + Konig)
    // -------------------------------------------------------------------------

    private RectBuffer runChordMISWithFallback(int px0, int py0, boolean tryBothUnresolved) {
        if (!buildChordBase(px0, py0)) {
            return runDualRLE(px0, py0);
        }

        // First orientation: vertical rays for unresolved concave vertices.
        boolean okV = extractWithUnresolvedRays(px0, py0, true, bufA);
        if (!okV) {
            return runDualRLE(px0, py0);
        }
        if (!tryBothUnresolved) {
            return bufA;
        }

        RectBuffer best = bufA;
        if (lastHadUnresolved) {
            System.arraycopy(hCutBase, 0, hCut, 0, (parentY + 1) * parentX);
            System.arraycopy(vCutBase, 0, vCut, 0, parentY * (parentX + 1));
            boolean okH = extractWithUnresolvedRays(px0, py0, false, bufB);
            if (okH && bufB.size < best.size) {
                best = bufB;
            }
            if (best.size > 4) {
                RectBuffer other = (best == bufA) ? bufB : bufA;
                runRowRLE(px0, py0, other);
                if (other.size < best.size) {
                    best = other;
                }
                other = (best == bufA) ? bufB : bufA;
                runColRLE(px0, py0, other);
                if (other.size < best.size) {
                    best = other;
                }
            }
        }
        return best;
    }

    private boolean lastHadUnresolved;

    /**
     * Computes natural label-boundary cuts and selects the Maximum Independent Set
     * of non-intersecting cogrid chords per label. Saves the post-MIS cuts into
     * hCutBase / vCutBase so unresolved-ray orientation can be tried cleanly.
     */
    private boolean buildChordBase(int px0, int py0) {
        int W = parentX;
        int H = parentY;
        int hCutLen = (H + 1) * W;
        int vCutLen = H * (W + 1);
        int vertStride = W + 1;
        int vertLen = (H + 1) * vertStride;

        Arrays.fill(hCut, 0, hCutLen, false);
        Arrays.fill(vCut, 0, vCutLen, false);
        Arrays.fill(vertLabel, 0, vertLen, (byte) -1);
        Arrays.fill(vertResolved, 0, vertLen, false);
        Arrays.fill(labelHead, 0, numLabels, -1);

        // 1. Initialize natural horizontal & vertical boundaries between different labels.
        for (int dy = 1; dy < H; dy++) {
            int rowBelow = (py0 + dy - 1) * xCount + px0;
            int rowAbove = (py0 + dy) * xCount + px0;
            int hOff = dy * W;
            for (int dx = 0; dx < W; dx++) {
                hCut[hOff + dx] = (grid[rowBelow + dx] != grid[rowAbove + dx]);
            }
        }
        for (int dy = 0; dy < H; dy++) {
            int rowOff = (py0 + dy) * xCount + px0;
            int vOff = dy * vertStride;
            for (int dx = 1; dx < W; dx++) {
                vCut[vOff + dx] = (grid[rowOff + dx - 1] != grid[rowOff + dx]);
            }
        }

        // 2. Scan interior grid vertices (1..W-1, 1..H-1) for concave vertices (3 of 4 cells match L).
        int cvCount = 0;
        for (int gy = 1; gy < H; gy++) {
            int rBelow = (py0 + gy - 1) * xCount + px0;
            int rAbove = (py0 + gy) * xCount + px0;
            int vIdxBase = gy * vertStride;
            for (int gx = 1; gx < W; gx++) {
                byte bl = grid[rBelow + gx - 1];
                byte br = grid[rBelow + gx];
                byte tl = grid[rAbove + gx - 1];
                byte tr = grid[rAbove + gx];

                byte concLbl = -1;
                byte missing = -1;
                if (br == tl && br == tr && bl != br) {
                    concLbl = br;
                    missing = 0; // BL missing -> right + up rays
                } else if (bl == tl && bl == tr && br != bl) {
                    concLbl = bl;
                    missing = 1; // BR missing -> left + up rays
                } else if (bl == br && bl == tr && tl != bl) {
                    concLbl = bl;
                    missing = 2; // TL missing -> right + down rays
                } else if (bl == br && bl == tl && tr != bl) {
                    concLbl = bl;
                    missing = 3; // TR missing -> left + down rays
                }

                if (concLbl >= 0) {
                    int vIdx = vIdxBase + gx;
                    vertLabel[vIdx] = concLbl;
                    vertMissing[vIdx] = missing;

                    int li = concLbl & 0xFF;
                    cvGx[cvCount] = gx;
                    cvGy[cvCount] = gy;
                    cvMissing[cvCount] = missing;
                    cvNext[cvCount] = labelHead[li];
                    labelHead[li] = cvCount;
                    cvCount++;
                }
            }
        }

        // 3. For each label with concave vertices, find cogrid chords & compute MIS via Hopcroft-Karp + Konig.
        for (int li = 0; li < numLabels; li++) {
            if (labelHead[li] == -1) {
                continue;
            }
            byte lbl = (byte) li;
            int hCount = 0;
            int vCount = 0;

            for (int ci = labelHead[li]; ci != -1; ci = cvNext[ci]) {
                int gx = cvGx[ci];
                int gy = cvGy[ci];
                byte miss = cvMissing[ci];

                // Horizontal chord starting rightward from (gx, gy): miss == 0 (BL) or 2 (TL).
                if ((miss & 1) == 0) {
                    int x = gx;
                    int rBelow = (py0 + gy - 1) * xCount + px0;
                    int rAbove = (py0 + gy) * xCount + px0;
                    while (x < W && grid[rBelow + x] == lbl && grid[rAbove + x] == lbl) {
                        x++;
                    }
                    if (x < W) {
                        int endV = gy * vertStride + x;
                        if (vertLabel[endV] == lbl && (vertMissing[endV] & 1) == 1) {
                            hC_x1[hCount] = gx;
                            hC_x2[hCount] = x;
                            hC_y[hCount] = gy;
                            hCount++;
                        }
                    }
                }

                // Vertical chord starting upward from (gx, gy): miss == 0 (BL) or 1 (BR).
                if (miss < 2) {
                    int y = gy;
                    while (y < H && grid[(py0 + y) * xCount + px0 + gx - 1] == lbl
                            && grid[(py0 + y) * xCount + px0 + gx] == lbl) {
                        y++;
                    }
                    if (y < H) {
                        int endV = y * vertStride + gx;
                        if (vertLabel[endV] == lbl && vertMissing[endV] >= 2) {
                            vC_x[vCount] = gx;
                            vC_y1[vCount] = gy;
                            vC_y2[vCount] = y;
                            vCount++;
                        }
                    }
                }
            }

            if (hCount == 0 && vCount == 0) {
                continue;
            }
            if (hCount == 0) {
                for (int vi = 0; vi < vCount; vi++) {
                    applyVerticalChord(vC_x[vi], vC_y1[vi], vC_y2[vi], vertStride);
                }
                continue;
            }
            if (vCount == 0) {
                for (int hi = 0; hi < hCount; hi++) {
                    applyHorizontalChord(hC_x1[hi], hC_x2[hi], hC_y[hi], W, vertStride);
                }
                continue;
            }

            // Paint horizontal chords on grid vertices to discover H-V intersections in O(sum lengths).
            for (int hi = 0; hi < hCount; hi++) {
                int base = hC_y[hi] * vertStride;
                int x1 = hC_x1[hi];
                int x2 = hC_x2[hi];
                for (int x = x1; x <= x2; x++) {
                    hChordAt[base + x] = hi;
                }
            }

            Arrays.fill(csrHead, 0, hCount, -1);
            int edgeCount = 0;
            for (int vi = 0; vi < vCount; vi++) {
                int x = vC_x[vi];
                int y1 = vC_y1[vi];
                int y2 = vC_y2[vi];
                for (int y = y1; y <= y2; y++) {
                    int hi = hChordAt[y * vertStride + x];
                    if (hi >= 0) {
                        if (edgeCount == csrTo.length) {
                            int newCap = csrTo.length << 1;
                            csrTo = Arrays.copyOf(csrTo, newCap);
                            csrNext = Arrays.copyOf(csrNext, newCap);
                        }
                        csrTo[edgeCount] = vi;
                        csrNext[edgeCount] = csrHead[hi];
                        csrHead[hi] = edgeCount++;
                    }
                }
            }

            // Clear painted hChordAt entries cleanly.
            for (int hi = 0; hi < hCount; hi++) {
                int base = hC_y[hi] * vertStride;
                int x1 = hC_x1[hi];
                int x2 = hC_x2[hi];
                for (int x = x1; x <= x2; x++) {
                    hChordAt[base + x] = -1;
                }
            }

            // Hopcroft-Karp maximum bipartite matching between H-chords and V-chords.
            Arrays.fill(matchH, 0, hCount, -1);
            Arrays.fill(matchV, 0, vCount, -1);
            while (hkBfs(hCount)) {
                for (int hi = 0; hi < hCount; hi++) {
                    if (matchH[hi] == -1) {
                        hkDfs(hi);
                    }
                }
            }

            // Konig's MIS via alternating-path BFS from unmatched H vertices.
            Arrays.fill(visH, 0, hCount, false);
            Arrays.fill(visV, 0, vCount, false);
            int qHead = 0, qTail = 0;
            for (int hi = 0; hi < hCount; hi++) {
                if (matchH[hi] == -1) {
                    visH[hi] = true;
                    bfsQueue[qTail++] = hi;
                }
            }
            while (qHead < qTail) {
                int hi = bfsQueue[qHead++];
                for (int e = csrHead[hi]; e != -1; e = csrNext[e]) {
                    int vi = csrTo[e];
                    if (matchH[hi] != vi && !visV[vi]) {
                        visV[vi] = true;
                        int nextH = matchV[vi];
                        if (nextH != -1 && !visH[nextH]) {
                            visH[nextH] = true;
                            bfsQueue[qTail++] = nextH;
                        }
                    }
                }
            }

            // Apply MIS: H-chords with visH[hi] == true and V-chords with visV[vi] == false.
            for (int hi = 0; hi < hCount; hi++) {
                if (visH[hi]) {
                    applyHorizontalChord(hC_x1[hi], hC_x2[hi], hC_y[hi], W, vertStride);
                }
            }
            for (int vi = 0; vi < vCount; vi++) {
                if (!visV[vi]) {
                    applyVerticalChord(vC_x[vi], vC_y1[vi], vC_y2[vi], vertStride);
                }
            }
        }

        // Save post-MIS cut state so we can test vertical vs horizontal unresolved rays.
        System.arraycopy(hCut, 0, hCutBase, 0, hCutLen);
        System.arraycopy(vCut, 0, vCutBase, 0, vCutLen);
        return true;
    }

    private void applyHorizontalChord(int x1, int x2, int gy, int W, int vertStride) {
        int hOff = gy * W;
        for (int x = x1; x < x2; x++) {
            hCut[hOff + x] = true;
        }
        vertResolved[gy * vertStride + x1] = true;
        vertResolved[gy * vertStride + x2] = true;
    }

    private void applyVerticalChord(int gx, int y1, int y2, int vertStride) {
        for (int y = y1; y < y2; y++) {
            vCut[y * vertStride + gx] = true;
        }
        vertResolved[y1 * vertStride + gx] = true;
        vertResolved[y2 * vertStride + gx] = true;
    }

    private boolean hkBfs(int hCount) {
        int qHead = 0, qTail = 0;
        for (int hi = 0; hi < hCount; hi++) {
            if (matchH[hi] == -1) {
                distH[hi] = 0;
                bfsQueue[qTail++] = hi;
            } else {
                distH[hi] = -1;
            }
        }
        boolean foundAugmenting = false;
        while (qHead < qTail) {
            int hi = bfsQueue[qHead++];
            int dNext = distH[hi] + 1;
            for (int e = csrHead[hi]; e != -1; e = csrNext[e]) {
                int vi = csrTo[e];
                int nextH = matchV[vi];
                if (nextH == -1) {
                    foundAugmenting = true;
                } else if (distH[nextH] == -1) {
                    distH[nextH] = dNext;
                    bfsQueue[qTail++] = nextH;
                }
            }
        }
        return foundAugmenting;
    }

    private boolean hkDfs(int hi) {
        int dNext = distH[hi] + 1;
        for (int e = csrHead[hi]; e != -1; e = csrNext[e]) {
            int vi = csrTo[e];
            int nextH = matchV[vi];
            if (nextH == -1 || (distH[nextH] == dNext && hkDfs(nextH))) {
                matchH[hi] = vi;
                matchV[vi] = hi;
                return true;
            }
        }
        distH[hi] = -1;
        return false;
    }

    private boolean extractWithUnresolvedRays(int px0, int py0, boolean verticalRays, RectBuffer out) {
        int W = parentX;
        int H = parentY;
        int vertStride = W + 1;

        // Shoot rays from remaining unresolved concave vertices.
        lastHadUnresolved = false;
        for (int li = 0; li < numLabels; li++) {
            for (int ci = labelHead[li]; ci != -1; ci = cvNext[ci]) {
                int gx = cvGx[ci];
                int gy = cvGy[ci];
                int vIdx = gy * vertStride + gx;
                if (vertResolved[vIdx]) {
                    continue;
                }
                lastHadUnresolved = true;
                byte miss = cvMissing[ci];
                if (verticalRays) {
                    if (miss < 2) {
                        // Shoot UP from gy until parent boundary or full horizontal cut at nextY.
                        for (int y = gy; y < H; y++) {
                            vCut[y * vertStride + gx] = true;
                            int nextY = y + 1;
                            if (nextY == H || (hCut[nextY * W + gx - 1] && hCut[nextY * W + gx])) {
                                break;
                            }
                        }
                    } else {
                        // Shoot DOWN from gy - 1 until parent boundary or full horizontal cut at y.
                        for (int y = gy - 1; y >= 0; y--) {
                            vCut[y * vertStride + gx] = true;
                            if (y == 0 || (hCut[y * W + gx - 1] && hCut[y * W + gx])) {
                                break;
                            }
                        }
                    }
                } else {
                    if ((miss & 1) == 0) {
                        // Shoot RIGHT from gx until parent boundary or full vertical cut at nextX.
                        for (int x = gx; x < W; x++) {
                            hCut[gy * W + x] = true;
                            int nextX = x + 1;
                            if (nextX == W || (vCut[(gy - 1) * vertStride + nextX] && vCut[gy * vertStride + nextX])) {
                                break;
                            }
                        }
                    } else {
                        // Shoot LEFT from gx - 1 until parent boundary or full vertical cut at x.
                        for (int x = gx - 1; x >= 0; x--) {
                            hCut[gy * W + x] = true;
                            if (x == 0 || (vCut[(gy - 1) * vertStride + x] && vCut[gy * vertStride + x])) {
                                break;
                            }
                        }
                    }
                }
            }
        }

        // Extract maximal cut-bounded rectangles and verify partition invariants.
        out.clear();
        Arrays.fill(cellVisited, 0, W * H, false);
        int covered = 0;

        for (int y = 0; y < H; y++) {
            int cellRow = y * W;
            int gridRow = (py0 + y) * xCount + px0;
            int vRow = y * vertStride;
            for (int x = 0; x < W; x++) {
                if (cellVisited[cellRow + x]) {
                    continue;
                }
                byte lbl = grid[gridRow + x];
                int w = 1;
                while (x + w < W && !vCut[vRow + x + w]) {
                    w++;
                }
                int h = 1;
                while (y + h < H) {
                    int hOff = (y + h) * W;
                    boolean blocked = false;
                    for (int xx = x; xx < x + w; xx++) {
                        if (hCut[hOff + xx]) {
                            blocked = true;
                            break;
                        }
                    }
                    if (blocked) {
                        break;
                    }
                    h++;
                }

                // Mark cells visited while verifying monochromaticity and disjointness.
                for (int yy = y; yy < y + h; yy++) {
                    int cOff = yy * W;
                    int gOff = (py0 + yy) * xCount + px0;
                    for (int xx = x; xx < x + w; xx++) {
                        if (cellVisited[cOff + xx] || grid[gOff + xx] != lbl) {
                            return false; // Safety invariant guard: fall back cleanly to DUAL_RLE.
                        }
                        cellVisited[cOff + xx] = true;
                    }
                }
                covered += w * h;
                out.add(px0 + x, py0 + y, w, h, lbl);
            }
        }

        return covered == W * H;
    }

    // -------------------------------------------------------------------------
    // Input Parsing & Entry Point
    // -------------------------------------------------------------------------

    public static void main(String[] args) throws Exception {
        long startNanos = System.nanoTime();
        Algo algo = Algo.CHORD_MIS_BEST;
        for (String arg : args) {
            if (arg.startsWith("--algo=")) {
                algo = Algo.valueOf(arg.substring("--algo=".length()));
            }
        }

        FastReader reader = new FastReader(System.in);
        String header = reader.nextLine();
        if (header == null) {
            return;
        }
        String[] hdr = header.trim().split(",");
        int xCount = Integer.parseInt(hdr[0].trim());
        int yCount = Integer.parseInt(hdr[1].trim());
        int zCount = Integer.parseInt(hdr[2].trim());
        int parentX = Integer.parseInt(hdr[3].trim());
        int parentY = Integer.parseInt(hdr[4].trim());
        int parentZ = Integer.parseInt(hdr[5].trim());
        if (zCount != 1 || parentZ != 1) {
            throw new IllegalArgumentException("Only 2D models (z_count=1, parent_z=1) are supported.");
        }

        byte[] tagToId = new byte[128];
        Arrays.fill(tagToId, (byte) -1);
        byte[][] idToLabelBytes = new byte[64][];
        int numLabels = 0;

        while (true) {
            String line = reader.nextLine();
            if (line == null || line.trim().isEmpty()) {
                break;
            }
            int comma = line.indexOf(',');
            String tagStr = line.substring(0, comma).trim();
            String label = trimTrailingWhitespace(line.substring(comma + 1));
            char tagChar = tagStr.charAt(0);
            if (numLabels == idToLabelBytes.length) {
                idToLabelBytes = Arrays.copyOf(idToLabelBytes, numLabels * 2);
            }
            int id = numLabels++;
            idToLabelBytes[id] = label.getBytes(StandardCharsets.UTF_8);
            tagToId[tagChar] = (byte) id;
        }

        byte[] grid = new byte[xCount * yCount];
        for (int y = 0; y < yCount; y++) {
            reader.readGridRow(tagToId, grid, y * xCount, xCount, y);
        }

        Main compressor = new Main(grid, xCount, yCount, parentX, parentY,
                numLabels, idToLabelBytes, startNanos);
        FastWriter writer = new FastWriter();
        compressor.compressAll(algo, writer);
        writer.flush();
    }

    private static String trimTrailingWhitespace(String s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }
}
