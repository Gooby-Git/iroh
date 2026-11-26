package dev.elemore.iroh.ui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * TIER-0: the two screens behind the tier button, as placeholders. "Shader Settings" (OFF/GLSL) is replaced by the pack
 * list screen of card UI-PACKS when it merges; "Advanced Options" (NO_RT..CRAZY) lists the section headings of the
 * built-in Vulkan shader's options (DECISIONS "Rendering quality modes", Advanced Options scope) until the NR/LOW cards
 * fill them. Plain GuiGraphics, no state, nothing is stored.
 */
public final class TierScreens {
    private TierScreens() {}

    /** Advanced Options sections (lang keys iroh.advanced.section.N); order = the owner's scope list. */
    public static final List<String> ADVANCED_SECTIONS = List.of("features", "shadows", "ao", "reflections", "gi", "emissive",
            "denoiser", "sky", "grade", "fog", "water", "budget");

    public static Screen shaderSettings(Screen parent) {
        return new Placeholder(Component.translatable("iroh.shaders.shaderSettings"), parent, List.of(), "iroh.shaders.shaderSettings.placeholder");
    }

    public static Screen advancedOptions(Screen parent) {
        return new Placeholder(Component.translatable("iroh.shaders.advancedOptions"), parent,
                ADVANCED_SECTIONS.stream().map(k -> "iroh.advanced.section." + k).toList(), "iroh.shaders.advancedOptions.placeholder");
    }

    private static final class Placeholder extends Screen {
        private final Screen parent;
        private final List<String> headings;
        private final String noteKey;

        Placeholder(Component title, Screen parent, List<String> headings, String noteKey) {
            super(title);
            this.parent = parent;
            this.headings = headings;
            this.noteKey = noteKey;
        }

        @Override
        protected void init() {
            addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> onClose()).bounds(this.width / 2 - 100, this.height - 28, 200, 20).build());
        }

        @Override
        public void onClose() {
            this.minecraft.setScreen(parent);
        }

        @Override
        public void render(GuiGraphics g, int mx, int my, float dt) {
            super.render(g, mx, my, dt);
            g.drawCenteredString(this.font, this.title, this.width / 2, 16, 0xFFFFFF);
            g.drawCenteredString(this.font, Component.translatable(noteKey), this.width / 2, 34, 0xA0A0A0);
            int y = 56;
            for (String k : headings) {
                g.drawCenteredString(this.font, Component.translatable(k), this.width / 2, y, 0xE0E0E0);
                y += 14;
            }
        }
    }
}
