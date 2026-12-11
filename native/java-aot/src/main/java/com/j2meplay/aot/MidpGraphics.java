package com.j2meplay.aot;

import java.util.Arrays;

/** Software MIDP framebuffer. Presentation is handled by the iOS texture plugin. */
final class MidpGraphics {
    final int width, height;
    private final int[] pixels;
    private int color;
    private MidpFont font = MidpFont.DEFAULT;
    private int stroke;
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

    MidpGraphics(int width, int height, int[] pixels) {
        this.width = width; this.height = height; this.pixels = pixels;
        reset();
    }

    void reset() {
        color = 0xff000000;
        font = MidpFont.DEFAULT; stroke = 0;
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
            case "getRedComponent()I": return color >> 16 & 255;
            case "getGreenComponent()I": return color >> 8 & 255;
            case "getBlueComponent()I": return color & 255;
            case "setGrayScale(I)V": { int gray=num(args,0); if(gray<0 || gray>255)throw new IllegalArgumentException(); color=0xff000000|gray*0x10101; return null; }
            case "getGrayScale()I": return ((color>>16&255)*30+(color>>8&255)*59+(color&255)*11)/100;
            case "getDisplayColor(I)I": return num(args,0)&0xffffff;
            case "setStrokeStyle(I)V": stroke=num(args,0); if(stroke!=0&&stroke!=1)throw new IllegalArgumentException(); return null;
            case "getStrokeStyle()I": return stroke;
            case "setFont(Ljavax/microedition/lcdui/Font;)V": font=args[0]==null?MidpFont.DEFAULT:(MidpFont)CoreHost.value(args[0]); return null;
            case "getFont()Ljavax/microedition/lcdui/Font;": return new CoreHost.Ref(MidpFont.OWNER,font);
            case "drawString(Ljava/lang/String;III)V": font.draw(this,CoreHost.string(args[0]),num(args,1),num(args,2),num(args,3)); return null;
            case "drawSubstring(Ljava/lang/String;IIIII)V": font.draw(this,CoreHost.string(args[0]).substring(num(args,1),num(args,1)+num(args,2)),num(args,3),num(args,4),num(args,5)); return null;
            case "drawChar(CIII)V": font.draw(this,Character.toString((char)num(args,0)),num(args,1),num(args,2),num(args,3)); return null;
            case "drawChars([CIIIII)V": font.draw(this,new String((char[])args[0],num(args,1),num(args,2)),num(args,3),num(args,4),num(args,5)); return null;
            case "drawLine(IIII)V": line(num(args,0),num(args,1),num(args,2),num(args,3)); return null;
            case "drawRegion(Ljavax/microedition/lcdui/Image;IIIIIIII)V": {
                MidpImage image=MidpImage.region((MidpImage)args[0],num(args,1),num(args,2),num(args,3),num(args,4),num(args,5));
                blit(image.pixels,image.width,image.height,num(args,6),num(args,7),num(args,8)); return null;
            }
            case "drawRGB([IIIIIIIZ)V": {
                int[] data=(int[])args[0]; int offset=num(args,1), stride=num(args,2), w=num(args,5),h=num(args,6);
                if(w<0||h<0||w>2048||h>2048)throw new IllegalArgumentException();
                int[] rgb=new int[w*h];
                for(int row=0;row<h;row++)for(int col=0;col<w;col++)rgb[row*w+col]=data[offset+row*stride+col] | (num(args,7)==0?0xff000000:0);
                blit(rgb,w,h,num(args,3),num(args,4),20);return null;
            }
            case "drawArc(IIIIII)V": case "fillArc(IIIIII)V":
                arc(num(args,0),num(args,1),num(args,2),num(args,3),num(args,4),num(args,5),signature.startsWith("fill")); return null;
            case "drawRoundRect(IIIIII)V": case "fillRoundRect(IIIIII)V":
                roundRect(num(args,0),num(args,1),num(args,2),num(args,3),num(args,4),num(args,5),signature.startsWith("fill")); return null;
            case "fillTriangle(IIIIII)V":
                triangle(num(args,0),num(args,1),num(args,2),num(args,3),num(args,4),num(args,5));return null;
            case "drawImage(Ljavax/microedition/lcdui/Image;III)V": {
                MidpImage image = (MidpImage) args[0];
                blit(image.pixels, image.width, image.height, num(args, 1), num(args, 2), num(args, 3));
                return null;
            }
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

    void plot(int x,int y) {
        long px=(long)x+tx,py=(long)y+ty;
        if(px>=left && px<right && py>=top && py<bottom)pixels[(int)py*width+(int)px]=color;
    }

    private void line(int x1,int y1,int x2,int y2) {
        // Clip the line before rasterizing, so off-screen coordinates cannot cause long loops.
        double dx=(double)x2-x1,dy=(double)y2-y1;
        double t0=0,t1=1;
        double[] p={-dx,dx,-dy,dy};
        double[] q={(double)x1+tx-left,(double)right-1-x1-tx,(double)y1+ty-top,(double)bottom-1-y1-ty};
        for(int i=0;i<4;i++) {
            if(p[i]==0){if(q[i]<0)return;}
            else {double r=q[i]/p[i];if(p[i]<0)t0=Math.max(t0,r);else t1=Math.min(t1,r);}
        }
        if(t0>t1)return;
        int x=(int)Math.round(x1+t0*dx),y=(int)Math.round(y1+t0*dy);
        int ex=(int)Math.round(x1+t1*dx),ey=(int)Math.round(y1+t1*dy);
        int ax=Math.abs(ex-x),ay=-Math.abs(ey-y),sx=x<ex?1:-1,sy=y<ey?1:-1,err=ax+ay,step=0;
        while(true){if(stroke==0||(step++&1)==0)plot(x,y);if(x==ex&&y==ey)break;int e=2*err;if(e>=ay){err+=ay;x+=sx;}if(e<=ax){err+=ax;y+=sy;}}
    }
    private void arc(int x,int y,int w,int h,int start,int angle,boolean fill) {
        if(w<=0||h<=0||angle==0)return;
        double rx=w/2.0,ry=h/2.0,cx=x+rx,cy=y+ry;
        int x0=clamp((long)x+tx,left,right),x1=clamp((long)x+w+tx+1,left,right);
        int y0=clamp((long)y+ty,top,bottom),y1=clamp((long)y+h+ty+1,top,bottom);
        for(int py=y0;py<y1;py++)for(int px=x0;px<x1;px++){
            double a=(px-tx-cx)/rx,b=(cy-py+ty)/ry,r=a*a+b*b;
            if(r>1.08||(!fill&&r<Math.max(0,1-2/Math.min(rx,ry))))continue;
            double deg=(Math.toDegrees(Math.atan2(b,a))-start)%360;if(deg<0)deg+=360;
            if(Math.abs((long)angle)>=360||(angle>0?deg<=angle:deg==0||deg>=360+angle))plot(px-tx,py-ty);
        }
    }
    private void roundRect(int x,int y,int w,int h,int aw,int ah,boolean filled) {
        if(w<=0||h<=0)return;
        double rx=Math.min(w,Math.max(0,aw))/2.0,ry=Math.min(h,Math.max(0,ah))/2.0;
        int x0=clamp((long)x+tx,left,right),x1=clamp((long)x+w+tx+1,left,right);
        int y0=clamp((long)y+ty,top,bottom),y1=clamp((long)y+h+ty+1,top,bottom);
        for(int py=y0;py<y1;py++)for(int px=x0;px<x1;px++){
            double xx=px-tx-x,yy=py-ty-y;
            double a=Math.max(0,Math.max(rx-xx,xx-(w-rx))),b=Math.max(0,Math.max(ry-yy,yy-(h-ry)));
            double d=(rx==0?0:a*a/(rx*rx))+(ry==0?0:b*b/(ry*ry));
            if(d>1.05)continue;
            if(filled||xx==0||yy==0||xx==w||yy==h||d>=Math.max(0,1-2/Math.max(1,Math.min(rx,ry)))&&(a>0&&b>0))plot(px-tx,py-ty);
        }
    }
    private static double edge(int x1,int y1,int x2,int y2,int x,int y){
        return ((double)x-x1)*((double)y2-y1)-((double)y-y1)*((double)x2-x1);
    }
    private void triangle(int a,int b,int c,int d,int e,int f){
        int l=clamp((long)Math.min(a,Math.min(c,e))+tx,left,right),r=clamp((long)Math.max(a,Math.max(c,e))+tx+1,left,right);
        int t=clamp((long)Math.min(b,Math.min(d,f))+ty,top,bottom),v=clamp((long)Math.max(b,Math.max(d,f))+ty+1,top,bottom);
        for(int y=t;y<v;y++)for(int x=l;x<r;x++){
            double p=edge(a,b,c,d,x-tx,y-ty),q=edge(c,d,e,f,x-tx,y-ty),s=edge(e,f,a,b,x-tx,y-ty);
            if((p>=0&&q>=0&&s>=0)||(p<=0&&q<=0&&s<=0))plot(x-tx,y-ty);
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

    private void blit(int[] data, int w, int h, int x, int y, int anchor) {
        if ((anchor & 1) != 0) x -= w / 2;
        else if ((anchor & 8) != 0) x -= w;
        if ((anchor & 2) != 0) y -= h / 2;
        else if ((anchor & 32) != 0) y -= h;
        long px = (long) x + tx, py = (long) y + ty;
        int x0 = clamp(px, left, right), x1 = clamp(px + w, left, right);
        int y0 = clamp(py, top, bottom), y1 = clamp(py + h, top, bottom);
        for (int row = y0; row < y1; row++) {
            for (int col = x0; col < x1; col++) {
                int source = data[(int) (row - py) * w + (int) (col - px)];
                int alpha = source >>> 24, index = row * width + col;
                if (alpha == 255) pixels[index] = source;
                else if (alpha != 0) {
                    int target = pixels[index], inv = 255 - alpha;
                    int r = ((source >> 16 & 255) * alpha + (target >> 16 & 255) * inv) / 255;
                    int g = ((source >> 8 & 255) * alpha + (target >> 8 & 255) * inv) / 255;
                    int b = ((source & 255) * alpha + (target & 255) * inv) / 255;
                    pixels[index] = 0xff000000 | r << 16 | g << 8 | b;
                }
            }
        }
    }

    void copyRegion(MidpGraphics source, int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        int x0 = Math.max(0, x), y0 = Math.max(0, y);
        int x1 = (int)Math.min(Math.min(width, source.width), (long)x + w);
        int y1 = (int)Math.min(Math.min(height, source.height), (long)y + h);
        if (x1 <= x0 || y1 <= y0) return;
        for (int row = y0; row < y1; row++)
            System.arraycopy(source.pixels, row * source.width + x0, pixels, row * width + x0, x1 - x0);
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
