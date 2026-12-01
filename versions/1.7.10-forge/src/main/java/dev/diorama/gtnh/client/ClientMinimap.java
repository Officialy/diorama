package dev.diorama.gtnh.client;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.HashMap;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityClientPlayerMP;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;
import net.minecraftforge.client.event.RenderGameOverlayEvent;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import dev.diorama.MapStyle;
import dev.diorama.Projection;
import dev.diorama.bake.TileBaker;
import dev.diorama.bake.TileImage;
import dev.diorama.bake.TileKey;
import dev.diorama.gtnh.capture.PreviewOverview;
import dev.diorama.gtnh.capture.PreviewTileStore;
import dev.diorama.gtnh.capture.TerrainMetrics;
import dev.diorama.gtnh.capture.TerrainPreview;
import dev.diorama.gtnh.diagnostic.ProbePixels;

/** Shared bounded terrain session; fullscreen map and HUD consume the same resident raster and texture. */
public final class ClientMinimap {

    private static final Logger LOG = LogManager.getLogger("Diorama");
    private static final int HD_TILES = 4;
    private static final int SVG_PATH_LIMIT = 16384, SVG_FRAME_PATHS = 32768;
    private static final ThreadPoolExecutor VECTOR_WORKER = new ThreadPoolExecutor(1,1,15,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(2),task -> {
            Thread thread=new Thread(task,"Diorama-svg-paths");
            thread.setDaemon(true);thread.setPriority(Thread.MIN_PRIORITY+1);return thread;
        });
    private static final int OVERVIEW_TILES = 128;
    private static final int PATCH_BATCH = 64;
    private static final int PATCH_SIDE = Projection.TILE_PIXELS / TileImage.BLOCK;
    private static @Nullable ClientMinimap installed;
    private static final AtomicBoolean EXPORTING = new AtomicBoolean();
    private static volatile String exportStatus = "";

    private final Map<TileKey, CachedTile> tiles = new LinkedHashMap<>(193, 0.75f, false);
    private static final int NATIVE_CACHE_LIMIT=32;
    private final Map<TileKey,CachedTile> nativeCache=new LinkedHashMap<>(32,.75f,true);
    private final Set<TileKey> vectorWanted=new HashSet<>();
    private final Map<TileKey, CachedTile> highRes = new LinkedHashMap<>(HD_TILES + 1, 0.75f, true);
    private final Map<TileKey, int[]> history = new LinkedHashMap<>(193, 0.75f, true);
    private final Set<TileKey> visibleKeys = new HashSet<>();
    private final Set<TileKey> visibleParents = new HashSet<>();
    private long viewSequence;
    private final Map<TileKey, CachedTile> overviews = new LinkedHashMap<>(OVERVIEW_TILES + 1, 0.75f, true);
    private final MinimapOptions options;
    private final SharedTileIo io = new SharedTileIo();
    private boolean persistent;
    private @Nullable WorldClient layerWorld;
    private boolean manualCave;
    private int manualCut = TileKey.SURFACE;
    private int layer = TileKey.SURFACE;
    private @Nullable WorldClient world;
    private long storageGeneration;
    private ClientCaptureLifecycle.@Nullable Session session;
    private @Nullable TerrainWindow window;
    private float[] sunTint, shadowTint;
    private int centerX, centerZ;
    private long textureGeneration;
    private int vectorTiles,rasterTiles,nativeTiles;
    private int activeBakes;
    private long completedBakes, provisionalBakes, coarseBakes, bakeSequence;
    private @Nullable ProbeGlState drawing;
    private boolean updating;
    private @Nullable WorldClient lastFrameWorld;
    private TerrainMetrics.@Nullable FrameView lastFrameView;
    private long lastFrameStart;
    private int retryTicks;

    ClientMinimap(Path optionsFile) {
        options = new MinimapOptions(optionsFile);
        try {
            options.load();
        } catch (IOException | IllegalArgumentException failure) {
            LOG.warn("Could not read Diorama minimap options; using defaults", failure);
        }
        installed = this;
        applyRenderOptions();
    }

    static MinimapOptions options() {
        return java.util.Objects.requireNonNull(installed).options;
    }

    /** Freeze a bounded, representative surface workload without loading any new chunks. */
    static List<TerrainPreview.Work> benchmarkInputs(Minecraft mc) {
        ClientMinimap owner = installed;
        if (!ClientProxy.mapAllowed(mc) || owner == null || owner.window == null || !owner.current(mc) || mc.thePlayer == null)
            return List.of();
        ClientMapDimension dimension = ClientMapDimension.of(mc.theWorld);
        if (dimension == null || !dimension.surfaceTerrain()) return List.of();
        double u = Projection.u(mc.thePlayer.posX, mc.thePlayer.posZ);
        double v = Projection.v(mc.thePlayer.posX, mc.thePlayer.posY, mc.thePlayer.posZ);
        List<TileKey> keys = new ArrayList<>(owner.window.candidates(TileKey.SURFACE));
        keys.sort(Comparator.comparingDouble(key -> Math.hypot(key.minU()+key.units()*.5-u,
            key.minV()+key.units()*.5-v)));
        List<TerrainPreview.Work> work = new ArrayList<>();
        for (TileKey key : keys) {
            if (owner.window.hasReady(key) && owner.window.topY(key) > 0) work.add(owner.window.prepare(key));
            if (work.size() == Math.min(12,Math.max(4,Runtime.getRuntime().availableProcessors()))) break;
        }
        return List.copyOf(work);
    }

    static void applyRenderOptions() {
        ClientMinimap hud = installed;
        if (hud == null) return;
        TerrainPreviewJob.setWorkerLimit(hud.options.workers);
        boolean qualityChanged = TileBaker.fast() != hud.options.fast;
        TileBaker.setFast(hud.options.fast);
        for (var item : hud.tiles.entrySet()) {
            CachedTile tile = item.getValue();
            if ((!hud.options.gpuRefine && tile.gpuApproximate) ||
                (qualityChanged && !hud.options.progressive && hud.visibleKeys.contains(item.getKey()))) {
                tile.needsFull = true;
                tile.revision++;
            }
        }
        // Changing render quality is applied to new jobs. Previously accepted canonical pixels
        // remain valid; pending results are fenced by the existing revision and style checks.
    }

    static boolean saveOptions() {
        try {
            applyRenderOptions();
            options().save();
            return true;
        } catch (IOException failure) {
            LOG.warn("Could not save Diorama minimap options", failure);
            return false;
        }
    }

    static void toggle() {
        MinimapOptions settings = options();
        settings.visible = !settings.visible;
        saveOptions();
    }

    static int layer(Minecraft mc) {
        ClientMinimap hud = installed;
        return hud != null && hud.layerWorld == mc.theWorld ? hud.layer : TileKey.SURFACE;
    }

    static void toggleLayer(Minecraft mc) {
        ClientMinimap hud = installed;
        ClientMapDimension dimension = ClientMapDimension.of(mc.theWorld);
        if (hud != null && dimension != null && dimension.surfaceTerrain() && ClientProxy.caveAllowed()) {
            hud.observeLayer(mc);
            hud.manualCave = !hud.manualCave;
            hud.manualCut = TileKey.SURFACE;
            hud.observeLayer(mc);
        }
    }

    static boolean lockedCaveHeight(Minecraft mc) {
        ClientMinimap hud = installed;
        return hud != null && hud.layerWorld == mc.theWorld && hud.manualCut != TileKey.SURFACE;
    }

    static void adjustCaveHeight(Minecraft mc, boolean up) {
        ClientMinimap hud = installed;
        if (hud == null || hud.layerWorld != mc.theWorld || hud.layer == TileKey.SURFACE) return;
        hud.manualCut = MinimapViewport.stepCaveLayer(hud.layer, up);
        hud.observeLayer(mc);
    }

    static void followCaveHeight(Minecraft mc) {
        ClientMinimap hud = installed;
        if (hud == null || hud.layerWorld != mc.theWorld) return;
        hud.manualCut = TileKey.SURFACE;
        hud.observeLayer(mc);
    }

    private void observeLayer(Minecraft mc) {
        if (layerWorld != mc.theWorld) {
            layerWorld = mc.theWorld;
            manualCave = false;
            manualCut = TileKey.SURFACE;
            layer = TileKey.SURFACE;
        }
        ClientMapDimension dimension = ClientMapDimension.of(mc.theWorld);
        EntityClientPlayerMP player = mc.thePlayer;
        int next = TileKey.SURFACE;
        if (player != null && dimension != null && ClientProxy.caveAllowed() && (!dimension.surfaceTerrain() || manualCave)) {
            double feet = player.boundingBox.minY;
            if (manualCut != TileKey.SURFACE) next = manualCut;
            else if (feet >= 0 && feet < 256) next = MinimapViewport.caveLayer(MathHelper.floor_double(feet), layer);
        }
        if (next != layer) {
            layer = next;
            discardJob();
        }
    }

    static void frameStart(Minecraft mc) {
        ClientMinimap hud = installed;
        if (!TerrainMetrics.ENABLED || hud == null) return;
        WorldClient world = mc.theWorld;
        TerrainMetrics.FrameView view = null;
        if (world != null && mc.thePlayer != null && Display.isActive()) {
            if (mc.currentScreen instanceof SharedTerrainMapScreen map && map.belongsTo(world)) {
                view = TerrainMetrics.FrameView.MAP;
            } else if (mc.currentScreen == null && mc.inGameHasFocus
                && !mc.gameSettings.hideGUI
                && !mc.gameSettings.showDebugInfo) {
                    view = hud.options.visible ? TerrainMetrics.FrameView.HUD : TerrainMetrics.FrameView.HUD_HIDDEN;
                }
        }
        long now = view == null ? 0 : System.nanoTime();
        // The cadence is between comparable render starts, not the CPU cost of one GL call.
        if (view != null && view == hud.lastFrameView && world == hud.lastFrameWorld)
            TerrainMetrics.recordFrame(view, now - hud.lastFrameStart);
        hud.lastFrameWorld = view == null ? null : world;
        hud.lastFrameView = view;
        hud.lastFrameStart = now;
    }

    static void tick(Minecraft mc) {
        if (installed != null) {
            TerrainPreviewJob.setWorkerLimit(LegacyGpuBaker.adaptiveWorkers(installed.options.workers));
            installed.update(mc);
        }
        if (TerrainMetrics.ENABLED) {
            String report = TerrainMetrics.reportIfDue();
            if (report != null) LOG.info("Diorama terrain metrics {}", report);
        }
    }

    private static @Nullable TerrainWindow eventWindow(World source) {
        Minecraft mc = Minecraft.getMinecraft();
        ClientMinimap hud = installed;
        return hud != null && hud.world == source && mc.theWorld == source && mc.func_152345_ab() ? hud.window : null;
    }

    public static void blockChanged(World world, int cx, int cz, int x, int y, int z) {
        TerrainWindow input = eventWindow(world);
        if (input == null || !input.contains(cx, cz)) return;
        input.blockChanged(cx, cz, x, z); // Invalidate only when the new detached data differs.
    }

    public static void chunkFilled(World world, int cx, int cz, boolean full) {
        TerrainWindow input = eventWindow(world);
        if (input == null) return;
        input.chunkFilled(cx, cz, full);
    }

    public static void chunkUnloaded(World world, int cx, int cz) {
        TerrainWindow input = eventWindow(world);
        if (input == null) return;
        input.chunkUnloaded(cx, cz);
    }

    private void dirtyHalo(int cx, int cz) {
        // Fill and unload may affect adjacent biome samples and light. Unlike a single block
        // update, neither supplies a safe height bound.
        for (var entry : tiles.entrySet()) {
            if (entry.getKey().isCave() && !DirtyTerrainTiles.intersectsChunk(entry.getKey(), cx, cz)) continue;
            entry.getValue()
                .invalidate(
                    DirtyTerrainTiles
                        .range(entry.getKey(), cx * 16 - 16, 0, cz * 16 - 16, cx * 16 + 31, 255, cz * 16 + 31),
                    entry.getKey()
                        .isCave());
        }
    }

    private void dirtyChunk(int cx, int cz) {
        for (var entry : tiles.entrySet()) {
            if (!DirtyTerrainTiles.intersectsChunk(entry.getKey(), cx, cz)) continue;
            if (window != null && !window.hasSnapshot(cx, cz)) entry.getValue().coverageChanged = true;
            BitSet sections=window==null?null:window.changedSections(cx,cz);
            BitSet dirty;
            if(sections==null)dirty=DirtyTerrainTiles.chunk(entry.getKey(),cx,cz);
            else{
                dirty=new BitSet();
                for(int y=sections.nextSetBit(0);y>=0;y=sections.nextSetBit(y+1))
                    dirty.or(DirtyTerrainTiles.section(entry.getKey(),cx,y,cz));
            }
            entry.getValue().invalidate(dirty,entry.getKey().isCave());
        }
    }

    private boolean canShow(Minecraft mc) {
        return ClientProxy.mapAllowed(mc) && (layer == TileKey.SURFACE || ClientProxy.caveAllowed()) && options.visible && !mc.gameSettings.hideGUI
            && !mc.gameSettings.showDebugInfo
            && (mc.currentScreen == null || mc.currentScreen instanceof GuiChat);
    }

    private static boolean bounded(double x, double y, double z) {
        return x >= -29999984 && x < 29999984 && z >= -29999984 && z < 29999984 && y >= 0 && y < 256;
    }

    private boolean current(Minecraft mc) {
        ClientCaptureLifecycle.Session opened = session;
        return opened != null && world == mc.theWorld && storageGeneration==ClientPreviewStorage.generation()
            && TerrainPreview.supported()
            && Arrays.equals(sunTint, MapStyle.DEFAULT.sunTint())
            && Arrays.equals(shadowTint, MapStyle.DEFAULT.shadowTint())
            && ClientCaptureLifecycle.accepts(opened.token(), opened.looks())
            && session == opened
            && world == mc.theWorld;
    }

    static String coverageStatus() {
        ClientMinimap hud = installed;
        TerrainWindow input = hud == null ? null : hud.window;
        if (input == null) return "Terrain capture window not initialized";
        return "Capture radius: " + input.radius()
            + "; ready chunks: "
            + input.ready()
            + "; pending: "
            + input.pendingCount()
            + "; missing: "
            + input.missing()
            + "; resident tiles: "
            + hud.tiles.size()
            + "; quality: "
            + (hud.options.progressive ? "progressive" : TileBaker.fast() ? "fast" : "full")
            + "; coarse previews: "
            + hud.coarseBakes
            + "; backend: " + LegacyGpuBaker.backendStatus()
            + "; GPU preview: " + LegacyGpuBaker.stats()
            + "; GPU refinement: " + LegacyGpuVolume.stats()
            + "; GPU tiles pending canonical persistence: "
            + hud.tiles.values().stream().filter(t -> hud.persistent && t.gpuApproximate).count()
            + "; visible detail requests: " + hud.visibleKeys.size()
            + "; visible overview requests: " + hud.visibleParents.size()
            + "; retained history: "
            + hud.history.size()
            + "; active bakes: "
            + hud.activeBakes
            + "; completed: "
            + hud.completedBakes
            + "; provisional: "
            + hud.provisionalBakes;
    }

    private static int captureRadius(Minecraft mc) {
        int configured = options().radius == 0 ? mc.gameSettings.renderDistanceChunks : options().radius;
        return Math.max(1, Math.min(TerrainPreviewRefresh.MAX_RADIUS, configured));
    }

    private void update(Minecraft mc) {
        if (updating) return;
        updating = true;
        try {
            if (world != null && !current(mc)) reset();
            if(!ClientProxy.mapAllowed(mc)){if(world!=null)reset();return;}
            observeLayer(mc);
            if (retryTicks > 0) {
                retryTicks--;
                return;
            }
            SharedTerrainMapScreen map = mc.currentScreen instanceof SharedTerrainMapScreen screen
                && screen.belongsTo(mc.theWorld) ? screen : null;
            // Continue mapping while playing, even with HUD hidden or an inventory open.
            if (map == null && !options.visible && !Boolean.getBoolean("diorama.backgroundCapture")) return;
            WorldClient active = mc.theWorld;
            EntityClientPlayerMP player = mc.thePlayer;
            ClientMapDimension dimension = ClientMapDimension.of(active);
            if (active == null || player == null
                || dimension == null
                || !bounded(player.posX, player.boundingBox.minY, player.posZ)
                || !TerrainPreview.supported()) return;
            if (session == null) {
                ClientCaptureLifecycle.Session opened = ClientCaptureLifecycle.openSession(TerrainWindow.CAPACITY);
                if (opened == null || active != mc.theWorld) return;
                world = active;
                storageGeneration=ClientPreviewStorage.generation();
                session = opened;
                sunTint = MapStyle.DEFAULT.sunTint()
                    .clone();
                shadowTint = MapStyle.DEFAULT.shadowTint()
                    .clone();
                PreviewTileStore store = dimension.surfaceTerrain() ? ClientPreviewStorage.forWorld(mc, active) : null;
                if (!current(mc)) return;
                io.reset(store);
                persistent = store != null;
            }
            if (!current(mc)) return;
            int cx = MathHelper.floor_double(player.posX) >> 4, cz = MathHelper.floor_double(player.posZ) >> 4;
            int radius = captureRadius(mc);
            if (window == null || cx != centerX || cz != centerZ || window.radius() != radius) {
                centerX = cx;
                centerZ = cz;
                window = new TerrainWindow(session, cx, cz, radius, () -> current(mc), window, this::dirtyChunk);
            }
            finish(mc);
            finishHighResolution(mc);
            if (!current(mc) || RenderBenchmark.active()) return;
            window.tick(options.captures, LegacyGpuBaker.adaptiveCaptureMs(options.captureMs) * 1_000_000L);
            if(layer!=TileKey.SURFACE)window.observeCaves(mc);
            if (!current(mc)) return;
            io.drain(this::restore);
            List<TileKey> visible = map == null ? view(player.posX, player.boundingBox.minY, player.posZ, layer).tiles()
                .stream()
                .map(MinimapViewport.Tile::key)
                .collect(java.util.stream.Collectors.toList()) : mapWanted(map.viewport(), layer);
            List<TileKey> wanted = new ArrayList<>();
            visibleParents.clear();
            for (TileKey key : visible) {
                if (key.lod() == 0) wanted.add(key);
                else {
                    visibleParents.add(key);
                    for (int i = 0; i < 4; i++) wanted.add(PreviewOverview.childKey(key, i));
                }
            }
            // Do not pin more detail tiles than the cache can hold. Prefer data already available
            // to speculative disk placeholders at overview zoom.
            if (!visibleParents.isEmpty()) wanted.sort(Comparator.comparingInt(key ->
                tiles.containsKey(key) && tiles.get(key).pixels != null || history.containsKey(key) ? 0
                    : window.hasReady(key) ? 1 : 2));
            wanted = new ArrayList<>(wanted.subList(0, Math.min(wanted.size(), options.resident - 8)));
            visibleKeys.clear();
            visibleKeys.addAll(wanted);
            Set<TileKey> requested = new HashSet<>(visibleKeys);
            requested.addAll(visibleParents);
            for (TileKey cancelled : io.retainReads(requested)) {
                CachedTile tile = tileFor(cancelled);
                if (tile != null) tile.readRequested = false;
            }
            while (tiles.size() > options.resident && evict(tiles, true)) { }
            while (history.size() > options.history) history.remove(history.keySet().iterator().next());
            // Parents cover four times the area. Queue them before detail reads, not after.
            for (TileKey key : visible) {
                if (key.lod() != 1 || !persistent || key.isCave()) continue;
                CachedTile parent = overviews.get(key);
                if (parent == null) {
                    if (overviews.size() >= OVERVIEW_TILES && !evict(overviews, false)) continue;
                    parent = new CachedTile();
                    parent.children = new int[4][];
                    overviews.put(key, parent);
                }
                if (!parent.readRequested) parent.readRequested = io.read(key);
            }
            List<TileKey> live = new ArrayList<>();
            for (TileKey key : wanted) {
                boolean local = window.hasReady(key);
                if (local) live.add(key);
                boolean onDisk = persistent && !key.isCave();
                CachedTile parent = visibleParents.isEmpty() ? null : overviews.get(key.parent());
                // A ready overview suffices at this zoom; don't fill the detail cache with
                // remote disk-only children. Legacy maps without an overview still restore detail.
                boolean covered = parent != null && parent.pixels != null;
                if (local || history.containsKey(key) || tiles.containsKey(key) || onDisk && !covered) {
                    CachedTile tile = detail(key);
                    if (tile != null) tile.lastViewed = ++viewSequence;
                    if (onDisk && tile != null && !tile.readRequested && tile.pixels == null && !covered)
                        tile.readRequested = io.read(key);
                    // A local partial tile can still need its older disk coverage.
                    if (onDisk && tile != null && !tile.readRequested && local && !covered)
                        tile.readRequested = io.read(key);
                }
            }
            if (!visibleParents.isEmpty()) buildOverview(visible);
            flushWrites();
            if (retryTicks > 0 || TerrainPreviewJob.availableDetailSlots() == 0 || window.ready() == 0) return;
            // Visible tiles first, then pre-bake the rest of the received render-distance footprint.
            List<TileKey> background = window.candidates(layer);
            double playerU = Projection.u(player.posX, player.posZ);
            double playerV = Projection.v(player.posX, player.boundingBox.minY, player.posZ);
            background.sort(
                Comparator.comparingDouble(
                    key -> Math
                        .hypot(key.minU() + key.units() * .5 - playerU, key.minV() + key.units() * .5 - playerV)));
            LinkedHashSet<TileKey> ordered = new LinkedHashSet<>(live);
            for (TileKey key : background) if (window.hasReady(key)) ordered.add(key);
            // All first renders take priority over repeat refinements. Avoid holding a queue of
            // obsolete Work objects: only prepare when a worker is available.
            List<TileKey> candidates = new ArrayList<>(ordered);
            if (candidates.size() > options.resident - 8) candidates = candidates.subList(0, options.resident - 8);
            if (map != null && map.viewport().pixelsPerUnit() >= 6 && options.highResolution
                && !(layer!=TileKey.SURFACE&&TerrainPreview.caveFogEnabled())
                && TerrainPreviewJob.availableDetailSlots() >= 2 && chooseMissing(live) == null
                && chooseCoarse(live) == null) scheduleHighResolution(live, map.viewport());
            int freeSlots = TerrainPreviewJob.availableDetailSlots();
            for (int slots = freeSlots; slots > 0; slots--) {
                // Reserve the first available slot for visible coverage, then give visible
                // refinements a turn before filling the remaining background slots.
                boolean refinementTurn = options.progressive && ((bakeSequence & 3) == 3 || slots == freeSlots - 1);
                TileKey selected = chooseMissing(live);
                boolean forceRefine = false;
                if (selected == null && refinementTurn) {
                    selected = chooseRefinement(live);
                    if (selected == null) selected = chooseRefinement(candidates);
                    forceRefine = selected != null;
                }
                if (selected == null && options.progressive && slots == freeSlots) selected = chooseCoarse(live);
                if (selected == null && slots == freeSlots) selected = choose(live, window);
                if (selected == null && options.progressive) selected = chooseCoarse(candidates);
                if (selected == null) selected = choose(candidates, window);
                boolean reserveCoverage = options.progressive && chooseCoarse(candidates) != null;
                if (reserveCoverage && TerrainPreviewJob.workerLimit() > 1
                    && activeRefinements() >= TerrainPreviewJob.workerLimit() - 1) {
                    selected = chooseCoarse(candidates);
                    forceRefine = false;
                }
                if (selected == null) break;
                CachedTile entry = detail(selected);
                if (entry == null || !current(mc)) return;
                long revision = entry.revision;
                TerrainPreview.Work work = window.prepare(selected);
                if (!current(mc) || entry.revision != revision) return;
                boolean coarse = options.progressive && !forceRefine && needsCoarse(entry)
                    && !(selected.isCave()&&TerrainPreview.caveFogEnabled());
                // With several workers, leave one slot available for newly explored terrain.
                if (reserveCoverage && !coarse && TerrainPreviewJob.workerLimit() > 1
                    && activeRefinements() >= TerrainPreviewJob.workerLimit() - 1) break;
                int[] history = coarse ? entry.pixels : entry.coarseShown || entry.gpuApproximate ? entry.confirmedPixels : entry.pixels;
                BitSet patches = !coarse && !entry.coarseShown && !entry.gpuApproximate && !selected.isCave() && history != null
                    && !entry.needsFull
                    && entry.top == work.topY()
                    && !entry.dirty.isEmpty()
                    ? DirtyTerrainTiles.batch(entry.dirty,PATCH_BATCH) : null;
                boolean canonical = TerrainPreviewFrame.requiresCanonical(persistent,selected.isCave(),entry.gpuApproximate,options.consistentShading);
                if(options.consistentShading&&history!=null&&!coarse)canonical=true;
                int previewStride = LegacyGpuBaker.adaptiveStride(options.stride,
                    coarse&&entry.pixels==null&&chooseMissing(live)!=null);
                boolean resident=coarse&&history==null&&!options.svg&&!mc.gameSettings.anaglyph&&options.gpuPreview
                    &&Boolean.parseBoolean(System.getProperty("diorama.gpuResidentPreview","true"));
                TerrainPreviewJob job = coarse ? (resident?TerrainPreviewJob.startResidentCoarse(work,previewStride,()->LegacyGpuBaker.residentPreview(work))
                    :TerrainPreviewJob.startCoarse(work, history, previewStride, () -> LegacyGpuBaker.preview(work)))
                    : options.progressive ? (canonical ? TerrainPreviewJob.startRefined(work,history,patches)
                        : TerrainPreviewJob.startRefined(work, history, patches, () -> LegacyGpuVolume.refine(work)))
                        : patches == null ? TerrainPreviewJob.startDetail(work, history)
                            : TerrainPreviewJob.startDetailPatches(work, history, patches);
                if (job == null) break;
                entry.job = job;
                entry.jobCoarse = coarse;
                if (coarse) entry.lastCoarseNanos = System.nanoTime();
                entry.jobRevision = revision;
                entry.jobTop = work.topY();
                entry.jobPatches = patches;
                entry.jobHistory = entry.pixels;
                entry.lastAttempt = ++bakeSequence;
                activeBakes++;
            }
        } catch (RuntimeException failure) {
            backoff(failure);
        } finally {
            updating = false;
        }
    }

    private void scheduleHighResolution(List<TileKey> visible, MapViewportController view) {
        for (CachedTile item : highRes.values()) if (item.job != null) return;
        List<TileKey> ordered = new ArrayList<>(visible);
        ordered.sort(Comparator.comparingDouble(key -> Math.hypot(key.minU() + key.units() * .5 - view.centerU(),
            key.minV() + key.units() * .5 - view.centerV())));
        if (ordered.size() > HD_TILES) ordered = ordered.subList(0, HD_TILES);
        for (TileKey key : ordered) {
            CachedTile base = tiles.get(key);
            if (base == null || base.pixels == null || base.coarseShown || base.needsFull || base.job != null) continue;
            CachedTile hd = highRes.get(key);
            if (hd != null && hd.jobHistory == base.pixels && hd.pixels != null) continue;
            if (hd == null) {
                if (highRes.size() >= HD_TILES && !evict(highRes, false)) return;
                hd = new CachedTile();
                highRes.put(key, hd);
            }
            TerrainPreviewJob task = TerrainPreviewJob.startHighResolution(window.prepare(key));
            if (task != null) {
                hd.job = task;
                hd.jobHistory = base.pixels;
                hd.jobRevision = base.revision;
            }
            return;
        }
    }

    private void finishHighResolution(Minecraft mc) {
        for (var entry : highRes.entrySet()) {
            CachedTile hd = entry.getValue();
            if (hd.job == null || !hd.job.done()) continue;
            TerrainPreviewFrame frame = hd.job.takeFrame();
            hd.job.close();
            hd.job = null;
            CachedTile base = tiles.get(entry.getKey());
            if (current(mc) && base != null && base.revision == hd.jobRevision && base.pixels == hd.jobHistory
                && frame != null && frame.detail() != null) hd.pixels = frame.detail();
            else hd.jobHistory = null;
        }
    }

    private int activeRefinements() {
        int count = 0;
        for (CachedTile entry : tiles.values()) if (entry.job != null && !entry.jobCoarse) count++;
        return count;
    }

    private static boolean needsCoarse(CachedTile entry) {
        return entry.coarseRevision != entry.revision && (entry.lastAttempt == 0 || entry.coverageChanged)
            && (!entry.coarseShown || System.nanoTime() - entry.lastCoarseNanos >= 250_000_000L);
    }

    private @Nullable TileKey chooseMissing(List<TileKey> wanted) {
        for (TileKey key : wanted) {
            CachedTile entry = tiles.get(key);
            if (entry == null && !history.containsKey(key) || entry != null && entry.job == null
                && entry.pixels == null && entry.lastAttempt == 0) return key;
        }
        return null;
    }

    private @Nullable TileKey chooseCoarse(List<TileKey> wanted) {
        TileKey refresh = null;
        for (TileKey key : wanted) {
            if(key.isCave()&&TerrainPreview.caveFogEnabled())continue;
            CachedTile entry = tiles.get(key);
            if (entry == null) {
                if (history.containsKey(key) && !visibleKeys.contains(key)) continue;
                return key;
            }
            if (entry.job != null || !needsCoarse(entry)) continue;
            if (entry.pixels == null) return key;
            if (refresh == null) refresh = key;
        }
        return refresh;
    }

    private @Nullable TileKey chooseRefinement(List<TileKey> wanted) {
        TileKey selected = null;
        long oldest = Long.MAX_VALUE;
        for (TileKey key : wanted) {
            CachedTile entry = tiles.get(key);
            if (entry != null && entry.job == null && (entry.coarseShown
                || TerrainPreviewFrame.requiresCanonical(persistent,key.isCave(),entry.gpuApproximate,options.consistentShading)) && entry.lastAttempt < oldest) {
                oldest = entry.lastAttempt;
                selected = key;
            }
        }
        return selected;
    }

    private @Nullable TileKey choose(List<TileKey> wanted, TerrainWindow input) {
        TileKey stale = null;
        long oldest = Long.MAX_VALUE;
        for (TileKey key : wanted) {
            CachedTile entry = tiles.get(key);
            if (entry == null) return key;
            if (entry.job != null) continue;
            if (entry.lastAttempt == 0 && entry.needsFull) return key;
            if (entry.lastAttempt < oldest
                && (entry.needsFull || !entry.dirty.isEmpty() || entry.top != input.topY(key))) {
                stale = key;
                oldest = entry.lastAttempt;
            }
        }
        return stale;
    }

    private void finish(Minecraft mc) {
        if (!current(mc)) return;
        for (var item : tiles.entrySet()) {
            CachedTile entry = item.getValue();
            TerrainPreviewJob finished = entry.job;
            if (finished == null || !finished.done()) continue;
            TileKey key = item.getKey();
            TerrainPreviewFrame frame = finished.takeFrame();
            String failure = finished.failure();
            BitSet patches = entry.jobPatches;
            boolean coarse = entry.jobCoarse;
            finished.close();
            entry.job = null;
            entry.jobPatches = null;
            activeBakes--;
            boolean sameHistory = entry.jobHistory == entry.pixels;
            entry.jobHistory = null;
            if (key.layer() != layer || !sameHistory) {
                if(frame!=null)LegacyGpuBaker.releaseResident(frame.residentTicket());
                entry.needsFull = true;
                continue;
            }
            if (failure != null || frame == null) {
                entry.needsFull = true;
                if (coarse) entry.coarseRevision = entry.jobRevision;
                LOG.warn("Diorama minimap tile bake failed: {}", failure == null ? "missing result" : failure);
                continue;
            }
            // A newer chunk snapshot no longer throws away visible progress. Publish the
            // completed raster provisionally, retain dirty flags, and schedule a refinement.
            // The session and history checks above still fence world changes and disk restores.
            boolean stable = entry.jobRevision == entry.revision && window.topY(key) == entry.jobTop;
            if (coarse) {
                if(frame.residentTicket()!=0){
                    LegacyGpuBaker.releaseResident(entry.residentTicket);
                    entry.residentTicket=frame.residentTicket();
                }
                if (!entry.coarseShown && !entry.gpuApproximate) entry.confirmedPixels = entry.pixels;
                entry.coarseShown = true;
                entry.coarseRevision = entry.jobRevision;
                entry.coverageChanged = !stable;
                entry.needsFull = true;
                entry.savePending = false;
                if (frame.detail() != null) {
                    entry.pixels = options.consistentShading
                        ? PreviewTileStore.retain(frame.detail(),entry.confirmedPixels):frame.detail();
                    entry.pendingUpload = null;
                }
                coarseBakes++;
                continue;
            }
            if (frame.gpuApproximate() && !options.gpuRefine) {
                entry.needsFull = true;
                continue;
            }
            if (frame.gpuApproximate()) {
                if (!entry.coarseShown && !entry.gpuApproximate) entry.confirmedPixels = entry.pixels;
                entry.gpuApproximate = true;
                entry.coarseShown = false;
                entry.pixels = options.consistentShading
                    ? PreviewTileStore.retain(PreviewTileStore.retain(entry.pixels,frame.detail()),entry.confirmedPixels)
                    : PreviewTileStore.retain(entry.pixels,frame.detail());
                entry.pendingUpload = null;
                entry.savePending = false;
                entry.needsFull = !stable || TerrainPreviewFrame.requiresCanonical(persistent,key.isCave(),true,options.consistentShading);
                entry.top = entry.jobTop;
                if (stable) {
                    entry.dirty.clear();
                    entry.coverageChanged = false;
                    completedBakes++;
                } else provisionalBakes++;
                continue;
            }
            if (!stable && (entry.coarseShown || entry.gpuApproximate)) {
                // The snapshot set changed mid-flight. Keep provisional coverage visible, but retain
                // only the canonical result as confirmed history for the next refinement.
                entry.confirmedPixels = frame.detail();
                entry.coarseShown = true;
                entry.gpuApproximate = false;
                entry.pixels = options.consistentShading
                    ? PreviewTileStore.retain(entry.confirmedPixels,frame.detail())
                    : PreviewTileStore.retain(entry.pixels, frame.detail());
                entry.pendingUpload = null;
                entry.needsFull = true;
                entry.savePending = false;
                provisionalBakes++;
                continue;
            }
            boolean wasCoarse = entry.coarseShown || entry.gpuApproximate;
            entry.coarseShown = false;
            entry.gpuApproximate = false;
            entry.confirmedPixels = null;
            if (stable) {
                entry.coverageChanged = false;
                if(patches==null)entry.dirty.clear();else entry.dirty.andNot(patches);
                entry.needsFull = false;
                completedBakes++;
            } else {
                entry.needsFull = true;
                provisionalBakes++;
            }
            entry.top = entry.jobTop;
            if ((frame.detail() != null || wasCoarse) && frame.detail() != entry.pixels) {
                entry.pixels = frame.detail();
                entry.savePending = entry.pixels != null && stable && entry.dirty.isEmpty() && persistent && !key.isCave();
                if (!stable || patches == null) entry.pendingUpload = null;
                else if (entry.pendingUpload != null) entry.pendingUpload.or(patches);
            } else if (stable && entry.dirty.isEmpty() && entry.pixels != null && persistent && !key.isCave()) {
                entry.savePending = true;
            }
        }
    }

    private void discardJob() {
        for (CachedTile entry : tiles.values()) {
            if (entry.job == null) continue;
            entry.job.close();
            entry.job = null;
            entry.jobHistory = null;
            entry.jobPatches = null;
            entry.needsFull = true;
        }
        for (CachedTile hd : highRes.values()) {
            if (hd.job != null) hd.job.close();
            hd.job = null;
            hd.jobHistory = null;
        }
        activeBakes = 0;
    }

    private @Nullable CachedTile detail(TileKey key) {
        CachedTile tile = tiles.get(key);
        if (tile != null) return tile;
        while (tiles.size() >= options.resident) if (!evict(tiles, true)) return null;
        tile = new CachedTile();
        tile.pixels = history.remove(key);
        tile.lastViewed = ++viewSequence;
        tiles.put(key, tile);
        return tile;
    }

    private boolean evict(Map<TileKey, CachedTile> cache, boolean detail) {
        TileKey victim = null;
        CachedTile oldest = null;
        for (var entry : cache.entrySet()) {
            CachedTile candidate = entry.getValue();
            if (cache == overviews && visibleParents.contains(entry.getKey())) continue;
            if (detail && (candidate.job != null || candidate.savePending || visibleKeys.contains(entry.getKey())))
                continue;
            if (oldest == null || candidate.lastViewed < oldest.lastViewed) {
                victim = entry.getKey();
                oldest = candidate;
            }
            if (!detail && cache != overviews) break;
        }
        if (oldest == null || victim == null) return false;
        cache.remove(victim);
        oldest.cancelVector();
        oldest.cancelNative();
        nativeCache.remove(victim,oldest);
        LegacyGpuBaker.releaseResident(oldest.residentTicket);
        if (detail && !victim.isCave() && options.history > 0) {
            int[] confirmed = oldest.coarseShown || oldest.gpuApproximate ? oldest.confirmedPixels : oldest.pixels;
            if (confirmed != null) {
                history.put(victim, confirmed);
                while (history.size() > options.history) history.remove(history.keySet().iterator().next());
            }
        }
        textureGeneration++;
        if (oldest.texture != null) try (ProbeGlState state = new ProbeGlState()) {
            oldest.release(state);
        }
        return true;
    }

    private void restore(SharedTileIo.Read result) {
        if (result.key()
            .isCave()) return;
        CachedTile tile = tileFor(result.key());
        if (tile == null) return;
        if (result.failure() != null) {
            LOG.warn("Diorama tile cache read failed: {}", result.key(), result.failure());
            return;
        }
        if (result.pixels() == null) return;
        boolean provisional = tile.coarseShown || tile.gpuApproximate;
        int[] previous = provisional ? tile.confirmedPixels : tile.pixels;
        int[] merged = PreviewTileStore.retain(result.pixels(), previous);
        if (merged != previous) {
            // Keep provisional gap coverage visible while replacing overlapping pixels with saved,
            // confirmed history. A later stable refinement can replace the remaining provisional data.
            tile.revision++;
            if (provisional) {
                tile.confirmedPixels = merged;
                tile.pixels = PreviewTileStore.retain(tile.pixels, merged);
            } else tile.pixels = merged;
            tile.needsFull = true;
            tile.pendingUpload = null;
        }
    }

    private void flushWrites() {
        if (!persistent) return;
        for (var entry : tiles.entrySet()) {
            CachedTile tile = entry.getValue();
            if (tile.savePending && io.write(entry.getKey(), tile.pixels)) tile.savePending = false;
        }
    }

    private void buildOverview(List<TileKey> visible) {
        int edge = Projection.TILE_PIXELS, half = edge / 2;
        int built = 0;
        long started = System.nanoTime();
        for (TileKey key : visible) {
            CachedTile parent = overviews.get(key);
            int[][] children = new int[4][];
            int provisionalChildren = 0;
            int retainChildren = 0;
            boolean changed = false;
            for (int i = 0; i < 4; i++) {
                CachedTile child = tiles.get(PreviewOverview.childKey(key, i));
                children[i] = child == null ? null : child.pixels;
                int bit = 1 << i;
                if (child != null && (child.coarseShown || child.gpuApproximate)) provisionalChildren |= bit;
                if (child == null && parent != null && (parent.provisionalChildren & bit) == 0) {
                    retainChildren |= bit;
                    if (parent.children[i] != null) changed = true;
                } else if (parent == null ? children[i] != null
                    : parent.children[i] != children[i] || (parent.provisionalChildren & bit) != (provisionalChildren & bit)) {
                    changed = true;
                }
            }
            if (!changed) continue;
            int[] pixels = PreviewOverview.build(key, children);
            if (parent == null) {
                if (overviews.size() >= OVERVIEW_TILES && !evict(overviews, false)) continue;
                parent = new CachedTile();
                overviews.put(key, parent);
            } else if (parent.pixels != null) for (int i = 0; i < 4; i++) if ((retainChildren & (1 << i)) != 0 && parent.children[i] != null) {
                // A child evicted from the detail cache leaves its already known quadrant intact.
                int start = (i / 2) * half * edge + (i % 2) * half;
                for (int y = 0; y < half; y++)
                    System.arraycopy(parent.pixels, start + y * edge, pixels, start + y * edge, half);
                // Keep the quadrant in parent.pixels, not a second strong reference to the evicted child.
            }
            if (parent.pixels != null) {
                int[] remembered = parent.pixels;
                for (int i = 0; i < 4; i++) if (children[i] == null && (parent.provisionalChildren & (1 << i)) == 0) {
                    int start = (i / 2) * half * edge + (i % 2) * half;
                    for (int y = 0; y < half; y++) System.arraycopy(remembered, start + y * edge, pixels, start + y * edge, half);
                }
            }
            if (parent.pixels != null && parent.provisionalChildren == 0)
                pixels = PreviewTileStore.retain(parent.pixels, pixels);
            parent.children = children;
            parent.provisionalChildren = provisionalChildren;
            parent.pixels = pixels;
            if (++built >= 4 || System.nanoTime() - started >= 3_000_000L) return;
        }
    }

    private void reset() {
        flushWrites();
        io.reset(null);
        persistent = false;
        discardJob();
        LegacyGpuBaker.clearResident();
        LegacyGpuVolume.clearChunkPages();
        LegacyVectorRenderer.clear();
        nativeCache.clear();
        vectorWanted.clear();
        completedBakes = provisionalBakes = coarseBakes = bakeSequence = 0;
        window = null;
        session = null;
        world = null;
        List<CachedTile> released = new ArrayList<>(tiles.values());
        released.addAll(overviews.values());
        released.addAll(highRes.values());
        highRes.clear();
        tiles.clear();
        history.clear();
        visibleKeys.clear();
        visibleParents.clear();
        viewSequence = 0;
        overviews.clear();
        textureGeneration++;
        for (CachedTile entry : released) {
            entry.cancelVector();
            entry.cancelNative();
            if (entry.texture == null) continue;
            if (drawing != null) entry.release(drawing);
            else try (ProbeGlState state = new ProbeGlState()) {
                entry.release(state);
            }
        }
    }

    private void backoff(RuntimeException failure) {
        retryTicks = 100;
        LOG.warn("Diorama minimap temporarily unavailable", failure);
        reset();
    }

    private static MinimapViewport view(double x, double y, double z, int layer) {
        return new MinimapViewport(Projection.u(x, z), Projection.v(x, y, z), layer);
    }

    private static double lerp(double old, double now, float fraction) {
        return old + (now - old) * fraction;
    }

    @SubscribeEvent
    public void draw(RenderGameOverlayEvent.Post event) {
        if (event.type != RenderGameOverlayEvent.ElementType.ALL || drawing != null) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (!canShow(mc) || !current(mc)) return;
        EntityClientPlayerMP player = mc.thePlayer;
        if (player == null) return;
        float delta = event.partialTicks;
        double x = lerp(player.lastTickPosX, player.posX, delta),
            y = player.boundingBox.minY + (player.lastTickPosY - player.posY) * (1 - delta),
            z = lerp(player.lastTickPosZ, player.posZ, delta);
        if (!bounded(x, y, z)) return;
        int drawnLayer = layer;
        MinimapViewport view = view(x, y, z, drawnLayer);
        ClientCaptureLifecycle.Session shown = session;
        try (ProbeGlState state = new ProbeGlState()) {
            drawing = state;
            int uploads = 0;
            long uploadStart = System.nanoTime();
            for (MinimapViewport.Tile part : view.tiles()) {
                CachedTile tile = tiles.get(part.key());
                if (tile != null && tile.pixels != null
                    && (tile.pixels != tile.uploaded || tile.anaglyph != mc.gameSettings.anaglyph)) {
                    if (!uploadPatch(mc, part.key(), tile, state, false)) upload(mc, part.key(), tile, state, false);
                    if (++uploads >= options.uploads || System.nanoTime() - uploadStart >= 3_000_000L) break;
                }
            }
            float yaw = player.prevRotationYaw
                + MathHelper.wrapAngleTo180_float(player.rotationYaw - player.prevRotationYaw) * delta;
            long shownTextures = textureGeneration;
            LegacyMinimapDraw
                .draw(mc, event.resolution.getScaledWidth(), event.resolution.getScaledHeight(), view, key -> {
                    CachedTile tile = tiles.get(key);
                    if (tile != null) tile.lastViewed = ++viewSequence;
                    return displayTexture(tile,mc);
                }, key -> { CachedTile tile=tiles.get(key); return tile==null?null:tile.uploaded; },
                    ClientWaypoints.visibleBook(mc),
                    options.size(),
                    yaw,
                    options.coordinates
                        ? MathHelper.floor_double(x) + ", "
                            + MathHelper.floor_double(y)
                            + ", "
                            + MathHelper.floor_double(z)
                        : "",
                    () -> current(mc) && canShow(mc)
                        && layer == drawnLayer
                        && session == shown
                        && textureGeneration == shownTextures);
        } catch (RuntimeException failure) {
            drawing = null; // The try-with-resources state has already been restored.
            backoff(failure);
        } finally {
            drawing = null;
        }
    }

    private static int displayTexture(@Nullable CachedTile tile,Minecraft mc){
        if(tile==null)return -1;
        if(tile.id>0&&tile.uploaded!=null){
            if(tile.residentTicket!=0){LegacyGpuBaker.releaseResident(tile.residentTicket);tile.residentTicket=0;}
            return tile.id;
        }
        return !mc.gameSettings.anaglyph&&!options().svg?LegacyGpuBaker.residentTexture(tile.residentTicket):-1;
    }

    private static List<TileKey> mapWanted(MapViewportController view, int layer) {
        int lod = view.preferredLod();
        return view.wanted(layer, lod, lod == 0 ? options().resident - 8 : OVERVIEW_TILES);
    }

    static String exportStatus() {
        return exportStatus;
    }

    /** Explicit export: capture immutable tile references on the client thread; encode off-thread. */
    static void exportMap(Minecraft mc, SharedTerrainMapScreen screen,int maxEdge,boolean overlays) {
        ClientMinimap owner=installed;
        if(!ClientProxy.mapAllowed(mc)||owner==null||(owner.layer!=TileKey.SURFACE&&!ClientProxy.caveAllowed())||!owner.current(mc)||!screen.belongsTo(mc.theWorld)||!EXPORTING.compareAndSet(false,true)) return;
        try {
            MapViewportController view=screen.viewport();
            double u0=view.projectedU(0),v0=view.projectedV(0),u1=view.projectedU(screen.width),v1=view.projectedV(screen.height);
            int layer=owner.layer;
            Map<TileKey,int[]> data=new HashMap<>();
            for(var item:owner.history.entrySet()) {
                if(item.getKey().layer()==layer&&view.clip(item.getKey())!=null)data.put(item.getKey(),item.getValue());
            }
            for(var item:owner.overviews.entrySet()) {
                CachedTile tile=item.getValue();
                if(item.getKey().layer()==layer&&view.clip(item.getKey())!=null&&tile.pixels!=null&&tile.provisionalChildren==0)
                    data.put(item.getKey(),tile.pixels);
            }
            for(var item:owner.tiles.entrySet()) {
                CachedTile tile=item.getValue();
                int[] confirmed=tile.coarseShown||tile.gpuApproximate?tile.confirmedPixels:tile.pixels;
                if(item.getKey().layer()==layer&&view.clip(item.getKey())!=null&&confirmed!=null)
                    data.put(item.getKey(),confirmed);
            }
            PreviewTileStore disk=owner.persistent&&layer==TileKey.SURFACE?ClientPreviewStorage.forWorld(mc,mc.theWorld):null;
            List<TileKey> diskKeys=disk==null?List.of():view.tiles(layer,view.preferredLod()).stream().map(MapViewportController.Tile::key)
                .sorted(Comparator.comparingDouble(key->Math.hypot(key.minU()+key.units()*.5-view.centerU(),key.minV()+key.units()*.5-view.centerV())))
                .limit(128).collect(java.util.stream.Collectors.toList());
            List<LegacyWaypointBook.Point> pins=overlays?List.copyOf(ClientWaypoints.visibleBook(mc)):List.of();
            if(data.isEmpty()&&disk==null) {
                exportStatus="No confirmed map tiles in this viewport";
                EXPORTING.set(false);
                return;
            }
            int cap=maxEdge==4096?4096:2048;
            double scale=Math.min(Projection.PIXELS_PER_UNIT,cap/(Math.max(u1-u0,v1-v0)));
            int w=Math.max(1,Math.min(cap,(int)Math.round((u1-u0)*scale)));
            int h=Math.max(1,Math.min(cap,(int)Math.round((v1-v0)*scale)));
            Path directory=mc.mcDataDir.toPath().resolve("screenshots");
            exportStatus="Exporting map...";
            Thread worker=new Thread(()->writeExport(data,layer,u0,v0,u1,v1,w,h,directory,disk,diskKeys,pins,overlays),"Diorama-map-export");
            worker.setDaemon(true);
            worker.setPriority(Thread.MIN_PRIORITY+1);
            worker.start();
        } catch(RuntimeException|LinkageError failure) {
            exportStatus="Map export could not start";
            EXPORTING.set(false);
            LOG.warn("Could not start Diorama export",failure);
        }
    }

    private static void writeExport(Map<TileKey,int[]> data,int layer,double u0,double v0,double u1,double v1,
        int w,int h,Path directory,@Nullable PreviewTileStore disk,List<TileKey> diskKeys,List<LegacyWaypointBook.Point> pins,boolean overlays) {
        Path temp=null;
        try {
            if(disk!=null)for(TileKey key:diskKeys){
                try {
                    int[] saved=disk.read(key);
                    int[] merged=PreviewTileStore.retain(saved,data.get(key));
                    if(merged!=null)data.put(key,merged);
                }catch(IOException|RuntimeException unavailable){LOG.debug("Export skipped unavailable tile {}",key);}
            }
            if(data.isEmpty()){exportStatus="No confirmed tiles in export area";return;}
            int[] argb=MapViewportController.exportRaster(data,layer,u0,v0,u1,v1,w,h);
            BufferedImage image=new BufferedImage(w,h,BufferedImage.TYPE_INT_ARGB);
            image.setRGB(0,0,w,h,argb,0,w);
            if(overlays)drawExportOverlay(image,pins,u0,v0,u1,v1);
            Files.createDirectories(directory);
            temp=Files.createTempFile(directory,"diorama-map-",".tmp");
            if(!ImageIO.write(image,"png",temp.toFile()))throw new IOException("PNG writer unavailable");
            String name=temp.getFileName().toString();
            Path output=temp.resolveSibling(name.substring(0,name.length()-4)+".png");
            Files.move(temp,output);
            exportStatus=new StringBuilder("Saved screenshots/").append(output.getFileName()).toString();
        } catch(IOException|RuntimeException|LinkageError failure) {
            exportStatus="Map export failed; see log";
            LOG.warn("Diorama PNG export failed",failure);
        } finally {
            if(temp!=null)try { Files.deleteIfExists(temp); } catch(IOException cleanup) {
                LOG.warn("Could not remove unfinished Diorama export",cleanup);
            }
            EXPORTING.set(false);
        }
    }

    private static void drawExportOverlay(BufferedImage image,List<LegacyWaypointBook.Point> pins,
        double u0,double v0,double u1,double v1){
        java.awt.Graphics2D graphics=image.createGraphics();
        try{
            int width=image.getWidth(),height=image.getHeight();
            graphics.setComposite(java.awt.AlphaComposite.DstOver);
            graphics.setColor(new java.awt.Color(24,32,42));
            graphics.fillRect(0,0,width,height);
            graphics.setComposite(java.awt.AlphaComposite.SrcOver);
            graphics.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING,java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setFont(new java.awt.Font("SansSerif",java.awt.Font.BOLD,Math.max(11,Math.min(24,width/100))));
            for(LegacyWaypointBook.Point pin:pins){
                if(!pin.enabled())continue;
                double u=pin.x()+.5,v=(pin.z()+.5)*Math.sin(Math.toRadians(MapStyle.DEFAULT.pitchDegrees()))
                    -pin.y()*Math.cos(Math.toRadians(MapStyle.DEFAULT.pitchDegrees()));
                int x=(int)Math.round((u-u0)*width/(u1-u0)),y=(int)Math.round((v-v0)*height/(v1-v0));
                if(x<0||y<0||x>=width||y>=height)continue;
                graphics.setColor(java.awt.Color.BLACK);graphics.fillOval(x-6,y-6,13,13);
                graphics.setColor(new java.awt.Color(pin.markerColor()));graphics.fillOval(x-4,y-4,9,9);
                String name=pin.label();int tx=Math.max(2,Math.min(x+8,width-graphics.getFontMetrics().stringWidth(name)-2));
                int ty=Math.max(graphics.getFontMetrics().getAscent()+2,Math.min(y-6,height-2));
                graphics.setColor(java.awt.Color.BLACK);graphics.drawString(name,tx+1,ty+1);
                graphics.setColor(java.awt.Color.WHITE);graphics.drawString(name,tx,ty);
            }
        }finally{graphics.dispose();}
    }

    static String vectorStatus() {
        ClientMinimap hud=installed;
        return hud==null?"Vector map":new StringBuilder(options().nativeVector?"Native vector | path tiles: ":"Raster-derived paths: ").append(hud.vectorTiles)
            .append(" tiles | native faces: ").append(hud.nativeTiles).append(" | raster fallback: ").append(hud.rasterTiles).append(" | ").append(LegacyVectorRenderer.stats()).toString();
    }

    /** Native face jobs share the small vector worker queue but do not consume a baked raster. */
    private float @Nullable [] nativeVector(TileKey key,CachedTile tile){
        if(key.isCave()||key.lod()!=0||!vectorWanted.contains(key))return null;
        nativeCache.get(key);
        if(tile.nativeJob!=null&&tile.nativeJob.isDone()){
            try{
                float[] next=tile.nativeJob.get();
                if(next!=null&&next.length>0){
                    tile.pendingFaces=next;
                }
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            catch(java.util.concurrent.ExecutionException|java.util.concurrent.CancellationException failed){LOG.debug("Native vector fallback",failed);}
            finally{tile.nativeJob=null;}
        }
        if(window==null||!window.hasReady(key))return tile.faces;
        if(tile.nativeJob==null&&tile.pendingFaces==null&&tile.nativeRevision!=tile.revision&&System.nanoTime()>=tile.nextNativeUpdate){
            if(!nativeCache.containsKey(key)&&nativeCache.size()>=NATIVE_CACHE_LIMIT){
                TileKey victim=null;
                for(TileKey k:nativeCache.keySet())if(!vectorWanted.contains(k)){victim=k;break;}
                if(victim==null)return tile.faces;
                nativeCache.remove(victim).cancelNative();
            }
            try{
                TerrainPreview.Work work=window.prepare(key);
                tile.nativeJob=VECTOR_WORKER.submit(()->work.nativeFaces(32768));
                nativeCache.put(key,tile);
                tile.nativeRevision=tile.revision;
                tile.nextNativeUpdate=System.nanoTime()+500_000_000L;
            }catch(RejectedExecutionException busy){return tile.faces;}
        }
        return tile.faces;
    }

    /** Keep the last successfully built paths until a replacement has finished. */
    private int @Nullable [] vector(CachedTile tile) {
        int[] source=tile.pixels;
        if(tile.vectorJob!=null&&tile.vectorJob.isDone()){
            try{
                int[] next=tile.vectorJob.get();
                if(next!=null){
                    tile.pendingPaths=next;
                }
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            catch(java.util.concurrent.ExecutionException|java.util.concurrent.CancellationException failure){LOG.debug("Diorama vector tile fell back to raster",failure);}
            finally{tile.vectorJob=null;}
        }
        if(source!=null&&tile.vectorJob==null&&tile.pendingPaths==null&&tile.vectorSource!=source&&System.nanoTime()>=tile.nextVectorUpdate){
            try{
                tile.vectorJob=VECTOR_WORKER.submit(()->MapViewportController.vectorPaths(source,SVG_PATH_LIMIT));
                tile.vectorSource=source;
                tile.nextVectorUpdate=System.nanoTime()+500_000_000L;
            }catch(RejectedExecutionException busy){return tile.paths;}
        }
        return tile.paths;
    }

    /** Render the filled SVG path geometry directly, not a texture generated from an SVG file. */
    private static void drawVector(Tessellator mesh,MapViewportController.Tile part,int[] paths) {
        double edge=Projection.TILE_PIXELS;
        double left=part.u0()*edge,top=part.v0()*edge,right=part.u1()*edge,bottom=part.v1()*edge;
        double sx=(part.x1()-part.x0())/(right-left),sy=(part.y1()-part.y0())/(bottom-top);
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        try {
            mesh.startDrawingQuads();
            for(int i=0;i<paths.length;i+=5) {
                double x0=Math.max(left,paths[i]),y0=Math.max(top,paths[i+1]);
                double x1=Math.min(right,paths[i+2]),y1=Math.min(bottom,paths[i+3]);
                if(x1<=x0||y1<=y0)continue;
                x0=part.x0()+(x0-left)*sx;x1=part.x0()+(x1-left)*sx;
                y0=part.y0()+(y0-top)*sy;y1=part.y0()+(y1-top)*sy;
                int c=paths[i+4],rgb=((c&255)<<16)|(c&0xFF00)|((c>>>16)&255);
                mesh.setColorRGBA_I(rgb,c>>>24);
                mesh.addVertex(x0,y1,0);mesh.addVertex(x1,y1,0);
                mesh.addVertex(x1,y0,0);mesh.addVertex(x0,y0,0);
            }
            mesh.draw();
        } finally {
            GL11.glEnable(GL11.GL_TEXTURE_2D);
            GL11.glColor4f(1,1,1,1);
        }
    }

    static void drawMap(Minecraft mc, SharedTerrainMapScreen screen) {
        ClientMinimap owner = installed;
        if (owner != null) owner.drawSharedMap(mc, screen);
    }

    private void drawSharedMap(Minecraft mc, SharedTerrainMapScreen screen) {
        if (!ClientProxy.mapAllowed(mc) || (layer != TileKey.SURFACE && !ClientProxy.caveAllowed()) || drawing != null || !screen.belongsTo(mc.theWorld) || !current(mc)) return;
        ClientCaptureLifecycle.Session shown = session;
        MapViewportController view = screen.viewport();
        int drawnLayer = layer;
        try (ProbeGlState state = new ProbeGlState()) {
            drawing = state;
            int preferred = view.preferredLod();
            // Keep the previous resolution visible until its replacement has actually uploaded.
            LinkedHashSet<TileKey> uploadSet = new LinkedHashSet<>(mapWanted(view, drawnLayer));
            for (TileKey key : overviews.keySet()) if (key.layer() == drawnLayer && view.clip(key) != null) uploadSet.add(key);
            for (TileKey key : tiles.keySet()) if (key.layer() == drawnLayer && view.clip(key) != null) uploadSet.add(key);
            List<TileKey> uploadKeys = new ArrayList<>(uploadSet);
            uploadKeys.removeIf(key -> { CachedTile tile = tileFor(key); return tile == null || tile.pixels == null; });
            uploadKeys.sort(Comparator.<TileKey>comparingInt(key -> tileFor(key).id <= 0 ? 0 : 1)
                .thenComparingInt(key -> key.lod() == preferred ? 0 : 1)
                .thenComparingDouble(key -> Math.hypot(key.minU() + key.units()*.5 - view.centerU(),key.minV()+key.units()*.5-view.centerV())));
            int uploads = 0;
            long uploadStart = System.nanoTime();
            for (TileKey key : uploadKeys) {
                CachedTile tile = tileFor(key);
                if (tile != null && tile.pixels != null
                    && (tile.pixels != tile.uploaded || tile.anaglyph != mc.gameSettings.anaglyph)) {
                    boolean first = tile.id <= 0;
                    if (!uploadPatch(mc, key, tile, state, true)) upload(mc, key, tile, state, true);
                    if (++uploads >= (first ? Math.min(12, options.uploads * 3) : options.uploads)
                        || System.nanoTime() - uploadStart >= (first ? 5_000_000L : 3_000_000L)) break;
                }
            }
            List<TileKey> keys = new ArrayList<>(overviews.keySet());
            keys.addAll(tiles.keySet());
            long shownTextures = textureGeneration;
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_LIGHTING);
            GL11.glDisable(GL11.GL_ALPHA_TEST);
            GL11.glEnable(GL11.GL_BLEND);
            OpenGlHelper.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ZERO);
            Tessellator mesh = new Tessellator();
            LegacyMinimapDraw.fog(mesh, 0, 0, screen.mapWidth(), screen.mapHeight(),
                view.projectedU(0), view.projectedV(0), 1.0 / view.pixelsPerUnit(), drawnLayer != TileKey.SURFACE);
            GL11.glEnable(GL11.GL_TEXTURE_2D);
            GL11.glColor4f(1, 1, 1, 1);
            LegacyFogShader.begin(0,0,screen.mapWidth(),screen.mapHeight());
            vectorWanted.clear();
            if(options.svg&&options.nativeVector){
                List<TileKey> nearest=new ArrayList<>();
                for(TileKey key:keys)if(key.layer()==drawnLayer&&key.lod()==0&&view.clip(key)!=null)nearest.add(key);
                nearest.sort(Comparator.comparingDouble(key->Math.hypot(key.minU()+key.units()*.5-view.centerU(),key.minV()+key.units()*.5-view.centerV())));
                vectorWanted.addAll(nearest.subList(0,Math.min(NATIVE_CACHE_LIMIT,nearest.size())));
            }
            LegacyVectorRenderer.beginFrame();
            int vectorBudget=SVG_FRAME_PATHS,gpuBudget=250000;
            vectorTiles=rasterTiles=nativeTiles=0;
            Set<TileKey> nativeDrawn=new HashSet<>();
            for (TileKey key : keys) {
                if (key.layer() != drawnLayer) continue;
                MapViewportController.Tile part = view.clip(key);
                if (part == null) continue;
                CachedTile tile = tileFor(key);
                if (tile == null) continue;
                boolean nativeMode=options.svg&&options.nativeVector&&!mc.gameSettings.anaglyph&&key.lod()==0;
                if(tile.pixels==null&&displayTexture(tile,mc)<=0&&!nativeMode)continue;
                tile.lastViewed = ++viewSequence;
                if (preferred == 1 && key.lod() == 0) {
                    CachedTile parent = overviews.get(key.parent());
                    if (parent != null && parent.id > 0 && parent.pixels == parent.uploaded
                        && parent.children != null && parent.children[PreviewOverview.childIndex(key)] == tile.pixels)
                        continue;
                }
                if (!mapCurrent(mc, screen, shown, shownTextures, drawnLayer)) return;
                float[] faces=nativeMode&&gpuBudget>0?nativeVector(key,tile):null;
                if(options.svg && !options.nativeVector && !mc.gameSettings.anaglyph && (gpuBudget>0||vectorBudget>0)) {
                    int[] paths=vector(tile);
                    if(tile.pendingPaths!=null&&tile.pendingPaths.length/5<=gpuBudget
                        &&LegacyVectorRenderer.draw(tile.pendingPaths,part,screen.mapWidth(),screen.mapHeight())){
                        if(tile.paths!=null)LegacyVectorRenderer.forget(tile.paths);
                        tile.paths=tile.pendingPaths;tile.pendingPaths=null;
                        gpuBudget-=tile.paths.length/5;vectorTiles++;
                        LegacyFogShader.cover(tile.pixels,part.x0(),part.y0(),part.x1(),part.y1(),part.u0(),part.v0(),part.u1(),part.v1());
                        continue;
                    }
                    if(paths==null&&tile.pendingPaths!=null){paths=tile.pendingPaths;tile.paths=paths;tile.pendingPaths=null;}
                    if(paths!=null) {
                        int count=paths.length/5;
                        boolean rendered=count<=gpuBudget&&LegacyVectorRenderer.draw(paths,part,screen.mapWidth(),screen.mapHeight());
                        if(rendered)gpuBudget-=count;
                        else if(count<=vectorBudget){drawVector(mesh,part,paths);vectorBudget-=count;rendered=true;}
                        if(rendered){
                            vectorTiles++;
                            LegacyFogShader.cover(tile.pixels,part.x0(),part.y0(),part.x1(),part.y1(),part.u0(),part.v0(),part.u1(),part.v1());
                            continue;
                        }
                    }
                }
                int display=displayTexture(tile,mc);
                if(display>0){
                rasterTiles++;
                GL11.glBindTexture(GL11.GL_TEXTURE_2D,display);
                LegacyMinimapDraw.filter(view.pixelsPerUnit() * (1 << key.lod()));
                if (!mapCurrent(mc, screen, shown, shownTextures, drawnLayer)) return;
                mesh.startDrawingQuads();
                mesh.addVertexWithUV(part.x0(), part.y1(), 0, part.u0(), part.v1());
                mesh.addVertexWithUV(part.x1(), part.y1(), 0, part.u1(), part.v1());
                mesh.addVertexWithUV(part.x1(), part.y0(), 0, part.u1(), part.v0());
                mesh.addVertexWithUV(part.x0(), part.y0(), 0, part.u0(), part.v0());
                if (!mapCurrent(mc, screen, shown, shownTextures, drawnLayer)) return;
                mesh.draw();
                LegacyFogShader.cover(tile.uploaded,part.x0(),part.y0(),part.x1(),part.y1(),part.u0(),part.v0(),part.u1(),part.v1());
                }
                // Preserve the normal raster underneath incomplete native geometry.
                if(nativeMode&&tile.pendingFaces!=null&&tile.pendingFaces.length/36<=gpuBudget
                    &&LegacyVectorRenderer.draw(tile.pendingFaces,part,screen.mapWidth(),screen.mapHeight())){
                    if(tile.faces!=null)LegacyVectorRenderer.forget(tile.faces);
                    tile.faces=tile.pendingFaces;tile.pendingFaces=null;
                    gpuBudget-=tile.faces.length/36;nativeTiles++;nativeDrawn.add(key);
                }else if(faces!=null&&faces.length/36<=gpuBudget
                    &&LegacyVectorRenderer.draw(faces,part,screen.mapWidth(),screen.mapHeight())){
                    gpuBudget-=faces.length/36;nativeTiles++;nativeDrawn.add(key);
                }
            }
            if(options.highResolution&&view.pixelsPerUnit()>=6)drawHighResolution(mc,view,state,mesh,drawnLayer,nativeDrawn);
            LegacyFogShader.finish(view.projectedU(0),view.projectedV(0),1.0/view.pixelsPerUnit(),drawnLayer!=TileKey.SURFACE);
        } catch (RuntimeException failure) {
            drawing = null;
            backoff(failure);
        } finally {
            drawing = null;
        }
    }

    private void drawHighResolution(Minecraft mc, MapViewportController view, ProbeGlState state,
        Tessellator mesh, int drawnLayer,Set<TileKey> nativeDrawn) {
        boolean uploaded = false;
        for (TileKey key : new ArrayList<>(highRes.keySet())) {
            if (key.layer() != drawnLayer || nativeDrawn.contains(key)) continue;
            MapViewportController.Tile part = view.clip(key);
            CachedTile hd = highRes.get(key), base = tiles.get(key);
            if (part == null || hd == null || base == null || hd.pixels == null || hd.jobHistory != base.pixels
                || hd.jobRevision != base.revision) continue;
            if (!uploaded && (hd.uploaded != hd.pixels || hd.anaglyph != mc.gameSettings.anaglyph)) {
                int edge = Projection.TILE_PIXELS * 2;
                DynamicTexture texture = new DynamicTexture(edge, edge);
                boolean success = false;
                try {
                    ProbePixels.copyToArgb(hd.pixels, texture.getTextureData());
                    texture.updateDynamicTexture();
                    if (hd.texture != null) hd.release(state);
                    hd.texture = texture;
                    hd.id = texture.getGlTextureId();
                    hd.uploaded = hd.pixels;
                    hd.anaglyph = mc.gameSettings.anaglyph;
                    success = true;
                } finally {
                    if (!success) texture.deleteGlTexture();
                }
                uploaded = true;
            }
            if (hd.id <= 0 || hd.uploaded != hd.pixels) continue;
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, hd.id);
            LegacyMinimapDraw.filter(view.pixelsPerUnit() / 2);
            mesh.startDrawingQuads();
            mesh.addVertexWithUV(part.x0(), part.y1(), 0, part.u0(), part.v1());
            mesh.addVertexWithUV(part.x1(), part.y1(), 0, part.u1(), part.v1());
            mesh.addVertexWithUV(part.x1(), part.y0(), 0, part.u1(), part.v0());
            mesh.addVertexWithUV(part.x0(), part.y0(), 0, part.u0(), part.v0());
            mesh.draw();
            LegacyFogShader.cover(hd.uploaded,part.x0(),part.y0(),part.x1(),part.y1(),part.u0(),part.v0(),part.u1(),part.v1());
        }
    }

    private boolean mapCurrent(Minecraft mc, SharedTerrainMapScreen screen, ClientCaptureLifecycle.Session shown,
        long shownTextures, int drawnLayer) {
        return layer == drawnLayer && current(mc)
            && mc.currentScreen == screen
            && screen.belongsTo(mc.theWorld)
            && session == shown
            && textureGeneration == shownTextures;
    }

    private @Nullable CachedTile tileFor(TileKey key) {
        return (key.lod() == 0 ? tiles : overviews).get(key);
    }

    private boolean uploadPatch(Minecraft mc, TileKey key, CachedTile tile, ProbeGlState state, boolean map) {
        BitSet mask = tile.pendingUpload;
        if (tile.texture == null || mask == null || mask.isEmpty() || tile.anaglyph != mc.gameSettings.anaglyph)
            return false;
        int left = PATCH_SIDE, top = PATCH_SIDE, right = 0, bottom = 0;
        for (int bit = mask.nextSetBit(0); bit >= 0; bit = mask.nextSetBit(bit + 1)) {
            int x = bit % PATCH_SIDE, y = bit / PATCH_SIDE;
            left = Math.min(left, x);
            top = Math.min(top, y);
            right = Math.max(right, x + 1);
            bottom = Math.max(bottom, y + 1);
        }
        int width = (right - left) * TileImage.BLOCK, height = (bottom - top) * TileImage.BLOCK;
        if (width * height > Projection.TILE_PIXELS * Projection.TILE_PIXELS / 4) return false;
        int[] pixels = tile.pixels;
        DynamicTexture texture = tile.texture;
        int id = tile.id;
        long revision = tile.revision;
        boolean anaglyph = tile.anaglyph;
        long started = TerrainMetrics.ENABLED ? System.nanoTime() : 0;
        boolean ok = false;
        try {
            ok = HudTexturePatchUpload.upload(
                id,
                Projection.TILE_PIXELS,
                Projection.TILE_PIXELS,
                pixels,
                left * TileImage.BLOCK,
                top * TileImage.BLOCK,
                width,
                height,
                anaglyph,
                () -> current(mc) && mc.gameSettings.anaglyph == anaglyph
                    && tileFor(key) == tile
                    && tile.texture == texture
                    && tile.pixels == pixels
                    && tile.pendingUpload == mask
                    && tile.revision == revision);
            if (ok) {
                tile.uploaded = pixels;
                tile.pendingUpload = new BitSet();
                textureGeneration++;
            }
        } catch (RuntimeException failure) {
            LOG.warn("Diorama HUD partial upload failed; reverting to full texture", failure);
        } finally {
            if (!ok && tile.texture == texture) {
                textureGeneration++;
                tile.release(state);
            }
            recordUpload(map, started, ok, !ok);
        }
        return true; // One attempted upload per frame. A tainted texture falls back next frame.
    }

    private void upload(Minecraft mc, TileKey key, CachedTile tile, ProbeGlState state, boolean map) {
        int[] scratch = tile.pixels;
        boolean anaglyph = mc.gameSettings.anaglyph;
        if (tile.texture != null && tile.id > 0 && tile.anaglyph == anaglyph) {
            int edge = Projection.TILE_PIXELS;
            long started = TerrainMetrics.ENABLED ? System.nanoTime() : 0;
            boolean ok = false;
            try {
                ok = HudTexturePatchUpload.upload(tile.id, edge, edge, scratch, 0, 0, edge, edge, anaglyph,
                    () -> current(mc) && tileFor(key) == tile && tile.pixels == scratch
                        && mc.gameSettings.anaglyph == anaglyph);
                if (ok) {
                    tile.uploaded = scratch;
                    tile.pendingUpload = new BitSet();
                    textureGeneration++;
                }
            } catch (RuntimeException failure) {
                LOG.warn("Diorama in-place tile upload failed; replacing texture", failure);
            } finally {
                recordUpload(map, started, ok, !ok);
            }
            if (ok) return;
        }
        DynamicTexture old = tile.texture;
        int oldId = tile.id;
        int edge = Projection.TILE_PIXELS;
        int[] raw = { -1 };
        long started = TerrainMetrics.ENABLED ? System.nanoTime() : 0;
        boolean published = false, failed = true;
        try {
            published = PreviewUpload.transfer(() -> new DynamicTexture(edge, edge), texture -> {
                raw[0] = texture.getGlTextureId();
                ProbePixels.copyToArgb(scratch, texture.getTextureData());
                if (current(mc) && tileFor(key) == tile && tile.pixels == scratch) texture.updateDynamicTexture();
            },
                () -> current(mc) && mc.gameSettings.anaglyph == anaglyph
                    && tileFor(key) == tile
                    && tile.pixels == scratch
                    && tile.texture == old,
                texture -> {
                    tile.texture = texture;
                    tile.id = raw[0];
                    tile.uploaded = scratch;
                    tile.anaglyph = anaglyph;
                    tile.pendingUpload = new BitSet();
                    textureGeneration++;
                },
                texture -> {
                    if (raw[0] >= 0) state.forgetDeletedTexture(raw[0]);
                    texture.deleteGlTexture();
                });
            failed = false;
        } finally {
            recordUpload(map, started, published, failed);
        }
        if (published && old != null) {
            state.forgetDeletedTexture(oldId);
            old.deleteGlTexture();
        }
    }

    private static void recordUpload(boolean map, long started, boolean published, boolean failed) {
        if (!TerrainMetrics.ENABLED) return;
        TerrainMetrics.record(
            map ? TerrainMetrics.Phase.MAP_UPLOAD : TerrainMetrics.Phase.HUD_UPLOAD,
            System.nanoTime() - started);
        TerrainMetrics.Counter outcome = failed
            ? (map ? TerrainMetrics.Counter.MAP_UPLOAD_FAILED : TerrainMetrics.Counter.HUD_UPLOAD_FAILED)
            : published
                ? (map ? TerrainMetrics.Counter.MAP_UPLOAD_PUBLISHED : TerrainMetrics.Counter.HUD_UPLOAD_PUBLISHED)
                : (map ? TerrainMetrics.Counter.MAP_UPLOAD_REJECTED : TerrainMetrics.Counter.HUD_UPLOAD_REJECTED);
        TerrainMetrics.add(outcome, 1);
    }

    private static final class CachedTile {

        private final BitSet dirty = new BitSet();
        private long revision, lastAttempt, jobRevision, lastViewed;
        private int jobTop;
        private @Nullable TerrainPreviewJob job;
        private int @Nullable [] jobHistory;
        private @Nullable BitSet jobPatches;
        private boolean readRequested, savePending;
        private boolean coarseShown, jobCoarse, coverageChanged, gpuApproximate;
        private long coarseRevision = -1, lastCoarseNanos;
        private int @Nullable [] confirmedPixels;
        private int[][] children;
        private int provisionalChildren;
        private int top;
        private boolean needsFull = true, anaglyph;
        private @Nullable BitSet pendingUpload;

        private void invalidate(BitSet patches, boolean full) {
            if (full) {
                needsFull = true;
                revision++;
                return;
            }
            if (patches.isEmpty()) return;
            dirty.or(patches);
            revision++;
        }

        private int[] pixels, uploaded;
        private int @Nullable [] vectorSource,paths,pendingPaths;
        private @Nullable Future<int[]> vectorJob;
        private @Nullable Future<float[]> nativeJob;
        private float @Nullable [] faces,pendingFaces;
        private long nativeRevision=-1,nextNativeUpdate,nextVectorUpdate;
        private void cancelNative(){
            if(nativeJob!=null){nativeJob.cancel(false);VECTOR_WORKER.purge();}
            if(faces!=null)LegacyVectorRenderer.forget(faces);
            if(pendingFaces!=null)LegacyVectorRenderer.forget(pendingFaces);
            nativeJob=null;faces=null;pendingFaces=null;nativeRevision=-1;nextNativeUpdate=0;
        }

        private void cancelVector() {
            if(vectorJob!=null){vectorJob.cancel(false);VECTOR_WORKER.purge();}
            if(paths!=null)LegacyVectorRenderer.forget(paths);
            if(pendingPaths!=null)LegacyVectorRenderer.forget(pendingPaths);
            vectorJob=null;vectorSource=null;paths=null;pendingPaths=null;nextVectorUpdate=0;
        }
        private DynamicTexture texture;
        private int id = -1;
        private int residentTicket;

        private void release(ProbeGlState state) {
            DynamicTexture old = texture;
            int raw = id;
            id = -1;
            texture = null;
            uploaded = null;
            state.forgetDeletedTexture(raw);
            old.deleteGlTexture();
        }
    }
}
