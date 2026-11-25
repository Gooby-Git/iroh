package dev.elemore.iroh.ui.packs;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * UI-PACKS: placeholder of the "Advanced Options" screen shown instead of Shader Settings on the ray traced levels
 * (Low / Medium / High). The tweak screen for the built-in Vulkan ray traced shader does not exist on this line yet
 * (owner decision "Rendering quality modes", FINAL context button); only the switch that reaches it is wired.
 */
public final class RtAdvancedScreen extends Screen {
    private final Screen parent;

    public RtAdvancedScreen(Screen parent) {
        super(Component.translatable("iroh.packs.advanced.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> this.minecraft.setScreen(parent))
                .bounds(this.width / 2 - 60, this.height - 30, 120, 20).build());
    }

    @Override
    public void render(GuiGraphics g, int mx, int my, float dt) {
        this.renderBackground(g, mx, my, dt);
        g.drawCenteredString(this.font, this.title, this.width / 2, 14, 0xFFFFFF);
        g.drawCenteredString(this.font, Component.translatable("iroh.packs.advanced.body"), this.width / 2, 60, 0xA0A0A0);
        super.render(g, mx, my, dt);
    }

    @Override
    public void onClose() {
        this.minecraft.setScreen(parent);
    }
}
