package dev.diorama.gtnh.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLSync;
import java.util.concurrent.atomic.AtomicLong;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;
import org.jspecify.annotations.Nullable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import dev.diorama.Projection;
import dev.diorama.gtnh.capture.TerrainPreview;

/**
 * Experimental LWJGL2 heightfield raymarch. Workers prepare detached data; GL is used only
 * during the render tick. Results are provisional; the canonical CPU pass remains authoritative.
 */
final class LegacyGpuBaker {

    private static final Logger LOG = LogManager.getLogger("Diorama");
    private static final int BATCH=Math.max(1,Math.min(8,Integer.getInteger("diorama.gpuBatch",4)));
    private static final ArrayBlockingQueue<Runnable> PENDING=new ArrayBlockingQueue<>(8);
    private static final Semaphore PREVIEW_SLOTS=new Semaphore(8);
    private static final int[] previewPbo=new int[8];
    private static final GLSync[] previewFence=new GLSync[8];
    private static final java.util.Map<Integer,CompletableFuture<int[]>> previewReads=new java.util.HashMap<>();
    private static int previewInput,previewOutput,previewFbo;
    private static long previewBatches,previewSubmitted,previewPeak;
    private static final AtomicLong PREP_NS=new AtomicLong(),PREP_COUNT=new AtomicLong(),SUBMIT_NS=new AtomicLong();
    private static int previewInFlight;
    private static volatile String lastFailure="none";
    private static volatile boolean asyncReadback=Boolean.parseBoolean(System.getProperty("diorama.gpuAsyncReadback","true"));
    static String failureReason(){return lastFailure;}
    private static void readbackFailure(String reason){lastFailure=reason;asyncReadback=false;LOG.warn("GPU preview: {}; subsequent jobs use synchronous readback",reason);}
    static int batchSize(){return BATCH;}
    private static final AtomicLong COMPLETED = new AtomicLong(), FALLBACKS = new AtomicLong();
    private static final int SIZE = 128;
    private static int program;
    private static ByteBuffer columnStaging;
    private static ByteBuffer pixelStaging;
    private static volatile boolean failed;
    private static volatile boolean backendAllowed=true;
    private static volatile String backendStatus="not checked";
    private static long nextBackendCheck;
    private static java.lang.reflect.Method shaderPackCheck;
    private static boolean shaderPackLookup;
    private static java.lang.reflect.Method foreignBegin,foreignEnd;
    private static boolean foreignLookup;
    private static boolean coreProfile;
    private static int triangleVao;
    private static final java.util.LinkedHashMap<Integer,Integer> RESIDENT=new java.util.LinkedHashMap<>(64,.75f,true);
    private static final java.util.ArrayDeque<Integer> RETIRED=new java.util.ArrayDeque<>();
    private static int nextTicket;
    private static long residentCompleted;

    static int residentTexture(int ticket){Integer id=RESIDENT.get(ticket);return id==null?-1:id;}
    static void releaseResident(int ticket){Integer id=RESIDENT.remove(ticket);if(id!=null)RETIRED.add(id);}
    static void clearResident(){RETIRED.addAll(RESIDENT.values());RESIDENT.clear();}
    private static int publishResident(int id){
        while(RESIDENT.size()>=64)releaseResident(RESIDENT.keySet().iterator().next());
        if(nextTicket==Integer.MAX_VALUE){clearResident();nextTicket=0;}
        RESIDENT.put(++nextTicket,id);residentCompleted++;return nextTicket;
    }
    static boolean legacyFogAvailable(){return backendAllowed&&!coreProfile;}
    static boolean beginForeign() throws ReflectiveOperationException {
        if(foreignBegin==null)return false;foreignBegin.invoke(null);return true;
    }
    static void endForeign(boolean entered) throws ReflectiveOperationException {if(entered)foreignEnd.invoke(null);}
    private static long previousFrame;
    private static int slowFrames,frameSequence;
    private static double frameEma=12;
    private static int workerCap=12;
    private static long lastAdjustment;

    static int adaptiveStride(int requested,boolean backlog){
        if(!Boolean.parseBoolean(System.getProperty("diorama.adaptiveStride","true")))return requested;
        double target=Math.max(12,Integer.getInteger("diorama.targetFrameMs",20));
        if(frameEma>target*1.1)return 4;
        if(backlog&&frameEma<target*.7&&Boolean.parseBoolean(System.getProperty("diorama.fastFirstCoverage","true")))return 8;
        return requested;
    }

    static int adaptiveCaptureMs(int requested){
        double target=Math.max(12,Integer.getInteger("diorama.targetFrameMs",20));
        return Boolean.parseBoolean(System.getProperty("diorama.adaptiveCapture","true"))&&frameEma>target*1.2
            ? Math.max(1,requested/2):requested;
    }

    static int adaptiveWorkers(int requested){
        if(!Boolean.parseBoolean(System.getProperty("diorama.adaptiveWorkers","true")))return requested;
        return Math.max(1,Math.min(requested,workerCap));
    }

    static boolean backendAvailable(){return backendAllowed;}
    static String backendStatus(){return backendStatus;}

    /** Only render-thread checks: avoid expensive GL and optional API calls on bake workers. */
    private static void checkBackend(){
        long now=System.nanoTime();if(now-nextBackendCheck<0)return;nextBackendCheck=now+1_000_000_000L;
        try{
            if(!GLContext.getCapabilities().OpenGL32){backendAllowed=false;backendStatus="OpenGL 3.2 unavailable";return;}
            coreProfile=(GL11.glGetInteger(org.lwjgl.opengl.GL32.GL_CONTEXT_PROFILE_MASK)
                &org.lwjgl.opengl.GL32.GL_CONTEXT_CORE_PROFILE_BIT)!=0;
            if(cpw.mods.fml.common.Loader.isModLoaded("angelica")&&!foreignLookup){
                foreignLookup=true;
                try{
                    Class<?> gl=Class.forName("com.gtnewhorizons.angelica.glsm.GLStateManager",false,LegacyGpuBaker.class.getClassLoader());
                    foreignBegin=gl.getMethod("beginForeignDraw");foreignEnd=gl.getMethod("endForeignDraw");
                }catch(ReflectiveOperationException unavailable){foreignBegin=null;foreignEnd=null;}
            }
            if(coreProfile&&cpw.mods.fml.common.Loader.isModLoaded("angelica")&&foreignBegin==null){
                backendAllowed=false;backendStatus="Angelica foreign draw API unavailable";return;
            }
            if(cpw.mods.fml.common.Loader.isModLoaded("angelica")&&!Boolean.getBoolean("diorama.forceAngelicaGpu")){
                if(!shaderPackLookup){shaderPackLookup=true;try{
                    shaderPackCheck=Class.forName("com.gtnewhorizons.angelica.api.shaders.ShaderPacks",false,LegacyGpuBaker.class.getClassLoader()).getMethod("isInUse");
                }catch(ReflectiveOperationException unavailable){shaderPackCheck=null;}}
                if(shaderPackCheck==null||Boolean.TRUE.equals(shaderPackCheck.invoke(null))){backendAllowed=false;backendStatus="Angelica shaderpack/API: CPU fallback";return;}
            }
            backendAllowed=true;backendStatus=coreProfile?"core profile: GPU triangle":"compatibility profile: GPU triangle";
        }catch(ReflectiveOperationException|RuntimeException|LinkageError unavailable){backendAllowed=false;backendStatus="GL/Angelica check failed: CPU fallback";}
    }
    private static final String VERTEX = "#version 150\nvoid main(){vec2 p=vec2((gl_VertexID==1)?3.0:-1.0,(gl_VertexID==2)?3.0:-1.0);gl_Position=vec4(p,0,1);}";
    private static final String FRAGMENT = "#version 150\nout vec4 outColor;\n"
        + "uniform sampler2D columns;uniform vec2 pitch;uniform float offset;uniform float top;"
        + "vec3 encode(vec3 c){c=clamp(c,0.0,1.0);return mix(c*12.92,1.055*pow(c,vec3(1.0/2.4))-0.055,step(vec3(0.0031308),c));}"
        + "vec3 grade(vec3 c){float l=dot(c,vec3(0.2126,0.7152,0.0722));return encode((vec3(l)+(c-vec3(l))*1.35)*1.16);}"
        + "vec3 shade(vec3 c,bool face,float y,float sky){vec3 lit=vec3(0.74,0.86,1.18)*0.34*(1.0-0.85*(1.0-(0.15+0.85*sky)))+vec3(1.14,1.0,0.8)*0.62*(face?1.0:0.613);"
        + "lit*=1.0+0.22*clamp((y-64.0)/64.0,-1.0,1.0);return grade(c*lit*(face?1.0:0.82));}"
        + "void main(){int x=int(gl_FragCoord.x);float v=gl_FragCoord.y;"
        + "float y=top+0.0001;float k=pitch.y/pitch.x;float z=offset+(v+y*pitch.y)/pitch.x;"
        + "for(int i=0;i<400;i++){int row=int(floor(z));if(y<0.0||row<0||row>=400)break;"
        + "vec4 c=texelFetch(columns,ivec2(x,row),0);if(c.a<-1.5){outColor=vec4(0);return;}"
        + "float dy=max(fract(z)/k,0.0001);float bottom=max(0.0,y-dy);"
        + "if(c.a>0.0&&c.a>=bottom){bool face=c.a<=y;float hit=face?c.a:y;float sky=1.0;"
        + "for(int s=1;s<=4;s++){int rz=row-s;if(rz<0)break;float h=texelFetch(columns,ivec2(x,rz),0).a;"
        + "if(h>hit+float(s)*0.8)sky-=0.125;}"
        + "outColor=vec4(shade(c.rgb,face,hit,sky),1);return;}"
        + "y-=dy+0.0001;z-=(dy+0.0001)*k;}outColor=vec4(0);}";

    private LegacyGpuBaker() {}

    static int @Nullable [] preview(TerrainPreview.Work work) {
        return preview(work, ClientMinimap.options().gpuPreview);
    }

    static int @Nullable [] preview(TerrainPreview.Work work,boolean enabled){
        return requestPreview(work,enabled,false);
    }

    static int residentPreview(TerrainPreview.Work work){
        int[] result=requestPreview(work,ClientMinimap.options().gpuPreview,true);
        return result!=null&&result.length==1?result[0]:0;
    }

    private static int @Nullable [] requestPreview(TerrainPreview.Work work,boolean enabled,boolean resident){
        if(!enabled)return null;
        if(!backendAllowed||failed){if(!failed)lastFailure=backendStatus;return null;}
        if(work.key().isCave()){lastFailure="cave tile unsupported";return null;}
        if(!PREVIEW_SLOTS.tryAcquire()){lastFailure="preview slots busy";return null;}
        CompletableFuture<int[]> future=new CompletableFuture<>();
        Runnable request=null;
        try{
            long prep=System.nanoTime();
            float[] columns=work.gpuColumns();
            PREP_NS.addAndGet(System.nanoTime()-prep);PREP_COUNT.incrementAndGet();
            double origin=work.key().minV()/Projection.sin();
            float offset=(float)(origin-Math.floor(origin));
            request=()->{
                if(future.isDone())return;
                try{
                    if(!backendAllowed||failed||!work.stillCurrent()){
                        if(!failed)lastFailure=!work.stillCurrent()?"stale work":backendStatus;
                        future.complete(null);return;
                    }
                    int[] result=bake(columns,offset,Math.max(0,work.topY()),resident,future);
                    if(result!=null||!previewReads.containsValue(future))future.complete(result);
                }catch(RuntimeException|LinkageError failure){lastFailure=failure.getClass().getSimpleName()+": "+failure.getMessage();LOG.warn("GPU preview request failed",failure);future.complete(null);}
            };
            if(!PENDING.offer(request)){lastFailure="preview queue full";return null;}
            int[] result=future.get(3000,TimeUnit.MILLISECONDS);
            if(result!=null)COMPLETED.incrementAndGet();else FALLBACKS.incrementAndGet();
            return result;
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();return null;}
        catch(Exception|LinkageError failure){lastFailure=failure.getClass().getSimpleName()+": "+failure.getMessage();FALLBACKS.incrementAndGet();return null;}
        finally{
            if(request!=null)PENDING.remove(request);
            if(!future.isDone())future.cancel(false);
            PREVIEW_SLOTS.release();
        }
    }

    private static void pollPreview(){
        for(int slot=0;slot<previewFence.length;slot++){
            GLSync fence=previewFence[slot];
            if(fence==null)continue;
            int status=GL32.glClientWaitSync(fence,0,0L);
            if(status==GL32.GL_TIMEOUT_EXPIRED)continue;
            CompletableFuture<int[]> future=previewReads.remove(slot);
            int previous=GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
            try{
                if(future==null||future.isDone())continue;
                if(status==GL32.GL_WAIT_FAILED){readbackFailure("preview fence wait failed");future.complete(null);continue;}
                if(pixelStaging==null)pixelStaging=BufferUtils.createByteBuffer(SIZE*SIZE*4);
                pixelStaging.clear();
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,previewPbo[slot]);
                GL15.glGetBufferSubData(GL21.GL_PIXEL_PACK_BUFFER,0L,pixelStaging);
                future.complete(decodePreview(pixelStaging));
            }catch(RuntimeException|LinkageError failure){readbackFailure(failure.getClass().getSimpleName()+": "+failure.getMessage());if(future!=null)future.complete(null);}
            finally{
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,previous);
                GL32.glDeleteSync(fence);previewFence[slot]=null;previewInFlight--;
            }
        }
    }

    private static int[] decodePreview(ByteBuffer result){
        int edge=Projection.TILE_PIXELS;
        int[] pixels=new int[edge*edge];
        for(int y=0;y<SIZE;y++)for(int x=0;x<SIZE;x++){
            int i=(y*SIZE+x)*4;
            int pixel=(result.get(i)&255)|((result.get(i+1)&255)<<8)|((result.get(i+2)&255)<<16)|((result.get(i+3)&255)<<24);
            for(int row=0;row<4;row++)java.util.Arrays.fill(pixels,(y*4+row)*edge+x*4,(y*4+row)*edge+x*4+4,pixel);
        }
        return pixels;
    }

    static void frame() {
        checkBackend();
        long now=System.nanoTime();
        if(previousFrame!=0&&!RenderBenchmark.active()){
            double ms=(now-previousFrame)/1e6;
            if(ms<500)frameEma=frameEma*.95+ms*.05;
            if(now-lastAdjustment>=2_000_000_000L){
                double target=Math.max(12,Integer.getInteger("diorama.targetFrameMs",20));
                if(frameEma>target*1.25)workerCap=Math.max(2,Math.min(workerCap,ClientMinimap.options().workers)-1);
                else if(frameEma<target*.85)workerCap=Math.min(12,workerCap+1);
                lastAdjustment=now;
            }
        }
        if(previousFrame!=0&&now-previousFrame>50_000_000L)slowFrames=Math.min(8,slowFrames+1);
        else slowFrames=Math.max(0,slowFrames-1);
        previousFrame=now;frameSequence++;
        boolean foreign=false;
        try{
            if(foreignBegin!=null){foreignBegin.invoke(null);foreign=true;}
            while(!RETIRED.isEmpty())GL11.glDeleteTextures(RETIRED.removeFirst());
            pollPreview();
            boolean paced=slowFrames>=3&&!RenderBenchmark.active()&&(frameSequence&3)!=0;
            int submitted=0;
            long began=System.nanoTime();
            int cap=paced?1:BATCH;
            for(int k=0;k<cap&&previewInFlight<previewFence.length;k++){
                Runnable task=PENDING.poll();if(task==null)break;
                long submit=System.nanoTime();task.run();SUBMIT_NS.addAndGet(System.nanoTime()-submit);submitted++;
                if(System.nanoTime()-began>3_000_000L&&!RenderBenchmark.active())break;
            }
            if(submitted>0){previewBatches++;previewSubmitted+=submitted;GL11.glFlush();}
            // Refinement has its own admission budget: previews cannot starve it indefinitely.
            LegacyGpuVolume.frame(backendAllowed&&!paced);
        }catch(ReflectiveOperationException|RuntimeException|LinkageError failure){
            backendAllowed=false;backendStatus="foreign GL draw failed";
            LOG.warn("GPU submission failed",failure);
        }finally{
            if(foreign)try{foreignEnd.invoke(null);}catch(ReflectiveOperationException|RuntimeException failure){
                backendAllowed=false;backendStatus="foreign GL restore failed";
            }
        }
    }

    static String stats() {
        return new StringBuilder(ClientMinimap.options().gpuPreview ? "enabled" : "off").append(", completed=").append(COMPLETED.get())
            .append(", fallback=").append(FALLBACKS.get()).append(", disabled=").append(failed)
            .append(", resident previews=").append(residentCompleted).append(", live resident=").append(RESIDENT.size())
            .append(", batches=").append(previewBatches).append(", submissions=").append(previewSubmitted)
            .append(", readback=").append(asyncReadback?"PBO":"sync").append(", last failure=").append(lastFailure)
            .append(", queued=").append(PENDING.size()).append(", peak in-flight=").append(previewPeak)
            .append(", prep us/job=").append(PREP_NS.get()/Math.max(1,PREP_COUNT.get())/1000)
            .append(", submit us/job=").append(SUBMIT_NS.get()/Math.max(1,previewSubmitted)/1000).toString();
    }

    // Explicit state snapshot: attribute stacks and fixed-function alpha test are invalid in core GL.
    private static final int[] CAPS={GL11.GL_DEPTH_TEST,GL11.GL_BLEND,GL11.GL_SCISSOR_TEST,GL11.GL_CULL_FACE,
        GL11.GL_STENCIL_TEST,GL11.GL_COLOR_LOGIC_OP,GL11.GL_DITHER,GL30.GL_FRAMEBUFFER_SRGB,GL30.GL_RASTERIZER_DISCARD};
    private static final int[] STORE={GL11.GL_PACK_ALIGNMENT,GL11.GL_PACK_ROW_LENGTH,GL11.GL_PACK_SKIP_ROWS,
        GL11.GL_PACK_SKIP_PIXELS,GL11.GL_PACK_SWAP_BYTES,GL11.GL_UNPACK_ALIGNMENT,GL11.GL_UNPACK_ROW_LENGTH,
        GL11.GL_UNPACK_SKIP_ROWS,GL11.GL_UNPACK_SKIP_PIXELS,GL11.GL_UNPACK_SWAP_BYTES,
        GL12.GL_UNPACK_IMAGE_HEIGHT,GL12.GL_UNPACK_SKIP_IMAGES};
    private static final IntBuffer QUERY=BufferUtils.createIntBuffer(16);
    private static final ByteBuffer FLAGS=BufferUtils.createByteBuffer(16);

    static int[] saveDrawState(){
        int[] state=new int[10+CAPS.length+STORE.length];
        state[0]=GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        state[1]=GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        QUERY.clear();GL11.glGetInteger(GL11.GL_VIEWPORT,QUERY);
        for(int i=0;i<4;i++)state[2+i]=QUERY.get(i);
        FLAGS.clear();GL11.glGetBoolean(GL11.GL_COLOR_WRITEMASK,FLAGS);
        for(int i=0;i<4;i++)if(FLAGS.get(i)!=0)state[6]|=1<<i;
        QUERY.clear();GL11.glGetInteger(GL11.GL_POLYGON_MODE,QUERY);
        state[7]=QUERY.get(0);state[8]=QUERY.get(1);
        state[9]=!coreProfile&&GL11.glIsEnabled(GL11.GL_ALPHA_TEST)?1:0;
        for(int i=0;i<CAPS.length;i++)state[10+i]=GL11.glIsEnabled(CAPS[i])?1:0;
        for(int i=0;i<STORE.length;i++)state[10+CAPS.length+i]=GL11.glGetInteger(STORE[i]);
        return state;
    }

    static void prepareDrawState(){
        for(int cap:CAPS)GL11.glDisable(cap);
        if(!coreProfile)GL11.glDisable(GL11.GL_ALPHA_TEST);
        GL11.glPolygonMode(GL11.GL_FRONT_AND_BACK,GL11.GL_FILL);
        GL11.glColorMask(true,true,true,true);
    }

    static void restoreDrawState(int[] state){
        GL20.glUseProgram(state[0]);GL30.glBindVertexArray(state[1]);
        GL11.glViewport(state[2],state[3],state[4],state[5]);
        GL11.glColorMask((state[6]&1)!=0,(state[6]&2)!=0,(state[6]&4)!=0,(state[6]&8)!=0);
        if(coreProfile||state[7]==state[8])GL11.glPolygonMode(GL11.GL_FRONT_AND_BACK,state[7]);
        else{GL11.glPolygonMode(GL11.GL_FRONT,state[7]);GL11.glPolygonMode(GL11.GL_BACK,state[8]);}
        if(!coreProfile){if(state[9]!=0)GL11.glEnable(GL11.GL_ALPHA_TEST);else GL11.glDisable(GL11.GL_ALPHA_TEST);}
        for(int i=0;i<CAPS.length;i++){if(state[10+i]!=0)GL11.glEnable(CAPS[i]);else GL11.glDisable(CAPS[i]);}
        for(int i=0;i<STORE.length;i++)GL11.glPixelStorei(STORE[i],state[10+CAPS.length+i]);
    }

    static void drawTriangle(){
        if(triangleVao==0||!GL30.glIsVertexArray(triangleVao))triangleVao=GL30.glGenVertexArrays();
        GL30.glBindVertexArray(triangleVao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES,0,3);
    }

    static int shaderProgram(String vertex, String fragment) {
        int vs = 0, fs = 0, linked = 0;
        try {
            vs = shader(GL20.GL_VERTEX_SHADER, vertex);
            fs = shader(GL20.GL_FRAGMENT_SHADER, fragment);
            linked = GL20.glCreateProgram();
            GL20.glAttachShader(linked, vs);
            GL20.glAttachShader(linked, fs);
            GL20.glLinkProgram(linked);
            if (GL20.glGetProgrami(linked, GL20.GL_LINK_STATUS) == 0)
                throw new IllegalStateException(GL20.glGetProgramInfoLog(linked, 4096));
            int result = linked;
            linked = 0;
            return result;
        } finally {
            if (vs != 0) GL20.glDeleteShader(vs);
            if (fs != 0) GL20.glDeleteShader(fs);
            if (linked != 0) GL20.glDeleteProgram(linked);
        }
    }

    private static int shader(int type, String source) {
        int id = GL20.glCreateShader(type);
        GL20.glShaderSource(id, source);
        GL20.glCompileShader(id);
        if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == 0) {
            String log = GL20.glGetShaderInfoLog(id, 4096);
            GL20.glDeleteShader(id);
            throw new IllegalStateException(log);
        }
        return id;
    }

    private static int @Nullable [] bake(float[] data,float offset,int top,boolean resident,CompletableFuture<int[]> future) {
        if(!GLContext.getCapabilities().OpenGL32){lastFailure="OpenGL 3.2 unavailable";return null;}
        int oldPack=GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING),oldUnpack=GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int draw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int read = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int active = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int previousTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(active);
        int fbo = 0, input = 0, output = 0;
        int[] state=saveDrawState();
        try {
            if (program == 0||!GL20.glIsProgram(program)) program = shaderProgram(VERTEX, FRAGMENT);
            prepareDrawState();
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,0);GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER,0);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            if(previewInput==0||!GL11.glIsTexture(previewInput)){
                previewInput=GL11.glGenTextures();GL11.glBindTexture(GL11.GL_TEXTURE_2D,previewInput);textureParams();
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D,0,GL30.GL_RGBA32F,128,400,0,GL11.GL_RGBA,GL11.GL_FLOAT,(ByteBuffer)null);
            }
            input=previewInput;GL11.glBindTexture(GL11.GL_TEXTURE_2D,input);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SWAP_BYTES, 0);
            if(columnStaging==null||columnStaging.capacity()<data.length*Float.BYTES)
                columnStaging=BufferUtils.createByteBuffer(data.length*Float.BYTES).order(ByteOrder.nativeOrder());
            ByteBuffer columns=columnStaging;
            columns.clear();columns.limit(data.length*Float.BYTES);columns.asFloatBuffer().put(data);
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D,0,0,0,128,400,GL11.GL_RGBA,GL11.GL_FLOAT,columns);
            if(resident||previewOutput==0||!GL11.glIsTexture(previewOutput)){
                output=GL11.glGenTextures();GL11.glBindTexture(GL11.GL_TEXTURE_2D,output);textureParams();
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D,0,GL11.GL_RGBA8,SIZE,SIZE,0,GL11.GL_RGBA,GL11.GL_UNSIGNED_BYTE,(ByteBuffer)null);
                if(!resident)previewOutput=output;
            }else output=previewOutput;
            if(previewFbo==0||!GL30.glIsFramebuffer(previewFbo))previewFbo=GL30.glGenFramebuffers();
            fbo=previewFbo;
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                GL11.GL_TEXTURE_2D, output, 0);
            if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException("GPU preview framebuffer incomplete");
            GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
            GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
            GL11.glViewport(0, 0, SIZE, SIZE);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glColorMask(true, true, true, true);
            GL11.glDisable(GL30.GL_FRAMEBUFFER_SRGB);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, input);
            GL20.glUseProgram(program);
            GL20.glUniform1i(GL20.glGetUniformLocation(program, "columns"), 0);
            GL20.glUniform2f(GL20.glGetUniformLocation(program, "pitch"), (float) Projection.sin(), (float) Projection.cos());
            GL20.glUniform1f(GL20.glGetUniformLocation(program, "offset"), offset);
            GL20.glUniform1f(GL20.glGetUniformLocation(program,"top"),top);
            drawTriangle();
            if(resident){int ticket=publishResident(output);output=0;return new int[]{ticket};}
            int slot=0;
            while(slot<previewFence.length&&previewFence[slot]!=null)slot++;
            if(slot==previewFence.length)return null;
            GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT,4);
            GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH,0);
            GL11.glPixelStorei(GL11.GL_PACK_SKIP_ROWS,0);
            GL11.glPixelStorei(GL11.GL_PACK_SKIP_PIXELS,0);
            if(!asyncReadback){
                if(pixelStaging==null)pixelStaging=BufferUtils.createByteBuffer(SIZE*SIZE*4);
                pixelStaging.clear();GL11.glReadPixels(0,0,SIZE,SIZE,GL11.GL_RGBA,GL11.GL_UNSIGNED_BYTE,pixelStaging);
                return decodePreview(pixelStaging);
            }
            try{
                if(previewPbo[slot]==0){
                    previewPbo[slot]=GL15.glGenBuffers();
                    GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,previewPbo[slot]);
                    GL15.glBufferData(GL21.GL_PIXEL_PACK_BUFFER,(long)SIZE*SIZE*4,GL15.GL_STREAM_READ);
                }else GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,previewPbo[slot]);
                GL11.glReadPixels(0,0,SIZE,SIZE,GL11.GL_RGBA,GL11.GL_UNSIGNED_BYTE,0L);
                GLSync fence=GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE,0);
                if(fence==null)throw new IllegalStateException("preview fence allocation failed");
                previewFence[slot]=fence;previewReads.put(slot,future);previewInFlight++;
                previewPeak=Math.max(previewPeak,previewInFlight);
                return null;
            }catch(RuntimeException|LinkageError failure){
                readbackFailure(failure.getClass().getSimpleName()+": "+failure.getMessage());
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,0);
                if(pixelStaging==null)pixelStaging=BufferUtils.createByteBuffer(SIZE*SIZE*4);
                pixelStaging.clear();GL11.glReadPixels(0,0,SIZE,SIZE,GL11.GL_RGBA,GL11.GL_UNSIGNED_BYTE,pixelStaging);
                return decodePreview(pixelStaging);
            }finally{GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,0);}
        } catch (RuntimeException | LinkageError failure) {
            failed = true;lastFailure=failure.getClass().getSimpleName()+": "+failure.getMessage();
            LOG.warn("Experimental GPU preview disabled; falling back to CPU", failure);
            return null;
        } finally {
            GL20.glUseProgram(0);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, read);
            if (resident&&output!=0)GL11.glDeleteTextures(output);
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER,oldPack);GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER,oldUnpack);
            restoreDrawState(state);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousTexture);
            GL13.glActiveTexture(active);
        }
    }

    private static void textureParams() {
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
    }
}
