package dev.diorama.gtnh.client;

import java.util.List;
import java.util.Locale;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

/** Review measured candidates before applying the automatically ranked bake configuration. */
final class RenderBenchmarkScreen extends GuiScreen {
    private final SharedTerrainMapScreen map;
    private final GuiScreen parent;
    private RenderBenchmark benchmark;
    private GuiButton start,apply,copy,filterButton;
    private int filter;
    private static final int LIST_TOP=76;
    private String message="Stand in a loaded, representative area before starting.";
    private int scroll;

    RenderBenchmarkScreen(SharedTerrainMapScreen map,GuiScreen parent){this.map=map;this.parent=parent;}

    @Override public void initGui(){
        int cell=Math.max(1,Math.min(132,(width-24)/4));
        int x=(width-4*cell-12)/2,y=height-25;
        start=new GuiButton(0,x,y,cell,20,"Run benchmark");
        apply=new GuiButton(1,x+cell+4,y,cell,20,"Apply best");
        copy=new GuiButton(3,x+2*(cell+4),y,cell,20,"Copy results");
        buttonList.add(start);buttonList.add(apply);buttonList.add(copy);
        buttonList.add(new GuiButton(2,x+3*(cell+4),y,cell,20,"Back"));
        filterButton=new GuiButton(4,6,40,Math.min(112,width-12),20,filterLabel());
        buttonList.add(filterButton);
    }
    private String filterLabel(){return filter==1?"Show: GPU":filter==2?"Show: CPU":"Show: All";}
    private List<RenderBenchmark.Result> rows(){
        if(benchmark==null)return List.of();
        return benchmark.results().stream().filter(r->filter==0||(filter==1)==r.mode().startsWith("GPU")).toList();
    }
    private String report(){
        StringBuilder text=new StringBuilder("Diorama benchmark\nMode,Workers,Stride,ms/tile,P95 ms,Recall %,Precision %,RGB error,Status\n");
        for(var r:benchmark.results())text.append(String.format(Locale.ROOT,"%s,%d,%d,%.2f,%.2f,%.1f,%.1f,%.3f,%s%n",
            r.mode(),r.workers(),r.stride(),r.ms(),r.p95(),r.recall()*100,r.precision()*100,r.error(),
            r.valid()?"OK":r.failure().replace(',', ';').replace('\n',' ')));
        return text.toString();
    }
    @Override protected void actionPerformed(GuiButton button){
        if(button.id==2){mc.displayGuiScreen(parent);return;}
        if(button.id==4){filter=(filter+1)%3;filterButton.displayString=filterLabel();scroll=0;return;}
        if(button.id==3&&benchmark!=null){setClipboardString(report());message="Benchmark results copied";return;}
        if(button.id==0){
            if(RenderBenchmark.active())return;
            List<dev.diorama.gtnh.capture.TerrainPreview.Work> inputs=ClientMinimap.benchmarkInputs(mc);
            if(inputs.size()<2){message="Not enough captured surface tiles. Explore more and retry.";return;}
            benchmark=new RenderBenchmark(inputs);
            if(!benchmark.start()){message="Could not start; another benchmark is active.";return;}
            scroll=0;
        }
        if(button.id==1&&benchmark!=null){
            message=benchmark.apply(ClientMinimap.options())?"Recommended settings applied and saved":"Could not save recommendation";
        }
    }
    @Override public void handleMouseInput(){
        super.handleMouseInput();
        int wheel=Mouse.getEventDWheel();
        if(wheel!=0)scroll=Math.max(0,scroll+(wheel<0?3:-3));
    }
    @Override public void drawScreen(int x,int y,float delta){
        drawDefaultBackground();
        drawRect(0,0,width,64,0xE5182028);
        drawCenteredString(fontRendererObj,"Diorama / Renderer benchmark",width/2,5,-1);
        if(benchmark!=null)benchmark.frame();
        String status=benchmark==null?message:benchmark.status();
        drawCenteredString(fontRendererObj,fontRendererObj.trimStringToWidth(status,width-12),width/2,18,0xFFE5EAF0);
        drawCenteredString(fontRendererObj,fontRendererObj.trimStringToWidth("Two trials, same captured terrain. Scroll to browse results.",width-12),width/2,30,0xFFB9C7D5);
        if(benchmark!=null){
            List<RenderBenchmark.Result> rows=rows();
            int count=Math.max(1,(height-LIST_TOP-70)/14);
            scroll=Math.min(scroll,Math.max(0,rows.size()-count));
            int yy=LIST_TOP;
            drawRect(4,64,width-4,76,0xFF344454);
            boolean wide=width>=420;
            if(wide){
                drawString(fontRendererObj,"Renderer",8,66,0xFFE6EAF0);
                drawString(fontRendererObj,"ms/tile",(int)(width*.43),66,-1);
                drawString(fontRendererObj,"P95",(int)(width*.57),66,-1);
                drawString(fontRendererObj,"Recall / Prec.",(int)(width*.68),66,-1);
                drawString(fontRendererObj,"RGB",(int)(width*.89),66,-1);
            }else drawString(fontRendererObj,"Renderer / performance",8,66,-1);
            for(int i=scroll;i<Math.min(rows.size(),scroll+count);i++){
                var r=rows.get(i);
                boolean chosen=r.equals(benchmark.preview())||r.equals(benchmark.refinement());
                drawRect(4,yy,width-4,yy+14,chosen?0xD5284736:(i%2==0?0xC7212A33:0xC7192129));
                int color=r.valid()?chosen?0xFF9CE5A9:0xFFE0E0E0:0xFFFF8888;
                String mode=r.mode()+" "+r.workers()+"W"+(r.stride()==0?"":"/"+r.stride());
                if(r.valid()&&wide){
                    drawString(fontRendererObj,fontRendererObj.trimStringToWidth(mode,(int)(width*.43)-12),8,yy+3,color);
                    drawString(fontRendererObj,String.format(Locale.ROOT,"%.1f",r.ms()),(int)(width*.43),yy+3,color);
                    drawString(fontRendererObj,String.format(Locale.ROOT,"%.1f",r.p95()),(int)(width*.57),yy+3,color);
                    drawString(fontRendererObj,String.format(Locale.ROOT,"%.0f / %.0f%%",r.recall()*100,r.precision()*100),(int)(width*.68),yy+3,color);
                    drawString(fontRendererObj,String.format(Locale.ROOT,"%.2f",r.error()),(int)(width*.89),yy+3,color);
                }else{
                    String line=r.valid()?String.format(Locale.ROOT,"%s | %.1fms | P95 %.1f | %.0f/%.0f%% | RGB %.2f",mode,r.ms(),r.p95(),r.recall()*100,r.precision()*100,r.error()):mode+" - "+r.failure();
                    drawString(fontRendererObj,fontRendererObj.trimStringToWidth(line,width-18),8,yy+3,color);
                }
                yy+=14;
            }
            if(rows.size()>count){
                int track=Math.max(1,count*14),thumb=Math.max(6,track*count/rows.size());
                int at=LIST_TOP+(track-thumb)*scroll/Math.max(1,rows.size()-count);
                drawRect(width-5,LIST_TOP,width-2,LIST_TOP+track,0xFF35404A);
                drawRect(width-5,at,width-2,at+thumb,0xFF94A8BB);
            }
            drawRect(0,height-66,width,height,0xE5182028);
            if(benchmark.done()){
                var p=benchmark.preview();var r=benchmark.refinement();
                String recommendation=r==null?"No recommendation":String.format(Locale.ROOT,"Recommended: %s / %dW; %s",
                    r.mode(),r.workers(),p==null?"existing preview":p.mode()+(p.stride()>0?" stride "+p.stride():""));
                drawCenteredString(fontRendererObj,fontRendererObj.trimStringToWidth(recommendation,width-12),width/2,height-60,0xFF9CE5A9);
                drawCenteredString(fontRendererObj,fontRendererObj.trimStringToWidth(message,width-12),width/2,height-47,0xFFB9C7D5);
            }else drawCenteredString(fontRendererObj,"Normal mapping pauses during the benchmark",width/2,height-47,0xFFB9C7D5);
        }
        start.enabled=!RenderBenchmark.active();
        apply.enabled=benchmark!=null&&benchmark.done()&&benchmark.refinement()!=null;
        copy.enabled=benchmark!=null&&!benchmark.results().isEmpty();
        super.drawScreen(x,y,delta);
    }
    @Override protected void keyTyped(char c,int key){if(key==Keyboard.KEY_ESCAPE)mc.displayGuiScreen(parent);
        else if(key==Keyboard.KEY_PRIOR)scroll=Math.max(0,scroll-8);
        else if(key==Keyboard.KEY_NEXT)scroll+=8;
        else super.keyTyped(c,key);}
    @Override public void updateScreen(){if(!map.belongsTo(mc.theWorld))mc.displayGuiScreen(null);}
    @Override public void onGuiClosed(){if(benchmark!=null&&!benchmark.done())benchmark.cancel();}
    @Override public boolean doesGuiPauseGame(){return false;}
}
