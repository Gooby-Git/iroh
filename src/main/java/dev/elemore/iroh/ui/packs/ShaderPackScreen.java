package dev.elemore.iroh.ui.packs;

import dev.elemore.iroh.config.IrohOptions;
import dev.elemore.iroh.lod.LodFeature;
import dev.elemore.iroh.shaderpack.PackCapability;
import dev.elemore.iroh.shaderpack.StandardMacros;
import dev.elemore.iroh.shaderpack.ui.PackListModel;
import dev.elemore.iroh.shaderpack.ui.PackScanner;
import dev.elemore.iroh.shaderpack.ui.PackSelection;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.vulkanmod.Initializer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * UI-PACKS: the "Shader Settings" screen (rendering level Off / GLSL): the shader pack list in the style of Iris's.
 * Each pack shows its capability verdict (a warning sign and a tooltip with the reasons; a refused pack is greyed and
 * cannot be chosen), "None" comes first, a pack can be added by dropping a .zip or a folder on the window, and the
 * pack's own option screens open from the Pack options button. Apply / Done write {@code config/iroh.json} and push the
 * choice into the pack runtime ({@link PackSelection#apply}); Escape leaves without changes.
 */
public final class ShaderPackScreen extends Screen {

    private final Screen parent;
    private final Path dir;
    private final CellGrid grid = new CellGrid(22);
    private volatile List<PackCapability.Entry> entries = List.of();
    private volatile boolean scanning = true;
    private volatile String notice = "";
    private volatile int scanGeneration;
    private String pending;
    private PackListModel model;
    private Button optionsButton, applyButton;

    public ShaderPackScreen(Screen parent) {
        super(Component.translatable("iroh.packs.title"));
        this.parent = parent;
        this.dir = PackSelection.packsDir(Minecraft.getInstance().gameDirectory.toPath());
        this.pending = Initializer.CONFIG.shaderPack == null || Initializer.CONFIG.shaderPack.isBlank() ? null : Initializer.CONFIG.shaderPack;
    }

    @Override
    protected void init() {
        int listW = Math.min(420, this.width - 40);
        int x = (this.width - listW) / 2;
        grid.layout(x, 36, listW, this.height - 36 - 62, 1);
        int bw = (listW - 4) / 2;
        this.addRenderableWidget(Button.builder(Component.translatable("iroh.packs.openFolder"), b -> openFolder())
                .bounds(x, this.height - 56, bw, 20).build());
        optionsButton = this.addRenderableWidget(Button.builder(Component.translatable("iroh.packs.options"), b -> openOptions())
                .bounds(x + bw + 4, this.height - 56, bw, 20).build());
        applyButton = this.addRenderableWidget(Button.builder(Component.translatable("iroh.buttons.apply"), b -> apply())
                .bounds(x, this.height - 30, bw, 20).build());
        this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> {
            apply();
            this.minecraft.setScreen(parent);
        }).bounds(x + bw + 4, this.height - 30, bw, 20).build());
        rebuild();
        if (entries.isEmpty() && scanning)
            startScan();
    }

    private void startScan() {
        int gen = ++scanGeneration;
        scanning = true;
        StandardMacros.Env env = StandardMacros.Env.defaults().withLod(LodFeature.active(), System.getProperty("iroh.pack.lodPath", "auto"));
        Thread t = new Thread(() -> {
            List<PackCapability.Entry> acc = new ArrayList<>();
            try {
                PackScanner.scan(dir, env, e -> {
                    if (gen != scanGeneration)
                        return;
                    acc.add(e);
                    entries = List.copyOf(acc);
                });
            } catch (RuntimeException e) {
                notice = e.toString();
            } finally {
                if (gen == scanGeneration)
                    scanning = false;
            }
        }, "Iroh pack scan");
        t.setDaemon(true);
        t.start();
    }

    private List<PackCapability.Entry> shown;

    private void rebuild() {
        shown = entries;
        model = PackListModel.build(shown, pending);
        List<CellGrid.Cell> cells = new ArrayList<>();
        for (PackListModel.Row r : model.rows())
            cells.add(new PackCell(r));
        grid.setCells(cells);
    }

    private final class PackCell extends CellGrid.Cell {
        final PackListModel.Row row;

        PackCell(PackListModel.Row row) {
            this.row = row;
            this.label = row.isNone() ? Component.translatable("iroh.packs.none") : Component.literal(row.label());
            this.active = row.selectable();
            this.selected = row.selected();
        }

        @Override Component marker() {
            if (row.refused()) return Component.literal("x");
            if (row.warns()) return Component.literal("!");
            return Component.empty();
        }

        @Override int markerColor() {
            return row.refused() ? 0xFF6060 : 0xFFD040;
        }

        @Override Component value() {
            return row.selected() && !row.isNone() ? Component.translatable("iroh.packs.selected") : Component.empty();
        }

        @Override void click(int button) {
            if (button != 0 || !row.selectable())
                return;
            pending = row.id();
            model = model.select(pending);
            for (CellGrid.Cell c : grid.cells())
                c.selected = ((PackCell) c).row.id() == null ? pending == null : ((PackCell) c).row.id().equals(pending);
        }

        @Override List<Component> tooltip() {
            List<Component> t = new ArrayList<>();
            if (row.isNone()) {
                t.add(Component.translatable("iroh.packs.none.tooltip"));
            } else if (row.refused()) {
                t.add(Component.translatable("iroh.packs.refused").withStyle(ChatFormatting.RED));
                for (String n : row.notes()) t.add(Component.literal(n).withStyle(ChatFormatting.GRAY));
            } else if (row.warns()) {
                t.add(Component.translatable("iroh.packs.warnings").withStyle(ChatFormatting.YELLOW));
                for (String n : row.notes()) t.add(Component.literal(n).withStyle(ChatFormatting.GRAY));
            } else {
                t.add(Component.translatable("iroh.packs.supported").withStyle(ChatFormatting.GREEN));
            }
            return t;
        }

        @Override int color() {
            return row.refused() ? 0x808080 : 0xFFFFFF;
        }
    }

    private void apply() {
        Initializer.CONFIG.shaderPack = Initializer.CONFIG.shaderPack == null ? "" : Initializer.CONFIG.shaderPack;
        PackSelection.select(Initializer.CONFIG, pending);
        IrohOptions.save();
        notice = PackSelection.apply(Initializer.CONFIG, dir);
    }

    private void openFolder() {
        try {
            Files.createDirectories(dir);
        } catch (java.io.IOException ignored) {
        }
        Util.getPlatform().openFile(dir.toFile());
    }

    private void openOptions() {
        if (pending == null)
            return;
        this.minecraft.setScreen(new PackOptionsScreen(this, dir.resolve(pending)));
    }

    /** drag and drop of .zip files and pack folders onto the window */
    @Override
    public void onFilesDrop(List<Path> files) {
        Thread t = new Thread(() -> {
            List<String> added = PackSelection.add(dir, files);
            notice = added.isEmpty() ? Component.translatable("iroh.packs.dropRefused").getString()
                    : Component.translatable("iroh.packs.added", String.join(", ", added)).getString();
            if (!added.isEmpty())
                startScan();
        }, "Iroh pack add");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void render(GuiGraphics g, int mx, int my, float dt) {
        if (shown != entries)
            rebuild();
        // Screen.render (1.21.1) itself calls renderBackground (menu blur) before the widgets: call it FIRST and draw
        // everything else after, or a second blur runs over the title and list (FIX-MENUBLUR)
        optionsButton.active = pending != null;
        super.render(g, mx, my, dt);
        g.drawCenteredString(this.font, this.title, this.width / 2, 14, 0xFFFFFF);
        grid.render(g, mx, my);
        if (entries.isEmpty() && !scanning)
            g.drawCenteredString(this.font, Component.translatable("iroh.packs.empty"), this.width / 2, 70, 0xA0A0A0);
        else if (scanning)
            g.drawCenteredString(this.font, Component.translatable("iroh.packs.scanning"), this.width / 2, 24, 0xA0A0A0);
        if (!notice.isEmpty())
            g.drawCenteredString(this.font, notice, this.width / 2, this.height - 12, 0xA0A0A0);
        List<Component> tip = grid.tooltipAt(mx, my);
        if (!tip.isEmpty())
            g.renderComponentTooltip(this.font, tip, mx, my);
    }

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        return grid.mouseClicked(mx, my, button) || super.mouseClicked(mx, my, button);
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
        scanGeneration++;
        this.minecraft.setScreen(parent);
    }
}
