package com.j2meplay.aot;

import java.io.*;
import java.util.zip.InflaterInputStream;

/** PNG decoding for the guest framebuffer, without a desktop graphics dependency. */
final class MidpImage {
    static final String OWNER = "javax/microedition/lcdui/Image";
    final int width, height;
    final int[] pixels;
    final boolean mutable;

    MidpImage(int width, int height, boolean mutable) {
        if (width < 1 || height < 1 || width > 16384 || height > 16384 || (long) width * height > 4194304L)
            throw new IllegalArgumentException("Invalid image dimensions");
        this.width = width;
        this.height = height;
        this.mutable = mutable;
        pixels = new int[width * height];
        if (mutable) java.util.Arrays.fill(pixels, 0xffffffff);
    }

    static MidpImage region(MidpImage src,int x,int y,int w,int h,int transform) {
        if(w<=0||h<=0||x<0||y<0||(long)x+w>src.width||(long)y+h>src.height||transform<0||transform>7)throw new IllegalArgumentException("Invalid image region");
        boolean swap=transform>=4;
        MidpImage out=new MidpImage(swap?h:w,swap?w:h,false);
        for(int sy=0;sy<h;sy++)for(int sx=0;sx<w;sx++){
            int dx=sx,dy=sy;
            switch(transform){
                case 1:dy=h-1-sy;break;
                case 2:dx=w-1-sx;break;
                case 3:dx=w-1-sx;dy=h-1-sy;break;
                case 4:dx=sy;dy=sx;break;
                case 5:dx=h-1-sy;dy=sx;break;
                case 6:dx=sy;dy=w-1-sx;break;
                case 7:dx=h-1-sy;dy=w-1-sx;break;
            }
            out.pixels[dy*out.width+dx]=src.pixels[(y+sy)*src.width+x+sx];
        }
        return out;
    }
    static MidpImage decode(byte[] bytes) throws IOException {
        if (bytes == null) throw new IOException("Missing image");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readLong() != 0x89504e470d0a1a0aL) throw new IOException("Unsupported image format");
        int width = 0, height = 0, depth = 0, color = -1, interlace = 0;
        byte[] palette = null, transparency = null;
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        while (in.available() >= 12) {
            int size = in.readInt(), type = in.readInt();
            if (size < 0 || size > in.available() - 4) throw new IOException("Invalid PNG chunk");
            byte[] data = new byte[size]; in.readFully(data); in.readInt();
            if (type == 0x49484452) {
                if (size != 13) throw new IOException("Invalid PNG header");
                DataInputStream header = new DataInputStream(new ByteArrayInputStream(data));
                width = header.readInt(); height = header.readInt();
                depth = header.readUnsignedByte(); color = header.readUnsignedByte();
                if (header.readUnsignedByte() != 0 || header.readUnsignedByte() != 0)
                    throw new IOException("Unsupported PNG compression");
                interlace = header.readUnsignedByte();
            } else if (type == 0x504c5445) palette = data;
            else if (type == 0x74524e53) transparency = data;
            else if (type == 0x49444154) compressed.write(data);
            else if (type == 0x49454e44) break;
        }
        int channels = color == 0 || color == 3 ? 1 : color == 2 ? 3 : color == 4 ? 2 : color == 6 ? 4 : 0;
        if (channels == 0 || interlace != 0 || (depth != 8 &&
                !((color == 0 || color == 3) && (depth == 1 || depth == 2 || depth == 4))))
            throw new IOException("Unsupported PNG encoding");
        MidpImage image = new MidpImage(width, height, false);
        int rowBytes = (width * channels * depth + 7) / 8;
        int stride = Math.max(1, (channels * depth + 7) / 8);
        byte[] previous = new byte[rowBytes], row = new byte[rowBytes];
        try (DataInputStream pixels = new DataInputStream(new InflaterInputStream(
                new ByteArrayInputStream(compressed.toByteArray())))) {
            for (int y = 0; y < height; y++) {
                int filter = pixels.readUnsignedByte();
                pixels.readFully(row);
                for (int i = 0; i < rowBytes; i++) {
                    int left = i < stride ? 0 : row[i - stride] & 255;
                    int up = previous[i] & 255;
                    int upperLeft = i < stride ? 0 : previous[i - stride] & 255;
                    int add;
                    switch (filter) {
                        case 0: add = 0; break;
                        case 1: add = left; break;
                        case 2: add = up; break;
                        case 3: add = (left + up) / 2; break;
                        case 4: add = paeth(left, up, upperLeft); break;
                        default: throw new IOException("Invalid PNG filter");
                    }
                    row[i] = (byte) ((row[i] & 255) + add);
                }
                for (int x = 0; x < width; x++) {
                    int r, g, b, a = 255;
                    int sample = depth == 8 ? row[x * channels] & 255 :
                            (row[x * depth / 8] >>> (8 - depth - (x * depth % 8))) & ((1 << depth) - 1);
                    if (color == 3) {
                        if (palette == null || sample * 3 + 2 >= palette.length) throw new IOException("Invalid PNG palette");
                        r = palette[sample * 3] & 255; g = palette[sample * 3 + 1] & 255; b = palette[sample * 3 + 2] & 255;
                        if (transparency != null && sample < transparency.length) a = transparency[sample] & 255;
                    } else if (color == 0 || color == 4) {
                        r = g = b = sample * 255 / ((1 << depth) - 1);
                        if (color == 4) a = row[x * channels + 1] & 255;
                        else if (transparency != null && transparency.length == 2 &&
                                sample == ((transparency[0] & 255) << 8 | (transparency[1] & 255))) a = 0;
                    } else {
                        int i = x * channels;
                        r = row[i] & 255; g = row[i + 1] & 255; b = row[i + 2] & 255;
                        if (color == 6) a = row[i + 3] & 255;
                        else if (transparency != null && transparency.length == 6 &&
                                r == ((transparency[0] & 255) << 8 | (transparency[1] & 255)) &&
                                g == ((transparency[2] & 255) << 8 | (transparency[3] & 255)) &&
                                b == ((transparency[4] & 255) << 8 | (transparency[5] & 255))) a = 0;
                    }
                    image.pixels[y * width + x] = a << 24 | r << 16 | g << 8 | b;
                }
                byte[] swap = previous; previous = row; row = swap;
            }
        }
        return image;
    }

    private static int paeth(int a, int b, int c) {
        int p = a + b - c, pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
        return pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
    }

    Object invoke(String key, Object[] args) {
        switch (key) {
            case "getWidth()I": return width;
            case "getHeight()I": return height;
            case "isMutable()Z": return mutable ? 1 : 0;
            case "getGraphics()Ljavax/microedition/lcdui/Graphics;":
                if (!mutable) throw new IllegalStateException("Immutable image");
                return new MidpGraphics(width, height, pixels);
            case "getRGB([IIIIIII)V": {
                int[] target = (int[]) args[0];
                int offset = (Integer) args[1], scan = (Integer) args[2];
                int x = (Integer) args[3], y = (Integer) args[4], w = (Integer) args[5], h = (Integer) args[6];
                if (x < 0 || y < 0 || w < 0 || h < 0 || x > width - w || y > height - h)
                    throw new IllegalArgumentException("Image region");
                for (int i = 0; i < h; i++)
                    System.arraycopy(pixels, (y + i) * width + x, target, offset + i * scan, w);
                return null;
            }
            default: throw new NoSuchMethodError(OWNER + "." + key);
        }
    }
}
