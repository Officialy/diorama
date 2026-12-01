package dev.diorama.gtnh.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import dev.diorama.Projection;
import dev.diorama.bake.TileKey;

/** Shared map camera and tile geometry, in projected map units and GUI pixels. */
final class MapViewportController {

    // Exact legacy Xaero control messages only. 1.7.10 cannot authenticate the origin of chat.
    // An incoming message may tighten restrictions, never relax them.
    static int tightenRules(int previous,String message) {
        if("§f§a§i§r§x§a§e§r§o".equals(message))return previous|1;
        if("§n§o§m§i§n§i§m§a§p".equals(message))return previous|2;
        return previous;
    }

    private static final double WHEEL_FACTOR = 1.25;
    // Match the detailed zoom cutoff in the modern MapViewport, in GUI pixels per unit.
    private static final double DETAILED_ZOOM = 0.5;
    private final double minPixelsPerUnit, maxPixelsPerUnit;
    private double centerU, centerV, pixelsPerUnit;
    private int x, y, width, height;

    MapViewportController(double centerU, double centerV, double pixelsPerUnit, double minPixelsPerUnit,
        double maxPixelsPerUnit) {
        if (!(minPixelsPerUnit > 0) || !(maxPixelsPerUnit >= minPixelsPerUnit)
            || !Double.isFinite(maxPixelsPerUnit)
            || !Double.isFinite(pixelsPerUnit)
            || !(pixelsPerUnit > 0)) {
            throw new IllegalArgumentException("Invalid map scale");
        }
        this.minPixelsPerUnit = minPixelsPerUnit;
        this.maxPixelsPerUnit = maxPixelsPerUnit;
        this.pixelsPerUnit = clampScale(pixelsPerUnit);
        recenter(centerU, centerV);
    }

    /** Change the GUI rectangle without moving or zooming the camera. Zero-sized views draw nothing. */
    void resize(int x, int y, int width, int height) {
        if (width < 0 || height < 0) throw new IllegalArgumentException("Negative viewport size");
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
    }

    double centerU() {
        return centerU;
    }

    double centerV() {
        return centerV;
    }

    double pixelsPerUnit() {
        return pixelsPerUnit;
    }

    double screenX(double u) {
        return x + width / 2.0 + (u - centerU) * pixelsPerUnit;
    }

    double screenY(double v) {
        return y + height / 2.0 + (v - centerV) * pixelsPerUnit;
    }

    double projectedU(double mouseX) {
        return centerU + (mouseX - (x + width / 2.0)) / pixelsPerUnit;
    }

    double projectedV(double mouseY) {
        return centerV + (mouseY - (y + height / 2.0)) / pixelsPerUnit;
    }

    /** Recenter on an already projected point, retaining the current zoom. */
    void recenter(double u, double v) {
        if (!Double.isFinite(u) || !Double.isFinite(v)) throw new IllegalArgumentException("Invalid map center");
        centerU = u;
        centerV = v;
    }

    /** Drag the map content by this many GUI pixels. */
    void panBy(double dx, double dy) {
        recenter(centerU - dx / pixelsPerUnit, centerV - dy / pixelsPerUnit);
    }

    /** Positive wheel steps zoom in. Keep the cursor's map point fixed, including on a clamped step. */
    void zoomAt(double mouseX, double mouseY, double steps) {
        if (!Double.isFinite(steps)) throw new IllegalArgumentException("Invalid map wheel input");
        double next = clampScale(pixelsPerUnit * Math.pow(WHEEL_FACTOR, steps));
        if (next == pixelsPerUnit) return;
        double offsetX = mouseX - (x + width / 2.0);
        double offsetY = mouseY - (y + height / 2.0);
        recenter(projectedU(mouseX) - offsetX / next, projectedV(mouseY) - offsetY / next);
        pixelsPerUnit = next;
    }

    private double clampScale(double scale) {
        return Math.max(minPixelsPerUnit, Math.min(maxPixelsPerUnit, scale));
    }

    /** Preferred shared surface LOD by zoom only; callers may fall back to detail if needed. */
    int preferredLod() {
        return pixelsPerUnit < DETAILED_ZOOM ? 1 : 0;
    }

    /** Visible detail surface tiles in row-major order. */
    List<Tile> tiles() {
        return tiles(0);
    }

    /** Visible surface tiles at the requested LOD, in row-major order. Use {@link #clip} for sparse maps. */
    List<Tile> tiles(int lod) {
        return tiles(TileKey.SURFACE, lod);
    }

    List<Tile> tiles(int layer, int lod) {
        if (lod < 0 || lod > 1) throw new IllegalArgumentException("Expected LOD0 or LOD1");
        if (width == 0 || height == 0) return List.of();
        double units = (double) Projection.TILE_UNITS * (1 << lod);
        // Include boundary candidates, then use the same positive-area test as sparse clipping.
        // Do not narrow to int before looping: the exclusive end may be Integer.MAX_VALUE + 1.
        long firstU = firstTile(projectedU(x), units);
        long firstV = firstTile(projectedV(y), units);
        long endU = endTile(projectedU(x + (double) width), units);
        long endV = endTile(projectedV(y + (double) height), units);
        if (firstU >= endU || firstV >= endV) return List.of();
        List<Tile> visible = new ArrayList<>();
        for (long v = firstV; v < endV; v++) {
            for (long u = firstU; u < endU; u++) {
                Tile tile = clip(new TileKey(layer, (int) u, (int) v, lod));
                if (tile != null) visible.add(tile);
            }
        }
        return List.copyOf(visible);
    }

    List<TileKey> wanted(int layer,int lod,int limit) {
        if(limit<=0)return List.of();
        List<Tile> candidates=new ArrayList<>(tiles(layer,lod));
        candidates.sort(java.util.Comparator.comparingDouble(tile ->
            Math.hypot(tile.key().minU()+tile.key().units()*.5-centerU,
                tile.key().minV()+tile.key().units()*.5-centerV)));
        List<TileKey> result=new ArrayList<>();
        for(Tile tile:candidates) {
            if(result.size()>=limit)break;
            result.add(tile.key());
        }
        return result;
    }

    private static long firstTile(double at, double units) {
        return (long) Math.max(Integer.MIN_VALUE, Math.floor(at / units) - 1);
    }

    private static long endTile(double at, double units) {
        return (long) Math.min(Integer.MAX_VALUE + 1.0, Math.floor(at / units) + 1);
    }

    /** Clip a known tile at any supported LOD. Returns null for no positive-area intersection. */
    Tile clip(TileKey key) {
        if (width == 0 || height == 0) return null;
        if (key.lod() < 0 || key.lod() > TileKey.MAX_LOD) throw new IllegalArgumentException("Invalid tile LOD");
        double units = key.units();
        double left = key.minU(), top = key.minV();
        double sx0 = screenX(left), sy0 = screenY(top);
        double sx1 = screenX(left + units), sy1 = screenY(top + units);
        double x0 = Math.max(x, sx0), y0 = Math.max(y, sy0);
        double x1 = Math.min(x + (double) width, sx1), y1 = Math.min(y + (double) height, sy1);
        if (!(x0 < x1 && y0 < y1)) return null;
        double size = units * pixelsPerUnit;
        return new Tile(
            key,
            x0,
            y0,
            x1,
            y1,
            x0 == sx0 ? 0 : uv((x0 - sx0) / size),
            y0 == sy0 ? 0 : uv((y0 - sy0) / size),
            x1 == sx1 ? 1 : uv(1 - (sx1 - x1) / size),
            y1 == sy1 ? 1 : uv(1 - (sy1 - y1) / size));
    }

    private static double uv(double value) {
        return Math.max(0, Math.min(1, value));
    }

    /**
     * Compact SVG path geometry: five integers per closed M/H/V/H/Z path
     * (x0,y0,x1,y1,ABGR fill). Vertically merge identical horizontal spans.
     * Alpha is exact, and the colour simplification is optional and bounded.
     * Null means the tile is too complex and should retain its raster representation.
     */
    static int @org.jspecify.annotations.Nullable [] vectorPaths(int[] pixels,int limit) {
        int[] exact=vectorPaths(pixels,limit,8);
        if(exact!=null)return exact;
        int[] reduced=vectorPaths(pixels,limit,5);
        return reduced!=null?reduced:vectorPaths(pixels,limit,4);
    }

    static int @org.jspecify.annotations.Nullable [] vectorPaths(int[] pixels,int limit,int bits) {
        int edge=(int)Math.sqrt(pixels.length);
        if(edge<1||edge>1024||edge*edge!=pixels.length||limit<1||limit>32768||bits<4||bits>8)
            throw new IllegalArgumentException("Invalid vector tile");
        int[] paths=new int[Math.min(limit,pixels.length)*5];
        int[] previous=new int[edge],next=new int[edge];
        java.util.Arrays.fill(previous,-1);
        int size=0;
        for(int y=0;y<edge;y++) {
            java.util.Arrays.fill(next,-1);
            for(int x=0;x<edge;) {
                int color=vectorColor(pixels[y*edge+x],bits),end=x+1;
                while(end<edge&&vectorColor(pixels[y*edge+end],bits)==color)end++;
                if((color>>>24)!=0) {
                    int old=previous[x];
                    if(old>=0&&paths[old+2]==end&&paths[old+4]==color) {
                        paths[old+3]=y+1;next[x]=old;
                    } else {
                        if(size==paths.length)return null;
                        paths[size]=x;paths[size+1]=y;paths[size+2]=end;paths[size+3]=y+1;paths[size+4]=color;
                        next[x]=size;size+=5;
                    }
                }
                x=end;
            }
            int[] swap=previous;previous=next;next=swap;
        }
        return java.util.Arrays.copyOf(paths,size);
    }

    private static int vectorColor(int abgr,int bits) {
        if((abgr>>>24)==0)return 0;
        if(bits==8)return abgr;
        int result=abgr&0xFF000000,levels=(1<<bits)-1;
        for(int shift=0;shift<24;shift+=8) {
            int c=(abgr>>>shift)&255;
            int rounded=(c*levels+127)/255;
            result|=((rounded*255+levels/2)/levels)<<shift;
        }
        return result;
    }

    /** Render detached ABGR tiles into a bounded ARGB PNG raster. Prefer detail over overview. */
    static int[] exportRaster(Map<TileKey, int[]> tiles, int layer, double u0, double v0,
        double u1, double v1, int width, int height) {
        if (width < 1 || width > 4096 || height < 1 || height > 4096
            || !Double.isFinite(u0) || !Double.isFinite(v0) || !Double.isFinite(u1) || !Double.isFinite(v1)
            || u1 <= u0 || v1 <= v0) throw new IllegalArgumentException("Invalid export area");
        int[] output = new int[width * height];
        int edge = Projection.TILE_PIXELS;
        int units = Projection.TILE_UNITS;
        int[] col0 = new int[width], col1 = new int[width], x0 = new int[width], x1 = new int[width];
        for (int x=0; x<width; x++) {
            double u = u0 + (x+.5)*(u1-u0)/width;
            col0[x] = (int)Math.floor(u/units);
            col1[x] = (int)Math.floor(u/(2*units));
            x0[x] = sampleIndex(u,col0[x],units,edge);
            x1[x] = sampleIndex(u,col1[x],2*units,edge);
        }
        for (int y=0; y<height; y++) {
            double v = v0 + (y+.5)*(v1-v0)/height;
            int row0=(int)Math.floor(v/units), row1=(int)Math.floor(v/(2*units));
            int y0=sampleIndex(v,row0,units,edge)*edge, y1=sampleIndex(v,row1,2*units,edge)*edge;
            int[] detail=null, overview=null;
            for (int x=0;x<width;x++) {
                if(x==0||col0[x]!=col0[x-1]) detail=tiles.get(new TileKey(layer,col0[x],row0,0));
                if(x==0||col1[x]!=col1[x-1]) overview=tiles.get(new TileKey(layer,col1[x],row1,1));
                int p=detail==null?0:detail[y0+x0[x]];
                if((p>>>24)==0&&overview!=null)p=overview[y1+x1[x]];
                output[y*width+x]=(p&0xFF00FF00)|((p&255)<<16)|((p>>>16)&255);
            }
        }
        return output;
    }

    private static int sampleIndex(double coordinate,int tile,int units,int edge) {
        return Math.max(0,Math.min(edge-1,(int)Math.floor((coordinate-(double)tile*units)*edge/units)));
    }

    /** Clipped absolute GUI edges paired with normalized source texture edges. */
    record Tile(TileKey key, double x0, double y0, double x1, double y1, double u0, double v0, double u1, double v1) {}
}
