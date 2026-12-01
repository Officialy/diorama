package dev.diorama.gtnh.capture;

import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import dev.diorama.Facing;
import dev.diorama.MapStyle;
import dev.diorama.Projection;
import dev.diorama.bake.PreparedBlockLooks;
import dev.diorama.bake.Looks;
import dev.diorama.bake.TileBaker;
import dev.diorama.bake.TileImage;
import dev.diorama.bake.TileKey;
import dev.diorama.bake.VoxelReader;
import dev.diorama.data.ChunkSnapshot;

/** Bounded numeric preview. Not a scheduler, loaded-world view or complete lighting halo. */
public final class TerrainPreview {

    public static final int MAX_SNAPSHOTS = 9;
    public static final int MAX_EXTENDED_SNAPSHOTS = 65 * 65;
    private static final int WORLD_TOP = 256;
    private static final int COARSE_STRIDE = Integer.getInteger("diorama.coarseStride", 4) == 2 ? 2
        : Integer.getInteger("diorama.coarseStride", 4) == 8 ? 8 : 4;
    // The canonical player-follow cut can round up just beyond the world storage span.
    private static final int MAX_CAVE_LAYER = WORLD_TOP + 4;

    private TerrainPreview() {}

    public static boolean caveFogEnabled(){return Boolean.getBoolean("diorama.caveFogOfWar");}

    /** A conservative voxel DDA: callback is invoked only until the first opaque/unknown cell. */
    public static void sightRay(double x,double y,double z,double dx,double dy,double dz,int radius,
        java.util.function.IntPredicate visit){
        int ox=(int)Math.floor(x),oy=(int)Math.floor(y),oz=(int)Math.floor(z);
        int cx=ox,cy=oy,cz=oz,side=radius*2+1;
        int sx=dx>0?1:-1,sy=dy>0?1:-1,sz=dz>0?1:-1;
        double tx=dx==0?Double.POSITIVE_INFINITY:(dx>0?cx+1-x:x-cx)/Math.abs(dx);
        double ty=dy==0?Double.POSITIVE_INFINITY:(dy>0?cy+1-y:y-cy)/Math.abs(dy);
        double tz=dz==0?Double.POSITIVE_INFINITY:(dz>0?cz+1-z:z-cz)/Math.abs(dz);
        double ax=dx==0?Double.POSITIVE_INFINITY:1/Math.abs(dx),ay=dy==0?Double.POSITIVE_INFINITY:1/Math.abs(dy),az=dz==0?Double.POSITIVE_INFINITY:1/Math.abs(dz);
        for(int i=0;i<radius*4+1;i++){
            int rx=cx-ox,ry=cy-oy,rz=cz-oz;
            if(Math.abs(rx)>radius||Math.abs(ry)>radius||Math.abs(rz)>radius||rx*rx+ry*ry+rz*rz>radius*radius)return;
            if(!visit.test(((ry+radius)*side+rz+radius)*side+rx+radius))return;
            double nearest=Math.min(tx,Math.min(ty,tz));if(!Double.isFinite(nearest)||nearest>radius)return;
            // Stop at exact edge/corner crossings instead of stepping diagonally past an occluder.
            if(tx==nearest&&ty==nearest||tx==nearest&&tz==nearest||ty==nearest&&tz==nearest)return;
            if(tx==nearest){cx+=sx;tx+=ax;}else if(ty==nearest){cy+=sy;ty+=ay;}else{cz+=sz;tz+=az;}
        }
    }

    /** Uses the current default north-facing projection; never changes global style or tile size. */
    public static TileKey keyFor(double x, double y, double z) {
        requireSupported();
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z))
            throw new IllegalArgumentException("Non-finite preview position");
        double u = Math.floor(Projection.u(x, z) / Projection.TILE_UNITS);
        double v = Math.floor(Projection.v(x, y, z) / Projection.TILE_UNITS);
        if (u < Integer.MIN_VALUE || u > Integer.MAX_VALUE || v < Integer.MIN_VALUE || v > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Preview tile coordinate overflow");
        TileKey key = new TileKey(TileKey.SURFACE, (int) u, (int) v);
        checkKey(key);
        requireSupported();
        return key;
    }

    public static Work prepare(PreparedBlockLooks looks, Object token, TileKey key,
        ChunkSnapshot @Nullable [] snapshots) {
        return new Work(looks, token, key, Objects.requireNonNull(snapshots, "snapshots"), false);
    }

    /** Full render-distance input: detached snapshot validation is deferred to the bake worker. */
    public static Work prepareExtended(PreparedBlockLooks looks, Object token, TileKey key, ChunkSnapshot[] snapshots) {
        return new Work(looks, token, key, Objects.requireNonNull(snapshots, "snapshots"), true);
    }

    public static Work prepareExtended(PreparedBlockLooks looks,Object token,TileKey key,ChunkSnapshot[] snapshots,
        Map<Long,BitSet> seen) {
        Work work=new Work(looks,token,key,Objects.requireNonNull(snapshots,"snapshots"),true);
        if(!key.isCave())throw new IllegalArgumentException("Sight mask requires cave tile");
        work.seen=new HashMap<>();
        for(ChunkSnapshot snapshot:snapshots)if(snapshot!=null){
            BitSet bits=seen.get(snapshot.key());
            if(bits!=null)work.seen.put(snapshot.key(),(BitSet)bits.clone());
        }
        return work;
    }

    public static boolean supported() {
        return MapStyle.get() == MapStyle.DEFAULT && Projection.facing() == Facing.NORTH
            && Projection.sin() == Math.sin(Math.toRadians(MapStyle.DEFAULT.pitchDegrees()))
            && Projection.cos() == Math.cos(Math.toRadians(MapStyle.DEFAULT.pitchDegrees()));
    }

    private static void requireSupported() {
        if (!supported())
            throw new IllegalStateException("Preview requires unchanged default style and north facing");
    }

    /** Exclusive cave ray ceiling; the raw layer remains part of the cache key. */
    public static int caveCeiling(TileKey key) {
        if (key.layer() <= 0 || key.layer() > MAX_CAVE_LAYER)
            throw new IllegalArgumentException("Expected a cave cut in 1.." + MAX_CAVE_LAYER);
        return Math.min(key.layer(), WORLD_TOP);
    }

    private static void checkKey(TileKey key) {
        Objects.requireNonNull(key, "key");
        if (key.lod() != 0) throw new IllegalArgumentException("Preview requires LOD0");
        if (key.isCave()) caveCeiling(key);
        // Canonical baker pixel origins are ints and include a neighbouring-pixel outline halo.
        for (int tile : new int[] { key.tileU(), key.tileV() }) {
            long origin = (long) tile * Projection.TILE_PIXELS;
            if (origin < (long) Integer.MIN_VALUE + Projection.TILE_PIXELS
                || origin + 2L * Projection.TILE_PIXELS > Integer.MAX_VALUE)
                throw new IllegalArgumentException("Preview raster coordinate overflow");
        }
    }

    /** Only detached snapshots and append-only published numeric looks cross into bake(). */
    public static final class Work implements VoxelReader.Inputs {

        private final PreparedBlockLooks looks;
        private final Object token;
        private final TileKey key;
        private final ChunkSnapshot[] snapshots;
        private final Map<Long, ChunkSnapshot> byCoordinate = new HashMap<>();
        private final boolean extended;
        private @Nullable Map<Long,BitSet> seen;
        private final boolean fastQuality;
        private final int count;
        private final int top;
        private final float[] sunTint;
        private final float[] shadowTint;
        private volatile boolean current = true;

        private Work(PreparedBlockLooks looks, Object token, TileKey key, ChunkSnapshot[] snapshots, boolean extended) {
            this.extended = extended;
            this.fastQuality = TileBaker.fast();
            this.looks = Objects.requireNonNull(looks, "looks");
            this.token = Objects.requireNonNull(token, "token");
            if (looks.session() != token) throw new IllegalArgumentException("Preview token does not own looks");
            checkKey(key);
            requireSupported();
            this.key = key;
            this.sunTint = MapStyle.DEFAULT.sunTint()
                .clone();
            this.shadowTint = MapStyle.DEFAULT.shadowTint()
                .clone();
            if (snapshots.length == 0 || snapshots.length > (extended ? MAX_EXTENDED_SNAPSHOTS : MAX_SNAPSHOTS))
                throw new IllegalArgumentException("Invalid preview snapshot count");
            this.snapshots = snapshots.clone();
            int n = 0, highest = Integer.MIN_VALUE;
            for (int i = 0; i < this.snapshots.length; i++) {
                ChunkSnapshot snapshot = this.snapshots[i];
                if (snapshot == null) continue;
                n++;
                if (!extended) validate(snapshot);
                else if (snapshot.lookDomain() != this.looks || snapshot.airId() != this.looks.airId()
                    || snapshot.minSectionY != 0
                    || snapshot.sectionCount() != 16)
                    throw new IllegalArgumentException("Invalid extended snapshot domain or height");
                if (this.byCoordinate.put(snapshot.key(), snapshot) != null)
                    throw new IllegalArgumentException("Duplicate preview chunk coordinate");
                highest = Math.max(highest, snapshot.maxY);
            }
            if (n == 0) throw new IllegalArgumentException("Preview requires at least one ready snapshot");
            this.count = n;
            this.top = key.isCave() ? caveCeiling(key) : highest == Integer.MIN_VALUE ? 0 : highest + 1;
            if (!this.stillCurrent()) throw new IllegalStateException("Preview style changed during preparation");
        }

        private void validate(ChunkSnapshot snapshot) {
            if (snapshot.lookDomain() != this.looks || snapshot.airId() != this.looks.airId())
                throw new IllegalArgumentException("Preview snapshot air/look domain mismatch");
            if (snapshot.minSectionY != 0 || snapshot.sectionCount() != 16)
                throw new IllegalArgumentException("Preview snapshot must cover 0..256");
            for (int coordinate : new int[] { snapshot.chunkX, snapshot.chunkZ }) {
                long origin = (long) coordinate * 16;
                if (origin < Integer.MIN_VALUE || origin + 15 > Integer.MAX_VALUE)
                    throw new IllegalArgumentException("Preview chunk block coordinate overflow");
            }
            int highest = Integer.MIN_VALUE;
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                int y = snapshot.surface(x, z);
                if (y != Integer.MIN_VALUE && (y < 0 || y > 255))
                    throw new IllegalArgumentException("Invalid preview surface height");
                highest = Math.max(highest, y);
            }
            if (snapshot.maxY != highest) throw new IllegalArgumentException("Preview maxY disagrees with column tops");
            for (int section = 0; section < 16; section++) {
                int[] ids = snapshot.sectionIds(section);
                if (ids == null) continue;
                for (int id : ids) {
                    if (id != ChunkSnapshot.UNKNOWN_LOOK && !this.looks.isPrepared(id))
                        throw new IllegalArgumentException("Preview snapshot contains an unprepared look");
                }
            }
        }

        public TileKey key() {
            return this.key;
        }

        public Object token() {
            return this.token;
        }

        public PreparedBlockLooks looks() {
            return this.looks;
        }

        public int snapshotCount() {
            return this.count;
        }

        /** Projection/style predicate only; the native owner must independently revalidate its epoch. */
        public boolean stillCurrent() {
            if (!this.current) return false;
            if (!supported() || this.fastQuality != TileBaker.fast()
                || !Arrays.equals(this.sunTint, MapStyle.DEFAULT.sunTint())
                || !Arrays.equals(this.shadowTint, MapStyle.DEFAULT.shadowTint())) {
                this.current = false;
                return false;
            }
            return true;
        }

        /** Full canonical ABGR tile; missing chunks remain unknown/transparent, never invented air. */
        public TileImage bake() {
            return this.bake(null);
        }

        /** Full HUD L0 refresh. An existing raster can become explicitly transparent, not absent. */
        public int @Nullable [] bakeDetail(int @Nullable [] history) {
            return this.bakeDetail(history, false);
        }

        public int @Nullable [] bakeDetail(int @Nullable [] history, boolean refined) {
            if (history != null) checkRaster(history);
            int[] fresh = Objects.requireNonNull(
                this.bake(null, refined)
                    .mips(),
                "full tile")[0];
            if (history == null || this.top != this.minY()) return PreviewTileStore.retain(history, fresh);
            int[] merged = history.clone();
            this.mergeDetail(merged, fresh, 0, 0, Projection.TILE_PIXELS);
            return merged;
        }

        /**
         * Updates only the requested 32px blocks (row-major tile coordinates). The returned full
         * L0 raster is detached from read-only history; it can be paired with the same mask.
         */
        public int[] bakeDetailPatches(int[] history, BitSet patches) {
            return this.bakeDetailPatches(history, patches, false);
        }

        public int[] bakeDetailPatches(int[] history, BitSet patches, boolean refined) {
            if (this.key.isCave()) throw new IllegalArgumentException("Cave previews require a full tile refresh");
            checkRaster(history);
            int perRow = Projection.TILE_PIXELS / TileImage.BLOCK;
            if (patches.isEmpty() || patches.length() > perRow * perRow)
                throw new IllegalArgumentException("Expected nonempty preview patch mask within the tile");
            TileImage image = this.bake(patches, refined);
            int[] merged = history.clone();
            for (TileImage.Patch patch : image.patches()) {
                this.mergeDetail(
                    merged,
                    patch.mips()[0],
                    patch.blockX() * TileImage.BLOCK,
                    patch.blockY() * TileImage.BLOCK,
                    TileImage.BLOCK);
            }
            return merged;
        }

        public static final int GPU_COLUMNS = 128, GPU_ROWS = 400;

        /** Detached surface height/colour texture for the approximate GPU preview. */
        private static float linearChannel(int c){
            float s=c/255F;
            return s<=0.04045F?s/12.92F:(float)Math.pow((s+0.055F)/1.055F,2.4);
        }
        private static final float[] GPU_LINEAR=new float[256];
        static {for(int i=0;i<256;i++)GPU_LINEAR[i]=linearChannel(i);}

        public float[] gpuColumns() {
            this.validateForBake();
            if (this.key.isCave()) throw new IllegalStateException("GPU surface preview only");
            float[] columns = new float[GPU_COLUMNS * GPU_ROWS * 4];
            for (int i = 3; i < columns.length; i += 4) columns[i] = -2;
            int x0 = (int) this.key.minU(), z0 = (int) Math.floor(this.key.minV() / Projection.sin());
            for (ChunkSnapshot snapshot : this.snapshots) {
                if (snapshot == null) continue;
                int[][] ids = new int[16][];
                boolean[] loaded = new boolean[16];
                ChunkSnapshot.Tints tints = snapshot.bakeTints();
                for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    int u = snapshot.chunkX * 16 + x - x0, v = snapshot.chunkZ * 16 + z - z0;
                    if (u < 0 || u >= GPU_COLUMNS || v < 0 || v >= GPU_ROWS) continue;
                    int i = (v * GPU_COLUMNS + u) * 4;
                    int y = snapshot.surface(x, z);
                    if (y < 0 || y >= 256) { columns[i + 3] = -1; continue; }
                    int section = y >> 4;
                    if (!loaded[section]) {
                        ids[section] = snapshot.sectionIds(section);
                        loaded[section] = true;
                    }
                    int[] states = ids[section];
                    if (states == null) continue;
                    int id = states.length == 1 ? states[0] : states[((y & 15) << 8) | (z << 4) | x];
                    if (id < 0 || !this.looks.isPrepared(id) || this.looks.kind[id] == Looks.AIR) continue;
                    int tint = this.looks.constantTint[id];
                    int col = (z << 4) | x;
                    if (tint < 0) tint = switch (this.looks.tint[id]) {
                        case Looks.TINT_GRASS -> tints.grass()[col];
                        case Looks.TINT_FOLIAGE -> tints.foliage()[col];
                        case Looks.TINT_DRY_FOLIAGE -> tints.dryFoliage()[col];
                        case Looks.TINT_WATER -> tints.water()[col];
                        default -> 0xFFFFFF;
                    };
                    float weight = this.looks.topTintWeight[id];
                    for (int channel = 0; channel < 3; channel++) {
                        int shift = 16 - channel * 8;
                        float plain=GPU_LINEAR[(this.looks.top[id]>>shift)&255];
                        float tinted=GPU_LINEAR[(this.looks.topTinted[id]>>shift)&255];
                        float multiplier=GPU_LINEAR[(tint>>shift)&255];
                        columns[i + channel] = plain * (1 - weight) + tinted * multiplier * weight;
                    }
                    columns[i + 3] = y + 1;
                }
            }
            return columns;
        }

        /**
         * Native projected surface geometry, never reconstructed from a raster.
         * Each vertex has local projected x/y and straight RGBA. Painter order is
         * far-to-near along Z, then ascending Y, for the fixed north projection.
         * Conservative full ray-span coverage is required to avoid revealing faces through gaps.
         */
        public float @Nullable [] nativeFaces(int maxFaces) {
            this.validateForBake();
            if(key.isCave()||top<=0||maxFaces<1||maxFaces>32768)return null;
            int x0=(int)key.minU(),z0=(int)Math.floor(key.minV()/Projection.sin());
            double sin=Projection.sin(),cos=Projection.cos(),v0=z0*sin-key.minV();
            int rows=(int)Math.ceil((key.units()+top*cos-v0)/sin)+2;
            if(rows>GPU_ROWS)return null;
            // For each X, track the nearest missing column in front of each face.
            // A face can be drawn only above the minimum projected V of that missing column.
            // This permits genuinely known geometry in a partially captured tile.
            int[] frontMissing=new int[GPU_COLUMNS*rows];
            for(int x=0;x<GPU_COLUMNS;x++){
                int missing=chunk((x0+x)>>4,(z0+rows)>>4)==null?rows:Integer.MAX_VALUE;
                for(int z=rows-1;z>=0;z--){
                    frontMissing[z*GPU_COLUMNS+x]=missing;
                    if(chunk((x0+x)>>4,(z0+z)>>4)==null)missing=z;
                }
            }
            java.util.Map<Long,int[][]> decoded=new HashMap<>();
            java.util.Map<Long,ChunkSnapshot.Tints> tintCache=new HashMap<>();
            it.unimi.dsi.fastutil.floats.FloatArrayList mesh=new it.unimi.dsi.fastutil.floats.FloatArrayList(8192);
            float[] cube={0,0,0,1,1,1};
            float[][] shapes=looks.shapes;
            for(int z=0;z<rows;z++)for(int x=0;x<GPU_COLUMNS;x++){
                int wx=x0+x,wz=z0+z;
                ChunkSnapshot current=chunk(wx>>4,wz>>4),south=chunk(wx>>4,(wz+1)>>4);
                if(current==null)continue;
                int missing=frontMissing[z*GPU_COLUMNS+x];
                float clipBottom=missing==Integer.MAX_VALUE?Projection.TILE_PIXELS:
                    (float)((v0+missing*sin-top*cos)*Projection.PIXELS_PER_UNIT);
                if(clipBottom<=0)continue;
                int yTop=current.surface(wx,wz);
                if(yTop<0)continue;
                int southTop=south==null?yTop:south.surface(wx,wz+1);
                int first=Math.max(0,Math.min(yTop,southTop+1));
                int[][] sections=decoded.get(current.key());
                if(sections==null){
                    sections=new int[16][];
                    for(int i=0;i<16;i++)sections[i]=current.sectionIds(i);
                    decoded.put(current.key(),sections);
                }
                ChunkSnapshot.Tints t=tintCache.get(current.key());
                if(t==null){t=current.bakeTints();tintCache.put(current.key(),t);}
                int column=((wz&15)<<4)|(wx&15);
                for(int y=first;y<=yTop;y++){
                    int[] section=sections[y>>4];
                    if(section==null)continue;
                    int id=section.length==1?section[0]:section[((y&15)<<8)|column];
                    if(id<0||!looks.isPrepared(id)||looks.kind[id]==Looks.AIR)continue;
                    // Vector art is intentionally flat-shaded. Treat foliage and transparent materials
                    // as stylised opaque faces rather than rejecting the entire tile.
                    int shape=looks.shape[id];
                    float[] boxes=shape==0?cube:shape<shapes.length?shapes[shape]:null;
                    if(boxes==null||boxes.length==0||boxes.length%6!=0||boxes.length>96)boxes=cube;
                    int tint=looks.constantTint[id];
                    if(tint<0)tint=switch(looks.tint[id]){
                        case Looks.TINT_GRASS -> t.grass()[column];
                        case Looks.TINT_FOLIAGE -> t.foliage()[column];
                        case Looks.TINT_DRY_FOLIAGE -> t.dryFoliage()[column];
                        case Looks.TINT_WATER -> t.water()[column];
                        default -> 0xFFFFFF;
                    };
                    int topColor=nativeColor(looks.top[id],looks.topTinted[id],looks.topTintWeight[id],tint,true,y);
                    int sideColor=nativeColor(looks.side[id],looks.sideTinted[id],looks.sideTintWeight[id],tint,false,y);
                    for(int b=0;b<boxes.length;b+=6){
                        float xA=(x+boxes[b])*Projection.PIXELS_PER_UNIT,xB=(x+boxes[b+3])*Projection.PIXELS_PER_UNIT;
                        float za=z+boxes[b+2],zb=z+boxes[b+5],ya=y+boxes[b+1],yb=y+boxes[b+4];
                        float nearTop=(float)((v0+zb*sin-yb*cos)*Projection.PIXELS_PER_UNIT);
                        float farTop=(float)((v0+za*sin-yb*cos)*Projection.PIXELS_PER_UNIT);
                        float nearBottom=(float)((v0+zb*sin-ya*cos)*Projection.PIXELS_PER_UNIT);
                        if(y==yTop&&!nativeQuad(mesh,maxFaces,xA,farTop,xB,Math.min(nearTop,clipBottom),topColor))return null;
                        if((y>southTop||shape!=0&&y==yTop)&&!nativeQuad(mesh,maxFaces,xA,nearTop,xB,Math.min(nearBottom,clipBottom),sideColor))return null;
                    }
                }
            }
            if(!stillCurrent())return null;
            return mesh.isEmpty()?null:mesh.toFloatArray();
        }

        private static int nativeColor(int plain,int tinted,float weight,int tint,boolean top,int y){
            float height=1+.22F*Math.max(-1,Math.min(1,(y-64)/64F));
            float direct=.62F*(top?1:.613F),factor=height*(top?1:.82F);
            float red=nativeChannel(plain,tinted,tint,weight,16)*(.34F*.74F+direct*1.14F)*factor;
            float green=nativeChannel(plain,tinted,tint,weight,8)*(.34F*.86F+direct)*factor;
            float blue=nativeChannel(plain,tinted,tint,weight,0)*(.34F*1.18F+direct*.8F)*factor;
            float l=.2126F*red+.7152F*green+.0722F*blue;
            return 0xFF000000|(encodeNative((l+(red-l)*1.35F)*1.16F)<<16)
                |(encodeNative((l+(green-l)*1.35F)*1.16F)<<8)|encodeNative((l+(blue-l)*1.35F)*1.16F);
        }

        private static float nativeChannel(int plain,int tinted,int tint,float weight,int shift){
            return GPU_LINEAR[(plain>>>shift)&255]*(1-weight)+GPU_LINEAR[(tinted>>>shift)&255]*GPU_LINEAR[(tint>>>shift)&255]*weight;
        }
        private static int encodeNative(float c){
            c=Math.max(0,Math.min(1,c));
            return Math.round(255*(c<=.0031308F?c*12.92F:1.055F*(float)Math.pow(c,1/2.4)-.055F));
        }

        private static boolean nativeQuad(it.unimi.dsi.fastutil.floats.FloatArrayList mesh,int maxFaces,
            float x0,float y0,float x1,float y1,int color){
            if(x1<=x0||y1<=y0||x1<=0||y1<=0||x0>=Projection.TILE_PIXELS||y0>=Projection.TILE_PIXELS)return true;
            if(mesh.size()/36>=maxFaces)return false;
            nativeVertex(mesh,x0,y0,color);nativeVertex(mesh,x1,y0,color);nativeVertex(mesh,x1,y1,color);
            nativeVertex(mesh,x0,y0,color);nativeVertex(mesh,x1,y1,color);nativeVertex(mesh,x0,y1,color);
            return true;
        }

        private static void nativeVertex(it.unimi.dsi.fastutil.floats.FloatArrayList mesh,float x,float y,int c){
            mesh.add(x);mesh.add(y);mesh.add(((c>>>16)&255)/255F);mesh.add(((c>>>8)&255)/255F);mesh.add((c&255)/255F);mesh.add(1F);
        }

        /** Unsigned 16-bit appearance ids; 65535 is unknown, zero is air. Layout x,z,y. */
        public short[] gpuVoxels() {
            this.validateForBake();
            if (this.key.isCave() || this.top <= 0 || this.top > 256)
                throw new IllegalStateException("GPU voxel refinement requires a nonempty surface tile");
            short[] voxels = new short[GPU_COLUMNS * GPU_ROWS * this.top];
            Arrays.fill(voxels, (short) -1);
            int x0 = (int) this.key.minU(), z0 = (int) Math.floor(this.key.minV() / Projection.sin());
            for (ChunkSnapshot snapshot : this.snapshots) {
                if (snapshot == null) continue;
                int sx = snapshot.chunkX * 16 - x0, sz = snapshot.chunkZ * 16 - z0;
                if (sx >= GPU_COLUMNS || sx + 16 <= 0 || sz >= GPU_ROWS || sz + 16 <= 0) continue;
                int lx0 = Math.max(0,-sx), lx1 = Math.min(16,GPU_COLUMNS-sx);
                int lz0 = Math.max(0,-sz), lz1 = Math.min(16,GPU_ROWS-sz);
                for (int section = 0; section < (this.top + 15) / 16; section++) {
                    int[] ids = snapshot.sectionIds(section);
                    for (int ly = 0; ly < 16 && section * 16 + ly < this.top; ly++) {
                        int y = section * 16 + ly;
                        for (int z = lz0; z < lz1; z++) {
                            int dst = (y * GPU_ROWS + sz + z) * GPU_COLUMNS + sx;
                            if (ids == null || ids.length == 1) {
                                int id = ids == null ? snapshot.airId() : ids[0];
                                Arrays.fill(voxels,dst+lx0,dst+lx1,(short) (id < 0 ? 65535 : id));
                            } else {
                                int from = (ly << 8) | (z << 4);
                                for (int x = lx0; x < lx1; x++) {
                                    int id = ids[from+x];
                                    voxels[dst+x] = (short) (id < 0 ? 65535 : id);
                                }
                            }
                        }
                    }
                }
            }
            return voxels;
        }

        public float[] gpuPalette() {
            this.validateForBake();
            float[] result = new float[256 * 128 * 6 * 4];
            // The owner may append immutable appearances while workers read already published ids.
            // used() is owner-only; scan the bounded published-kind array instead.
            for (int id = 1; id < Math.min(32768, this.looks.kind.length); id++) {
                if (!this.looks.isPrepared(id)) continue;
                int at = id * 4, stride = 32768 * 4;
                gpuRgb(result,at,this.looks.top[id],this.looks.topTintWeight[id]);
                gpuRgb(result,at+stride,this.looks.topTinted[id],this.looks.kind[id]);
                gpuRgb(result,at+stride*2,this.looks.side[id],this.looks.sideTintWeight[id]);
                gpuRgb(result,at+stride*3,this.looks.sideTinted[id],this.looks.tint[id]);
                int tint = this.looks.constantTint[id];
                gpuRgb(result,at+stride*4,tint < 0 ? 0xFFFFFF : tint,tint < 0 ? 0 : 1);
                result[at+stride*5] = this.looks.shape[id];
                result[at+stride*5+1] = this.looks.emission[id];
            }
            return result;
        }

        private static void gpuRgb(float[] target, int at, int rgb, float extra) {
            target[at] = ((rgb >>> 16) & 255) / 255F;
            target[at+1] = ((rgb >>> 8) & 255) / 255F;
            target[at+2] = (rgb & 255) / 255F;
            target[at+3] = extra;
        }

        public float[] gpuTints() {
            this.validateForBake();
            float[] result = new float[GPU_COLUMNS * 4 * GPU_ROWS * 4];
            Arrays.fill(result,1);
            int x0 = (int) this.key.minU(), z0 = (int) Math.floor(this.key.minV() / Projection.sin());
            for (ChunkSnapshot snapshot : this.snapshots) {
                if (snapshot == null) continue;
                ChunkSnapshot.Tints t = snapshot.bakeTints();
                for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    int u = snapshot.chunkX * 16 + x - x0, v = snapshot.chunkZ * 16 + z - z0;
                    if (u < 0 || u >= GPU_COLUMNS || v < 0 || v >= GPU_ROWS) continue;
                    int at = (v * GPU_COLUMNS * 4 + u * 4) * 4;
                    int col = (z << 4) | x;
                    gpuRgb(result,at,t.grass()[col],1);
                    gpuRgb(result,at+4,t.foliage()[col],1);
                    gpuRgb(result,at+8,t.dryFoliage()[col],1);
                    gpuRgb(result,at+12,t.water()[col],1);
                }
            }
            return result;
        }

        /** Each row holds up to 16 axis-aligned boxes, two texels per box. */
        public float[] gpuShapes() {
            this.validateForBake();
            float[][] shapes = this.looks.shapes;
            if (shapes.length > 8192) throw new IllegalStateException("GPU shape table exceeds limit");
            float[] result = new float[Math.max(1,shapes.length) * 32 * 4];
            for (int shape = 1; shape < shapes.length; shape++) {
                float[] boxes = shapes[shape];
                if (boxes == null || boxes.length == 0) continue;
                if (boxes.length > 96 || boxes.length % 6 != 0)
                    throw new IllegalStateException("GPU shape is not a bounded box union");
                int count = boxes.length / 6;
                for (int i = 0; i < count; i++) {
                    int at = shape * 128 + i * 8;
                    System.arraycopy(boxes,i*6,result,at,3);
                    System.arraycopy(boxes,i*6+3,result,at+4,3);
                    result[at+3] = count;
                }
            }
            return result;
        }

        public int[] bakeHighResolution() {
            this.validateForBake();
            if(seen!=null)throw new IllegalStateException("HD cave fog is not supported yet");
            int[] raster = TileBaker.bakeHighResolution(this.key, this, this.looks);
            if (!this.stillCurrent()) throw new IllegalStateException("Stale high-resolution preview");
            return raster;
        }

        /** Only fill gaps in existing confirmed detail; provisional samples must never replace it. */
        public int @Nullable [] bakeCoarse(int @Nullable [] history) {
            return bakeCoarse(history, COARSE_STRIDE);
        }

        public int @Nullable [] bakeCoarse(int @Nullable [] history, int stride) {
            if (history != null) checkRaster(history);
            this.validateForBake();
            if(seen!=null)throw new IllegalStateException("Coarse cave fog is not supported yet");
            int[] fresh = TileBaker.bakeCoarse(this.key, this, this.looks, stride);
            if (!this.stillCurrent()) throw new IllegalStateException("Preview projection/style changed while baking");
            return PreviewTileStore.retain(fresh, history);
        }

        private void validateForBake() {
            if (!this.stillCurrent()) throw new IllegalStateException("Stale preview projection/style");
            if (this.extended) for (ChunkSnapshot snapshot : this.snapshots) if (snapshot != null) validate(snapshot);
        }

        private TileImage bake(@Nullable BitSet patches) {
            return this.bake(patches, false);
        }

        private TileImage bake(@Nullable BitSet patches, boolean refined) {
            this.validateForBake();
            TileImage image = refined && seen==null ? TileBaker.bakeRefined(this.key, this, this.looks, patches)
                : TileBaker.bake(this.key, this, this.looks, patches, seen!=null);
            if (!this.stillCurrent()) throw new IllegalStateException("Preview projection/style changed while baking");
            return image;
        }

        private static void checkRaster(int[] history) {
            if (history.length != Projection.TILE_PIXELS * Projection.TILE_PIXELS)
                throw new IllegalArgumentException("Expected full preview history raster");
        }

        private void mergeDetail(int[] merged, int[] fresh, int x0, int y0, int edge) {
            for (int y = 0; y < edge; y++) {
                int dst = (y0 + y) * Projection.TILE_PIXELS + x0;
                for (int x = 0; x < edge; x++) {
                    int pixel = fresh[y * edge + x];
                    if ((pixel >>> 24) != 0 || ((merged[dst + x] >>> 24) != 0 && this.knownEmpty(x0 + x, y0 + y)))
                        merged[dst + x] = pixel;
                }
            }
        }

        private boolean knownEmpty(int x, int y) {
            // Zero normally means no ray was known. If all ready chunks are empty, TileBaker
            // exits before tracing. Clear only where the entire pixel footprint at the start
            // plane (world bottom) belongs to ready chunks; missing edges still retain history.
            if (this.top != this.minY()) return false;
            double step = 1.0 / Projection.PIXELS_PER_UNIT;
            int cx = (int) Math.floor(this.key.minU() + x * step) >> 4;
            double v = this.key.minV() + y * step;
            // Use the supported pitch, not a global projection that can change after bake().
            double invSin = 1.0 / Math.sin(Math.toRadians(MapStyle.DEFAULT.pitchDegrees()));
            int north = (int) Math.floor(v * invSin) >> 4;
            int south = (int) Math.floor((v + step) * invSin) >> 4;
            return this.chunk(cx, north) != null && (north == south || this.chunk(cx, south) != null);
        }

        @Override
        public @Nullable ChunkSnapshot chunk(int chunkX, int chunkZ) {
            return this.byCoordinate.get(ChunkSnapshot.key(chunkX, chunkZ));
        }

        @Override
        public int airId() {
            return this.looks.airId();
        }

        @Override
        public Object lookDomain() {
            return this.looks;
        }

        @Override
        public int minY() {
            return 0;
        }

        @Override
        public int maxY() {
            return WORLD_TOP;
        }

        @Override
        public int topY() {
            return this.top;
        }

        @Override
        public boolean isSeen(int x, int y, int z) {
            if(seen==null)return true;
            if(y<0||y>=256)return false;
            BitSet bits=seen.get(ChunkSnapshot.key(x>>4,z>>4));
            return bits!=null&&bits.get((y<<8)|((z&15)<<4)|(x&15));
        }
    }
}
