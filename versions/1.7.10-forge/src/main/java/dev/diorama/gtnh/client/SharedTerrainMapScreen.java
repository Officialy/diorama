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

    private static final int BUTTON_X = 6;
    private static final int BUTTON_Y = 6;
    private static final int BUTTON_WIDTH = 114;
    private static final int BUTTON_HEIGHT = 20;
    private static final int OPTIONS_X = BUTTON_X + BUTTON_WIDTH + 4;
    private static final int WAYPOINT_X = OPTIONS_X + BUTTON_WIDTH + 4;
    private static final int WAYPOINT_WIDTH = 72;
    private static final int LAYER_Y = BUTTON_Y + BUTTON_HEIGHT + 4;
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
        view.resize(0, 0, width, height);
        buttonList.add(
            new GuiButton(0, BUTTON_X, BUTTON_Y, BUTTON_WIDTH, BUTTON_HEIGHT, I18n.format("diorama.map.recenter")));
        buttonList.add(
            new GuiButton(1, OPTIONS_X, BUTTON_Y, BUTTON_WIDTH, BUTTON_HEIGHT, I18n.format("diorama.minimap.options")));
        if (dimension != null) {
            buttonList.add(
                new GuiButton(2, WAYPOINT_X, BUTTON_Y, WAYPOINT_WIDTH, BUTTON_HEIGHT, WaypointEditScreen.text("list")));
        }
        if (dimension != null && dimension.surfaceTerrain() && ClientProxy.caveAllowed()) {
            buttonList.add(new GuiButton(3, BUTTON_X, LAYER_Y, BUTTON_WIDTH, BUTTON_HEIGHT, nextLayerLabel()));
        }
        followHeight = null;
        if (dimension != null) {
            followHeight = new GuiButton(
                4,
                OPTIONS_X,
                LAYER_Y,
                BUTTON_WIDTH,
                BUTTON_HEIGHT,
                I18n.format("diorama.map.follow_height"));
            buttonList.add(followHeight);
            updateHeightControl();
        }
        if (dimension != null && ClientProxy.radarAllowed() && LegacyProspectingOverlay.installed())
            buttonList.add(new GuiButton(5, WAYPOINT_X, LAYER_Y, WAYPOINT_WIDTH, BUTTON_HEIGHT, depositLabel()));
        buttonList.add(new GuiButton(6, BUTTON_X, LAYER_Y + 24, BUTTON_WIDTH, BUTTON_HEIGHT, "Export PNG"));
        buttonList.add(new GuiButton(10,OPTIONS_X,LAYER_Y+24,184,BUTTON_HEIGHT,exportLabel()));
        depositSearch=null;
        if(dimension!=null&&ClientProxy.radarAllowed()&&LegacyProspectingOverlay.installed()){
            depositSearch=new GuiTextField(fontRendererObj,6,LAYER_Y+48,Math.max(60,Math.min(148,width-12)),20);
            depositSearch.setMaxStringLength(80);depositSearch.setText(depositQuery);
            depletionButton=new GuiButton(7,6,LAYER_Y+72,100,20,hideDepleted?"Active only":"All deposits");
            neiButton=new GuiButton(8,110,LAYER_Y+72,92,20,useNei?"NEI: On":"NEI: Off");
            nearestButton=new GuiButton(9,206,LAYER_Y+72,100,20,"Find nearest");
            buttonList.add(depletionButton);buttonList.add(neiButton);buttonList.add(nearestButton);
            updateDepositControls();
        }
        dragging = false;
        if (!initialized) {
            recenter();
            initialized = true;
        }
    }

    int mapWidth() { return width; }
    int mapHeight() { return height; }

    private String exportLabel(){return (exportMode>=2?"4K":"2K")+(exportMode%2==0?" / Transparent":" / Pins + background");}

    private void updateDepositControls(){
        boolean show=prospectMode!=0 && ClientProxy.radarAllowed();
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
        if (!ClientProxy.radarAllowed() && (button.id == 5 || button.id == 7 || button.id == 8 || button.id == 9)) return;
        if (button.id == 0) recenter();
        if (button.id == 6) ClientMinimap.exportMap(mc,this,exportMode>=2?4096:2048,exportMode%2!=0);
        if(button.id==10){exportMode=(exportMode+1)%4;button.displayString=exportLabel();}
        if (button.id == 5) {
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
            button.displayString = nextLayerLabel();
            updateHeightControl();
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
        if(depositSearch!=null&&prospectMode!=0&&depositSearch.isFocused()&&keyCode!=Keyboard.KEY_ESCAPE){
            if(depositSearch.textboxKeyTyped(character,keyCode))depositQuery=depositSearch.getText();
            return;
        }
        if (ClientProxy.isMapKey(keyCode)) {
            if (!Keyboard.isRepeatEvent()) mc.displayGuiScreen(null);
            return;
        }
        if(keyCode==Keyboard.KEY_V&&!Keyboard.isRepeatEvent()) {
            ClientMinimap.options().svg=!ClientMinimap.options().svg;
            ClientMinimap.saveOptions();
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
            view.zoomAt(x, y, wheel > 0 ? 1 : -1);
        }
    }

    @Override
    protected void mouseClicked(int x, int y, int button) {
        super.mouseClicked(x, y, button);
        boolean controls = y >= BUTTON_Y && y < BUTTON_Y + BUTTON_HEIGHT
            && ((x >= BUTTON_X && x < BUTTON_X + BUTTON_WIDTH) || (x >= OPTIONS_X && x < OPTIONS_X + BUTTON_WIDTH)
                || (x >= WAYPOINT_X && x < WAYPOINT_X + WAYPOINT_WIDTH && dimension != null));
        controls |= dimension != null && dimension.surfaceTerrain()
            && x >= BUTTON_X
            && x < BUTTON_X + BUTTON_WIDTH
            && y >= LAYER_Y
            && y < LAYER_Y + BUTTON_HEIGHT;
        controls |= followHeight != null && followHeight.visible
            && x >= OPTIONS_X
            && x < OPTIONS_X + BUTTON_WIDTH
            && y >= LAYER_Y
            && y < LAYER_Y + BUTTON_HEIGHT;
        controls |= dimension != null && LegacyProspectingOverlay.installed()
            && x >= WAYPOINT_X && x < WAYPOINT_X + WAYPOINT_WIDTH && y >= LAYER_Y && y < LAYER_Y + BUTTON_HEIGHT;
        controls |= x >= BUTTON_X && x < OPTIONS_X + 184
            && y >= LAYER_Y + 24 && y < LAYER_Y + 24 + BUTTON_HEIGHT;
        if(depositSearch!=null&&prospectMode!=0){
            depositSearch.mouseClicked(x,y,button);
            controls|=y>=LAYER_Y+48&&y<LAYER_Y+92&&x>=6&&x<306;
        }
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
        if (belongsTo(mc.theWorld)) {
            String status = dimension == null ? I18n.format("diorama.map.unsupported_dimension")
                : dimension.suffix()
                    .startsWith("dim-") ? I18n.format("diorama.map.dimension.custom", dimension.id())
                        : I18n.format("diorama.map.dimension." + dimension.suffix());
            int bottom = height - fontRendererObj.FONT_HEIGHT - 6;
            drawString(fontRendererObj, status, 6, bottom, 0xFFDDDDDD);
            if(ClientMinimap.options().svg)drawString(fontRendererObj,
                fontRendererObj.trimStringToWidth(ClientMinimap.vectorStatus()+" (V: Raster)",Math.max(0,width-12)),
                6,bottom-60,0xFFDDDDDD);
            String export = ClientMinimap.exportStatus();
            if (!export.isEmpty()) drawString(fontRendererObj, fontRendererObj.trimStringToWidth(export,Math.max(0,width-12)),
                6, bottom - 48, 0xFFDDDDDD);
            int layer = ClientMinimap.layer(mc);
            if (layer != TileKey.SURFACE) {
                drawString(
                    fontRendererObj,
                    I18n.format(
                        ClientMinimap.lockedCaveHeight(mc) ? "diorama.map.cave_locked" : "diorama.map.cave_layer",
                        Math.min(256, layer)),
                    6,
                    bottom - 12,
                    0xFFDDDDDD);
            }
        }
        updateHeightControl();
        if(depositSearch!=null&&prospectMode!=0){depositSearch.drawTextBox();if(depositQuery.isEmpty()&&!depositSearch.isFocused())drawString(fontRendererObj,"Search ore / fluid",10,LAYER_Y+54,0xFFAAAAAA);}
        super.drawScreen(mouseX, mouseY, partialTicks);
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
            if (distance < closest) { closest=distance; hoveredDeposit=marker; }
        }
        drawString(fontRendererObj, prospecting.status(), 6, height - 42, 0xFFCCCCCC);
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
        if (hovered != null
            && !(mouseY >= BUTTON_Y && mouseY < BUTTON_Y + BUTTON_HEIGHT && mouseX < WAYPOINT_X + WAYPOINT_WIDTH)) {
            String name = fontRendererObj.trimStringToWidth(hovered.label(), Math.max(0, width - 8));
            int x = Math.max(3, Math.min(mouseX + 9, width - fontRendererObj.getStringWidth(name) - 3));
            drawString(fontRendererObj, name, x, Math.max(2, mouseY - 11), 0xFF000000 | hovered.markerColor());
        }
    }

    @Override
    public void updateScreen() {
        if (!belongsTo(mc.theWorld)) mc.displayGuiScreen(null);
        else if(depositSearch!=null)depositSearch.updateCursorCounter();
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }
}
