package cc.wuersan008.smprintserver;

import java.io.ByteArrayOutputStream;

/**
 * Streaming ESC/POS front-end for the Sunmi printer service.
 *
 * The P1's built-in "printer service" understands a useful subset of ESC/POS through
 * {@code IWoyouService.sendRAWData()}, but it treats anything it does not recognise as text
 * (or aborts the rest of the chunk).  Real-world clients (RawBT, Loyverse POS, generic
 * Epson/Star drivers) send status queries, code page switches, page-mode commands and
 * other things the Sunmi parser has never seen.  This class:
 *
 *  - splits the byte stream into complete commands (so chunks can be forwarded safely),
 *  - answers real-time status queries (DLE EOT, GS r, GS I, GS ( H ...) itself,
 *  - drops or neutralises commands the Sunmi parser would otherwise print as garbage,
 *  - normalises code page switches so non-ASCII text renders correctly,
 *  - converts old ESC i / ESC m cuts into GS V cuts.
 *
 * It is deliberately pure Java (no Android imports) so it can be unit-tested on the host.
 */
public final class EscPosProcessor {

    public interface Sink {
        /** Complete, normalised ESC/POS bytes ready for sendRAWData(). May be called many times. */
        void onPrintData(byte[] data);

        /** Bytes that must be written back to the client (status replies). */
        void onStatusResponse(byte[] response);

        /** Human readable event for the activity log. */
        void onEvent(String event);
    }

    private static final int MAX_COMMAND = 4 * 1024 * 1024;
    private static final int MAX_BUFFER = MAX_COMMAND + 65536;
    private static final int MAX_BARCODE = 512;

    private static final byte ESC = 0x1B;
    private static final byte FS = 0x1C;
    private static final byte GS = 0x1D;
    private static final byte DLE = 0x10;
    private static final byte US = 0x1F;

    private final Sink sink;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
    private final ByteArrayOutputStream resp = new ByteArrayOutputStream(32);

    private byte[] buf = new byte[8192];
    private int len = 0;
    private int pos = 0;

    /** Last known Sunmi printer state (1 = normal, 4 = out of paper, ...). */
    private volatile int printerState = 1;
    private volatile String printerSerial = "";

    /** Sunmi service text-mode state, tracked so we can normalise ESC t / FS C. */
    private boolean singleByteMode = false; // Sunmi default is multibyte GB18030

    /** Automatic Status Back mask (GS a n), 0 = disabled. */
    private int asbMask = 0;

    /** Optional raster buffer for GS ( L graphics (function 112 -> 50). */
    private byte[] graphicsBuffer;
    private int graphicsWidth;
    private int graphicsHeight;

    /** Downloaded bit image from GS * x y data, printed later by GS / m. */
    private byte[] downloadData;
    private int downloadX;
    private int downloadY;

    /** Emulate the Bixolon SPP-R210 handshake used by SumUp Business. */
    private boolean bixolonMode = false;

    /** Bixolon "BS C R" RLE image transfer state (store header, RLE stream, print trailer). */
    private ByteArrayOutputStream bixolonRleRaw;
    private int bixolonRleWidth;
    private int bixolonRleHeight;
    private int bixolonRleRowBytes;
    private int bixolonRleRemaining;

    public EscPosProcessor(Sink sink) {
        this.sink = sink;
    }

    public synchronized void setBixolonMode(boolean enabled) {
        this.bixolonMode = enabled;
    }

    public synchronized void setPrinterState(int state) {
        if (state <= 0) return;
        int old = this.printerState;
        this.printerState = state;
        if (asbMask != 0 && statusChanged(old, state, asbMask)) {
            sendImmediate(automaticStatusBytes());
        }
    }

    public synchronized void setPrinterSerial(String serial) {
        this.printerSerial = serial == null ? "" : serial;
    }

    public synchronized void reset() {
        len = 0;
        pos = 0;
        out.reset();
        resp.reset();
        singleByteMode = false;
        asbMask = 0;
        graphicsBuffer = null;
        downloadData = null;
        bixolonRleRaw = null;
        bixolonRleRemaining = 0;
    }

    /** Feed raw bytes from the Bluetooth socket. */
    public synchronized void feed(byte[] data, int off, int count) {
        if (count <= 0) return;
        appendBuf(data, off, count);
        pos = 0;
        while (pos < len) {
            if (!parseOne()) {
                break;
            }
            // Flush between commands so a huge job is streamed instead of buffered, while a
            // single command is never cut at an arbitrary boundary (except >256 KB rasters,
            // which the Sunmi service stitches back together via its headData path).
            if (out.size() >= 128 * 1024) {
                flushOut();
            }
        }
        compact();
        flushOut();
        flushResp();
    }

    /** Called when the client disconnects; incomplete trailing data is discarded. */
    public synchronized void finish() {
        len = 0;
        pos = 0;
        out.reset();
        resp.reset();
        asbMask = 0;
        graphicsBuffer = null;
        downloadData = null;
        bixolonRleRaw = null;
        bixolonRleRemaining = 0;
    }

    private void appendBuf(byte[] data, int off, int count) {
        if (len + count > buf.length) {
            int wanted = Math.max(buf.length * 2, len + count + 16);
            if (wanted > MAX_BUFFER) wanted = MAX_BUFFER;
            byte[] nb = new byte[wanted];
            System.arraycopy(buf, 0, nb, 0, len);
            buf = nb;
        }
        int can = Math.min(count, buf.length - len);
        System.arraycopy(data, off, buf, len, can);
        len += can;
        if (can < count && len >= 2) {
            // Runaway stream with no command boundary. Drop a byte so we can resynchronise.
            System.arraycopy(buf, 1, buf, 0, len - 1);
            len--;
        }
    }

    private void compact() {
        if (pos > 0) {
            int remain = len - pos;
            if (remain > 0) System.arraycopy(buf, pos, buf, 0, remain);
            len = remain;
            pos = 0;
        }
    }

    private void flushOut() {
        if (out.size() == 0) return;
        byte[] all = out.toByteArray();
        out.reset();
        // Keep binder transactions comfortably below the 1 MB limit. Multi-chunk commands
        // (raster images) are stitched back together by the Sunmi service automatically.
        int max = 256 * 1024;
        for (int i = 0; i < all.length; i += max) {
            int n = Math.min(max, all.length - i);
            byte[] chunk = new byte[n];
            System.arraycopy(all, i, chunk, 0, n);
            sink.onPrintData(chunk);
        }
    }

    private void flushResp() {
        if (resp.size() == 0) return;
        byte[] b = resp.toByteArray();
        resp.reset();
        sink.onStatusResponse(b);
    }

    private void sendImmediate(byte[] data) {
        sink.onStatusResponse(data);
    }

    private void event(String s) {
        sink.onEvent(s);
    }

    // ---------------------------------------------------------------------------------------
    // Parser helpers
    // ---------------------------------------------------------------------------------------

    private boolean need(int n) {
        return len - pos >= n;
    }

    private int u8(int idx) {
        return buf[pos + idx] & 0xFF;
    }

    private int u16(int idx) {
        return u8(idx) | (u8(idx + 1) << 8);
    }

    private void pass(int n) {
        out.write(buf, pos, n);
        pos += n;
    }

    private void drop(int n) {
        pos += n;
    }

    private void writeCut(int mode) {
        out.write(GS);
        out.write(0x56);
        out.write(mode);
        event("CUT");
    }

    private boolean parseOne() {
        if (bixolonMode) {
            if (bixolonRleRemaining > 0) {
                return parseBixolonRleData();
            }
            int b = buf[pos] & 0xFF;
            if (b == 0x08) {
                if (!need(3)) return false;
                if (u8(1) == 0x43 && u8(2) == 0x52) {
                    if (!need(4)) return false;
                    int sub = u8(3);
                    if (sub == 0xFF) {
                        if (!need(5)) return false;
                        drop(5);
                        return true;
                    }
                    // Any other byte is the slice index (0, 1, ...). It is not a mode byte.
                    if (!need(12)) return false;
                    int width = u16(8);
                    int height = u16(10);
                    int rowBytes = (width + 7) / 8;
                    long rawSize = (long) rowBytes * height;
                    drop(12);
                    if (width <= 0 || height <= 0 || rowBytes <= 0 || rawSize <= 0
                            || rawSize > MAX_COMMAND) {
                        return true;
                    }
                    bixolonRleWidth = width;
                    bixolonRleHeight = height;
                    bixolonRleRowBytes = rowBytes;
                    bixolonRleRaw = new ByteArrayOutputStream((int) rawSize);
                    bixolonRleRemaining = (int) rawSize;
                    event("RLE_START " + width + "x" + height);
                    return true;
                }
            }
            // The Bixolon driver sends a 256-byte security/authentication blob right after
            // validation. It is not printable ESC/POS; discard it before it can reach Sunmi.
            if (b == 0x1B && len - pos >= 2 && u8(1) == 0x1D) {
                final int[] prefix = {0x1B, 0x1D, 0x53, 0x1C, 0x7A, 0x11};
                int avail = len - pos;
                int check = Math.min(avail, prefix.length);
                boolean prefixOk = true;
                for (int i = 0; i < check; i++) {
                    if ((buf[pos + i] & 0xFF) != prefix[i]) {
                        prefixOk = false;
                        break;
                    }
                }
                if (prefixOk) {
                    if (avail < prefix.length) return false;
                    if (len - pos < 256) return false;
                    drop(256);
                    event("SECURITY_BLOB");
                    return true;
                }
            }
        }
        int b = buf[pos] & 0xFF;
        switch (b) {
            case 0x1B: return parseEsc();
            case 0x1C: return parseFs();
            case 0x1D: return parseGs();
            case 0x10: return parseDle();
            case 0x1F: return parseUs();
            case 0x09:
            case 0x0A:
            case 0x0D:
                out.write(b);
                pos++;
                return true;
            case 0x0C: // FF: flush line
                out.write(0x0A);
                pos++;
                return true;
            default:
                if (b >= 0x20) {
                    out.write(b);
                    pos++;
                    return true;
                }
                // NUL, BS, CAN, SO, SI, ... have no meaning for us
                pos++;
                return true;
        }
    }

    // ---------------------------------------------------------------------------------------
    // ESC
    // ---------------------------------------------------------------------------------------

    private boolean parseEsc() {
        if (!need(2)) return false;
        int c = u8(1);
        switch (c) {
            case 0x40: // ESC @ init
                singleByteMode = false;
                asbMask = 0;
                graphicsBuffer = null;
                pass(2);
                event("INIT");
                return true;
            case 0x32: // ESC 2 default line spacing (2 bytes)
                pass(2);
                return true;
            case 0x69: // ESC i full cut
            case 0x6D: // ESC m partial cut
                drop(2);
                writeCut(0);
                return true;
            case 0x4C: // ESC L enter page mode
            case 0x53: // ESC S select standard mode
            case 0x3C: // ESC < return home
            case 0x0C: // ESC FF
                drop(2);
                return true;
            case 0x24: // ESC $ nL nH
            case 0x5C: // ESC \ nL nH
                if (!need(4)) return false;
                pass(4);
                return true;
            case 0x42: // ESC B n t buzzer (4 bytes)
                if (!need(4)) return false;
                drop(4);
                return true;
            case 0x63: // ESC c m n
                if (!need(4)) return false;
                drop(4);
                return true;
            case 0x70: // ESC p m t1 t2 cash drawer (no drawer on P1)
                if (!need(5)) return false;
                drop(5);
                event("DRAWER");
                return true;
            case 0x57: // ESC W xL xH yL yH dxL dxH dyL dyH (10 bytes, page mode)
                if (!need(10)) return false;
                drop(10);
                return true;
            case 0x44: // ESC D n1..nk NUL
                return parseEscTabStops();
            case 0x2A: // ESC * m nL nH data
                return parseEscColumnImage();
            case 0x26: // ESC & y c1 c2 ... user chars
                return parseEscUserChars();
            case 0x28: { // ESC ( fn pL pH data...
                if (!need(5)) return false;
                int n = 5 + u16(3);
                if (n > MAX_COMMAND) { drop(5); return true; }
                if (!need(n)) return false;
                drop(n);
                return true;
            }
            case 0x1D: { // ESC GS t n : RawBT "UTF-8 mode" start/end
                if (!need(4)) return false;
                if (u8(2) == 0x74) {
                    drop(4);
                    setUtf8Mode((u8(3) & 0x80) != 0);
                    return true;
                }
                drop(2);
                return true;
            }
            case 0x39: { // ESC 9 n : RawBT "UTF-8 mode" start/end
                if (!need(3)) return false;
                drop(3);
                setUtf8Mode(u8(2) != 0);
                return true;
            }
            // Commands the Sunmi service understands and we pass through unchanged.
            case 0x20: // ESC SP n
            case 0x21: // ESC ! n
            case 0x2D: // ESC - n
            case 0x33: // ESC 3 n
            case 0x45: // ESC E n
            case 0x47: // ESC G n
            case 0x4A: // ESC J n
            case 0x4D: // ESC M n
            case 0x52: // ESC R n
            case 0x61: // ESC a n
            case 0x64: // ESC d n
                if (!need(3)) return false;
                pass(3);
                return true;
            case 0x74: // ESC t n  (code page)
                if (!need(3)) return false;
                // Sunmi needs single-byte mode before ESC t is effective.
                if (!singleByteMode) {
                    out.write(FS);
                    out.write(0x2E);
                    singleByteMode = true;
                }
                int page = u8(2);
                // Map page numbers the Sunmi service doesn't know to CP437.
                if (!isSunmiSingleBytePage(page)) page = 0;
                out.write(ESC);
                out.write(0x74);
                out.write(page & 0xFF);
                pos += 3;
                return true;
            // Known ESC commands that Sunmi's parser does not understand: consume them whole
            // so their parameter bytes are never printed as text.
            case 0x25: // ESC % n
            case 0x2B: // ESC + n
            case 0x3D: // ESC = n
            case 0x3F: // ESC ? n
            case 0x41: // ESC A n
            case 0x4B: // ESC K n
            case 0x54: // ESC T n
            case 0x55: // ESC U n
            case 0x56: // ESC V n
            case 0x65: // ESC e n
            case 0x72: // ESC r n
            case 0x7B: // ESC { n
                if (!need(3)) return false;
                drop(3);
                return true;
            case 0x75: // ESC u n transmit peripheral status
                if (!need(3)) return false;
                drop(3);
                resp.write(0x00);
                flushResp();
                event("STATUS");
                return true;
            case 0x76: // ESC v transmit paper sensor status
                drop(2);
                resp.write(paperSensorByte());
                flushResp();
                event("STATUS");
                return true;
            default:
                drop(2);
                return true;
        }
    }

    private void setUtf8Mode(boolean utf8) {
        out.write(FS);
        out.write(0x26); // FS & multibyte mode
        out.write(FS);
        out.write(0x43);
        out.write(utf8 ? 0xFF : 0x00);
        singleByteMode = false;
    }

    private boolean isSunmiSingleBytePage(int p) {
        return p == 0 || p == 2 || p == 3 || p == 4 || p == 5 || p == 13 || p == 14
                || p == 15 || p == 16 || p == 17 || p == 18 || p == 19 || p == 21
                || p == 33 || p == 34 || p == 36 || p == 37 || p == 41 || p == 254;
    }

    private boolean parseEscTabStops() {
        // ESC D n1..nk NUL, max 32 stops
        if (!need(3)) return false;
        int maxIdx = Math.min(34, len - pos - 1);
        for (int i = 2; i <= maxIdx; i++) {
            if ((buf[pos + i] & 0xFF) == 0) {
                pass(i + 1);
                return true;
            }
        }
        if (len - pos >= 35) {
            drop(35);
            return true;
        }
        return false;
    }

    private boolean parseEscColumnImage() {
        if (!need(5)) return false;
        int m = u8(2);
        int cols = u16(3);
        int mult;
        boolean supported;
        switch (m) {
            case 0: case 1: mult = 1; supported = true; break;
            case 32: case 33: mult = 3; supported = true; break;
            default: mult = 1; supported = false; break;
        }
        long n = 5L + (long) cols * mult;
        if (n > MAX_COMMAND) { drop(5); return true; }
        if (!need((int) n)) return false;
        if (supported) {
            pass((int) n);
            event("IMAGE");
        } else {
            drop((int) n);
        }
        return true;
    }

    private boolean parseEscUserChars() {
        if (!need(5)) return false;
        int height = u8(2);
        int first = u8(3);
        int last = u8(4);
        if (height == 0 || first < 32 || first > 126 || last < first || last > 126) {
            drop(5);
            return true;
        }
        int total = 5;
        for (int ch = first; ch <= last; ch++) {
            if (!need(total + 1)) return false;
            int width = buf[pos + total] & 0xFF;
            total += 1 + height * width;
            if (total > MAX_COMMAND) { drop(5); return true; }
        }
        if (!need(total)) return false;
        drop(total);
        return true;
    }

    // ---------------------------------------------------------------------------------------
    // FS
    // ---------------------------------------------------------------------------------------

    private boolean parseFs() {
        if (!need(2)) return false;
        int c = u8(1);
        switch (c) {
            case 0x26: // FS & select multi-byte (Kanji) mode
                singleByteMode = false;
                pass(2);
                return true;
            case 0x2E: // FS . cancel multi-byte mode -> single byte
                singleByteMode = true;
                pass(2);
                return true;
            case 0x21: // FS ! n
            case 0x57: // FS W n
                if (!need(3)) return false;
                pass(3);
                return true;
            case 0x43: // FS C n (Kanji code system)
                if (!need(3)) return false;
                int n = u8(2);
                // RawBT's "UTF-8" printer profiles use FS C 8 / FS C 0.
                // FS C 0xFF is Epson's UTF-8 selection.
                if (n == 8 || n == 0xFF || n == 255) {
                    drop(3);
                    setUtf8Mode(true);
                    return true;
                }
                if (n == 0) {
                    drop(3);
                    setUtf8Mode(false);
                    return true;
                }
                pass(3);
                return true;
            case 0x2D: // FS - n (unsupported by Sunmi)
                if (!need(3)) return false;
                drop(3);
                return true;
            case 0x53: // FS S n1 n2
                if (!need(4)) return false;
                pass(4);
                return true;
            case 0x70: // FS p n m (print NV bit image)
                if (!need(4)) return false;
                drop(4);
                return true;
            case 0x71: // FS q n [xL xH yL yH data]...
                return parseFsNvDefine();
            case 0x28: { // FS ( fn pL pH data...
                if (!need(5)) return false;
                int fn = u8(2);
                int bodyLen = u16(3);
                int total = 5 + bodyLen;
                if (total > MAX_COMMAND) { drop(5); return true; }
                if (!need(total)) return false;
                // RawBT / Epson UTF-8 selection: FS ( C 2 0 48 2  (and 1 to end)
                if (fn == 0x43 && bodyLen == 2 && u8(5) == 48) {
                    int mode = u8(6);
                    if (mode == 2 || mode == 50) {
                        drop(total);
                        setUtf8Mode(true);
                        event("UTF8");
                        return true;
                    } else if (mode == 1 || mode == 49) {
                        drop(total);
                        setUtf8Mode(false);
                        return true;
                    }
                }
                if (fn == 0x4C) { // FS ( L (Sunmi print density / custom)
                    pass(total);
                    return true;
                }
                if (fn == 0x45) { // FS ( E user setup
                    pass(total);
                    return true;
                }
                drop(total);
                return true;
            }
            default:
                drop(2);
                return true;
        }
    }

    private boolean parseFsNvDefine() {
        if (!need(3)) return false;
        int count = u8(2);
        if (count == 0) { drop(3); return true; }
        int index = 3;
        for (int i = 0; i < count; i++) {
            if (!need(index + 4)) return false;
            int x = u16(index);
            int y = u16(index + 2);
            if (x == 0 || y == 0 || x > 1023 || y > 288) { drop(3); return true; }
            long next = (long) index + 4 + (long) x * y * 8;
            if (next > MAX_COMMAND) { drop(3); return true; }
            index = (int) next;
        }
        if (!need(index)) return false;
        drop(index);
        return true;
    }

    // ---------------------------------------------------------------------------------------
    // GS
    // ---------------------------------------------------------------------------------------

    private boolean parseGs() {
        if (!need(2)) return false;
        int c = u8(1);
        switch (c) {
            case 0x21: // GS ! n
            case 0x42: // GS B n
            case 0x48: // GS H n
            case 0x66: // GS f n
            case 0x68: // GS h n
            case 0x77: // GS w n
                if (!need(3)) return false;
                pass(3);
                return true;
            case 0x62: // GS b n (smoothing, unsupported by Sunmi)
            case 0x7C: // GS | n density (unsupported by Sunmi)
                if (!need(3)) return false;
                drop(3);
                return true;
            case 0x24: // GS $ nL nH (page mode)
            case 0x5C: // GS \ nL nH (page mode)
                if (!need(4)) return false;
                drop(4);
                return true;
            case 0x4C: // GS L nL nH left margin
            case 0x57: // GS W nL nH print width
                if (!need(4)) return false;
                pass(4);
                return true;
            case 0x50: // GS P x y motion units (unsupported)
                if (!need(4)) return false;
                drop(4);
                return true;
            case 0x4D: // GS M n font
            case 0x54: // GS T n
            case 0x74: // GS t n
            case 0x7A: // GS z n
            case 0x63: // GS c (counter)
                if (!need(3)) return false;
                drop(3);
                return true;
            case 0x28: // GS ( fn pL pH data...
                return parseGsParen();
            case 0x38: // GS 8 L p1 p2 p3 p4 ...
                return parseGs8L();
            case 0x2A: // GS * x y data
                return parseGsDownloadDefine();
            case 0x2F: // GS / m print downloaded image
                if (!need(3)) return false;
                drop(3);
                if (downloadData != null && downloadX > 0 && downloadY > 0) {
                    emitDownloadedImage();
                    event("IMAGE");
                }
                return true;
            case 0x3A: // GS : macro
                drop(2);
                return true;
            case 0x56: // GS V m [n] cut
                return parseGsCut();
            case 0x61: // GS a n ASB
                if (!need(3)) return false;
                asbMask = u8(2);
                drop(3);
                if (asbMask != 0) {
                    sendImmediate(automaticStatusBytes());
                }
                return true;
            case 0x72: // GS r n transmit status
                if (!need(3)) return false;
                return parseGsTransmitStatus();
            case 0x49: // GS I n printer ID
                if (!need(3)) return false;
                {
                    int n = u8(2);
                    drop(3);
                    respondPrinterId(n);
                }
                return true;
            case 0x67: // GS g ... maintenance counter
                if (!need(3)) return false;
                if (u8(2) == '2') {
                    if (!need(6)) return false;
                    drop(6);
                    resp.write(0x5F);
                    resp.write('0');
                    resp.write(0x00);
                    flushResp();
                    return true;
                }
                drop(3);
                return true;
            case 0x6B: // GS k barcode
                return parseGsBarcode();
            case 0x6C: { // GS l nL nH left margin -> GS L (Sunmi supports GS L)
                if (!need(4)) return false;
                int l = u8(2), h = u8(3);
                drop(4);
                out.write(GS);
                out.write(0x4C);
                out.write(l);
                out.write(h);
                return true;
            }
            case 0x76: // GS v 0 raster
                return parseGsRaster();
            default:
                drop(2);
                return true;
        }
    }

    private boolean parseGsParen() {
        if (!need(5)) return false;
        int fn = u8(2);
        int bodyLen = u16(3);
        int n = 5 + bodyLen;
        if (n > MAX_COMMAND) { drop(5); return true; }
        if (!need(n)) return false;
        switch (fn) {
            case 0x6B: // GS ( k QR -- Sunmi only understands QR (cn=49)
                if (bodyLen >= 3 && u8(5) == 49) pass(n); else drop(n);
                return true;
            case 0x41: // GS ( A test print: Sunmi expects exactly 7 bytes
                if (n == 7) pass(n); else drop(n);
                return true;
            case 0x45: // GS ( E user setup -- Sunmi forwards to MCU (print density)
                if (bixolonMode && bodyLen == 2 && u8(5) == 0x04) {
                    int param = u8(6);
                    drop(n);
                    if (param == 0x50) { // Bixolon GetMswInfo('P') -> 11-byte module info
                        // checkBluetoothMSO() only requires 11 bytes with byte[7] == '0'.
                        byte[] info = {0x5F, 0x42, 0x49, 0x58, 0x4F, 0x4C, 0x4F, 0x30, 0x00, 0x00, 0x00};
                        resp.write(info, 0, info.length);
                        flushResp();
                        event("STATUS");
                    }
                    return true;
                }
                pass(n);
                return true;
            case 0x4C: // GS ( L graphics
                handleGsGraphics(false, n);
                return true;
            case 0x48: // GS ( H response request
                handleGsResponseRequest(n);
                return true;
            default:
                drop(n);
                return true;
        }
    }

    private boolean parseGs8L() {
        if (!need(3)) return false;
        if (u8(2) != 0x4C) { drop(2); return true; }
        if (!need(7)) return false;
        long bl = (long) u8(3) | ((long) u8(4) << 8) | ((long) u8(5) << 16) | ((long) u8(6) << 24);
        long n = 7 + bl;
        if (n > MAX_COMMAND) { drop(7); return true; }
        if (!need((int) n)) return false;
        handleGsGraphics(true, (int) n);
        return true;
    }

    /**
     * Minimal GS ( L / GS 8 L support: converts raster graphics (function 112) into the
     * GS v 0 raster command understood by the Sunmi service, printed by function 50.
     */
    private void handleGsGraphics(boolean fourByteLength, int total) {
        int hdr = fourByteLength ? 7 : 5;
        int bodyLen = total - hdr;
        int m = buf[pos + hdr] & 0xFF;
        int fn = buf[pos + hdr + 1] & 0xFF;
        boolean handled = false;
        if (m == 48) {
            if (fn == 112) {
                // m=48, fn=112: a bx by c xL xH yL yH data
                if (bodyLen >= 10) {
                    int bx = buf[pos + hdr + 3] & 0xFF;
                    int by = buf[pos + hdr + 4] & 0xFF;
                    int x = (buf[pos + hdr + 6] & 0xFF) | ((buf[pos + hdr + 7] & 0xFF) << 8);
                    int y = (buf[pos + hdr + 8] & 0xFF) | ((buf[pos + hdr + 9] & 0xFF) << 8);
                    int rowBytes = (x + 7) / 8;
                    long need = 10L + (long) rowBytes * y;
                    if (x > 0 && y > 0 && bodyLen >= need) {
                        graphicsWidth = x;
                        graphicsHeight = y;
                        graphicsBuffer = new byte[(int) (rowBytes * (long) y)];
                        System.arraycopy(buf, pos + hdr + 10, graphicsBuffer, 0, graphicsBuffer.length);
                        handled = true;
                    }
                }
            } else if (fn == 50) {
                if (graphicsBuffer != null && graphicsWidth > 0 && graphicsHeight > 0) {
                    emitRasterFromColumns(graphicsBuffer, (graphicsWidth + 7) / 8, graphicsHeight);
                    graphicsBuffer = null;
                }
                handled = true;
            }
        }
        drop(total);
        if (handled) event("IMAGE");
    }

    private void emitRasterFromColumns(byte[] data, int rowBytes, int height) {
        int outRow = Math.min(48, rowBytes); // 384 dots max on the P1
        out.write(GS);
        out.write(0x76);
        out.write(0x30);
        out.write(0x00);
        out.write(outRow & 0xFF);
        out.write((outRow >> 8) & 0xFF);
        out.write(height & 0xFF);
        out.write((height >> 8) & 0xFF);
        byte[] row = new byte[outRow];
        for (int y = 0; y < height; y++) {
            int src = y * rowBytes;
            int copy = Math.min(outRow, rowBytes);
            System.arraycopy(data, src, row, 0, copy);
            if (copy < outRow) {
                for (int k = copy; k < outRow; k++) row[k] = 0;
            }
            out.write(row, 0, outRow);
        }
    }

    private void handleGsResponseRequest(int total) {
        int hdr = 5;
        int bodyLen = total - hdr;
        if (bodyLen == 6) {
            int fn = buf[pos + hdr] & 0xFF;
            if (fn == 48) {
                resp.write(0x37);
                resp.write(0x22);
                for (int i = 0; i < 4; i++) resp.write(buf[pos + hdr + 2 + i]);
                resp.write(0x00);
                flushResp();
            }
        }
        drop(total);
    }

    private boolean parseGsCut() {
        if (!need(3)) return false;
        int m = u8(2);
        if (m == 65 || m == 66) {
            if (!need(4)) return false;
            pass(4);
        } else if (m == 97 || m == 103) {
            if (!need(4)) return false;
            int n = u8(3);
            drop(4);
            out.write(GS); out.write(0x56); out.write(65); out.write(n);
        } else if (m == 98 || m == 104) {
            if (!need(4)) return false;
            int n = u8(3);
            drop(4);
            out.write(GS); out.write(0x56); out.write(66); out.write(n);
        } else if (m == 0 || m == 1 || m == 48 || m == 49) {
            pass(3);
        } else {
            drop(3);
            return true;
        }
        event("CUT");
        return true;
    }

    private boolean parseGsTransmitStatus() {
        int n = u8(2);
        drop(3);
        int answer;
        switch (n) {
            case 1: case 49:
                answer = paperTransmitStatus();
                break;
            case 2: case 50:
                answer = 0; // cash drawer pin
                break;
            default:
                return true;
        }
        resp.write(answer & 0xFF);
        flushResp();
        event("STATUS");
        return true;
    }

    private void respondPrinterId(int n) {
        byte[] answer;
        if (bixolonMode) {
            if (n == 0x42) { // 'B' -> manufacturer / output-complete marker
                sendIdent("BIXOLON");
                return;
            }
            if (n == 0x43) { // 'C' -> model name (Bixolon validates SPP-R210)
                sendIdent("SPP-R210");
                return;
            }
            if (n == 0x45) { // 'E' -> default code page (PC858 includes the euro sign)
                sendIdent("PC858");
                return;
            }
            if (n == 0xFA) { // unicode encoding query (not expected for SPP-R210)
                resp.write(0x00);
                flushResp();
                event("STATUS");
                return;
            }
        }
        switch (n) {
            case 1: case 49:
                answer = new byte[]{0x00};
                break;
            case 2: case 50:
                answer = new byte[]{0x00};
                break;
            case 3: case 51:
                answer = new byte[]{0x01};
                break;
            case 65:
                answer = identText("1.0");
                break;
            case 66:
                answer = identText("SUNMI");
                break;
            case 67:
                answer = identText("P1");
                break;
            case 68:
                answer = identText(printerSerial);
                break;
            default:
                return;
        }
        resp.write(answer, 0, answer.length);
        flushResp();
        event("STATUS");
    }

    private void sendIdent(String value) {
        byte[] answer = identText(value);
        resp.write(answer, 0, answer.length);
        flushResp();
        event("STATUS");
    }

    /** Decode one Bixolon RLE token into the raw raster buffer, then emit a GS v 0 image. */
    private boolean parseBixolonRleData() {
        if (bixolonRleRemaining <= 0 || bixolonRleRaw == null) return true;
        if (!need(1)) return false;
        int b = u8(0);
        if (b == 0x00 || b == 0xFF) {
            if (!need(2)) return false;
            int count = u8(1);
            drop(2);
            if (count == 0) return true;
            int emit = Math.min(count, bixolonRleRemaining);
            for (int i = 0; i < emit; i++) bixolonRleRaw.write(b);
            bixolonRleRemaining -= emit;
        } else {
            bixolonRleRaw.write(b);
            drop(1);
            bixolonRleRemaining--;
        }
        if (bixolonRleRemaining == 0) emitBixolonRleRaster();
        return true;
    }

    private void emitBixolonRleRaster() {
        ByteArrayOutputStream rawBuf = bixolonRleRaw;
        bixolonRleRaw = null;
        if (rawBuf == null) return;
        byte[] raw = rawBuf.toByteArray();
        int rowBytes = bixolonRleRowBytes;
        int height = bixolonRleHeight;
        bixolonRleRemaining = 0;
        if (rowBytes <= 0 || height <= 0 || raw.length < rowBytes * height) return;
        int outRow = Math.min(48, rowBytes); // P1 print head is 384 dots wide
        out.write(GS);
        out.write(0x76);
        out.write(0x30);
        out.write(0x00);
        out.write(outRow & 0xFF);
        out.write((outRow >> 8) & 0xFF);
        out.write(height & 0xFF);
        out.write((height >> 8) & 0xFF);
        for (int y = 0; y < height; y++) {
            out.write(raw, y * rowBytes, outRow);
        }
        event("RLE_IMAGE " + rowBytes + "x" + height);
    }

    private byte[] identText(String s) {
        byte[] str = (s == null ? "" : s).getBytes();
        byte[] out = new byte[str.length + 2];
        out[0] = 0x5F;
        System.arraycopy(str, 0, out, 1, str.length);
        out[out.length - 1] = 0x00;
        return out;
    }

    private boolean parseGsBarcode() {
        if (!need(3)) return false;
        int m = u8(2);
        if (m < 6) {
            int limit = Math.min(len - pos, 3 + MAX_BARCODE);
            for (int k = 3; k < limit; k++) {
                if ((buf[pos + k] & 0xFF) == 0) {
                    pass(k + 1);
                    return true;
                }
            }
            if (len - pos >= 3 + MAX_BARCODE) { drop(3 + MAX_BARCODE); return true; }
            return false;
        } else if (m >= 65) {
            if (!need(4)) return false;
            int n = 4 + u8(3);
            if (!need(n)) return false;
            pass(n);
            return true;
        }
        drop(3);
        return true;
    }

    private boolean parseGsRaster() {
        if (!need(4)) return false;
        if (u8(2) != 0x30) { drop(2); return true; }
        if (!need(8)) return false;
        int mode = u8(3);
        if (mode > 3 && !(mode >= 48 && mode <= 51)) {
            drop(8);
            return true;
        }
        int rowBytes = u16(4);
        int height = u16(6);
        long n = 8L + (long) rowBytes * height;
        if (n > MAX_COMMAND) { drop(8); return true; }
        if (!need((int) n)) return false;
        if (mode == 0 || mode == 48) {
            pass((int) n);
        } else {
            // Sunmi ignores the scale mode; send a plain mode-0 raster with the same pixels.
            out.write(GS); out.write(0x76); out.write(0x30); out.write(0x00);
            out.write(rowBytes & 0xFF); out.write((rowBytes >> 8) & 0xFF);
            out.write(height & 0xFF); out.write((height >> 8) & 0xFF);
            out.write(buf, pos + 8, (int) (n - 8));
            pos += (int) n;
        }
        event("IMAGE");
        return true;
    }

    private boolean parseGsDownloadDefine() {
        if (!need(4)) return false;
        int x = u8(2), y = u8(3);
        if (x == 0 || y == 0 || y > 48 || (long) x * y > 1536) { drop(4); return true; }
        long n = 4L + (long) x * y * 8;
        if (n > MAX_COMMAND) { drop(4); return true; }
        if (!need((int) n)) return false;
        downloadData = new byte[x * y * 8];
        System.arraycopy(buf, pos + 4, downloadData, 0, downloadData.length);
        downloadX = x;
        downloadY = y;
        drop((int) n);
        return true;
    }

    /** Convert GS * column data into a GS v 0 raster command for the Sunmi service. */
    private void emitDownloadedImage() {
        int x = downloadX;      // columns in bytes; width = x * 8 dots
        int y = downloadY;      // vertical bands; height = y * 8 dots
        int height = y * 8;
        int outRowBytes = Math.min(48, x); // P1 print head is 384 dots wide
        byte[] row = new byte[outRowBytes];
        out.write(GS);
        out.write(0x76);
        out.write(0x30);
        out.write(0x00);
        out.write(outRowBytes & 0xFF);
        out.write((outRowBytes >> 8) & 0xFF);
        out.write(height & 0xFF);
        out.write((height >> 8) & 0xFF);
        for (int r = 0; r < height; r++) {
            int band = r >> 3;
            int bit = 7 - (r & 7);
            for (int b = 0; b < outRowBytes; b++) {
                int v = 0;
                for (int k = 0; k < 8; k++) {
                    int col = b * 8 + k;
                    int src = downloadData[col * y + band] & 0xFF;
                    if (((src >> bit) & 1) != 0) {
                        v |= 0x80 >> k;
                    }
                }
                row[b] = (byte) v;
            }
            out.write(row, 0, outRowBytes);
        }
        downloadData = null;
    }

    // ---------------------------------------------------------------------------------------
    // DLE / US
    // ---------------------------------------------------------------------------------------

    private boolean parseDle() {
        if (!need(2)) return false;
        int c = u8(1);
        switch (c) {
            case 0x04: { // DLE EOT n real-time status
                if (!need(3)) return false;
                int n = u8(2);
                drop(3);
                if (n >= 1 && n <= 4) {
                    resp.write(realTimeStatus(n));
                    flushResp();
                    event("STATUS");
                }
                return true;
            }
            case 0x05: { // DLE ENQ n real-time request
                if (!need(3)) return false;
                drop(3);
                return true;
            }
            case 0x14: { // DLE DC4 fn ... cash drawer / buffer clear
                if (!need(3)) return false;
                int fn = u8(2);
                if (fn == 8) {
                    if (!need(10)) return false;
                    drop(10);
                    return true;
                }
                if (!need(5)) return false;
                if (fn == 1) event("DRAWER");
                drop(5);
                return true;
            }
            default:
                drop(2);
                return true;
        }
    }

    private boolean parseUs() {
        if (!need(2)) return false;
        int c = u8(1);
        if (c == 0x1B) { // Sunmi custom 1F 1B 1F ...
            if (!need(4)) return false;
            if (u8(2) == 0x1F) {
                int t = u8(3);
                if (t == 0x53) { pass(4); return true; }
                if (t == 0x50) { if (!need(5)) return false; pass(5); return true; }
                if (t == 0x72) { if (!need(11)) return false; pass(11); return true; }
            }
            drop(4);
            return true;
        }
        if (c == 0x74) { // US t n
            if (!need(3)) return false;
            drop(3);
            return true;
        }
        drop(2);
        return true;
    }

    // ---------------------------------------------------------------------------------------
    // Status bytes
    // ---------------------------------------------------------------------------------------

    private boolean isOffline(int s) {
        return s == 3 || s == 505 || s == 507 || s == -1;
    }

    private boolean isCoverOpen(int s) {
        return s == 6;
    }

    private boolean isPaperOut(int s) {
        return s == 4;
    }

    private boolean isCutterFault(int s) {
        return s == 7;
    }

    private boolean isRecoverableFault(int s) {
        return s == 5;
    }

    private boolean isUnrecoverableFault(int s) {
        return s == 3 || s == 505 || s == 507;
    }

    private boolean hasFault(int s) {
        return isOffline(s) || isCoverOpen(s) || isPaperOut(s) || isCutterFault(s)
                || isRecoverableFault(s) || isUnrecoverableFault(s);
    }

    /** DLE EOT n reply. 0x12 is the "all clear" skeleton (bits 1 and 4 are fixed set). */
    private int realTimeStatus(int n) {
        int s = printerState;
        int v = 0x12;
        switch (n) {
            case 1:
                if (isOffline(s)) v |= 0x08;
                break;
            case 2:
                if (isCoverOpen(s)) v |= 0x04;
                if (isPaperOut(s)) v |= 0x20;
                if (hasFault(s)) v |= 0x40;
                break;
            case 3:
                if (isCutterFault(s)) v |= 0x08;
                if (isUnrecoverableFault(s)) v |= 0x20;
                if (isRecoverableFault(s)) v |= 0x40;
                break;
            case 4:
                if (isPaperOut(s)) v |= 0x0C | 0x60;
                break;
            default:
                break;
        }
        return v;
    }

    private int paperTransmitStatus() {
        if (isPaperOut(printerState)) return 0x0F;
        return 0x00;
    }

    private int paperSensorByte() {
        // ESC v: bits 0-1 near end, 2-3 end sensor (0 = paper present)
        if (isPaperOut(printerState)) return 0x0C;
        return 0x00;
    }

    private byte[] automaticStatusBytes() {
        int s = printerState;
        int b0 = 0x10;
        if (isOffline(s)) b0 |= 0x08;
        if (isCoverOpen(s)) b0 |= 0x20;
        int b1 = 0;
        if (isCutterFault(s)) b1 |= 0x08;
        if (isUnrecoverableFault(s)) b1 |= 0x20;
        if (isRecoverableFault(s)) b1 |= 0x40;
        int b2 = 0;
        if (isPaperOut(s)) b2 |= 0x03 | 0x0C;
        return new byte[]{(byte) b0, (byte) b1, (byte) b2, 0x00};
    }

    private boolean statusChanged(int oldS, int newS, int mask) {
        // mask bits: 0x01 drawer, 0x02 online/offline, 0x04 error, 0x08 paper
        if ((mask & 0x02) != 0 && isOffline(oldS) != isOffline(newS)) return true;
        if ((mask & 0x04) != 0 && hasFault(oldS) != hasFault(newS)) return true;
        if ((mask & 0x08) != 0 && isPaperOut(oldS) != isPaperOut(newS)) return true;
        if ((mask & 0x01) != 0) return false;
        return false;
    }
}
