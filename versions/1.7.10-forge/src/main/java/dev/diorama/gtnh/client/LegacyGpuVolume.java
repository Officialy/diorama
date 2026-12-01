package dev.diorama.gtnh.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLSync;
import org.lwjgl.opengl.GLContext;
import org.jspecify.annotations.Nullable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import dev.diorama.Projection;
import dev.diorama.data.ChunkSnapshot;
import dev.diorama.gtnh.capture.TerrainPreview;

/** Optional full-resolution voxel raymarch. Approximate lighting; never authoritative disk data. */
final class LegacyGpuVolume {
    private static final Logger LOG = LogManager.getLogger("Diorama");
    private static final int SLOTS=Math.max(1,Math.min(4,Integer.getInteger("diorama.gpuVolumeSlots",3)));
    private static final Semaphore PREPARING=new Semaphore(SLOTS);
    private static volatile boolean failed;
    private static volatile String lastFailure="none";
    private static volatile boolean asyncReadback=Boolean.parseBoolean(System.getProperty("diorama.gpuAsyncReadback","true"));
    static String failureReason(){return lastFailure;}
    private static void readbackFailure(String reason){lastFailure=reason;asyncReadback=false;LOG.warn("GPU voxel: {}; subsequent jobs use synchronous readback",reason);}
    private static int program;
    private static final ArrayBlockingQueue<Runnable> REQUEST=new ArrayBlockingQueue<>(SLOTS);
    private static final AtomicLong COMPLETED = new AtomicLong(), FALLBACKS = new AtomicLong();
    private static final int[] readPbo=new int[SLOTS];
    private static final GLSync[] readFence=new GLSync[SLOTS];
    private static final java.util.Map<Integer,CompletableFuture<int[]>> readFutures=new java.util.HashMap<>();
    private static int activeSlot,inFlight;
    private static long submitted,peakInFlight;
    private static float[] previousPalette,previousShapes;
    private static final int GRID_X=9,GRID_Z=26;
    private static final boolean ATLAS=Boolean.parseBoolean(System.getProperty("diorama.gpuChunkAtlas","true"));
    private static final java.util.LinkedHashMap<ChunkSnapshot,short[]> PACKED=new java.util.LinkedHashMap<>(512,.75f,true);
    private static final java.util.LinkedHashMap<ChunkSnapshot,Integer> PAGES=new java.util.LinkedHashMap<>(512,.75f,true);
    private static int atlasTexture,atlasCapacity,nextPage=1;
    private static long pageHits,pageUploads;
    private static final AtomicLong PREP_NS=new AtomicLong(),PREP_COUNT=new AtomicLong(),SUBMIT_NS=new AtomicLong();
    static void clearChunkPages(){synchronized(PACKED){PACKED.clear();}PAGES.clear();nextPage=1;previousPalette=null;previousShapes=null;}
    private static ByteBuffer pageStaging,mapStaging;

    private static short[] pack(ChunkSnapshot chunk){
        synchronized(PACKED){short[] cached=PACKED.get(chunk);if(cached!=null)return cached;}
        short[] data=new short[65537];
        int nonAir=0;
        for(int s=0;s<16;s++){
            int[] ids=chunk.sectionIds(s);
            if(ids==null||ids.length==1){
                int id=ids==null?chunk.airId():ids[0];
                java.util.Arrays.fill(data,s*4096,(s+1)*4096,(short)(id<0?65535:id));
                if(id!=chunk.airId())nonAir|=1<<s;
            }else for(int i=0;i<4096;i++){
                data[s*4096+i]=(short)(ids[i]<0?65535:ids[i]);
                if(ids[i]!=chunk.airId())nonAir|=1<<s;
            }
        }
        data[65536]=(short)nonAir;
        synchronized(PACKED){
            if(PACKED.size()>=512)PACKED.remove(PACKED.keySet().iterator().next());
            PACKED.put(chunk,data);
        }
        return data;
    }

    private static void bindAtlas(ChunkSnapshot[] chunks,short[][] packed){
        int max=GL11.glGetInteger(GL12.GL_MAX_3D_TEXTURE_SIZE);
        int capacity=Math.min(max,Math.max(256,Math.min(1024,Integer.getInteger("diorama.gpuChunkPages",512))));
        if(capacity<=GRID_X*GRID_Z)throw new IllegalStateException("GPU chunk atlas too small");
        if(atlasTexture==0||!GL11.glIsTexture(atlasTexture)){
            atlasTexture=GL11.glGenTextures();atlasCapacity=0;
        }
        GL11.glBindTexture(GL12.GL_TEXTURE_3D,atlasTexture);
        if(atlasCapacity!=capacity){
            params(GL12.GL_TEXTURE_3D);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D,GL12.GL_TEXTURE_WRAP_R,GL12.GL_CLAMP_TO_EDGE);
            GL12.glTexImage3D(GL12.GL_TEXTURE_3D,0,GL30.GL_R16UI,256,256,capacity,0,
                GL30.GL_RED_INTEGER,GL11.GL_UNSIGNED_SHORT,(ByteBuffer)null);
            atlasCapacity=capacity;nextPage=1;PAGES.clear();ALLOCATIONS.incrementAndGet();
        }
        java.util.Set<ChunkSnapshot> pinned=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for(ChunkSnapshot chunk:chunks)if(chunk!=null)pinned.add(chunk);
        if(pageStaging==null)pageStaging=BufferUtils.createByteBuffer(65536*Short.BYTES).order(ByteOrder.nativeOrder());
        if(mapStaging==null)mapStaging=BufferUtils.createByteBuffer(GRID_X*GRID_Z*2*Short.BYTES).order(ByteOrder.nativeOrder());
        mapStaging.clear();
        ShortBuffer pageTable=mapStaging.asShortBuffer();
        for(int i=0;i<chunks.length;i++){
            ChunkSnapshot chunk=chunks[i];
            int mapIndex=(i/GRID_X)*GRID_X*2+i%GRID_X;
            if(chunk==null){pageTable.put(mapIndex,(short)0);pageTable.put(mapIndex+GRID_X,(short)-1);continue;}
            Integer page=PAGES.get(chunk);
            if(page==null){
                if(nextPage<atlasCapacity)page=nextPage++;
                else{
                    var it=PAGES.entrySet().iterator();
                    while(it.hasNext()){
                        var candidate=it.next();
                        if(!pinned.contains(candidate.getKey())){page=candidate.getValue();it.remove();break;}
                    }
                    if(page==null)throw new IllegalStateException("GPU chunk atlas exhausted");
                }
                pageStaging.clear();pageStaging.asShortBuffer().put(packed[i],0,65536);
                GL12.glTexSubImage3D(GL12.GL_TEXTURE_3D,0,0,0,page,256,256,1,
                    GL30.GL_RED_INTEGER,GL11.GL_UNSIGNED_SHORT,pageStaging);
                PAGES.put(chunk,page);pageUploads++;UPLOAD_BYTES.addAndGet(131072);
            }else pageHits++;
            pageTable.put(mapIndex,page.shortValue());
            pageTable.put(mapIndex+GRID_X,packed[i][65536]);
        }
        GL12.glTexSubImage3D(GL12.GL_TEXTURE_3D,0,0,0,0,GRID_X*2,GRID_Z,1,
            GL30.GL_RED_INTEGER,GL11.GL_UNSIGNED_SHORT,mapStaging);
        UPLOAD_BYTES.addAndGet(GRID_X*GRID_Z*4);
    }
    private static ByteBuffer readStaging;
    private static ByteBuffer voxelStaging;
    private static ByteBuffer floatStaging;
    private static final int[] cachedTextures=new int[5],allocatedHeights=new int[5];
    private static int cachedFbo, allocatedDepth;
    private static final AtomicLong UPLOAD_BYTES=new AtomicLong(), ALLOCATIONS=new AtomicLong();
    private static final String VERTEX = "#version 150\nvoid main(){vec2 p=vec2((gl_VertexID==1)?3.0:-1.0,(gl_VertexID==2)?3.0:-1.0);gl_Position=vec4(p,0,1);}";
    private static final String FRAGMENT = "#version 150\n"
        + "uniform usampler3D voxels; uniform sampler2D palette; uniform sampler2D tints; uniform sampler2D shapes;"
        + "uniform float top; uniform float offset; uniform vec2 pitch; uniform int samples; out vec4 outColor;"
        + "vec4 pal(int id,int plane){return texelFetch(palette,ivec2(id%256,id/256+plane*128),0);}"
        + "uniform int depthLighting;uniform int atlasMode;uniform vec2 chunkOffset;"
        + "vec3 linearize(vec3 c){return mix(c/12.92,pow((c+0.055)/1.055,vec3(2.4)),step(vec3(0.04045),c));}"
        + "vec3 encode(vec3 c){c=clamp(c,0.0,1.0);return mix(c*12.92,1.055*pow(c,vec3(1.0/2.4))-0.055,step(vec3(0.0031308),c));}"
        + "vec3 grade(vec3 c){float l=dot(c,vec3(0.2126,0.7152,0.0722));return encode((vec3(l)+(c-vec3(l))*1.35)*1.16);}"
        + "uint voxelAt(ivec3 c){if(atlasMode==0)return texelFetch(voxels,c,0).r;"
        + "ivec2 q=c.xy+ivec2(chunkOffset);ivec2 g=q/16;"
        + "uint page=texelFetch(voxels,ivec3(g,0),0).r;if(page==0u)return 65535u;"
        + "ivec2 local=q%16;return texelFetch(voxels,ivec3(local.y*16+local.x,c.z,int(page)),0).r;}"
        + "bool emptySection(ivec3 c){if(atlasMode==0)return false;ivec2 g=(c.xy+ivec2(chunkOffset))/16;"
        + "uint page=texelFetch(voxels,ivec3(g,0),0).r;if(page==0u)return false;"
        + "uint mask=texelFetch(voxels,ivec3(g+ivec2(9,0),0),0).r;return (mask&(1u<<uint(c.z/16)))==0u;}"
        + "bool opaqueAt(vec3 p,ivec3 origin){ivec3 c=ivec3(floor(p));"
        + "if(all(equal(c,origin)))return false;"
        + "if(c.x<0||c.x>=128||c.y<0||c.y>=400||c.z<0||c.z>=int(top))return false;"
        + "int id=int(voxelAt(c));if(id<=0||id>=32768)return false;"
        + "return int(pal(id,1).a+0.5)==1&&pal(id,5).r<0.5;}"
        + "float sunlight(vec3 p,ivec3 cell){vec3 d=vec3(-0.692,0.377,0.616);"
        + "for(int i=1;i<=24;i++){if(opaqueAt(p+d*float(i),cell))return 0.0;}return 1.0;}"
        + "float skylight(vec3 p,ivec3 cell){float blocked=0.0;"
        + "for(int i=1;i<=8;i++){if(opaqueAt(p+vec3(0,0,float(i)*2.0),cell)){blocked=1.0;break;}}"
        + "return 1.0-0.55*blocked;}"
        + "vec4 ray(vec2 screen){float x=screen.x*0.25;float v=screen.y*0.25;"
        + "float y=top-0.0002;float k=pitch.y/pitch.x;float z=offset+(v+y*pitch.y)/pitch.x;"
        + "float trans=1.0;vec3 sum=vec3(0);bool topFace=true;"
        + "for(int step=0;step<800;step++){ivec3 c=ivec3(floor(x),floor(z),floor(y));"
        + "if(c.x<0||c.x>=128||c.y<0||c.y>=400||c.z<0||c.z>=int(top))break;"
        + "if(emptySection(c)){float dy=max(mod(y,16.0),0.0001);"
        + "float dz=max(mod(z+chunkOffset.y,16.0)/k,0.0001);float jump=min(dy,dz)+0.0001;"
        + "topFace=dy<=dz;y-=jump;z-=jump*k;continue;}"
        + "int id=int(voxelAt(c));if(id==65535)return vec4(0);"
        + "vec3 local=vec3(fract(x),fract(y),fract(z));"
        + "float ty=max(local.y,0.0001);float tz=max(local.z/k,0.0001);float exit=min(ty,tz);"
        + "if(id>0&&id<32768){vec4 material=pal(id,1);int kind=int(material.a+0.5);"
        + "vec4 extra=pal(id,5);int shape=int(extra.r+0.5);"
        + "bool hit=shape==0;bool face=topFace;float best=1e9;"
        + "if(shape>0){int count=int(texelFetch(shapes,ivec2(0,shape),0).a+0.5);"
        + "for(int i=0;i<16;i++){if(i>=count)break;"
        + "vec3 lo=texelFetch(shapes,ivec2(i*2,shape),0).rgb;"
        + "vec3 hi=texelFetch(shapes,ivec2(i*2+1,shape),0).rgb;"
        + "if(local.x<lo.x||local.x>hi.x)continue;"
        + "float ny=local.y-hi.y,nz=(local.z-hi.z)/k;"
        + "float enter=max(0.0,max(ny,nz));float leave=min(exit,min(local.y-lo.y,(local.z-lo.z)/k));"
        + "if(enter<=leave&&enter<best){hit=true;best=enter;face=ny>=nz;}}}"
        + "if(hit&&kind>0){vec4 plain=pal(id,face?0:2);vec3 tintColor=pal(id,4).rgb;"
        + "int tintId=int(pal(id,3).a+0.5);"
        + "if(pal(id,4).a<0.5&&tintId>0&&tintId<=4)"
        + "tintColor=texelFetch(tints,ivec2(c.x*4+tintId-1,c.y),0).rgb;"
        + "vec3 tintBase=pal(id,face?1:3).rgb;"
        + "vec3 col=mix(linearize(plain.rgb),linearize(tintBase)*linearize(tintColor),plain.a);"
        + "float entry=shape>0?best:0.0;"
        + "vec3 p=vec3(x,z-entry*k,y-entry)+(face?vec3(0,0,0.015):vec3(0,0.015,0));"
        + "float sun=1.0,sky=1.0;if(depthLighting!=0){sun=sunlight(p,c);sky=skylight(p,c);}"
        + "vec3 lit=vec3(0.74,0.86,1.18)*0.34*(1.0-0.85*(1.0-(0.15+0.85*sky)))+vec3(1.14,1.0,0.8)*0.62*sun*(face?1.0:0.613);"
        + "lit*=1.0+0.22*clamp((p.z-64.0)/64.0,-1.0,1.0);"
        + "lit=max(lit,vec3(extra.g>0.0?0.35+extra.g/15.0*0.85:0.0));"
        + "col*=lit*(face?1.0:0.82);"
        + "float opacity=kind==2?0.42:kind==4?0.22:kind==5?0.50:1.0;"
        + "sum+=col*opacity*trans;trans*=1.0-opacity;"
        + "if(trans<0.015)return vec4(grade(sum/max(1.0-trans,0.001)),1.0-trans);}}"
        + "topFace=ty<=tz;y-=exit+0.0001;z-=(exit+0.0001)*k;}"
        + "float a=1.0-trans;return vec4(grade(sum/max(a,0.001)),a);}"
        + "void main(){vec2 p=gl_FragCoord.xy;if(samples==1){outColor=ray(p);return;}"
        + "vec4 a=ray(p+vec2(-0.25,-0.25)),b=ray(p+vec2(0.25,-0.25));"
        + "vec4 c=ray(p+vec2(-0.25,0.25)),d=ray(p+vec2(0.25,0.25));"
        + "float coverage=a.a+b.a+c.a+d.a;outColor=vec4((a.rgb*a.a+b.rgb*b.a+c.rgb*c.a+d.rgb*d.a)"
        + "/max(coverage,0.001),coverage*0.25);}";

    private LegacyGpuVolume() {}

    static int @Nullable [] refine(TerrainPreview.Work work) {
        return refine(work, ClientMinimap.options().gpuRefine, ClientMinimap.options().gpuFour);
    }

    static int @Nullable [] refine(TerrainPreview.Work work, boolean enabled, boolean four) {
        if(!enabled)return null;
        if(!LegacyGpuBaker.backendAvailable()||failed){if(!failed)lastFailure=LegacyGpuBaker.backendStatus();return null;}
        if(work.key().isCave()){lastFailure="cave tile unsupported";return null;}
        if(!PREPARING.tryAcquire()){lastFailure="voxel slots busy";return null;}
        try {
            if(work.topY()<=0||work.topY()>256){lastFailure="empty or invalid height";return null;}
            long prep=System.nanoTime();
            int x0=(int)work.key().minU(),z0=(int)Math.floor(work.key().minV()/Projection.sin());
            ChunkSnapshot[] chunks=ATLAS?new ChunkSnapshot[GRID_X*GRID_Z]:null;
            short[][] packed=ATLAS?new short[GRID_X*GRID_Z][]:null;
            if(ATLAS)for(int z=0;z<GRID_Z;z++)for(int x=0;x<GRID_X;x++){
                int i=z*GRID_X+x;
                ChunkSnapshot chunk=work.chunk((x0>>4)+x,(z0>>4)+z);
                chunks[i]=chunk;if(chunk!=null)packed[i]=pack(chunk);
            }
            short[] voxels=ATLAS?null:work.gpuVoxels();
            float[] palette = work.gpuPalette(), tints = work.gpuTints(), shapes = work.gpuShapes();
            PREP_NS.addAndGet(System.nanoTime()-prep);PREP_COUNT.incrementAndGet();
            int top = work.topY();
            double origin = work.key().minV()/Projection.sin();
            float offset = (float)(origin-Math.floor(origin));
            CompletableFuture<int[]> future = new CompletableFuture<>();
            Runnable request = () -> {
                if (future.isDone()) return;
                if(!work.stillCurrent()){lastFailure="stale work";future.complete(null);return;}
                try {
                    int[] pixels = bake(voxels,chunks,packed,x0&15,z0&15,palette,tints,shapes,top,offset,future,four);
                    if (pixels != null || !readFutures.containsValue(future)) future.complete(pixels);
                } catch (RuntimeException | LinkageError error) {
                    lastFailure=error.getClass().getSimpleName()+": "+error.getMessage();LOG.warn("GPU voxel request failed",error);
                    future.complete(null);
                }
            };
            if (!REQUEST.offer(request)) {
                lastFailure="voxel queue full";
                FALLBACKS.incrementAndGet();
                return null;
            }
            try {
                int[] pixels = future.get(5000,TimeUnit.MILLISECONDS);
                if (pixels != null) COMPLETED.incrementAndGet(); else FALLBACKS.incrementAndGet();
                return pixels;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                FALLBACKS.incrementAndGet();
                return null;
            } catch (Exception unavailable) {
                lastFailure=unavailable.getClass().getSimpleName()+": "+unavailable.getMessage();
                FALLBACKS.incrementAndGet();
                return null;
            } finally {
                REQUEST.remove(request);
                if (!future.isDone()) future.cancel(false);
            }
        } catch (RuntimeException | LinkageError unsupported) {
            lastFailure=unsupported.getClass().getSimpleName()+": "+unsupported.getMessage();LOG.warn("GPU voxel preparation failed",unsupported);
            FALLBACKS.incrementAndGet();
            return null;
        } finally { PREPARING.release(); }
    }

    static String stats() {
        return new StringBuilder(ClientMinimap.options().gpuRefine ? "enabled" : "off").append(", completed=").append(COMPLETED.get())
            .append(", fallback=").append(FALLBACKS.get()).append(", disabled=").append(failed)
            .append(", uploaded MiB=").append(UPLOAD_BYTES.get()/(1024*1024)).append(", GL allocations=").append(ALLOCATIONS.get())
            .append(", atlas pages=").append(PAGES.size()).append(", page hits=").append(pageHits)
            .append(", page uploads=").append(pageUploads).append(", submitted=").append(submitted).append(", readback=").append(asyncReadback?"PBO":"sync").append(", last failure=").append(lastFailure)
            .append(", queued=").append(REQUEST.size()).append(", peak in-flight=").append(peakInFlight)
            .append(", prep us/job=").append(PREP_NS.get()/Math.max(1,PREP_COUNT.get())/1000)
            .append(", submit us/job=").append(SUBMIT_NS.get()/Math.max(1,submitted)/1000).toString();
    }

    /** Poll independent readbacks; submit into each available slot without blocking the GL thread. */
    static void frame(boolean maySubmit){
        for(int slot=0;slot<SLOTS;slot++){
            if(readFence[slot]==null)continue;
            try{poll(slot);}catch(RuntimeException|LinkageError failure){
                CompletableFuture<int[]> future=readFutures.remove(slot);if(future!=null)future.complete(null);
                readbackFailure(failure.getClass().getSimpleName()+": "+failure.getMessage());
                try{clearReadback(slot);}catch(RuntimeException|LinkageError ignored){readFence[slot]=null;}
            }
        }
        if(!maySubmit||failed)return;
        long started=System.nanoTime();
        for(int slot=0;slot<SLOTS;slot++){
            if(readFence[slot]!=null)continue;
            Runnable request=REQUEST.poll();if(request==null)break;
            activeSlot=slot;long submit=System.nanoTime();request.run();SUBMIT_NS.addAndGet(System.nanoTime()-submit);
            if(System.nanoTime()-started>4_000_000L&&!RenderBenchmark.active())break;
        }
        if(inFlight>0)GL11.glFlush();
    }

    private static void poll(int slot){
        GLSync fence=readFence[slot];
        int status=GL32.glClientWaitSync(fence,0,0L);
        if(status==GL32.GL_TIMEOUT_EXPIRED)return;
        CompletableFuture<int[]> future=readFutures.remove(slot);
        int previous=GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
        try{
            if(future==null||future.isDone())return;
            if(status==GL32.GL_WAIT_FAILED){readbackFailure("voxel fence wait failed");future.complete(null);return;}
            int bytes=Projection.TILE_PIXELS*Projection.TILE_PIXELS*4;
            if(readStaging==null)readStaging=BufferUtils.createByteBuffer(bytes);
            readStaging.clear();
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,readPbo[slot]);
            GL15.glGetBufferSubData(GL21.GL_PIXEL_PACK_BUFFER,0L,readStaging);
            future.complete(decode(readStaging));
        }catch(RuntimeException|LinkageError failure){
            if(future!=null)future.complete(null);readbackFailure(failure.getClass().getSimpleName()+": "+failure.getMessage());
        }finally{GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,previous);clearReadback(slot);}
    }

    private static void clearReadback(int slot){
        if(readFence[slot]!=null){GL32.glDeleteSync(readFence[slot]);readFence[slot]=null;inFlight--;}
        readFutures.remove(slot);
    }

    private static int[] decode(ByteBuffer data) {
        int[] pixels = new int[Projection.TILE_PIXELS * Projection.TILE_PIXELS];
        for (int i=0;i<pixels.length;i++) pixels[i]=(data.get(i*4)&255)|((data.get(i*4+1)&255)<<8)
            |((data.get(i*4+2)&255)<<16)|((data.get(i*4+3)&255)<<24);
        return pixels;
    }

    private static int @Nullable [] bake(short[] voxels,ChunkSnapshot[] chunks,short[][] packed,int ox,int oz,
        float[] palette,float[] tints,float[] shapes,int top,float offset,
        CompletableFuture<int[]> future, boolean four) {
        if(!GLContext.getCapabilities().OpenGL32||GL11.glGetInteger(GL12.GL_MAX_3D_TEXTURE_SIZE)<400
            ||GL11.glGetInteger(GL11.GL_MAX_TEXTURE_SIZE)<Math.max(768,shapes.length/128)){lastFailure="GL texture limits";return null;}
        int oldPack=GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING),oldUnpack=GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int draw=GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING),read=GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int active=GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        int[] old2d=new int[4], old3d=new int[4], textures=cachedTextures;
        for(int i=0;i<4;i++){GL13.glActiveTexture(GL13.GL_TEXTURE0+i);old2d[i]=GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            old3d[i]=GL11.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);}
        GL13.glActiveTexture(active);
        int fbo=0;
        int[] state=LegacyGpuBaker.saveDrawState();
        try {
            if(program==0||!GL20.glIsProgram(program))program=LegacyGpuBaker.shaderProgram(VERTEX,FRAGMENT);
            LegacyGpuBaker.prepareDrawState();
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,0);GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER,0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT,2);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH,0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS,0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS,0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SWAP_BYTES,0);
            GL11.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT,0);
            GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES,0);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            if(chunks!=null)bindAtlas(chunks,packed);
            else{
            if(textures[0]==0||!GL11.glIsTexture(textures[0])){textures[0]=GL11.glGenTextures();allocatedDepth=0;}
            GL11.glBindTexture(GL12.GL_TEXTURE_3D,textures[0]);
            params(GL12.GL_TEXTURE_3D);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D,GL12.GL_TEXTURE_WRAP_R,GL12.GL_CLAMP_TO_EDGE);
            if(voxelStaging==null||voxelStaging.capacity()<voxels.length*Short.BYTES)
                voxelStaging=BufferUtils.createByteBuffer(voxels.length*Short.BYTES).order(ByteOrder.nativeOrder());
            voxelStaging.clear();voxelStaging.limit(voxels.length*Short.BYTES);voxelStaging.asShortBuffer().put(voxels);
            int capacity=((top+31)/32)*32;
            if(allocatedDepth<capacity){
                GL12.glTexImage3D(GL12.GL_TEXTURE_3D,0,GL30.GL_R16UI,128,400,capacity,0,
                    GL30.GL_RED_INTEGER,GL11.GL_UNSIGNED_SHORT,(ByteBuffer)null);
                allocatedDepth=capacity;ALLOCATIONS.incrementAndGet();
            }
            GL12.glTexSubImage3D(GL12.GL_TEXTURE_3D,0,0,0,0,128,400,top,
                GL30.GL_RED_INTEGER,GL11.GL_UNSIGNED_SHORT,voxelStaging);
            UPLOAD_BYTES.addAndGet((long)voxels.length*2);
            }
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT,4);
            if(!java.util.Arrays.equals(previousPalette,palette)||textures[1]==0||!GL11.glIsTexture(textures[1])){
                floatTexture(textures,1,palette,256,768);previousPalette=palette;
            }
            floatTexture(textures,2,tints,512,400);
            if(!java.util.Arrays.equals(previousShapes,shapes)||textures[3]==0||!GL11.glIsTexture(textures[3])){
                floatTexture(textures,3,shapes,32,shapes.length/128);previousShapes=shapes;
            }
            int edge=Projection.TILE_PIXELS;
            if(textures[4]==0||!GL11.glIsTexture(textures[4])){
                textures[4]=GL11.glGenTextures();allocatedHeights[4]=0;
            }
            GL11.glBindTexture(GL11.GL_TEXTURE_2D,textures[4]);
            params(GL11.GL_TEXTURE_2D);
            if(allocatedHeights[4]!=edge){
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D,0,GL11.GL_RGBA8,edge,edge,0,GL11.GL_RGBA,GL11.GL_UNSIGNED_BYTE,(ByteBuffer)null);
                allocatedHeights[4]=edge;ALLOCATIONS.incrementAndGet();
            }
            if(cachedFbo==0||!GL30.glIsFramebuffer(cachedFbo))cachedFbo=GL30.glGenFramebuffers();
            fbo=cachedFbo;GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER,fbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER,GL30.GL_COLOR_ATTACHMENT0,GL11.GL_TEXTURE_2D,textures[4],0);
            if(GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER)!=GL30.GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException("GPU voxel framebuffer incomplete");
            GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
            GL11.glViewport(0,0,edge,edge);GL11.glDisable(GL11.GL_DEPTH_TEST);GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glColorMask(true,true,true,true);GL11.glDisable(GL30.GL_FRAMEBUFFER_SRGB);
            for(int i=1;i<4;i++){GL13.glActiveTexture(GL13.GL_TEXTURE0+i);GL11.glBindTexture(GL11.GL_TEXTURE_2D,textures[i]);}
            GL20.glUseProgram(program);
            for(int i=0;i<4;i++)GL20.glUniform1i(GL20.glGetUniformLocation(program,new String[]{"voxels","palette","tints","shapes"}[i]),i);
            GL20.glUniform1i(GL20.glGetUniformLocation(program,"atlasMode"),chunks==null?0:1);
            GL20.glUniform2f(GL20.glGetUniformLocation(program,"chunkOffset"),ox,oz);
            GL20.glUniform1f(GL20.glGetUniformLocation(program,"top"),top);
            GL20.glUniform1f(GL20.glGetUniformLocation(program,"offset"),offset);
            GL20.glUniform2f(GL20.glGetUniformLocation(program,"pitch"),(float)Projection.sin(),(float)Projection.cos());
            GL20.glUniform1i(GL20.glGetUniformLocation(program,"samples"),four?4:1);
            GL20.glUniform1i(GL20.glGetUniformLocation(program,"depthLighting"),Boolean.parseBoolean(System.getProperty("diorama.gpuDepthLighting","true"))?1:0);
            LegacyGpuBaker.drawTriangle();
            GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT,4);GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH,0);
            GL11.glPixelStorei(GL11.GL_PACK_SKIP_ROWS,0);GL11.glPixelStorei(GL11.GL_PACK_SKIP_PIXELS,0);
            int slot=activeSlot;
            if(!asyncReadback){
                if(readStaging==null)readStaging=BufferUtils.createByteBuffer(edge*edge*4);
                readStaging.clear();GL11.glReadPixels(0,0,edge,edge,GL11.GL_RGBA,GL11.GL_UNSIGNED_BYTE,readStaging);
                return decode(readStaging);
            }
            try{
                if(readPbo[slot]==0){
                    readPbo[slot]=GL15.glGenBuffers();
                    GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,readPbo[slot]);
                    GL15.glBufferData(GL21.GL_PIXEL_PACK_BUFFER,(long)edge*edge*4,GL15.GL_STREAM_READ);
                }else GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,readPbo[slot]);
                GL11.glReadPixels(0,0,edge,edge,GL11.GL_RGBA,GL11.GL_UNSIGNED_BYTE,0L);
                GLSync fence=GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE,0);
                if(fence==null)throw new IllegalStateException("voxel fence allocation failed");
                readFence[slot]=fence;readFutures.put(slot,future);inFlight++;submitted++;
                peakInFlight=Math.max(peakInFlight,inFlight);
                return null;
            }catch(RuntimeException|LinkageError failure){
                readbackFailure(failure.getClass().getSimpleName()+": "+failure.getMessage());
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,0);
                if(readStaging==null)readStaging=BufferUtils.createByteBuffer(edge*edge*4);
                readStaging.clear();GL11.glReadPixels(0,0,edge,edge,GL11.GL_RGBA,GL11.GL_UNSIGNED_BYTE,readStaging);
                return decode(readStaging);
            }finally{GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,0);}
        } catch(RuntimeException|LinkageError failure){
            failed=true;lastFailure=failure.getClass().getSimpleName()+": "+failure.getMessage();LOG.warn("GPU voxel refinement disabled; falling back to CPU",failure);return null;
        } finally {
            GL20.glUseProgram(0);GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER,draw);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER,read);
            if(failed){if(cachedFbo!=0)GL30.glDeleteFramebuffers(cachedFbo);cachedFbo=0;
                for(int i=0;i<textures.length;i++){if(textures[i]!=0)GL11.glDeleteTextures(textures[i]);textures[i]=0;allocatedHeights[i]=0;}
                allocatedDepth=0;
                if(atlasTexture!=0)GL11.glDeleteTextures(atlasTexture);atlasTexture=0;atlasCapacity=0;PAGES.clear();}
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,oldPack);GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER,oldUnpack);
            LegacyGpuBaker.restoreDrawState(state);
            for(int i=0;i<4;i++){GL13.glActiveTexture(GL13.GL_TEXTURE0+i);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D,old2d[i]);GL11.glBindTexture(GL12.GL_TEXTURE_3D,old3d[i]);}
            GL13.glActiveTexture(active);
        }
    }

    private static void floatTexture(int[] textures,int unit,float[] data,int width,int height){
        GL13.glActiveTexture(GL13.GL_TEXTURE0+unit);
        if(textures[unit]==0||!GL11.glIsTexture(textures[unit])){textures[unit]=GL11.glGenTextures();allocatedHeights[unit]=0;}
        GL11.glBindTexture(GL11.GL_TEXTURE_2D,textures[unit]);params(GL11.GL_TEXTURE_2D);
        if(floatStaging==null||floatStaging.capacity()<data.length*Float.BYTES)
            floatStaging=BufferUtils.createByteBuffer(data.length*Float.BYTES).order(ByteOrder.nativeOrder());
        floatStaging.clear();floatStaging.limit(data.length*Float.BYTES);floatStaging.asFloatBuffer().put(data);
        if(allocatedHeights[unit]!=height){
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D,0,GL30.GL_RGBA32F,width,height,0,GL11.GL_RGBA,GL11.GL_FLOAT,(ByteBuffer)null);
            allocatedHeights[unit]=height;ALLOCATIONS.incrementAndGet();
        }
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D,0,0,0,width,height,GL11.GL_RGBA,GL11.GL_FLOAT,floatStaging);
        UPLOAD_BYTES.addAndGet((long)data.length*4);
    }

    private static void params(int target){
        GL11.glTexParameteri(target,GL11.GL_TEXTURE_MIN_FILTER,GL11.GL_NEAREST);
        GL11.glTexParameteri(target,GL11.GL_TEXTURE_MAG_FILTER,GL11.GL_NEAREST);
        GL11.glTexParameteri(target,GL11.GL_TEXTURE_WRAP_S,GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(target,GL11.GL_TEXTURE_WRAP_T,GL12.GL_CLAMP_TO_EDGE);
    }
}
