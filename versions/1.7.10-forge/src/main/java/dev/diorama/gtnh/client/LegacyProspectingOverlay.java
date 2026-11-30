package dev.diorama.gtnh.client;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cpw.mods.fml.common.Loader;
import dev.diorama.Projection;

/**
 * Optional read-only integration with VisualProspecting's client cache.
 * Does not inspect server caches, world blocks or send a prospecting request.
 * Instances belong to one open map screen and are discarded on world replacement.
 */
final class LegacyProspectingOverlay {
    private static final Logger LOG = LogManager.getLogger("Diorama");
    private static final String ROOT = "com.sinthoras.visualprospecting.database.";
    private static final int LIMIT = 8192;
    static final int REFERENCE_Y = 65;
    private List<Marker> markers = Collections.emptyList();
    private List<Marker> visibleMarkers = Collections.emptyList();
    private double viewedU=Double.NaN,viewedV,viewedScale,viewedWidth,viewedHeight;
    private long nextRefresh;
    private int lastDimension = Integer.MIN_VALUE, lastMode;
    private boolean unavailable;
    private String query="";
    private boolean hideDepleted,nei;
    private List<Marker> matches=Collections.emptyList();

    void filters(String text,boolean hide,boolean useNei) {
        String normalized=text.trim().toLowerCase(Locale.ROOT);
        if(query.equals(normalized)&&hideDepleted==hide&&nei==useNei)return;
        query=normalized;hideDepleted=hide;
        if(nei!=useNei){nei=useNei;nextRefresh=0;}
        filter();
    }

    private void filter() {
        List<Marker> result=new ArrayList<>();
        String[] terms=query.split("\\s+");
        for(Marker marker:markers) {
            if(hideDepleted&&marker.depleted||nei&&!marker.neiMatch)continue;
            boolean match=true;
            for(String term:terms)if(!marker.search.contains(term)){match=false;break;}
            if(match)result.add(marker);
        }
        matches=result;viewedU=Double.NaN;
    }

    Marker nearest(double x,double z) {
        Marker best=null;double distance=Double.POSITIVE_INFINITY;
        for(Marker marker:matches) {
            double d=Math.hypot(marker.x-x,marker.z-z);
            if(d<distance){distance=d;best=marker;}
        }
        return best;
    }

    static boolean installed() {
        return Loader.isModLoaded("visualprospecting");
    }

    void clear() {
        markers = Collections.emptyList();
        nextRefresh = 0;
        matches=Collections.emptyList();
        visibleMarkers=Collections.emptyList();
        viewedU=Double.NaN;
    }

    String status() {
        return unavailable ? "VisualProspecting API unavailable" : new StringBuilder().append(matches.size()).append("/").append(markers.size()).append(" deposits; reference Y=65").toString();
    }

    List<Marker> visible(MapViewportController view, int dimension, int mode) {
        if (mode == 0 || !installed()) {
            clear();
            return markers;
        }
        long now = System.nanoTime();
        if (dimension != lastDimension || mode != lastMode || now - nextRefresh >= 0) {
            lastDimension = dimension;
            lastMode = mode;
            nextRefresh = now + 2_000_000_000L;
            try {
                markers = snapshot(dimension, mode,nei);
                filter();
                unavailable = false;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                markers = Collections.emptyList();
                filter();
                if (!unavailable) LOG.warn("VisualProspecting client overlay unavailable", error);
                unavailable = true;
                nextRefresh = now + 10_000_000_000L;
            }
        }
        double width=view.screenX(view.centerU())*2,height=view.screenY(view.centerV())*2;
        if(viewedU==view.centerU()&&viewedV==view.centerV()&&viewedScale==view.pixelsPerUnit()
            &&viewedWidth==width&&viewedHeight==height)return visibleMarkers;
        viewedU=view.centerU(); viewedV=view.centerV(); viewedScale=view.pixelsPerUnit();
        viewedWidth=width; viewedHeight=height;
        List<Marker> visible = new ArrayList<>();
        for (Marker marker : matches) {
            double sx=view.screenX(marker.u()), sy=view.screenY(marker.v());
            if(sx<0||sy<0||sx>width||sy>height)continue;
            visible.add(marker);
        }
        if(visible.size()>512) {
            visible.sort(java.util.Comparator.comparingDouble(marker->Math.hypot(marker.u()-view.centerU(),marker.v()-view.centerV())));
            visibleMarkers=new ArrayList<>(visible.subList(0,512));
        } else {
            visibleMarkers=visible;
        }
        return visibleMarkers;
    }

    private static List<Marker> snapshot(int dimension, int mode,boolean nei) throws ReflectiveOperationException {
        ClassLoader loader = LegacyProspectingOverlay.class.getClassLoader();
        Class<?> cacheType = Class.forName(ROOT + "ClientCache", false, loader);
        Object cache = cacheType.getField("instance").get(null);
        List<Marker> found = new ArrayList<>();
        Pattern pattern=null;Object itemFilter=null;
        if(nei){
            Class<?> utils=Class.forName("com.sinthoras.visualprospecting.Utils",false,loader);
            pattern=(Pattern)utils.getMethod("getNEISearchPattern").invoke(null);
            itemFilter=utils.getMethod("getNEISearchItemFilter").invoke(null);
        }
        boolean neiActive=pattern!=null||itemFilter!=null;
        if ((mode & 1) != 0) {
            Class<?> ore = Class.forName(ROOT + "OreVeinPosition", false, loader);
            Class<?> vein = Class.forName(ROOT + "veintypes.VeinType", false, loader);
            Field dim = ore.getField("dimensionId"), type = ore.getField("veinType");
            Object none = vein.getField("NO_VEIN").get(null);
            Method x = ore.getMethod("getBlockX"), z = ore.getMethod("getBlockZ");
            Method depleted = ore.getMethod("isDepleted"), name = vein.getMethod("getVeinName");
            Method materials=vein.getMethod("getOreMaterialNames"),patternMatch=vein.getMethod("matchesPattern",Pattern.class),itemMatch=null;
            Field minY=vein.getField("minBlockY"),maxY=vein.getField("maxBlockY");
            if(itemFilter!=null)for(Method method:vein.getMethods())if(method.getName().equals("matchesItemFilter")
                &&method.getParameterCount()==1&&method.getParameterTypes()[0].isInstance(itemFilter)){itemMatch=method;break;}
            Map<Object,String> names=new IdentityHashMap<>(),contents=new IdentityHashMap<>();
            Map<Object,Boolean> matching=new IdentityHashMap<>();
            Collection<?> records = (Collection<?>) cacheType.getMethod("getAllOreVeins").invoke(cache);
            for (Object record : records) {
                if (found.size() >= LIMIT) break;
                if (dim.getInt(record) != dimension) continue;
                Object kind = type.get(record);
                if (kind == null || kind == none) continue;
                String label=names.get(kind),composition=contents.get(kind);
                if(label==null) {
                    label=String.valueOf(name.invoke(kind));
                    StringBuilder parts=new StringBuilder();
                    for(Object material:(Collection<?>)materials.invoke(kind)){
                        if(parts.length()>0)parts.append(", ");
                        parts.append(material);
                    }
                    composition=parts.toString();
                    names.put(kind,label);contents.put(kind,composition);
                    matching.put(kind,!neiActive||(pattern!=null&&Boolean.TRUE.equals(patternMatch.invoke(kind,pattern)))
                        ||(itemMatch!=null&&Boolean.TRUE.equals(itemMatch.invoke(kind,itemFilter))));
                }
                int px = ((Number)x.invoke(record)).intValue(), pz = ((Number)z.invoke(record)).intValue();
                if (valid(px,pz)) found.add(new Marker(px,pz,label,composition,
                    new StringBuilder("Ore Y range: ").append(minY.getInt(kind)).append("-").append(maxY.getInt(kind)).toString(),
                    Math.max(0,Math.min(255,(minY.getInt(kind)+maxY.getInt(kind))/2)),false,
                    Boolean.TRUE.equals(depleted.invoke(record)),Boolean.TRUE.equals(matching.get(kind))));
            }
        }
        if ((mode & 2) != 0) {
            Class<?> fluid = Class.forName(ROOT + "UndergroundFluidPosition", false, loader);
            Field dim = fluid.getField("dimensionId"), type = fluid.getField("fluid");
            Method x = fluid.getMethod("getBlockX"), z = fluid.getMethod("getBlockZ");
            Method max = fluid.getMethod("getMaxProduction"),min=fluid.getMethod("getMinProduction");
            Collection<?> records = (Collection<?>) cacheType.getMethod("getAllUndergroundFluids").invoke(cache);
            int fluids = 0;
            for (Object record : records) {
                if (fluids >= LIMIT) break;
                if (dim.getInt(record) != dimension) continue;
                Object kind = type.get(record);
                if (kind == null) continue;
                String label = String.valueOf(kind.getClass().getMethod("getName").invoke(kind));
                // VisualProspecting's fluid records refer to the corner of an 8x8 chunk area.
                int px = ((Number)x.invoke(record)).intValue() + 64, pz = ((Number)z.invoke(record)).intValue() + 64;
                if (valid(px,pz)) {
                    int maximum=((Number)max.invoke(record)).intValue();
                    found.add(new Marker(px,pz,label,"",new StringBuilder("Production: ").append(min.invoke(record)).append("-").append(maximum).toString(),
                        REFERENCE_Y,true,maximum<=0,!neiActive||(pattern!=null&&pattern.matcher(label).find())));
                    fluids++;
                }
            }
        }
        return found;
    }

    private static boolean valid(int x,int z) {
        return x >= -29999984 && x < 29999984 && z >= -29999984 && z < 29999984;
    }

    static final class Marker {
        final int x,z,y;
        final String name,composition,details,search;
        final boolean fluid,depleted,neiMatch;

        Marker(int x,int z,String name,String composition,String details,int y,boolean fluid,boolean depleted,boolean neiMatch) {
            this.x=x;this.z=z;this.y=y;this.name=name;this.composition=composition;this.details=details;
            this.search=new StringBuilder(name).append(" ").append(composition).toString().toLowerCase(Locale.ROOT);
            this.fluid=fluid;this.depleted=depleted;this.neiMatch=neiMatch;
        }

        double u() { return Projection.u(x+.5,z+.5); }
        double v() { return Projection.v(x+.5,REFERENCE_Y,z+.5); }
        int color() { return depleted ? 0xFF777777 : fluid ? 0xFF5CB5FF : 0xFFFFBA55; }
    }
}
