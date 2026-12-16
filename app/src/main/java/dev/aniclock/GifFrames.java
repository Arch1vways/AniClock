package dev.aniclock;

import android.graphics.Bitmap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Lightweight pure-Java GIF87a/GIF89a multi-frame decoder for AniClock's pixel-art digit assets.
 * Produces ARGB_8888 frames with their exact per-frame delays so the home screen widget can play
 * the same animations as the lock screen without external dependencies.
 */
final class GifFrames {
    static final class Frame {
        final Bitmap bitmap;
        final int delayMs;

        Frame(Bitmap bitmap, int delayMs) {
            this.bitmap = bitmap;
            this.delayMs = delayMs;
        }
    }

    private static final int MAX_STACK = 4096;
    private static final int DEFAULT_DELAY_MS = 100;

    final int width;
    final int height;
    final List<Frame> frames;
    final int totalDurationMs;

    private GifFrames(int width, int height, List<Frame> frames) {
        this.width = width;
        this.height = height;
        this.frames = frames;
        int sum = 0;
        for (int i = 0; i < frames.size(); i++) sum += frames.get(i).delayMs;
        this.totalDurationMs = sum;
    }

    Bitmap frameAt(int timeMs) {
        if (frames.isEmpty()) return null;
        if (frames.size() == 1 || totalDurationMs <= 0) return frames.get(0).bitmap;
        int t = ((timeMs % totalDurationMs) + totalDurationMs) % totalDurationMs;
        int acc = 0;
        for (int i = 0; i < frames.size(); i++) {
            Frame f = frames.get(i);
            acc += f.delayMs;
            if (t < acc) return f.bitmap;
        }
        return frames.get(frames.size() - 1).bitmap;
    }

    static GifFrames decode(byte[] data) {
        if (data == null || data.length < 14) return null;
        if (data[0] != 'G' || data[1] != 'I' || data[2] != 'F') return null;

        Cursor c = new Cursor(data);
        c.pos = 6; // skip "GIF89a" / "GIF87a"
        int screenW = c.u16();
        int screenH = c.u16();
        if (screenW <= 0 || screenH <= 0 || screenW > 2048 || screenH > 2048) return null;

        int packed = c.u8();
        c.u8(); // background color index
        c.u8(); // pixel aspect ratio

        int[] gct = null;
        if ((packed & 0x80) != 0) {
            int gctSize = 1 << ((packed & 0x07) + 1);
            gct = readColorTable(c, gctSize);
            if (gct == null) return null;
        }

        int[] canvas = new int[screenW * screenH];
        int[] prevCanvas = null;
        List<Frame> out = new ArrayList<>();

        int disposal = 0;
        boolean hasTrans = false;
        int transIdx = -1;
        int delayMs = DEFAULT_DELAY_MS;

        while (c.hasMore()) {
            int introducer = c.u8();
            if (introducer == 0x3B) {
                break; // trailer
            } else if (introducer == 0x21) {
                int label = c.u8();
                if (label == 0xF9) {
                    int blockSize = c.u8();
                    if (blockSize >= 4 && c.remaining() >= blockSize) {
                        int gcePacked = c.u8();
                        disposal = (gcePacked >> 2) & 0x07;
                        hasTrans = (gcePacked & 0x01) != 0;
                        int delayCs = c.u16();
                        delayMs = delayCs > 0 ? delayCs * 10 : DEFAULT_DELAY_MS;
                        transIdx = c.u8();
                        if (blockSize > 4) c.skip(blockSize - 4);
                    } else {
                        c.skip(blockSize);
                    }
                    skipSubBlocks(c);
                } else {
                    skipSubBlocks(c);
                }
            } else if (introducer == 0x2C) {
                int left = c.u16();
                int top = c.u16();
                int iw = c.u16();
                int ih = c.u16();
                int imgPacked = c.u8();
                boolean hasLct = (imgPacked & 0x80) != 0;
                boolean interlaced = (imgPacked & 0x40) != 0;
                int[] ct = gct;
                if (hasLct) {
                    int lctSize = 1 << ((imgPacked & 0x07) + 1);
                    ct = readColorTable(c, lctSize);
                }
                int minCodeSize = c.u8();
                byte[] indices = decodeLzw(c, minCodeSize, iw * ih);
                if (ct == null || indices == null || iw <= 0 || ih <= 0) break;

                if (disposal == 3) {
                    if (prevCanvas == null) prevCanvas = new int[canvas.length];
                    System.arraycopy(canvas, 0, prevCanvas, 0, canvas.length);
                }

                blit(canvas, screenW, screenH, indices, ct, left, top, iw, ih, interlaced, hasTrans, transIdx);
                Bitmap bmp = Bitmap.createBitmap(canvas, screenW, screenH, Bitmap.Config.ARGB_8888);
                out.add(new Frame(bmp, delayMs));

                if (disposal == 2) {
                    clearRect(canvas, screenW, screenH, left, top, iw, ih);
                } else if (disposal == 3 && prevCanvas != null) {
                    System.arraycopy(prevCanvas, 0, canvas, 0, canvas.length);
                }

                // Reset GCE for next image block
                disposal = 0;
                hasTrans = false;
                transIdx = -1;
                delayMs = DEFAULT_DELAY_MS;
            } else if (introducer == 0x00) {
                // ignore padding byte
            } else {
                break;
            }
        }
        return out.isEmpty() ? null : new GifFrames(screenW, screenH, out);
    }

    private static int[] readColorTable(Cursor c, int count) {
        if (c.remaining() < count * 3) return null;
        int[] table = new int[count];
        for (int i = 0; i < count; i++) {
            int r = c.u8();
            int g = c.u8();
            int b = c.u8();
            table[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        return table;
    }

    private static void skipSubBlocks(Cursor c) {
        while (c.hasMore()) {
            int size = c.u8();
            if (size <= 0) break;
            c.skip(size);
        }
    }

    private static void blit(int[] canvas, int sw, int sh, byte[] indices, int[] ct,
                             int left, int top, int iw, int ih, boolean interlaced,
                             boolean hasTrans, int transIdx) {
        int pass = 1;
        int inc = 8;
        int iline = 0;
        for (int y = 0; y < ih; y++) {
            int line = y;
            if (interlaced) {
                if (iline >= ih) {
                    pass++;
                    switch (pass) {
                        case 2: iline = 4; inc = 8; break;
                        case 3: iline = 2; inc = 4; break;
                        case 4: iline = 1; inc = 2; break;
                        default: break;
                    }
                }
                line = iline;
                iline += inc;
            }
            int dy = top + line;
            if (dy < 0 || dy >= sh) continue;
            int dstRow = dy * sw;
            int srcRow = y * iw;
            for (int x = 0; x < iw; x++) {
                int dx = left + x;
                if (dx < 0 || dx >= sw) continue;
                int idx = indices[srcRow + x] & 0xFF;
                if (hasTrans && idx == transIdx) continue;
                if (idx < ct.length) canvas[dstRow + dx] = ct[idx];
            }
        }
    }

    private static void clearRect(int[] canvas, int sw, int sh, int left, int top, int iw, int ih) {
        int x0 = Math.max(0, left);
        int x1 = Math.min(sw, left + iw);
        int y0 = Math.max(0, top);
        int y1 = Math.min(sh, top + ih);
        if (x0 >= x1 || y0 >= y1) return;
        for (int y = y0; y < y1; y++) {
            Arrays.fill(canvas, y * sw + x0, y * sw + x1, 0);
        }
    }

    private static byte[] decodeLzw(Cursor c, int minCodeSize, int pixelCount) {
        if (minCodeSize < 2 || minCodeSize > 11 || pixelCount <= 0) {
            skipSubBlocks(c);
            return null;
        }
        int clearCode = 1 << minCodeSize;
        int endCode = clearCode + 1;
        int available = clearCode + 2;
        int codeSize = minCodeSize + 1;
        int codeMask = (1 << codeSize) - 1;
        int oldCode = -1;

        short[] prefix = new short[MAX_STACK];
        byte[] suffix = new byte[MAX_STACK];
        byte[] stack = new byte[MAX_STACK + 1];
        for (int i = 0; i < clearCode; i++) {
            prefix[i] = 0;
            suffix[i] = (byte) i;
        }

        byte[] out = new byte[pixelCount];
        int outPos = 0;
        int top = 0;
        int first = 0;

        int datum = 0;
        int bits = 0;
        int blockRem = 0;

        while (outPos < pixelCount) {
            if (top == 0) {
                while (bits < codeSize) {
                    if (blockRem == 0) {
                        if (!c.hasMore()) break;
                        blockRem = c.u8();
                        if (blockRem == 0) break;
                    }
                    if (!c.hasMore()) break;
                    datum += (c.u8() & 0xFF) << bits;
                    bits += 8;
                    blockRem--;
                }
                if (bits < codeSize) break;

                int code = datum & codeMask;
                datum >>= codeSize;
                bits -= codeSize;

                if (code == clearCode) {
                    codeSize = minCodeSize + 1;
                    codeMask = (1 << codeSize) - 1;
                    available = clearCode + 2;
                    oldCode = -1;
                    continue;
                }
                if (code == endCode || code > available) break;
                if (oldCode == -1) {
                    stack[top++] = suffix[code];
                    oldCode = code;
                    first = code;
                    continue;
                }
                int inCode = code;
                if (code == available) {
                    stack[top++] = (byte) first;
                    code = oldCode;
                }
                while (code >= clearCode) {
                    stack[top++] = suffix[code];
                    code = prefix[code] & 0xFFF;
                    if (top >= MAX_STACK) break;
                }
                first = suffix[code] & 0xFF;
                if (available < MAX_STACK) {
                    prefix[available] = (short) oldCode;
                    suffix[available] = (byte) first;
                    available++;
                    if ((available & codeMask) == 0 && available < MAX_STACK) {
                        codeSize++;
                        codeMask += available;
                    }
                }
                stack[top++] = (byte) first;
                oldCode = inCode;
            }
            top--;
            out[outPos++] = stack[top];
        }

        // Consume any trailing unread bytes in the current sub-block + remaining sub-blocks.
        if (blockRem > 0) c.skip(blockRem);
        skipSubBlocks(c);
        return out;
    }

    private static final class Cursor {
        final byte[] data;
        int pos;

        Cursor(byte[] data) {
            this.data = data;
        }

        boolean hasMore() {
            return pos < data.length;
        }

        int remaining() {
            return Math.max(0, data.length - pos);
        }

        int u8() {
            return pos < data.length ? (data[pos++] & 0xFF) : 0;
        }

        int u16() {
            int lo = u8();
            int hi = u8();
            return lo | (hi << 8);
        }

        void skip(int n) {
            pos = Math.min(data.length, pos + Math.max(0, n));
        }
    }
}
