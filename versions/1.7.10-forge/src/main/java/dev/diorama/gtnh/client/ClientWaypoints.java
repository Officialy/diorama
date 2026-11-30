package dev.diorama.gtnh.client;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.util.MathHelper;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import dev.diorama.gtnh.client.LegacyWaypointBook.Point;

/** Client-world identity is independent of tile readiness and resource reloads. */
final class ClientWaypoints {

    private static final Logger LOG = LogManager.getLogger("Diorama");
    private static @Nullable ClientWaypoints current;
    private final WorldClient world;
    private final int dimensionId;
    private final long storageGeneration;
    private final @Nullable Path file;
    private long lock;
    private boolean unavailable;
    private boolean deathRecorded;
    private LegacyWaypointBook book = new LegacyWaypointBook();

    private ClientWaypoints(Minecraft mc, WorldClient world, ClientMapDimension dimension) {
        this.world = world;
        this.dimensionId = dimension.id();
        Path save = ClientPreviewStorage.savePath(mc, world);
        this.storageGeneration=ClientPreviewStorage.generation();
        file = save == null ? null : save.resolve("diorama-waypoints-v1-" + dimension.suffix() + ".dat");
        if (file == null) {
            unavailable = mc.isIntegratedServerRunning();
            return;
        }
        try {
            try (DataInputStream input = new DataInputStream(Files.newInputStream(save.resolve("session.lock")))) {
                lock = input.readLong();
                if (input.read() != -1) throw new IOException("Invalid save session lock");
            }
            book = LegacyWaypointBook.load(file, lock);
        } catch (IOException failure) {
            unavailable = true;
            LOG.warn("Could not open Diorama waypoints; existing data will be left untouched", failure);
        }
    }

    static boolean supported(@Nullable WorldClient world) {
        return ClientMapDimension.of(world) != null;
    }

    static void observe(Minecraft mc) {
        // Remote persistence requires a deliberate endpoint/world label; never reuse a live RAM book
        // across a replacement WorldClient, even across a dimension change.
        if (current != null && !current.valid(mc)) current = null;
        ClientMapDimension dimension = ClientMapDimension.of(mc.theWorld);
        if (current == null && dimension != null && mc.thePlayer != null) {
            // Wait until the local server exposes a save identity rather than opening a RAM-only book for it.
            if (mc.isIntegratedServerRunning() && mc.getIntegratedServer() == null) return;
            current = new ClientWaypoints(mc, mc.theWorld, dimension);
        }
        if (current != null && ClientProxy.mapAllowed(mc)) current.observeDeath(mc);
    }

    private void observeDeath(Minecraft mc) {
        var player = mc.thePlayer;
        if (player == null || !valid(mc)) return;
        if (player.getHealth() > 0 && !player.isDead) {
            deathRecorded = false;
            return;
        }
        if (deathRecorded) return;
        deathRecorded = true;
        if (!ClientMinimap.options().deathWaypoints || !writable()
            || points().size() >= LegacyWaypointBook.MAX_POINTS) return;
        try {
            int x = MathHelper.floor_double(player.posX);
            int y = Math.max(0, Math.min(255, MathHelper.floor_double(player.boundingBox.minY)));
            int z = MathHelper.floor_double(player.posZ);
            Point death = new Point("Death @ " + x + "," + y + "," + z, x, y, z, true);
            change(mc, updated -> updated.add(death));
        } catch (IllegalArgumentException invalid) {
            LOG.warn("Diorama skipped invalid death waypoint", invalid);
        }
    }

    static @Nullable ClientWaypoints active(Minecraft mc) {
        ClientWaypoints session = current;
        return session != null && session.valid(mc) ? session : null;
    }

    static List<Point> visibleBook(Minecraft mc) {
        ClientWaypoints session = active(mc);
        return session == null || !ClientProxy.mapAllowed(mc) ? List.of() : session.points();
    }

    boolean valid(Minecraft mc) {
        if (current != this || mc.theWorld != world || storageGeneration!=ClientPreviewStorage.generation()) return false;
        ClientMapDimension dimension = ClientMapDimension.of(world);
        return dimension != null && dimension.id() == dimensionId;
    }

    List<Point> points() {
        return book.points();
    }

    boolean writable() {
        return !unavailable;
    }

    boolean sessionOnly() {
        return file == null && !unavailable;
    }

    /** Explicit, dimension-scoped import; the source files are never modified. */
    String importStaged(Minecraft mc) {
        if (!valid(mc) || !writable()) return "Waypoint book unavailable";
        Path folder = mc.mcDataDir.toPath().resolve("diorama-waypoint-import");
        try {
            List<Point> imported = LegacyWaypointBook.readImports(folder, dimensionId);
            if (imported.isEmpty()) return "No valid points for this dimension. Copy JourneyMap 5 JSON or Xaero TXT here: " + folder;
            int before = points().size();
            if (!change(mc, updated -> updated.merge(imported))) return "Waypoint import could not be saved";
            return "Imported " + (points().size() - before) + " of " + imported.size() + " matching points (duplicates/capacity skipped)";
        } catch (IOException | RuntimeException failure) {
            LOG.warn("Waypoint import failed", failure);
            return "Waypoint import failed; check the import folder and log";
        }
    }

    /** User-requested copy of currently available persistent JourneyMap 6 points. */
    String importJourneyMap6(Minecraft mc) {
        if(!valid(mc)||!writable())return "Waypoint book unavailable";
        try {
            Object api=ClientPreviewStorage.journeyMapApi();
            if(api==null)return "JourneyMap 6 API unavailable (requires GTNH Navigator with JourneyMap 6)";
            Class<?> type=Class.forName("journeymap.api.v2.common.waypoint.Waypoint",false,ClientWaypoints.class.getClassLoader());
            java.util.Collection<?> source=(java.util.Collection<?>)ClientPreviewStorage.journeyMapApiType()
                .getMethod("getAllWaypoints",int.class).invoke(api,dimensionId);
            java.lang.reflect.Method name=type.getMethod("getName"),x=type.getMethod("getX"),y=type.getMethod("getY"),z=type.getMethod("getZ"),
                enabled=type.getMethod("isEnabled"),persistent=type.getMethod("isPersistent"),dimensions=type.getMethod("getDimensions");
            List<Point> imported=new java.util.ArrayList<>();
            int examined=0;
            for(Object point:source){
                if(++examined>4096||imported.size()>=LegacyWaypointBook.MAX_POINTS)break;
                if(!Boolean.TRUE.equals(persistent.invoke(point))
                    ||!((java.util.Collection<?>)dimensions.invoke(point)).contains(Integer.toString(dimensionId)))continue;
                try{
                    imported.add(new Point((String)name.invoke(point),((Number)x.invoke(point)).intValue(),
                        ((Number)y.invoke(point)).intValue(),((Number)z.invoke(point)).intValue(),Boolean.TRUE.equals(enabled.invoke(point))));
                }catch(IllegalArgumentException invalid){/* Reject unsupported names and heights. */}
            }
            int before=points().size();
            if(!change(mc,book->book.merge(imported)))return "JourneyMap import could not be saved";
            return new StringBuilder("Imported ").append(points().size()-before).append(" JourneyMap 6 points").toString();
        }catch(ReflectiveOperationException|RuntimeException|LinkageError failure){
            LOG.warn("JourneyMap 6 waypoint import unavailable",failure);
            return "JourneyMap 6 import failed; see log";
        }
    }

    boolean change(Minecraft mc, Consumer<LegacyWaypointBook> edit) {
        if (!valid(mc) || unavailable) return false;
        LegacyWaypointBook updated = new LegacyWaypointBook();
        for (Point point : points()) updated.add(point);
        edit.accept(updated);
        if (file != null) {
            try {
                updated.save(file, lock);
            } catch (IOException failure) {
                LOG.warn("Could not save Diorama waypoints", failure);
                return false;
            }
        }
        book = updated;
        return true;
    }
}
