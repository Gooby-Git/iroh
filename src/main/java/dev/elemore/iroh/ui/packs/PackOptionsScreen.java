package dev.elemore.iroh.ui.packs;

import dev.elemore.iroh.shaderpack.OptionModel.Option;
import dev.elemore.iroh.shaderpack.ui.PackOptionsModel;
import dev.elemore.iroh.shaderpack.ui.PackSelection;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.vulkanmod.Initializer;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * UI-PACKS: one pack's option screens: the screens, sliders, toggles and profiles of its shaders.properties
 * ({@link PackOptionsModel}). Click an option to step to the next value (right click: back), drag a slider, open a
 * sub-screen, cycle the profile row. Done writes {@code <pack>.txt} next to the pack (what the pack loader reads) and
 * reloads the pack if it is the one running; Escape discards the changes.
 */
public final class PackOptionsScreen extends Screen {

    private final Screen parent;
    private final Path pack;
    private final CellGrid grid = new CellGrid(22);
    private final Deque<String> path = new ArrayDeque<>();
    private PackOptionsModel model;
    private String error;
    private Button back;

    PackOptionsScreen(Screen parent, Path pack) {
        super(Component.translatable("iroh.packs.optionsTitle", PackSelection.packDisplayName(pack)));
        this.parent = parent;
        this.pack = pack;
        try {
            this.model = PackOptionsModel.load(pack);
        } catch (IOException | RuntimeException e) {
            this.error = String.valueOf(e.getMessage());
        }
        path.push("");
    }

    @Override
    protected void init() {
        int listW = Math.min(520, this.width - 40);
        int x = (this.width - listW) / 2;
        int bw = (listW - 8) / 3;
        back = this.addRenderableWidget(Button.builder(Component.translatable("iroh.packs.back"), b -> {
            if (path.size() > 1) {
                path.pop();
                refill();
            }
        }).bounds(x, this.height - 30, bw, 20).build());
        this.addRenderableWidget(Button.builder(Component.translatable("iroh.packs.reset"), b -> {
            if (model != null) {
                model.resetAll();
                refill();
            }
        }).bounds(x + bw + 4, this.height - 30, bw, 20).build());
        this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> saveAndClose())
                .bounds(x + 2 * (bw + 4), this.height - 30, bw, 20).build());
        grid.layout(x, 36, listW, this.height - 36 - 40, 1);
        refill();
    }

    private void refill() {
        if (model == null)
            return;
        String screen = path.peek();
        List<CellGrid.Cell> cells = new ArrayList<>();
        for (PackOptionsModel.Item item : model.items(screen)) {
            switch (item) {
                case PackOptionsModel.OptionItem o -> cells.add(new OptionCell(o));
                case PackOptionsModel.LinkItem l -> cells.add(new LinkCell(l.screen()));
                case PackOptionsModel.ProfileItem p -> cells.add(new ProfileCell());
                case PackOptionsModel.EmptyItem e -> cells.add(new CellGrid.Cell() { @Override boolean gap() { return true; } });
            }
        }
        grid.setCells(cells);
        grid.layout(grid.x, grid.y, grid.width, grid.height, model.columns(screen));
    }

    private final class OptionCell extends CellGrid.Cell {
        final Option opt;
        final boolean slider;

        OptionCell(PackOptionsModel.OptionItem item) {
            this.opt = item.option();
            this.slider = item.slider();
            this.label = Component.literal(model.label(opt));
            this.active = !opt.ambiguous;
        }

        @Override Component value() {
            return Component.literal(model.valueLabel(opt, model.value(opt)));
        }

        @Override int color() {
            return !active ? 0x808080 : model.isDefault(opt) ? 0xFFFFFF : 0xFFE080;
        }

        @Override double fraction() {
            if (!slider) return -1;
            List<String> v = model.valuesOf(opt);
            return v.size() < 2 ? 0 : v.indexOf(model.value(opt)) / (double) (v.size() - 1);
        }

        @Override void click(int button) {
            if (slider) return;
            if (button == 0) model.step(opt, 1);
            else if (button == 1) model.step(opt, -1);
        }

        @Override void drag(double f) {
            List<String> v = model.valuesOf(opt);
            model.set(opt, v.get((int) Math.round(f * (v.size() - 1))));
        }

        @Override List<Component> tooltip() {
            List<Component> t = new ArrayList<>();
            t.add(Component.literal(model.label(opt)));
            String c = model.comment(opt);
            if (!c.isEmpty()) t.add(Component.literal(c).withStyle(net.minecraft.ChatFormatting.GRAY));
            if (opt.ambiguous) t.add(Component.translatable("iroh.packs.ambiguous").withStyle(net.minecraft.ChatFormatting.RED));
            else if (!model.isDefault(opt))
                t.add(Component.translatable("iroh.packs.default", model.valueLabel(opt, opt.defaultValue)).withStyle(net.minecraft.ChatFormatting.DARK_GRAY));
            return t;
        }
    }

    private final class LinkCell extends CellGrid.Cell {
        final String screen;

        LinkCell(String screen) {
            this.screen = screen;
            this.label = Component.literal(model.screenLabel(screen));
        }

        @Override Component value() { return Component.literal(">"); }

        @Override void click(int button) {
            if (button != 0) return;
            path.push(screen);
            refill();
        }
    }

    private final class ProfileCell extends CellGrid.Cell {
        ProfileCell() {
            this.label = Component.translatable("iroh.packs.profile");
        }

        @Override Component value() {
            String p = model.currentProfile();
            return p == null ? Component.translatable("iroh.packs.profile.custom") : Component.literal(model.profileLabel(p));
        }

        @Override void click(int button) {
            if (button == 0) model.stepProfile(1);
            else if (button == 1) model.stepProfile(-1);
        }
    }

    private void saveAndClose() {
        if (model != null) {
            try {
                model.save(pack);
                Path active = PackSelection.plan(Initializer.CONFIG, pack.getParent()).path();
                if (pack.equals(active))
                    dev.elemore.iroh.shaderpack.runtime.PackRuntime.reload();
            } catch (IOException e) {
                dev.elemore.iroh.config.IrohOptions.LOGGER.warn("Could not save {}: {}", pack, e.toString());
            }
        }
        this.minecraft.setScreen(parent);
    }

    @Override
    public void render(GuiGraphics g, int mx, int my, float dt) {
        // Screen.render already runs renderBackground (blur): call super first (FIX-MENUBLUR)
        back.active = path.size() > 1;
        super.render(g, mx, my, dt);
        Component title = path.size() > 1 && model != null ? Component.literal(model.screenLabel(path.peek())) : this.title;
        g.drawCenteredString(this.font, title, this.width / 2, 14, 0xFFFFFF);
        if (error != null)
            g.drawCenteredString(this.font, Component.translatable("iroh.packs.optionsFailed", error), this.width / 2, 60, 0xFF6060);
        else if (model != null && !model.hasOptions())
            g.drawCenteredString(this.font, Component.translatable("iroh.packs.noOptions"), this.width / 2, 60, 0xA0A0A0);
        grid.render(g, mx, my);
        List<Component> tip = grid.tooltipAt(mx, my);
        if (!tip.isEmpty())
            g.renderComponentTooltip(this.font, tip, mx, my);
    }

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        return grid.mouseClicked(mx, my, button) || super.mouseClicked(mx, my, button);
    }

    @Override
    public boolean mouseDragged(double mx, double my, int button, double dx, double dy) {
        return grid.mouseDragged(mx) || super.mouseDragged(mx, my, button, dx, dy);
    }

    @Override
    public boolean mouseReleased(double mx, double my, int button) {
        grid.mouseReleased();
        return super.mouseReleased(mx, my, button);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double sx, double sy) {
        return grid.mouseScrolled(mx, my, sy) || super.mouseScrolled(mx, my, sx, sy);
    }

    @Override
    public void onClose() {
        if (path.size() > 1) {
            path.pop();
            refill();
        } else {
            this.minecraft.setScreen(parent);
        }
    }
}
