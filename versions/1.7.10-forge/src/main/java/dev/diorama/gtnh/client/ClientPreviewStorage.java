package dev.diorama.gtnh.client;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.server.integrated.IntegratedServer;

import org.jspecify.annotations.Nullable;

import dev.diorama.gtnh.capture.PreviewTileStore;
import dev.diorama.gtnh.capture.RemoteWorldIdentity;

/** Resolves an integrated save without opening its world data or keeping a server reference on the worker. */
final class ClientPreviewStorage {

    private static @Nullable Object remoteConnection;
    private static @Nullable String remoteEndpoint, remoteLabel;
    private static boolean autoWorld;
    private static long generation,nextIdentityPoll;

    static long generation(){return generation;}

    /** Read-only optional bridge to the public JourneyMap 6 API supplied by GTNH Navigator. */
    static @Nullable Object journeyMapApi() throws ReflectiveOperationException {
        if(!cpw.mods.fml.common.Loader.isModLoaded("journeymap")||!cpw.mods.fml.common.Loader.isModLoaded("navigator"))return null;
        Class<?> plugin=Class.forName("com.gtnewhorizons.navigator.internal.journeymap.v6.JourneyMapV6Plugin",false,ClientPreviewStorage.class.getClassLoader());
        return plugin.getMethod("getApi").invoke(null);
    }

    static Class<?> journeyMapApiType() throws ClassNotFoundException {
        return Class.forName("journeymap.api.v2.client.IClientAPI",false,ClientPreviewStorage.class.getClassLoader());
    }

    private static @Nullable String detectedWorld() {
        try {
            Object api=journeyMapApi();if(api==null)return null;
            Object value=journeyMapApiType().getMethod("getWorldId").invoke(api);
            if(!(value instanceof String id)||id.trim().isEmpty()||id.length()>4096)return null;
            return new StringBuilder("jm6-").append(java.util.UUID.nameUUIDFromBytes(id.getBytes(java.nio.charset.StandardCharsets.UTF_8))).toString();
        }catch(ReflectiveOperationException|RuntimeException|LinkageError unavailable){return null;}
    }

    private ClientPreviewStorage() {}

    static @Nullable PreviewTileStore forWorld(Minecraft minecraft, WorldClient world) {
        ClientMapDimension dimension = ClientMapDimension.of(world);
        if (dimension == null) return null;
        Path save = savePath(minecraft, world);
        if (save == null) return null;
        try {
            return PreviewTileStore.forSave(save, dimension.suffix());
        } catch (IOException invalid) {
            return null;
        }
    }

    static @Nullable Path savePath(Minecraft minecraft, WorldClient world) {
        if (ClientMapDimension.of(world) == null || minecraft.theWorld != world) return null;
        if (minecraft.isIntegratedServerRunning()) return integratedSavePath(minecraft, world);
        ServerData server = minecraft.func_147104_D();
        if (server == null) return null;
        try {
            observeRemote(minecraft);
            Object connection=minecraft.getNetHandler();
            if(connection==null)return null;
            return RemoteWorldIdentity.open(minecraft.mcDataDir.toPath(),server.serverIP,remoteEndpoint,remoteLabel);
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }

    static void observeRemote(Minecraft mc) {
        if(mc.theWorld==null||mc.isIntegratedServerRunning()||mc.getNetHandler()==null)return;
        ServerData server=mc.func_147104_D();
        if(server==null||server.serverIP==null)return;
        Object connection=mc.getNetHandler();
        if(connection!=remoteConnection||!server.serverIP.equals(remoteEndpoint)){
            remoteConnection=connection;remoteEndpoint=server.serverIP;remoteLabel=null;autoWorld=false;
            generation++;nextIdentityPoll=0;
            try{
                String configured=System.getProperty("diorama.remoteServer"),label=System.getProperty("diorama.remoteWorld");
                String selected=server.serverIP.equals(configured)&&label!=null?label:
                    RemoteWorldIdentity.profile(mc.mcDataDir.toPath(),server.serverIP);
                autoWorld="@jm6-auto".equals(selected);
                if(!autoWorld)remoteLabel=selected;
            }catch(IOException|RuntimeException invalid){remoteLabel=null;}
        }
        if(autoWorld&&System.nanoTime()-nextIdentityPoll>=0){
            nextIdentityPoll=System.nanoTime()+1_000_000_000L;
            String detected=detectedWorld();
            if(!java.util.Objects.equals(remoteLabel,detected)){
                remoteLabel=detected;generation++;
            }
        }
    }

    static void clearDisconnected(Minecraft mc) {
        if(mc.theWorld==null&&mc.getNetHandler()==null) {
            remoteConnection=null;
            remoteEndpoint=null;
            remoteLabel=null;autoWorld=false;nextIdentityPoll=0;
        }
    }

    static String remoteProfile(Minecraft mc,@Nullable String label,boolean change) {
        ServerData server=mc.func_147104_D();
        if(mc.theWorld==null||mc.isIntegratedServerRunning()||server==null)return "Remote server required";
        try {
            Path game=mc.mcDataDir.toPath();
            if(change) {
                RemoteWorldIdentity.setProfile(game,server.serverIP,"auto".equals(label)?"@jm6-auto":label);
                String override=System.getProperty("diorama.remoteServer");
                if(server.serverIP.equals(override)&&System.getProperty("diorama.remoteWorld")!=null)
                    return "Profile saved; remove the remote JVM override before reconnecting";
                return "auto".equals(label)?"JourneyMap 6 auto identity enabled for next reconnect (requires Navigator)":label==null?"Remote map persistence disabled for next reconnect":
                    "Remote profile saved. Reconnect to activate; use a unique label for each proxy world.";
            }
            String stored=RemoteWorldIdentity.profile(game,server.serverIP);
            return new StringBuilder("Active label: ").append(remoteLabel==null?"session only":remoteLabel)
                .append("; saved for reconnect: ").append(stored==null?"session only":"@jm6-auto".equals(stored)?"JourneyMap 6 auto":stored)
                .append("; /dioramaterrain world-label <label|auto|off>").toString();
        } catch(IOException|RuntimeException failure) {
            return "Could not read/save remote profile; use a nonempty label of at most 128 characters";
        }
    }

    private static @Nullable Path integratedSavePath(Minecraft minecraft, WorldClient world) {
        if (minecraft.theWorld != world || !minecraft.isIntegratedServerRunning()) return null;
        IntegratedServer server = minecraft.getIntegratedServer();
        if (server == null) return null;
        String folder = server.getFolderName();
        if (folder == null || folder.isEmpty()) return null;
        try {
            Path name = Paths.get(folder);
            if (name.getRoot() != null || name.getNameCount() != 1
                || !name.toString()
                    .equals(folder)
                || folder.equals(".")
                || folder.equals("..")
                || folder.indexOf('/') >= 0
                || folder.indexOf('\\') >= 0) return null;
            // A deleted/recreated save does not inherit a cache from a global name-based directory.
            return minecraft.mcDataDir.toPath()
                .resolve("saves")
                .resolve(name);
        } catch (InvalidPathException invalid) {
            return null;
        }
    }
}
