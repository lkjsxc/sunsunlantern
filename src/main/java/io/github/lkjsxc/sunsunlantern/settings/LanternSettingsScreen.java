package io.github.lkjsxc.sunsunlantern.settings;

import io.github.lkjsxc.sunsunlantern.settings.LanternOptions.Preset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.client.gui.ComponentPath;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.navigation.FocusNavigationEvent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.FormattedCharSequence;

/**
 * Groups on the left, their rows on the right, and the description of whatever is pointed at or focused below.
 * Every row keeps its capability note visible, and an unavailable row stays listed with its reason.
 */
final class LanternSettingsScreen extends Screen {
    static final Component TITLE = text("title");

    private static final int WHITE = 0xFFFFFFFF;
    private static final int MUTED = 0xFFB9B9B9;
    private static final int DIM = 0xFF858585;
    private static final int ACCENT = 0xFFFFC76B;
    private static final int WARNING = 0xFFE9A94F;
    private static final int PANEL = 0xB0000000;
    private static final int SELECTED = 0x38FFFFFF;
    private static final int HOVERED = 0x1CFFFFFF;

    private static final int MAX_WIDTH = 440;
    private static final int TAB_HEIGHT = 20;
    private static final int ROW_HEIGHT = 24;
    private static final int ROW_STEP = ROW_HEIGHT + 2;
    private static final int ROW_SLOTS = 4;
    private static final int PAD = 3;
    private static final int GAP = 4;
    private static final int DETAIL_HEIGHT = 74;

    private final Screen parent;
    private final List<GroupTab> tabs = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();
    private Group group = Group.QUALITY;
    private Button reset;
    private Button done;
    private int left;
    private int paneTop;
    private int paneHeight;
    private int sideWidth;
    private int rightX;
    private int rightWidth;
    private int detailY;

    LanternSettingsScreen(Screen parent) {
        super(TITLE);
        this.parent = parent;
    }

    @Override
    protected void init() {
        tabs.clear();
        rows.clear();
        for (Group value : Group.values()) {
            tabs.add(addRenderableWidget(new GroupTab(value)));
        }

        for (Preset preset : List.of(Preset.FULL, Preset.FAST, Preset.OFF)) {
            boolean advancedOnly = preset == Preset.FULL;
            rows.add(new Row(Group.QUALITY, preset.label(), null, () -> LanternOptions.preset() == preset,
                () -> text(presetNote(preset)), preset::description, advancedOnly,
                reverse -> LanternOptions.setPreset(preset)));
        }
        // Custom is a state the other two groups produce, so it is shown but never pressed.
        rows.add(new Row(Group.QUALITY, Preset.CUSTOM.label(), null, () -> LanternOptions.preset() == Preset.CUSTOM,
            () -> text("needs.custom"), Preset.CUSTOM::description, false, null));

        // The same saved setting runs multi-bounce lighting where the renderer can, and one bounce elsewhere.
        String bounce = LanternOptions.multiBounceSupported() ? "multi"
            : LanternOptions.advancedLightingSupported() ? "forced" : "single";
        rows.add(new Row(Group.LIGHT, text("bounce"),
            () -> text(LanternOptions.bounceEnabled() ? "on" : "preset.off"), null,
            () -> text("needs.bounce_" + bounce),
            () -> text("bounce.tooltip." + bounce), false,
            reverse -> LanternOptions.setBounce(!LanternOptions.bounceEnabled())));
        rows.add(toggle(Group.LIGHT, "direct", "needs.frame", true, LanternOptions::directEnabled,
            LanternOptions::setDirect));
        rows.add(new Row(Group.LIGHT, text("torch_light"), () -> LanternOptions.torchLight().label(), null,
            () -> text("needs.frame"), () -> text("torch_light.tooltip"), true,
            reverse -> LanternOptions.setTorchLight(next(TorchLightMode.values(), LanternOptions.torchLight(), reverse))));

        rows.add(toggle(Group.SKY_WATER, "sky", "needs.frame", true, LanternOptions::skyEnabled,
            LanternOptions::setSky));
        rows.add(new Row(Group.SKY_WATER, text("water"), () -> LanternOptions.water().label(), null,
            () -> text("needs.frame"), () -> text("water.tooltip." + LanternOptions.water().key()), true,
            reverse -> LanternOptions.setWater(next(WaterMode.values(), LanternOptions.water(), reverse))));
        rows.add(toggle(Group.SKY_WATER, "wet_ground", "needs.rain", true, LanternOptions::wetGroundEnabled,
            LanternOptions::setWetGround));
        rows.add(toggle(Group.SKY_WATER, "anti_aliasing", "needs.frame", true, LanternOptions::antiAliasingEnabled,
            LanternOptions::setAntiAliasing));
        rows.forEach(this::addRenderableWidget);

        reset = addRenderableWidget(Button.builder(text("reset"), button -> LanternOptions.reset())
            .width(Math.max(120, font.width(text("reset")) + 16)).build());
        done = addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> onClose()).width(80).build());
        repositionElements();
        select(group);
    }

    private Row toggle(Group owner, String name, String note, boolean advancedOnly, BooleanSupplier enabled,
                       Consumer<Boolean> apply) {
        return new Row(owner, text(name), () -> text(enabled.getAsBoolean() ? "on" : "preset.off"), null,
            () -> text(note), () -> text(name + ".tooltip"), advancedOnly,
            reverse -> apply.accept(!enabled.getAsBoolean()));
    }

    private static String presetNote(Preset preset) {
        if (preset == Preset.FAST && !LanternOptions.advancedLightingSupported()) {
            return "needs.fast_26_2";
        }
        return "needs." + preset.name().toLowerCase(Locale.ROOT);
    }

    private static <T> T next(T[] values, T current, boolean reverse) {
        int index = List.of(values).indexOf(current) + (reverse ? values.length - 1 : 1);
        return values[index % values.length];
    }

    /** Why a row cannot be changed here, or null when it can. */
    private static Component unavailable(boolean advancedOnly) {
        if (LanternOptions.shadersInstalled()) {
            return Component.translatable("sunsunlantern.settings.unavailable.shader", LanternOptions.shaderRenderer());
        }
        return advancedOnly && !LanternOptions.advancedLightingSupported() ? text("unavailable.advanced") : null;
    }

    private void select(Group next) {
        group = next;
        for (Row row : rows) {
            row.visible = row.owner == next;
        }
    }

    @Override
    protected void repositionElements() {
        int total = Math.min(width - 16, MAX_WIDTH);
        left = (width - total) / 2;
        int top = 26;
        int bottom = height - 30;
        paneHeight = Math.min(bottom - top, 2 * PAD + ROW_SLOTS * ROW_STEP - 2 + GAP + DETAIL_HEIGHT);
        paneTop = top + (bottom - top - paneHeight) / 2;

        int widest = 0;
        for (GroupTab tab : tabs) {
            widest = Math.max(widest, font.width(tab.getMessage()));
        }
        sideWidth = Math.max(60, Math.min(widest + 18 + 2 * PAD, total / 3));
        rightX = left + sideWidth + GAP;
        rightWidth = total - sideWidth - GAP;
        detailY = paneTop + 2 * PAD + ROW_SLOTS * ROW_STEP - 2 + GAP;

        for (int i = 0; i < tabs.size(); i++) {
            tabs.get(i).setRectangle(sideWidth - 2 * PAD, TAB_HEIGHT, left + PAD, paneTop + PAD + i * (TAB_HEIGHT + 2));
        }
        int[] slot = new int[Group.values().length];
        for (Row row : rows) {
            int index = slot[row.owner.ordinal()]++;
            row.setRectangle(rightWidth - 2 * PAD, ROW_HEIGHT, rightX + PAD, paneTop + PAD + index * ROW_STEP);
        }
        int buttons = reset.getWidth() + 6 + done.getWidth();
        reset.setPosition((width - buttons) / 2, height - 25);
        done.setPosition(reset.getRight() + 6, height - 25);
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractBackground(graphics, mouseX, mouseY, partialTick);
        int paneBottom = paneTop + paneHeight;
        graphics.fill(left, paneTop, left + sideWidth, paneBottom, PANEL);
        graphics.fill(rightX, paneTop, rightX + rightWidth, detailY - GAP, PANEL);
        graphics.fill(rightX, detailY, rightX + rightWidth, paneBottom, PANEL);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        graphics.centeredText(font, title, width / 2, 10, WHITE);

        Component heading = group.label();
        Component body = groupHint();
        int bodyColor = unavailable(false) != null ? WARNING : MUTED;
        Row shown = null;
        for (Row row : rows) {
            if (row.visible && (row.isHovered() || shown == null && row.isFocused())) {
                shown = row;
            }
        }
        if (shown != null) {
            heading = shown.label;
            body = shown.detail.get();
            bodyColor = MUTED;
        }
        int x = rightX + PAD + 4;
        int y = detailY + 5;
        int bottom = paneTop + paneHeight - 2;
        graphics.text(font, heading, x, y, ACCENT);
        y += font.lineHeight + 3;
        for (FormattedCharSequence line : font.split(body, rightWidth - 2 * PAD - 8)) {
            if (y + font.lineHeight > bottom) {
                break;
            }
            graphics.text(font, line, x, y, bodyColor, false);
            y += font.lineHeight + 1;
        }
    }

    private Component groupHint() {
        if (LanternOptions.shadersInstalled()) {
            return Component.translatable("sunsunlantern.settings.disabled.shader", LanternOptions.shaderRenderer());
        }
        if (!LanternOptions.advancedLightingSupported()) {
            return text("disabled.advanced");
        }
        return text("group." + group.key() + ".hint");
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    private FormattedCharSequence fit(Component value, int maxWidth) {
        if (font.width(value) <= maxWidth) {
            return value.getVisualOrderText();
        }
        FormattedText cut = font.substrByWidth(value, Math.max(0, maxWidth - font.width("...")));
        return Language.getInstance().getVisualOrder(FormattedText.composite(cut, FormattedText.of("...")));
    }

    private static Component text(String key) {
        return Component.translatable("sunsunlantern.settings." + key);
    }

    private enum Group {
        QUALITY, LIGHT, SKY_WATER;

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        Component label() {
            return text("group." + key());
        }
    }

    private final class GroupTab extends AbstractButton {
        private final Group target;

        GroupTab(Group target) {
            super(0, 0, 0, TAB_HEIGHT, target.label());
            this.target = target;
        }

        @Override
        public void onPress(InputWithModifiers input) {
            select(target);
        }

        // Tab stops only at the open group, so its rows stay reachable; the arrow keys move between groups.
        @Override
        public ComponentPath nextFocusPath(FocusNavigationEvent event) {
            if (event instanceof FocusNavigationEvent.TabNavigation && group != target) {
                return null;
            }
            return super.nextFocusPath(event);
        }

        // Arrow focus shows the group at once, as a tab list does.
        @Override
        public void setFocused(boolean focused) {
            super.setFocused(focused);
            if (focused) {
                select(target);
            }
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
            boolean current = group == target;
            if (current || isHovered()) {
                graphics.fill(getX(), getY(), getRight(), getBottom(), current ? SELECTED : HOVERED);
            }
            if (current) {
                graphics.fill(getX(), getY(), getX() + 2, getBottom(), ACCENT);
            }
            if (isFocused()) {
                graphics.outline(getX(), getY(), getWidth(), getHeight(), WHITE);
            }
            graphics.text(font, fit(getMessage(), getWidth() - 12), getX() + 8, getY() + (getHeight() - 8) / 2,
                current ? WHITE : MUTED);
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput output) {
            defaultButtonNarrationText(output);
        }
    }

    /** A setting or preset: name and value on the first line, what it needs on the second. */
    private final class Row extends AbstractButton {
        private final Group owner;
        private final Component label;
        private final Supplier<Component> value;
        private final BooleanSupplier chosen;
        private final Supplier<Component> note;
        private final Supplier<Component> detail;
        private final boolean advancedOnly;
        private final Consumer<Boolean> press;

        Row(Group owner, Component label, Supplier<Component> value, BooleanSupplier chosen, Supplier<Component> note,
            Supplier<Component> detail, boolean advancedOnly, Consumer<Boolean> press) {
            super(0, 0, 0, ROW_HEIGHT, label);
            this.owner = owner;
            this.label = label;
            this.value = value;
            this.chosen = chosen;
            this.note = note;
            this.detail = detail;
            this.advancedOnly = advancedOnly;
            this.press = press;
            this.active = press != null && unavailable(advancedOnly) == null;
        }

        @Override
        public void onPress(InputWithModifiers input) {
            press.accept(input.hasShiftDown());
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
            Component reason = unavailable(advancedOnly);
            boolean selected = chosen != null && chosen.getAsBoolean();
            boolean lit = reason == null && (press != null || selected);
            if (selected || isHovered() && active) {
                graphics.fill(getX(), getY(), getRight(), getBottom(), selected ? SELECTED : HOVERED);
            }
            if (isFocused()) {
                graphics.outline(getX(), getY(), getWidth(), getHeight(), WHITE);
            }

            int textX = getX() + 6;
            int end = getRight() - 6;
            if (chosen != null) {
                int boxY = getY() + 4;
                graphics.outline(textX, boxY, 7, 7, lit ? WHITE : DIM);
                if (selected) {
                    graphics.fill(textX + 2, boxY + 2, textX + 5, boxY + 5, ACCENT);
                }
                textX += 12;
            } else {
                Component current = value.get();
                boolean off = reason != null || current.getString().equals(text("preset.off").getString());
                end -= font.width(current);
                graphics.text(font, current, end, getY() + 8, reason != null ? DIM : off ? MUTED : ACCENT);
                end -= 8;
            }
            graphics.text(font, fit(label, end - textX), textX, getY() + 3, lit ? WHITE : DIM);
            graphics.text(font, fit(reason != null ? reason : note.get(), end - textX), textX, getY() + 13,
                reason != null ? WARNING : lit ? MUTED : DIM, false);
        }

        @Override
        protected MutableComponent createNarrationMessage() {
            Component reason = unavailable(advancedOnly);
            MutableComponent message = label.copy();
            if (value != null) {
                message.append(": ").append(value.get());
            }
            return message.append(". ").append(reason != null ? reason : note.get()).append(". ").append(detail.get());
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput output) {
            defaultButtonNarrationText(output);
        }
    }
}
