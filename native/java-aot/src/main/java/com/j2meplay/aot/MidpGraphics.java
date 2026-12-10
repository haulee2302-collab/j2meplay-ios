package com.j2meplay.aot;

import java.util.Arrays;

/** Software MIDP framebuffer. Presentation is handled by the iOS texture plugin. */
final class MidpGraphics {
    final int width, height;
    private final int[] pixels;
    private int color;
    private int left, top, right, bottom, tx, ty;

    MidpGraphics(int width, int height) {
        if (width < 1 || height < 1 || width > 2048 || height > 2048)
            throw new IllegalArgumentException("Invalid framebuffer dimensions");
        this.width = width;
        this.height = height;
        pixels = new int[width * height];
        Arrays.fill(pixels, 0xffffffff);
        reset();
    }

    void reset() {
        color = 0xff000000;
        left = top = tx = ty = 0;
        right = width;
        bottom = height;
    }

    Object invoke(String signature, Object[] args) {
        switch (signature) {
            case "setColor(I)V": color = 0xff000000 | (num(args, 0) & 0xffffff); return null;
            case "setColor(III)V":
                color = 0xff000000 | ((num(args, 0) & 255) << 16) |
                        ((num(args, 1) & 255) << 8) | (num(args, 2) & 255);
                return null;
            case "getColor()I": return color & 0xffffff;
            case "translate(II)V": tx += num(args, 0); ty += num(args, 1); return null;
            case "getTranslateX()I": return tx;
            case "getTranslateY()I": return ty;
            case "setClip(IIII)V": clip(args, false); return null;
            case "clipRect(IIII)V": clip(args, true); return null;
            case "getClipX()I": return left - tx;
            case "getClipY()I": return top - ty;
            case "getClipWidth()I": return right - left;
            case "getClipHeight()I": return bottom - top;
            case "fillRect(IIII)V": fill(num(args, 0), num(args, 1), num(args, 2), num(args, 3)); return null;
            case "drawRect(IIII)V":
                int x = num(args, 0), y = num(args, 1), w = num(args, 2), h = num(args, 3);
                if (w >= 0 && h >= 0 && w < Integer.MAX_VALUE && h < Integer.MAX_VALUE) {
                    fill(x, y, w + 1, 1); fill(x, y + h, w + 1, 1);
                    fill(x, y, 1, h + 1); fill(x + w, y, 1, h + 1);
                }
                return null;
            default: throw new UnsupportedOperationException("MIDP Graphics." + signature);
        }
    }

    private static int num(Object[] args, int i) { return (Integer) args[i]; }
    private static int clamp(long v, int min, int max) { return (int) Math.max(min, Math.min(max, v)); }

    private void clip(Object[] a, boolean intersect) {
        int l = clamp((long) num(a, 0) + tx, intersect ? left : 0, intersect ? right : width);
        int t = clamp((long) num(a, 1) + ty, intersect ? top : 0, intersect ? bottom : height);
        int r = clamp((long) num(a, 0) + tx + Math.max(0, num(a, 2)), l, intersect ? right : width);
        int b = clamp((long) num(a, 1) + ty + Math.max(0, num(a, 3)), t, intersect ? bottom : height);
        left = l; top = t; right = r; bottom = b;
    }

    private void fill(int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        long px = (long) x + tx, py = (long) y + ty;
        int x0 = clamp(px, left, right), x1 = clamp(px + w, left, right);
        int y0 = clamp(py, top, bottom), y1 = clamp(py + h, top, bottom);
        for (int row = y0; row < y1; row++) Arrays.fill(pixels, row * width + x0, row * width + x1, color);
    }

    byte[] bgra() {
        byte[] bytes = new byte[pixels.length * 4];
        for (int i = 0, j = 0; i < pixels.length; i++) {
            int p = pixels[i];
            bytes[j++] = (byte) p;
            bytes[j++] = (byte) (p >>> 8);
            bytes[j++] = (byte) (p >>> 16);
            bytes[j++] = (byte) 255;
        }
        return bytes;
    }
}
