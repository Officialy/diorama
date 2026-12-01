package dev.diorama.gtnh.client;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import dev.diorama.Projection;
import dev.diorama.bake.TileKey;
import dev.diorama.data.ChunkSnapshot;
import dev.diorama.gtnh.capture.ChunkCapture;
import dev.diorama.gtnh.capture.TerrainMetrics;
import dev.diorama.gtnh.capture.TerrainPreview;

/** Main-thread capture and change coalescing shared by the map and HUD. */
final class TerrainWindow {

    private static final Logger LOG = LogManager.getLogger("Diorama");
    // 32K states cost roughly 1.3 MiB for the base primitive arrays, before maps/shapes.
    static final int CAPACITY = 32768;
    private final ClientCaptureLifecycle.Session session;
    private final BooleanSupplier accepts;
    private final TerrainPreviewRefresh refresh;
    private final @Nullable BiConsumer<Integer, Integer> availabilityChanged;
    private final ChunkSnapshot[] snapshots;
    private final ChunkCapture.Status[] statuses;
    private int discoveryCursor, ready, pending, missing;
    private int appearanceCooldown;
    private @Nullable BitSet lastChangedSections;
    private int changeX,changeZ;
    BitSet changedSections(int x,int z){return x==changeX&&z==changeZ?lastChangedSections:null;}
    private final java.util.Map<Long,BitSet> seen;
    private static final int SIGHT_RADIUS=12,SIGHT_SIDE=25,SIGHT_RAYS=1024,SEEN_CHUNKS=1024;
    private int sightCursor,eyeX=Integer.MIN_VALUE,eyeY,eyeZ;
    private int sightDelay;

    TerrainWindow(ClientCaptureLifecycle.Session session, int cx, int cz, BooleanSupplier accepts,
        @Nullable TerrainWindow from) {
        this(session, cx, cz, accepts, from, null);
    }

    TerrainWindow(ClientCaptureLifecycle.Session session, int cx, int cz, BooleanSupplier accepts,
        @Nullable TerrainWindow from, @Nullable BiConsumer<Integer, Integer> availabilityChanged) {
        this(session, cx, cz, 1, accepts, from, availabilityChanged);
    }

    TerrainWindow(ClientCaptureLifecycle.Session session, int cx, int cz, int radius, BooleanSupplier accepts,
        @Nullable TerrainWindow from, @Nullable BiConsumer<Integer, Integer> availabilityChanged) {
        this.availabilityChanged = availabilityChanged;
        seen=from!=null&&from.session==session?from.seen:new java.util.HashMap<>();
        this.session = session;
        this.accepts = accepts;
        this.refresh = new TerrainPreviewRefresh(cx, cz, radius, System.nanoTime());
        snapshots = new ChunkSnapshot[refresh.slots()];
        statuses = new ChunkCapture.Status[refresh.slots()];
        if (from != null && from.session == session) {
            appearanceCooldown = from.appearanceCooldown;
            for (int slot = 0; slot < refresh.slots(); slot++) {
                int old = from.refresh.slot(refresh.x(slot), refresh.z(slot));
                if (old < 0) continue;
                snapshots[slot] = from.snapshots[old];
                statuses[slot] = from.statuses[old];
                refresh.inherit(slot, from.refresh, old);
            }
        }
        count();
    }

    int radius() {
        return refresh.radius();
    }

    boolean hasSnapshot(int cx, int cz) {
        int slot = refresh.slot(cx, cz);
        return slot >= 0 && snapshots[slot] != null;
    }

    boolean contains(int cx, int cz) {
        return refresh.slot(cx, cz) >= 0;
    }

    boolean near(int cx, int cz) {
        for (int z = cz - 1; z <= cz + 1; z++) for (int x = cx - 1; x <= cx + 1; x++) if (contains(x, z)) return true;
        return false;
    }

    int topY() {
        int top = Integer.MIN_VALUE;
        for (ChunkSnapshot snapshot : snapshots) if (snapshot != null) top = Math.max(top, snapshot.maxY);
        return top == Integer.MIN_VALUE ? 0 : top + 1;
    }

    /** Bake identity height: captured surface top, or the selected cave's exclusive cut. */
    int topY(TileKey key) {
        if (key.isCave()) return TerrainPreview.caveCeiling(key);
        int top = Integer.MIN_VALUE;
        for (ChunkSnapshot snapshot : inputs(key)) top = Math.max(top, snapshot.maxY);
        return top == Integer.MIN_VALUE ? 0 : top + 1;
    }

    int ready() {
        return ready;
    }

    int pendingCount() {
        return pending;
    }

    int missing() {
        return missing;
    }

    boolean queued() {
        return refresh.pending();
    }

    long revision() {
        return refresh.revision();
    }

    TerrainPreview.Work prepare(TileKey key) {
        requireCurrent();
        if(key.isCave()&&TerrainPreview.caveFogEnabled())return TerrainPreview.prepareExtended(session.looks(),session.token(),key,inputs(key),seen);
        return TerrainPreview.prepareExtended(session.looks(), session.token(), key, inputs(key));
    }

    /** Owner-thread only; no remote/unloaded chunk requests, and only air permits a sight line to continue. */
    void observeCaves(net.minecraft.client.Minecraft mc){
        if(!TerrainPreview.caveFogEnabled()||mc.thePlayer==null||mc.theWorld==null)return;
        double x=mc.thePlayer.posX,y=mc.thePlayer.posY+mc.thePlayer.getEyeHeight(),z=mc.thePlayer.posZ;
        int ox=(int)Math.floor(x),oy=(int)Math.floor(y),oz=(int)Math.floor(z);
        if(ox!=eyeX||oy!=eyeY||oz!=eyeZ){eyeX=ox;eyeY=oy;eyeZ=oz;sightCursor=0;sightDelay=0;}
        if(sightCursor>=SIGHT_RAYS){if(++sightDelay<20)return;sightCursor=0;sightDelay=0;}
        byte[] cells=new byte[SIGHT_SIDE*SIGHT_SIDE*SIGHT_SIDE];
        java.util.Set<Long> changed=new java.util.HashSet<>();
        long start=System.nanoTime();
        double ey=y;
        for(int n=0;n<128&&sightCursor<SIGHT_RAYS;n++){
            int i=sightCursor++;
            double dy=1-2*(i+.5)/SIGHT_RAYS,angle=i*2.399963229728653;
            double radial=Math.sqrt(Math.max(0,1-dy*dy));
            TerrainPreview.sightRay(x,ey,z,Math.cos(angle)*radial,dy,Math.sin(angle)*radial,SIGHT_RADIUS,cell->{
                if(cells[cell]!=0)return cells[cell]==1;
                int bx=ox+cell%SIGHT_SIDE-SIGHT_RADIUS;
                int bz=oz+cell/SIGHT_SIDE%SIGHT_SIDE-SIGHT_RADIUS;
                int by=oy+cell/(SIGHT_SIDE*SIGHT_SIDE)-SIGHT_RADIUS;
                if(by<0||by>=256||!hasSnapshot(bx>>4,bz>>4)||!mc.theWorld.getChunkProvider().chunkExists(bx>>4,bz>>4)){
                    cells[cell]=2;return false;
                }
                net.minecraft.block.Block block=mc.theWorld.getBlock(bx,by,bz);
                boolean open=block==net.minecraft.init.Blocks.air;
                cells[cell]=(byte)(open?1:2);
                long key=ChunkSnapshot.key(bx>>4,bz>>4);
                BitSet bits=seen.get(key);
                if(bits==null&&seen.size()<SEEN_CHUNKS){bits=new BitSet(65536);seen.put(key,bits);}
                int index=(by<<8)|((bz&15)<<4)|(bx&15);
                if(bits!=null&&!bits.get(index)){bits.set(index);changed.add(key);}
                return open;
            });
            if(System.nanoTime()-start>=1_000_000L)break;
        }
        if(availabilityChanged!=null)for(long key:changed){
            // ChunkSnapshot.key uses the low 32 bits for X and high 32 bits for Z? Decode via the actual slot.
            for(int cz=(oz-SIGHT_RADIUS)>>4;cz<=(oz+SIGHT_RADIUS)>>4;cz++)
                for(int cx=(ox-SIGHT_RADIUS)>>4;cx<=(ox+SIGHT_RADIUS)>>4;cx++)
                    if(ChunkSnapshot.key(cx,cz)==key)availabilityChanged.accept(cx,cz);
        }
    }

    private final java.util.Map<TileKey, ChunkSnapshot[]> inputCache = new java.util.HashMap<>();

    private ChunkSnapshot[] inputs(TileKey key) {
        ChunkSnapshot[] cached = inputCache.get(key);
        if (cached != null) return cached;
        int[] bounds = DirtyTerrainTiles.chunkBounds(key);
        int minX = Math.max(bounds[0], refresh.x(0));
        int minZ = Math.max(bounds[1], refresh.z(0));
        int maxX = Math.min(bounds[2], refresh.x(refresh.slots() - 1));
        int maxZ = Math.min(bounds[3], refresh.z(refresh.slots() - 1));
        List<ChunkSnapshot> input = new ArrayList<>();
        for (int z = minZ; z <= maxZ; z++) for (int x = minX; x <= maxX; x++) {
            ChunkSnapshot snapshot = snapshots[refresh.slot(x, z)];
            if (snapshot != null && DirtyTerrainTiles.intersectsChunk(key, x, z)) input.add(snapshot);
        }
        ChunkSnapshot[] result = input.toArray(new ChunkSnapshot[0]);
        if (inputCache.size() >= 512) inputCache.clear();
        inputCache.put(key, result);
        return result;
    }

    boolean hasReady(TileKey key) {
        return inputs(key).length != 0;
    }

    /** Conservative projected footprint of captured chunks, including the vertical ray span. */
    List<TileKey> candidates(int layer) {
        int x0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
        int top = 0;
        for (ChunkSnapshot snapshot : snapshots) {
            if (snapshot == null) continue;
            x0 = Math.min(x0, snapshot.chunkX * 16);
            z0 = Math.min(z0, snapshot.chunkZ * 16);
            x1 = Math.max(x1, snapshot.chunkX * 16 + 15);
            z1 = Math.max(z1, snapshot.chunkZ * 16 + 15);
            top = Math.max(top, snapshot.maxY + 1);
        }
        List<TileKey> keys = new ArrayList<>();
        if (x0 > x1) return keys;
        if (layer != TileKey.SURFACE) top = Math.min(256, layer);
        int u0 = (int) Math.floor(Projection.u(x0, z0) / Projection.TILE_UNITS);
        int u1 = (int) Math.floor(Projection.u(x1 + 1, z1 + 1) / Projection.TILE_UNITS);
        int v0 = (int) Math.floor(Projection.v(x0, top, z0) / Projection.TILE_UNITS);
        int v1 = (int) Math.floor(Projection.v(x1 + 1, 0, z1 + 1) / Projection.TILE_UNITS);
        for (int v = v0; v <= v1; v++) for (int u = u0; u <= u1; u++) keys.add(new TileKey(layer, u, v));
        return keys;
    }

    boolean tick(int budget) {
        return tick(budget, Long.MAX_VALUE);
    }

    boolean tick(int budget, long nanos) {
        requireCurrent();
        long now = System.nanoTime();
        if (appearanceCooldown > 0) appearanceCooldown--;
        if (appearanceCooldown == 0 && LegacyGeometryCapture.consumeChanged()) {
            appearanceCooldown = 20;
            session.invalidateSectionCache();
            for (int slot = 0; slot < refresh.slots(); slot++) {
                if (snapshots[slot] != null) {
                    refresh.request(slot, now, TerrainPreviewRefresh.CHANGE);
                }
            }
        }
        // Poll missing slots incrementally; packet notifications still accelerate new arrivals.
        int probes = Math.max(
            1,
            (refresh.slots() + TerrainPreviewRefresh.DISCOVERY_TICKS - 1) / TerrainPreviewRefresh.DISCOVERY_TICKS);
        for (int i = 0; i < probes; i++) {
            int slot = discoveryCursor++ % refresh.slots();
            if (discoveryCursor == refresh.slots()) discoveryCursor = 0;
            if (refresh.queued(slot)) continue;
            if (statuses[slot] != ChunkCapture.Status.MISSING_CHUNK
                && statuses[slot] != ChunkCapture.Status.PENDING_APPEARANCE) continue;
            if (session.access()
                .hasLoadedChunk(refresh.x(slot), refresh.z(slot))) refresh.request(slot, now, 0);
            requireCurrent();
        }
        BitSet attempted = new BitSet();
        boolean changed = false;
        for (; budget > 0; budget--) {
            if (!attempted.isEmpty() && System.nanoTime() - now >= nanos) break;
            int slot = refresh.takeDue(System.nanoTime(), attempted);
            if (slot < 0) break;
            attempted.set(slot);
            changed |= captureSlot(slot);
        }
        if (changed) inputCache.clear();
        if (!attempted.isEmpty()) count();
        return changed;
    }

    private void requireCurrent() {
        if (!accepts.getAsBoolean()) throw new IllegalStateException("Terrain window no longer current");
    }

    void blockChanged(int cx, int cz, int localX, int localZ) {
        long now = System.nanoTime();
        refresh.request(refresh.slot(cx, cz), now, TerrainPreviewRefresh.CHANGE);
        // Actual edits on the border can affect the preview's adjacent shading. This is not
        // a renderer dirty-range or a neighbour update notification.
        int dx = localX == 0 ? -1 : localX == 15 ? 1 : 0;
        int dz = localZ == 0 ? -1 : localZ == 15 ? 1 : 0;
        if (dx != 0) requestRecorded(cx + dx, cz, now, TerrainPreviewRefresh.CHANGE);
        if (dz != 0) requestRecorded(cx, cz + dz, now, TerrainPreviewRefresh.CHANGE);
        if (dx != 0 && dz != 0) requestRecorded(cx + dx, cz + dz, now, TerrainPreviewRefresh.CHANGE);
    }

    void chunkFilled(int cx, int cz, boolean full) {
        long now = System.nanoTime();
        long delay = full ? TerrainPreviewRefresh.LOAD : TerrainPreviewRefresh.CHANGE;
        // First packet coverage need not wait 750ms for existing-neighbour lighting to settle.
        int slot=refresh.slot(cx,cz);
        if(!hasSnapshot(cx,cz))refresh.prioritizeFirst(slot);
        refresh.request(slot, now, !hasSnapshot(cx, cz) ? 0 : delay);
        // Whole/partial packet writes may also replace light; full packets replace the biome
        // columns used by already recorded neighbours to blend their one-block tint halo.
        requestNeighbours(cx, cz, now, delay);
    }

    void chunkUnloaded(int cx, int cz) {
        long now = System.nanoTime();
        refresh.request(refresh.slot(cx, cz), now, 0);
        requestNeighbours(cx, cz, now, TerrainPreviewRefresh.CHANGE);
    }

    private void requestNeighbours(int cx, int cz, long now, long delay) {
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            if (dx != 0 || dz != 0) requestRecorded(cx + dx, cz + dz, now, delay);
        }
    }

    private void requestRecorded(int cx, int cz, long now, long delay) {
        int slot = refresh.slot(cx, cz);
        if (slot >= 0 && snapshots[slot] != null) refresh.request(slot, now, delay);
    }

    private boolean captureSlot(int slot) {
        long version = refresh.version(slot);
        ChunkSnapshot snapshot = null;
        ChunkCapture.Status outcome = ChunkCapture.Status.PENDING_APPEARANCE;
        int cx = refresh.x(slot), cz = refresh.z(slot);
        long start = TerrainMetrics.ENABLED ? System.nanoTime() : 0;
        try {
            ChunkCapture.Result result = session.capture(cx, cz,snapshots[slot]);
            requireCurrent();
            outcome = result.status();
            if (outcome == ChunkCapture.Status.READY) {
                if (ClientCaptureLifecycle.accepts(result)) snapshot = result.snapshot();
                else outcome = ChunkCapture.Status.STALE_SESSION;
            }
        } catch (RuntimeException error) {
            requireCurrent();
            if (TerrainMetrics.ENABLED) TerrainMetrics.add(TerrainMetrics.Counter.CAPTURE_FAILED, 1);
            LOG.warn("Diorama terrain capture pending at ({}, {})", cx, cz, error);
        } finally {
            if (TerrainMetrics.ENABLED)
                TerrainMetrics.record(TerrainMetrics.Phase.CAPTURE_SLOT, System.nanoTime() - start);
        }
        requireCurrent();
        if (version != refresh.version(slot)) {
            if (TerrainMetrics.ENABLED) TerrainMetrics.add(TerrainMetrics.Counter.CAPTURE_STALE, 1);
            return false; // Reentrant event owns the next attempt.
        }
        if (TerrainMetrics.ENABLED) TerrainMetrics.add(switch (outcome) {
            case READY -> TerrainMetrics.Counter.CAPTURE_READY;
            case MISSING_CHUNK -> TerrainMetrics.Counter.CAPTURE_MISSING;
            case PENDING_APPEARANCE -> TerrainMetrics.Counter.CAPTURE_PENDING;
            case STALE_SESSION -> TerrainMetrics.Counter.CAPTURE_STALE;
        }, 1);
        // A transient unresolved appearance must not remove the last usable snapshot.
        if (outcome == ChunkCapture.Status.PENDING_APPEARANCE && snapshots[slot] != null) {
            statuses[slot] = outcome;
            return false;
        }
        ChunkSnapshot old=snapshots[slot];
        BitSet differences=old==null||snapshot==null?null:old.changedSections(snapshot);
        boolean changed=old!=snapshot&&(differences==null||!differences.isEmpty());
        if(changed&&availabilityChanged!=null){
            changeX=cx;changeZ=cz;lastChangedSections=differences;
            try{availabilityChanged.accept(cx,cz);}finally{lastChangedSections=null;}
        }
        // Preserve identity for unchanged snapshots so workers and section reuse stay valid.
        if(changed)snapshots[slot]=snapshot;
        else if(snapshot!=null)session.retainSectionCache(snapshot,old);
        statuses[slot]=outcome;
        return changed;
    }

    private void count() {
        ready = pending = missing = 0;
        for (int slot = 0; slot < statuses.length; slot++) {
            if (snapshots[slot] != null) ready++;
            if (statuses[slot] == ChunkCapture.Status.MISSING_CHUNK) missing++;
            else if (statuses[slot] != ChunkCapture.Status.READY) pending++;
        }
    }

}
