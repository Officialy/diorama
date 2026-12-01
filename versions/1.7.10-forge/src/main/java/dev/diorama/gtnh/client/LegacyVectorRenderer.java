package dev.diorama.gtnh.client;

import java.nio.FloatBuffer;
import java.util.LinkedHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import dev.diorama.Projection;

/** Client GL thread only: persistent vertex buffers for vector paths, independent of viewport. */
final class LegacyVectorRenderer {
    private static final Logger LOG=LogManager.getLogger("Diorama");
    private static final int MAX_BUFFERS=96, MAX_VERTICES=6_500_000;
    private static final LinkedHashMap<Object,int[]> CACHE=new LinkedHashMap<>(64,.75f,true);
    private static int vertices,program,uploads;
    private static final java.util.Set<Object> drawnRecently=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private static final java.util.Set<Object> drawnThisFrame=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private static boolean failed;
    private static FloatBuffer staging;
    private static final String VERTEX="#version 150\nin vec2 position;in vec4 rgba;out vec4 color;out vec2 local;uniform vec4 transform;"
        +"void main(){local=position;color=rgba;gl_Position=vec4(position*transform.xy+transform.zw,0,1);}";
    private static final String FRAGMENT="#version 150\nin vec4 color;in vec2 local;out vec4 outColor;"
        +"void main(){if(any(lessThan(local,vec2(0)))||any(greaterThan(local,vec2(512))))discard;outColor=color;}";

    private LegacyVectorRenderer(){}
    static void beginFrame(){uploads=0;drawnRecently.clear();drawnRecently.addAll(drawnThisFrame);drawnThisFrame.clear();}
    static String stats(){return new StringBuilder().append(CACHE.size()).append(" VBOs, ").append(vertices).append(" vertices").toString();}

    static void forget(Object source){
        drawnRecently.remove(source);drawnThisFrame.remove(source);
        int[] item=CACHE.remove(source);
        if(item!=null){vertices-=item[2];GL30.glDeleteVertexArrays(item[0]);GL15.glDeleteBuffers(item[1]);}
    }

    static void clear(){
        for(Object key:new java.util.ArrayList<>(CACHE.keySet()))forget(key);
    }

    private static void vertex(FloatBuffer data,float x,float y,int c){
        data.put(x).put(y).put((c&255)/255F).put(((c>>>8)&255)/255F).put(((c>>>16)&255)/255F).put((c>>>24)/255F);
    }

    static boolean draw(Object geometry,MapViewportController.Tile part,int width,int height){
        if(failed||!LegacyGpuBaker.backendAvailable()||!GLContext.getCapabilities().OpenGL32||width<=0||height<=0)return false;
        int count=geometry instanceof int[] paths?paths.length/5*6:((float[])geometry).length/6;
        if(count==0)return true;
        if(count>MAX_VERTICES||count%3!=0)return false;
        int[] cached=CACHE.get(geometry);
        if(cached==null&&uploads>=2)return false;
        boolean entered=false;
        int oldProgram=0,oldVao=0,oldBuffer=0;
        boolean captured=false,cull=false;
        try{
            entered=LegacyGpuBaker.beginForeign();
            oldProgram=GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);oldVao=GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            oldBuffer=GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);cull=GL11.glIsEnabled(GL11.GL_CULL_FACE);captured=true;
            if(program==0||!GL20.glIsProgram(program))program=LegacyGpuBaker.shaderProgram(VERTEX,FRAGMENT);
            if(cached!=null&&(!GL30.glIsVertexArray(cached[0])||!GL15.glIsBuffer(cached[1]))){forget(geometry);cached=null;}
            if(cached==null){
                while(!CACHE.isEmpty()&&(CACHE.size()>=MAX_BUFFERS||vertices+count>MAX_VERTICES)){
                    Object victim=null;
                    for(Object key:CACHE.keySet())if(!drawnRecently.contains(key)&&!drawnThisFrame.contains(key)){victim=key;break;}
                    if(victim==null)return false;
                    forget(victim);
                }
                if(staging==null||staging.capacity()<count*6)staging=BufferUtils.createFloatBuffer(count*6);
                staging.clear();
                if(geometry instanceof int[] paths){
                    for(int i=0;i<paths.length;i+=5){
                        int x=paths[i],y=paths[i+1],x1=paths[i+2],y1=paths[i+3],c=paths[i+4];
                        vertex(staging,x,y,c);vertex(staging,x1,y,c);vertex(staging,x1,y1,c);
                        vertex(staging,x,y,c);vertex(staging,x1,y1,c);vertex(staging,x,y1,c);
                    }
                }else staging.put((float[])geometry);
                staging.flip();
                int vao=GL30.glGenVertexArrays(),vbo=GL15.glGenBuffers();
                boolean accepted=false;
                try{
                    GL30.glBindVertexArray(vao);GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER,vbo);
                    GL15.glBufferData(GL15.GL_ARRAY_BUFFER,staging,GL15.GL_STATIC_DRAW);
                    int pos=GL20.glGetAttribLocation(program,"position"),col=GL20.glGetAttribLocation(program,"rgba");
                    GL20.glEnableVertexAttribArray(pos);GL20.glVertexAttribPointer(pos,2,GL11.GL_FLOAT,false,24,0L);
                    GL20.glEnableVertexAttribArray(col);GL20.glVertexAttribPointer(col,4,GL11.GL_FLOAT,false,24,8L);
                    cached=new int[]{vao,vbo,count};CACHE.put(geometry,cached);vertices+=count;uploads++;accepted=true;
                }finally{if(!accepted){GL30.glDeleteVertexArrays(vao);GL15.glDeleteBuffers(vbo);}}
            }
            double edge=Projection.TILE_PIXELS;
            double sx=(part.x1()-part.x0())/((part.u1()-part.u0())*edge),sy=(part.y1()-part.y0())/((part.v1()-part.v0())*edge);
            double ox=part.x0()-part.u0()*edge*sx,oy=part.y0()-part.v0()*edge*sy;
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL20.glUseProgram(program);
            GL20.glUniform4f(GL20.glGetUniformLocation(program,"transform"),(float)(2*sx/width),(float)(-2*sy/height),
                (float)(2*ox/width-1),(float)(1-2*oy/height));
            GL30.glBindVertexArray(cached[0]);GL11.glDrawArrays(GL11.GL_TRIANGLES,0,cached[2]);drawnThisFrame.add(geometry);return true;
        }catch(ReflectiveOperationException|RuntimeException|LinkageError error){
            failed=true;LOG.warn("Diorama vector VBO renderer unavailable; using raster/path fallback",error);return false;
        }finally{
            if(captured){
                GL20.glUseProgram(oldProgram);GL30.glBindVertexArray(oldVao);GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER,oldBuffer);
                if(cull)GL11.glEnable(GL11.GL_CULL_FACE);else GL11.glDisable(GL11.GL_CULL_FACE);
            }
            try{LegacyGpuBaker.endForeign(entered);}catch(ReflectiveOperationException failure){failed=true;}
        }
    }
}
