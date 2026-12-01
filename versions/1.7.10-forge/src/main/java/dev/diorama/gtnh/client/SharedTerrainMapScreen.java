package dev.diorama.gtnh.client;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.resources.I18n;

import org.jspecify.annotations.Nullable;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

import dev.diorama.Projection;
import dev.diorama.bake.TileKey;
import dev.diorama.gtnh.client.LegacyWaypointBook.Point;

/** Fullscreen view of the same resident surface tiles used by the HUD. */
final class SharedTerrainMapScreen extends GuiScreen {

    private static final int MARGIN=6,GAP=4,BUTTON_HEIGHT=20;
    private final java.util.List<int[]> hitBoxes=new java.util.ArrayList<>();
    private int toolbarBottom,panelBottom,panelWidth,panel,searchY;
    private String gotoText="",gotoStatus="";
    private @Nullable GuiTextField coordinateSearch;
    private @Nullable GuiButton rendererButton;
    private int layoutLayer;
    private boolean layoutRadar,layoutCave;
    private final WorldClient world;
    private final long storageGeneration=ClientPreviewStorage.generation();
    private final @Nullable ClientMapDimension dimension;
    private final MapViewportController view = new MapViewportController(0, 0, 4, 0.25, 16);
    private boolean initialized, dragging;
    private @Nullable GuiButton followHeight;
    private int lastX, lastY;
    private int prospectMode,exportMode;
    private boolean hideDepleted,useNei;
    private String depositQuery="";
    private @Nullable GuiTextField depositSearch;
    private @Nullable GuiButton depletionButton,neiButton,nearestButton;
    private final LegacyProspectingOverlay prospecting = new LegacyProspectingOverlay();
    private LegacyProspectingOverlay.@Nullable Marker hoveredDeposit;

    SharedTerrainMapScreen(WorldClient world) {
        this.world = world;
        this.dimension = ClientMapDimension.of(world);
    }

    boolean belongsTo(WorldClient current) {
        return initialized && storageGeneration==ClientPreviewStorage.generation() && ClientProxy.mapAllowed(net.minecraft.client.Minecraft.getMinecraft()) && current == world && java.util.Objects.equals(ClientMapDimension.of(current), dimension);
    }

    MapViewportController viewport() {
        return view;
    }

    @Override
    public void initGui() {
        view.resize(0,0,width,height);
        layout();
        dragging=false;
        if(!initialized){recenter();initialized=true;}
    }

    private GuiButton add(int id,int x,int y,int w,String label){
        GuiButton button=new GuiButton(id,x,y,w,BUTTON_HEIGHT,
            fontRendererObj.trimStringToWidth(label,Math.max(0,w-8)));
        buttonList.add(button);
        hitBoxes.add(new int[]{x,y,x+w,y+BUTTON_HEIGHT});
        return button;
    }

    private String rendererLabel(){
        MinimapOptions options=ClientMinimap.options();
        return options.svg?(options.nativeVector?"Native vector":"Vector paths"):"Raster";
    }

    private void layout(){
        buttonList.clear();hitBoxes.clear();
        followHeight=null;depletionButton=null;neiButton=null;nearestButton=null;
        depositSearch=null;coordinateSearch=null;rendererButton=null;
        layoutLayer=ClientMinimap.layer(mc);layoutRadar=ClientProxy.radarAllowed();layoutCave=ClientProxy.caveAllowed();
        if(panel==1&&!ClientProxy.radarAllowed())panel=0;
        int cols=Math.max(2,Math.min(8,(width-2*MARGIN+GAP)/86));
        int cell=Math.max(1,Math.min(116,(width-2*MARGIN-(cols-1)*GAP)/cols));
        int[] ids={0,16,2,3,11,13,1,6};
        String[] labels={"Center player","Go to XYZ","Waypoints",nextLayerLabel(),rendererLabel(),"Rendering","Settings","Export"};
        int n=0;
        for(int k=0;k<ids.length;k++){
            int id=ids[k];
            if(id==2&&dimension==null||id==3&&(dimension==null||!dimension.surfaceTerrain()||!ClientProxy.caveAllowed()))continue;
            GuiButton b=add(id,MARGIN+(n%cols)*(cell+GAP),MARGIN+(n/cols)*(BUTTON_HEIGHT+GAP),cell,labels[k]);
            if(id==11)rendererButton=b;
            n++;
        }
        boolean deposits=dimension!=null&&ClientProxy.radarAllowed()&&LegacyProspectingOverlay.installed();
        if(deposits){add(5,MARGIN+(n%cols)*(cell+GAP),MARGIN+(n/cols)*(BUTTON_HEIGHT+GAP),cell,"Deposits");n++;}
        if(ClientMinimap.layer(mc)!=TileKey.SURFACE){
            followHeight=add(4,MARGIN+(n%cols)*(cell+GAP),MARGIN+(n/cols)*(BUTTON_HEIGHT+GAP),cell,"Follow height");n++;
            updateHeightControl();
        }
        toolbarBottom=MARGIN+((n+cols-1)/cols)*(BUTTON_HEIGHT+GAP);
        panelWidth=Math.min(318,Math.max(1,width-2*MARGIN));
        panelBottom=toolbarBottom;
        int x=MARGIN,y=toolbarBottom+GAP,half=Math.max(1,(panelWidth-GAP)/2);
        if(panel==1&&deposits){
            add(12,x,y,half,depositLabel());
            depletionButton=add(7,x+half+GAP,y,half,hideDepleted?"Active only":"All deposits");
            y+=24;searchY=y;
            depositSearch=new GuiTextField(fontRendererObj,x,y,panelWidth,20);
            depositSearch.setMaxStringLength(80);depositSearch.setText(depositQuery);
            y+=24;
            neiButton=add(8,x,y,half,useNei?"NEI: On":"NEI: Off");
            nearestButton=add(9,x+half+GAP,y,half,"Find nearest");
            panelBottom=y+24;
            updateDepositControls();
        }else if(panel==2){
            add(10,x,y,panelWidth,exportLabel());y+=24;
            add(14,x,y,panelWidth,"Save visible map as PNG");panelBottom=y+24;
        }else if(panel==3){
            searchY=y;
            coordinateSearch=new GuiTextField(fontRendererObj,x,y,panelWidth,20);
            coordinateSearch.setMaxStringLength(80);coordinateSearch.setText(gotoText);y+=24;
            add(17,x,y,panelWidth,"Center on coordinates");panelBottom=y+38;
        }
        add(18,width-28,Math.max(toolbarBottom,height-76),22,"+");
        add(19,width-28,Math.max(toolbarBottom+24,height-52),22,"-");
    }

    private boolean overControls(int x,int y){
        for(int i=0;i<hitBoxes.size();i++){
            if(!(buttonList.get(i) instanceof GuiButton button)||!button.visible)continue;
            int[] b=hitBoxes.get(i);if(x>=b[0]&&y>=b[1]&&x<b[2]&&y<b[3])return true;
        }
        return panel!=0&&x>=MARGIN&&x<MARGIN+panelWidth&&y>=toolbarBottom&&y<panelBottom
            ||y>=height-30;
    }

    private void goTo(){
        try{
            String[] xyz=gotoText.trim().split("[,\\s]+");
            if(xyz.length!=3)throw new IllegalArgumentException();
            double x=Double.parseDouble(xyz[0]),y=Double.parseDouble(xyz[1]),z=Double.parseDouble(xyz[2]);
            if(!Double.isFinite(x)||!Double.isFinite(y)||!Double.isFinite(z)
                ||Math.abs(x)>30_000_000||Math.abs(z)>30_000_000||y<0||y>256)throw new IllegalArgumentException();
            view.recenter(Projection.u(x,z),Projection.v(x,y,z));
            gotoStatus="Centered on X "+xyz[0]+" Y "+xyz[1]+" Z "+xyz[2];
        }catch(IllegalArgumentException invalid){gotoStatus="Enter X Y Z (Y: 0-256)";}
    }

    int mapWidth() { return width; }
    int mapHeight() { return height; }

    private String exportLabel(){return (exportMode>=2?"4K":"2K")+(exportMode%2==0?" / Transparent":" / Pins + background");}

    private void updateDepositControls(){
        boolean show=panel==1 && ClientProxy.radarAllowed();
        if(depositSearch!=null){depositSearch.setVisible(show);if(!show)depositSearch.setFocused(false);}
        if(depletionButton!=null)depletionButton.visible=show;
        if(neiButton!=null)neiButton.visible=show;
        if(nearestButton!=null)nearestButton.visible=show;
    }

    private String depositLabel() {
        switch (prospectMode) {
            case 1: return "Ores";
            case 2: return "Fluids";
            case 3: return "Deposits";
            default: return "Ores: Off";
        }
    }

    private void updateHeightControl() {
        if (followHeight == null) return;
        followHeight.visible = ClientMinimap.layer(mc) != TileKey.SURFACE;
        followHeight.enabled = ClientMinimap.lockedCaveHeight(mc);
    }

    private String nextLayerLabel() {
        return I18n
            .format(ClientMinimap.layer(mc) == TileKey.SURFACE ? "diorama.map.show_caves" : "diorama.map.show_surface");
    }

    void centerOn(Point point) {
        if (!belongsTo(mc.theWorld)) return;
        view.recenter(Projection.u(point.x() + .5, point.z() + .5),
            Projection.v(point.x() + .5, point.y(), point.z() + .5));
    }

    private void recenter() {
        if (mc.theWorld != world || mc.thePlayer == null) return;
        double x = mc.thePlayer.posX, z = mc.thePlayer.posZ, y = mc.thePlayer.boundingBox.minY;
        if (Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z))
            view.recenter(Projection.u(x, z), Projection.v(x, y, z));
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (!belongsTo(mc.theWorld)) return;
        if (!ClientProxy.radarAllowed() && (button.id == 5 || button.id == 7 || button.id == 8 || button.id == 9 || button.id==12)) return;
        if (button.id == 0) recenter();
        if(button.id==6||button.id==5||button.id==16){
            int target=button.id==5?1:button.id==6?2:3;
            panel=panel==target?0:target;layout();return;
        }
        if(button.id==14)ClientMinimap.exportMap(mc,this,exportMode>=2?4096:2048,exportMode%2!=0);
        if(button.id==13){mc.displayGuiScreen(new RenderSettingsScreen(this,this));return;}
        if(button.id==11){ClientMinimap.options().cycleMapRenderer();ClientMinimap.saveOptions();button.displayString=rendererLabel();}
        if(button.id==17)goTo();
        if(button.id==18||button.id==19)view.zoomAt(width/2.0,height/2.0,button.id==18?1:-1);
        if(button.id==10){exportMode=(exportMode+1)%4;button.displayString=exportLabel();}
        if (button.id == 12) {
            prospectMode = (prospectMode + 1) & 3;
            prospecting.clear();
            button.displayString = depositLabel();
            updateDepositControls();
        }
        if(button.id==7){hideDepleted=!hideDepleted;button.displayString=hideDepleted?"Active only":"All deposits";}
        if(button.id==8){useNei=!useNei;button.displayString=useNei?"NEI: On":"NEI: Off";}
        if(button.id==9&&dimension!=null&&mc.thePlayer!=null){
            prospecting.filters(depositQuery,hideDepleted,useNei);
            prospecting.visible(view,dimension.id(),prospectMode);
            LegacyProspectingOverlay.Marker nearest=prospecting.nearest(mc.thePlayer.posX,mc.thePlayer.posZ);
            if(nearest!=null)view.recenter(nearest.u(),nearest.v());
        }
        if (button.id == 1) mc.displayGuiScreen(new MinimapOptionsScreen(this));
        if (button.id == 3) {
            ClientMinimap.toggleLayer(mc);
            layout();
        }
        if (button.id == 4) {
            ClientMinimap.followCaveHeight(mc);
            updateHeightControl();
        }
        if (button.id == 2) {
            ClientWaypoints session = ClientWaypoints.active(mc);
            if (session != null) mc.displayGuiScreen(new WaypointListScreen(session, this));
        }
    }

    @Override
    protected void keyTyped(char character, int keyCode) {
        if(coordinateSearch!=null&&coordinateSearch.isFocused()&&keyCode!=Keyboard.KEY_ESCAPE){
            if(keyCode==Keyboard.KEY_RETURN||keyCode==Keyboard.KEY_NUMPADENTER){goTo();return;}
            if(coordinateSearch.textboxKeyTyped(character,keyCode))gotoText=coordinateSearch.getText();return;
        }
        if(depositSearch!=null&&panel==1&&depositSearch.isFocused()&&keyCode!=Keyboard.KEY_ESCAPE){
            if(depositSearch.textboxKeyTyped(character,keyCode))depositQuery=depositSearch.getText();
            return;
        }
        if (ClientProxy.isMapKey(keyCode)) {
            if (!Keyboard.isRepeatEvent()) mc.displayGuiScreen(null);
            return;
        }
        if(keyCode==Keyboard.KEY_V&&!Keyboard.isRepeatEvent()) {
            ClientMinimap.options().cycleMapRenderer();
            ClientMinimap.saveOptions();
            if(rendererButton!=null)rendererButton.displayString=rendererLabel();
            return;
        }
        super.keyTyped(character, keyCode);
    }

    @Override
    public void handleMouseInput() {
        if (Mouse.getEventButtonState() && ClientProxy.isMapMouseButton(Mouse.getEventButton())) {
            mc.displayGuiScreen(null);
            return;
        }
        super.handleMouseInput();
        int wheel = Mouse.getEventDWheel();
        if (wheel != 0) {
            if (belongsTo(mc.theWorld) && ClientMinimap.layer(mc) != TileKey.SURFACE && isShiftKeyDown()) {
                ClientMinimap.adjustCaveHeight(mc, wheel > 0);
                updateHeightControl();
                return;
            }
            double x = (double) Mouse.getEventX() * width / mc.displayWidth;
            double y = height - (double) Mouse.getEventY() * height / mc.displayHeight - 1;
            if(!overControls((int)x,(int)y))view.zoomAt(x, y, wheel > 0 ? 1 : -1);
        }
    }

    @Override
    protected void mouseClicked(int x, int y, int button) {
        boolean controls=overControls(x,y);
        if(depositSearch!=null)depositSearch.mouseClicked(x,y,button);
        if(coordinateSearch!=null)coordinateSearch.mouseClicked(x,y,button);
        super.mouseClicked(x,y,button);
        if(mc.currentScreen!=this)return;
        if (button == 1 && !controls && ClientProxy.radarAllowed() && isShiftKeyDown() && prospectMode != 0 && hoveredDeposit != null) {
            double dx=view.screenX(hoveredDeposit.u())-x,dy=view.screenY(hoveredDeposit.v())-y;
            if(dx*dx+dy*dy>49)return;
            ClientWaypoints session = ClientWaypoints.active(mc);
            if (session != null && session.writable() && session.points().size() < LegacyWaypointBook.MAX_POINTS) {
                LegacyProspectingOverlay.Marker marker = hoveredDeposit;
                String name = marker.name.replaceAll("[\\p{Cntrl}§]", "").trim();
                if (name.length() > LegacyWaypointBook.MAX_NAME - 4)
                    name = name.substring(0, LegacyWaypointBook.MAX_NAME - 4);
                try {
                    Point point = new Point((marker.fluid ? "[P] " : "[M] ") + name, marker.x,
                        marker.y, marker.z, true);
                    mc.displayGuiScreen(new WaypointEditScreen(session, this, -1, point));
                } catch (IllegalArgumentException invalid) {
                    // Unsupported names can still be viewed as a map-only marker.
                }
            }
            return;
        }
        if (button == 0 && !controls) {
            dragging = true;
            lastX = x;
            lastY = y;
        }
    }

    @Override
    protected void mouseClickMove(int x, int y, int button, long elapsed) {
        if (button != 0 || !dragging) return;
        view.panBy(x - lastX, y - lastY);
        lastX = x;
        lastY = y;
    }

    @Override
    protected void mouseMovedOrUp(int x, int y, int button) {
        super.mouseMovedOrUp(x, y, button);
        if (button == 0) dragging = false;
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawRect(0, 0, width, height, 0xFF111820);
        ClientMinimap.drawMap(mc, this);
        drawDeposits(mouseX, mouseY);
        drawWaypoints(mouseX, mouseY);
        drawPlayer();
        if(layoutLayer!=ClientMinimap.layer(mc)||layoutRadar!=ClientProxy.radarAllowed()||layoutCave!=ClientProxy.caveAllowed())layout();
        drawRect(0,0,width,toolbarBottom,0xC9111820);
        if(panel!=0)drawRect(2,toolbarBottom,width<panelWidth+10?width:panelWidth+10,panelBottom,0xE51A232D);
        drawRect(0,Math.max(0,height-30),width,height,0xE5141B23);
        if (belongsTo(mc.theWorld)) {
            String status = dimension == null ? I18n.format("diorama.map.unsupported_dimension")
                : dimension.suffix()
                    .startsWith("dim-") ? I18n.format("diorama.map.dimension.custom", dimension.id())
                        : I18n.format("diorama.map.dimension." + dimension.suffix());
            int bottom=height-12;
            int layer=ClientMinimap.layer(mc);
            String line=status+" | "+rendererLabel()+" | "+String.format(java.util.Locale.ROOT,"%.2f px/block",view.pixelsPerUnit());
            if(layer!=TileKey.SURFACE)line+=" | Cave Y "+Math.min(256,layer);
            if(mc.thePlayer!=null)line+=" | X "+(int)Math.floor(mc.thePlayer.posX)+" Y "+(int)Math.floor(mc.thePlayer.boundingBox.minY)+" Z "+(int)Math.floor(mc.thePlayer.posZ);
            drawString(fontRendererObj,fontRendererObj.trimStringToWidth(line,Math.max(0,width-12)),6,bottom,0xFFE6EAF0);
            String detail=ClientMinimap.exportStatus();
            if(detail.isEmpty())detail=ClientMinimap.options().svg?ClientMinimap.vectorStatus():
                "Drag to pan | Wheel to zoom | V: renderer | Shift+wheel: cave height";
            drawString(fontRendererObj,fontRendererObj.trimStringToWidth(detail,Math.max(0,width-12)),6,height-24,0xFFB9C7D5);
        }
        if(!ClientProxy.radarAllowed()&&panel==1){panel=0;layout();}
        updateHeightControl();
        if(depositSearch!=null){depositSearch.drawTextBox();if(depositQuery.isEmpty()&&!depositSearch.isFocused())drawString(fontRendererObj,"Search ore / fluid",MARGIN+4,searchY+6,0xFFAAAAAA);}
        if(coordinateSearch!=null){coordinateSearch.drawTextBox();if(gotoText.isEmpty()&&!coordinateSearch.isFocused())drawString(fontRendererObj,"X Y Z (e.g. 100 65 -200)",MARGIN+4,searchY+6,0xFFAAAAAA);
            drawString(fontRendererObj,fontRendererObj.trimStringToWidth(gotoStatus,Math.max(0,panelWidth)),MARGIN,panelBottom-12,0xFFB9C7D5);}
        drawMapButtons(mouseX,mouseY);
        drawCompassAndScale();
    }

    private void drawMapButtons(int mouseX,int mouseY){
        for(int i=0;i<hitBoxes.size();i++){
            if(!(buttonList.get(i) instanceof GuiButton b)||!b.visible)continue;
            int[] bounds=hitBoxes.get(i);
            int x=bounds[0],y=bounds[1],x1=bounds[2],y1=bounds[3];
            boolean hover=mouseX>=x&&mouseX<x1&&mouseY>=y&&mouseY<y1;
            boolean active=b.id==5&&(panel==1||prospectMode!=0)||b.id==6&&panel==2||b.id==16&&panel==3
                ||b.id==11&&ClientMinimap.options().svg||b.id==3&&ClientMinimap.layer(mc)!=TileKey.SURFACE;
            int border=!b.enabled?0xFF36414B:active?0xFF76B5B1:hover?0xFF8EA8BF:0xFF526476;
            int fill=!b.enabled?0xDA242B32:active?0xEC294B51:hover?0xF0394C5D:0xE82B3743;
            drawRect(x,y,x1,y1,border);
            drawRect(x+1,y+1,x1-1,y1-1,fill);
            if(active&&b.enabled)drawRect(x+1,y1-3,x1-1,y1-1,0xFF76B5B1);
            drawCenteredString(fontRendererObj,fontRendererObj.trimStringToWidth(b.displayString,Math.max(0,x1-x-8)),
                (x+x1)/2,y+6,b.enabled?0xFFF0F4F8:0xFF798794);
        }
    }

    private void drawPlayer(){
        if(!belongsTo(mc.theWorld)||mc.thePlayer==null)return;
        double x=mc.thePlayer.posX,z=mc.thePlayer.posZ,y=mc.thePlayer.boundingBox.minY;
        double u=Projection.u(x,z),v=Projection.v(x,y,z);
        int px=(int)Math.round(view.screenX(u)),py=(int)Math.round(view.screenY(v));
        if(px<8||py<8||px>=width-8||py>=height-8)return;
        double yaw=Math.toRadians(mc.thePlayer.rotationYaw);
        double dx=Projection.u(x-Math.sin(yaw),z+Math.cos(yaw))-u;
        double dy=Projection.v(x-Math.sin(yaw),y,z+Math.cos(yaw))-v;
        double norm=Math.hypot(dx,dy);if(norm<1e-6)return;
        dx/=norm;dy/=norm;
        int tx=px+(int)Math.round(dx*10),ty=py+(int)Math.round(dy*10);
        drawRect(px-4,py-4,px+5,py+5,0xFF15232C);
        drawRect(px-2,py-2,px+3,py+3,0xFF8BE5EE);
        mapLine(px,py,tx,ty,0xFF8BE5EE);
        mapLine(tx,ty,tx-(int)Math.round(dx*5+dy*3),ty-(int)Math.round(dy*5-dx*3),0xFFF0FFFF);
        mapLine(tx,ty,tx-(int)Math.round(dx*5-dy*3),ty-(int)Math.round(dy*5+dx*3),0xFFF0FFFF);
    }

    private void mapLine(int x0,int y0,int x1,int y1,int color){
        int steps=Math.max(Math.abs(x1-x0),Math.abs(y1-y0));
        for(int i=0;i<=steps;i++){
            int x=x0+(steps==0?0:Math.round((x1-x0)*i/(float)steps));
            int y=y0+(steps==0?0:Math.round((y1-y0)*i/(float)steps));
            drawRect(x,y,x+1,y+1,color);
        }
    }

    private void drawCompassAndScale(){
        if(width<220||height<180)return;
        int x=width-17,y=Math.max(toolbarBottom+17,height-104);
        drawRect(x-11,y-15,x+11,y+12,0xC91B2630);
        drawCenteredString(fontRendererObj,"N",x,y-13,0xFFE5EDF3);
        mapLine(x,y+7,x,y-2,0xFF8BE5EE);
        mapLine(x,y-2,x-3,y+2,0xFF8BE5EE);
        mapLine(x,y-2,x+3,y+2,0xFF8BE5EE);
        double ideal=72/view.pixelsPerUnit(),power=Math.pow(10,Math.floor(Math.log10(ideal)));
        double units=(ideal/power>=5?5:ideal/power>=2?2:1)*power;
        int length=(int)Math.round(units*view.pixelsPerUnit()),end=width-36,begin=end-length,base=height-36;
        drawRect(begin-4,base-13,end+4,base+4,0xC91B2630);
        drawRect(begin,base,end,base+1,0xFFE5EDF3);
        drawRect(begin,base-3,begin+1,base+3,0xFFE5EDF3);
        drawRect(end-1,base-3,end,base+3,0xFFE5EDF3);
        drawCenteredString(fontRendererObj,String.format(java.util.Locale.ROOT,"%.0f blocks",units),(begin+end)/2,base-12,0xFFE5EDF3);
    }

    private void drawDeposits(int mouseX, int mouseY) {
        if (!ClientProxy.radarAllowed()) updateDepositControls();
        hoveredDeposit = null;
        if (!belongsTo(mc.theWorld) || !ClientProxy.radarAllowed() || dimension == null || prospectMode == 0) return;
        prospecting.filters(depositQuery,hideDepleted,useNei);
        double closest = 49;
        for (LegacyProspectingOverlay.Marker marker : prospecting.visible(view, dimension.id(), prospectMode)) {
            double px = view.screenX(marker.u()), py = view.screenY(marker.v());
            if (px < 4 || px > width - 4 || py < 4 || py > height - 4) continue;
            int x = (int)Math.round(px), y = (int)Math.round(py);
            drawRect(x-3,y-3,x+4,y+4,0xFF171717);
            drawRect(x-2,y-2,x+3,y+3,marker.color());
            double distance = (px-mouseX)*(px-mouseX)+(py-mouseY)*(py-mouseY);
            if (distance < closest&&!overControls(mouseX,mouseY)) { closest=distance; hoveredDeposit=marker; }
        }
        if(panel==1)drawString(fontRendererObj,fontRendererObj.trimStringToWidth(prospecting.status(),Math.max(0,width-12)),6,Math.min(height-42,panelBottom+2),0xFFCCCCCC);
        if (hoveredDeposit != null) {
            String text = new StringBuilder(hoveredDeposit.name).append(hoveredDeposit.depleted ? " (depleted)" : "")
                .append(" | Shift+right-click: waypoint").toString();
            text = fontRendererObj.trimStringToWidth(text, Math.max(0,width-8));
            int x = Math.max(3,Math.min(mouseX+9,width-fontRendererObj.getStringWidth(text)-3));
            int y=Math.max(2,Math.min(height-44,mouseY+10));
            drawRect(x-2,y-2,Math.min(width,x+fontRendererObj.getStringWidth(text)+3),y+12,0xDD151515);
            drawString(fontRendererObj,text,x,y,hoveredDeposit.color());
            String detail=fontRendererObj.trimStringToWidth(hoveredDeposit.details+" | X "+hoveredDeposit.x+" Z "+hoveredDeposit.z,Math.max(0,width-8));
            drawString(fontRendererObj,detail,Math.min(x,Math.max(3,width-fontRendererObj.getStringWidth(detail)-3)),y+12,0xFFFFFFFF);
            if(!hoveredDeposit.composition.isEmpty()){
                String composition=fontRendererObj.trimStringToWidth(hoveredDeposit.composition,Math.max(0,width-8));
                drawString(fontRendererObj,composition,Math.min(x,Math.max(3,width-fontRendererObj.getStringWidth(composition)-3)),y+24,0xFFDDDDDD);
            }
        }
    }

    private void drawWaypoints(int mouseX, int mouseY) {
        if (!belongsTo(mc.theWorld)) return;
        Point hovered = null;
        double closest = 64;
        for (Point point : ClientWaypoints.visibleBook(mc)) {
            if (!point.enabled()) continue;
            double px = view.screenX(Projection.u(point.x() + .5, point.z() + .5));
            double py = view.screenY(Projection.v(point.x() + .5, point.y(), point.z() + .5));
            if (px < 4 || px > width - 4 || py < 4 || py > height - 4) continue;
            int x = (int) Math.round(px), y = (int) Math.round(py);
            drawRect(x - 4, y - 4, x + 4, y + 4, 0xFF211909);
            drawRect(x - 2, y - 2, x + 2, y + 2, 0xFF000000 | point.markerColor());
            drawCenteredString(fontRendererObj, point.icon(), x, y - 12, 0xFF000000 | point.markerColor());
            double distance = (px - mouseX) * (px - mouseX) + (py - mouseY) * (py - mouseY);
            if (distance < closest) {
                closest = distance;
                hovered = point;
            }
        }
        if (hovered != null && !overControls(mouseX,mouseY)) {
            String name = fontRendererObj.trimStringToWidth(hovered.label(), Math.max(0, width - 8));
            int x = Math.max(3, Math.min(mouseX + 9, width - fontRendererObj.getStringWidth(name) - 3));
            drawString(fontRendererObj, name, x, Math.max(2, mouseY - 11), 0xFF000000 | hovered.markerColor());
        }
    }

    @Override
    public void updateScreen() {
        if (!belongsTo(mc.theWorld)) mc.displayGuiScreen(null);
        else {if(depositSearch!=null)depositSearch.updateCursorCounter();if(coordinateSearch!=null)coordinateSearch.updateCursorCounter();}
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }
}
