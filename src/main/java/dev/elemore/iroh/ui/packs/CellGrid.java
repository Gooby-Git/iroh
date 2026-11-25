package dev.elemore.iroh.ui.packs;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * UI-PACKS: a small scrolling grid of clickable cells shared by the shader pack list (one column) and a pack's option
 * screens (one to four columns). Cells draw a label on the left and a value on the right; a slider cell also draws its
 * fill and follows a mouse drag. Plain GuiGraphics calls, no Iroh widget classes.
 */
final class CellGrid {

    abstract static class Cell {
        Component label = Component.empty();
        boolean active = true;
        boolean selected;

        /** right-aligned value text, may be empty */
        Component value() { return Component.empty(); }

        /** text colour of the label */
        int color() { return active ? 0xFFFFFF : 0x808080; }

        /** a marker drawn before the label (a warning sign), may be empty */
        Component marker() { return Component.empty(); }

        int markerColor() { return 0xFFD040; }

        /** 0..1 for a slider fill, negative for none */
        double fraction() { return -1; }

        void click(int button) {}

        void drag(double fraction) {}

        List<Component> tooltip() { return List.of(); }

        boolean gap() { return false; }
    }

    private final List<Cell> cells = new ArrayList<>();
    int x, y, width, height, columns = 1;
    final int cellHeight;
    private double scroll;
    private Cell pressed;
    private int pressedButton;

    CellGrid(int cellHeight) {
        this.cellHeight = cellHeight;
    }

    void layout(int x, int y, int width, int height, int columns) {
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
        this.columns = Math.max(1, columns);
        clamp();
    }

    void setCells(List<Cell> c) {
        cells.clear();
        cells.addAll(c);
        scroll = 0;
    }

    List<Cell> cells() {
        return cells;
    }

    private int cellWidth() {
        return (width - 6 - (columns - 1) * 4) / columns;
    }

    private int rows() {
        return (cells.size() + columns - 1) / columns;
    }

    private int contentHeight() {
        return rows() * (cellHeight + 2);
    }

    private void clamp() {
        scroll = Math.max(0, Math.min(scroll, Math.max(0, contentHeight() - height)));
    }

    private int cellX(int i) {
        return x + (i % columns) * (cellWidth() + 4);
    }

    private int cellY(int i) {
        return y + (i / columns) * (cellHeight + 2) - (int) scroll;
    }

    Cell at(double mx, double my) {
        if (mx < x || mx >= x + width || my < y || my >= y + height)
            return null;
        for (int i = 0; i < cells.size(); i++) {
            int cx = cellX(i), cy = cellY(i);
            if (mx >= cx && mx < cx + cellWidth() && my >= cy && my < cy + cellHeight)
                return cells.get(i);
        }
        return null;
    }

    private int indexOf(Cell c) {
        return cells.indexOf(c);
    }

    void render(GuiGraphics g, int mx, int my) {
        Font font = Minecraft.getInstance().font;
        g.enableScissor(x, y, x + width, y + height);
        Cell hover = at(mx, my);
        int w = cellWidth();
        for (int i = 0; i < cells.size(); i++) {
            Cell c = cells.get(i);
            if (c.gap())
                continue;
            int cx = cellX(i), cy = cellY(i);
            if (cy + cellHeight < y || cy > y + height)
                continue;
            int bg = c.selected ? 0xB0305080 : c == hover && c.active ? 0xA0404040 : 0x90202020;
            g.fill(cx, cy, cx + w, cy + cellHeight, bg);
            double f = c.fraction();
            if (f >= 0)
                g.fill(cx, cy + cellHeight - 3, cx + (int) ((w) * f), cy + cellHeight - 1, 0xFF60A0E0);
            int tx = cx + 6;
            int ty = cy + (cellHeight - 8) / 2;
            Component marker = c.marker();
            if (!marker.getString().isEmpty()) {
                g.drawString(font, marker, tx, ty, c.markerColor());
                tx += font.width(marker) + 4;
            }
            String val = c.value().getString();
            int valW = val.isEmpty() ? 0 : font.width(val) + 12;
            String label = font.plainSubstrByWidth(c.label.getString(), Math.max(8, w - 12 - valW - (tx - cx - 6)));
            g.drawString(font, label, tx, ty, c.color());
            if (!val.isEmpty())
                g.drawString(font, val, cx + w - 6 - font.width(val), ty, c.active ? 0xE0E060 : 0x808080);
        }
        g.disableScissor();
        // scroll bar
        if (contentHeight() > height) {
            int barH = Math.max(12, height * height / contentHeight());
            int barY = y + (int) ((height - barH) * (scroll / (contentHeight() - height)));
            g.fill(x + width - 4, barY, x + width - 1, barY + barH, 0xA0FFFFFF);
        }
    }

    /** the hovered cell's tooltip lines, empty when none */
    List<Component> tooltipAt(double mx, double my) {
        Cell c = at(mx, my);
        return c == null ? List.of() : c.tooltip();
    }

    boolean mouseClicked(double mx, double my, int button) {
        Cell c = at(mx, my);
        if (c == null || !c.active || c.gap())
            return false;
        pressed = c;
        pressedButton = button;
        c.click(button);
        if (c.fraction() >= 0)
            c.drag(fractionAt(c, mx));
        return true;
    }

    boolean mouseDragged(double mx) {
        if (pressed == null || pressed.fraction() < 0 || pressedButton != 0)
            return false;
        pressed.drag(fractionAt(pressed, mx));
        return true;
    }

    boolean mouseReleased() {
        boolean was = pressed != null;
        pressed = null;
        return was;
    }

    private double fractionAt(Cell c, double mx) {
        int cx = cellX(Math.max(0, indexOf(c)));
        return Math.max(0, Math.min(1, (mx - cx) / (double) cellWidth()));
    }

    boolean mouseScrolled(double mx, double my, double dy) {
        if (mx < x || mx >= x + width || my < y || my >= y + height)
            return false;
        scroll -= dy * (cellHeight + 2);
        clamp();
        return true;
    }
}
