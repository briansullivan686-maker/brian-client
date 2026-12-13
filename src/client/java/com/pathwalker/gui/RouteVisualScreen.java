package com.pathwalker.gui;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.PathWalkerConfig;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Compact visual subpanel of the existing navigation screen: whether the route is shown and shows through blocks, then the
 * guidance views (GuidanceRenderer), each on its own. The old walking-route styles (node boxes, glow ribbon) are gone.
 */
public final class RouteVisualScreen extends Screen {
    private final Screen parent;
    private final PathWalkerConfig config=PathWalkerClient.navigation().config();
    private final RouteVisualSettings s=config.visuals;
    public RouteVisualScreen(Screen parent){super(Component.literal(com.pathwalker.PathWalkerClient.NAME + " · Route visuals"));this.parent=parent;}
    private int top(){return Math.max(30,height/2-100);}
    @Override protected void init() {
        int x=width/2-155,y=top();
        toggle(x,y,"Show path",()->config.showPath,()->config.showPath=!config.showPath);
        toggle(x+160,y,"See through blocks",()->s.throughBlocks,()->s.throughBlocks=!s.throughBlocks);
        int row=y+30;
        // The guidance views, each on its own (GuidanceRenderer).
        toggle(x,row,"Guide line",()->s.guideLine,()->s.guideLine=!s.guideLine);
        toggle(x+160,row,"Guide corridor",()->s.guideCorridor,()->s.guideCorridor=!s.guideCorridor);
        toggle(x,row+25,"Movement trail",()->s.guideTrail,()->s.guideTrail=!s.guideTrail);
        toggle(x+160,row+25,"Plan being played",()->s.guidePlan,()->s.guidePlan=!s.guidePlan);
        toggle(x,row+50,"Guide landings",()->s.guideLandings,()->s.guideLandings=!s.guideLandings);
        toggle(x+160,row+50,"Time to go",()->s.guideCost,()->s.guideCost=!s.guideCost);
        toggle(x,row+75,"Search alternatives",()->s.guideAlternatives,()->s.guideAlternatives=!s.guideAlternatives);
        toggle(x+160,row+75,"Rejected moves",()->s.guideRejected,()->s.guideRejected=!s.guideRejected);
        toggle(x,row+100,"Original route",()->s.guideOriginal,()->s.guideOriginal=!s.guideOriginal);
        row+=130;
        addRenderableWidget(Button.builder(Component.literal("Done"),b->onClose()).bounds(width/2-75,row,150,20).build());
    }
    private void toggle(int x,int y,String name,BooleanSupplier get,Runnable change){action(x,y,()->name+": "+(get.getAsBoolean()?"On":"Off"),change);}
    private void action(int x,int y,Supplier<String> label,Runnable change) {
        addRenderableWidget(Button.builder(Component.literal(label.get()),b->{change.run();s.normalize();config.save();PathRenderer.invalidate();b.setMessage(Component.literal(label.get()));}).bounds(x,y,150,20).build());
    }
    @Override public void extractRenderState(GuiGraphicsExtractor g,int x,int y,float partial) {
        super.extractRenderState(g,x,y,partial);
        g.centeredText(font,title,width/2,top()-22,0xFFA6F8FF);
    }
    @Override public void onClose(){config.save();PathRenderer.invalidate();minecraft.gui.setScreen(parent);}
    @Override public void removed(){config.save();PathRenderer.invalidate();}
    @Override public boolean isPauseScreen(){return false;}
}
