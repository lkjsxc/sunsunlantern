package io.github.lkjsxc.sunsunlantern.settings;

import io.github.lkjsxc.sunsunlantern.settings.LanternOptions.Preset;
import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

final class LanternSettingsScreen extends Screen {
    static final Component TITLE = text("title");

    private final Screen parent;
    private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this);
    private CycleButton<Preset> preset;
    private MultiLineTextWidget presetDescription;
    private CycleButton<Boolean> bounce;
    private CycleButton<Boolean> direct;
    private CycleButton<Boolean> sky;
    private CycleButton<WaterMode> water;
    private CycleButton<TorchLightMode> torchLight;
    private CycleButton<Boolean> wetGround;

    LanternSettingsScreen(Screen parent) {
        super(TITLE);
        this.parent = parent;
    }

    @Override
    protected void init() {
        layout.removeChildren();
        layout.addTitleHeader(title, font);
        var rows = layout.addToContents(LinearLayout.vertical().spacing(5));
        int rowWidth = Math.min(width - 16, 410);
        preset = rows.addChild(CycleButton.builder(Preset::label, LanternOptions.preset())
            .withValues(LanternOptions.availablePresets())
            .create(0, 0, rowWidth, 20, text("preset"), (button, value) -> {
                LanternOptions.setPreset(value);
                refreshValues();
            }));
        boolean shaderBlocked = LanternOptions.shadersInstalled();
        preset.active = !shaderBlocked;
        presetDescription = shaderBlocked ? null : addNote(rows, rowWidth, LanternOptions.preset().description());

        rows.addChild(new StringWidget(text("lighting"), font), position -> position.paddingTop(5));
        bounce = addToggle(rows, rowWidth, "bounce", LanternOptions.bounceEnabled(), !shaderBlocked,
            LanternOptions::setBounce);
        boolean advancedLighting = LanternOptions.advancedLightingSupported();
        direct = addToggle(rows, rowWidth, "direct", LanternOptions.directEnabled(),
            !shaderBlocked && advancedLighting, LanternOptions::setDirect);
        sky = addToggle(rows, rowWidth, "sky", LanternOptions.skyEnabled(),
            !shaderBlocked && advancedLighting, LanternOptions::setSky);
        if (advancedLighting) {
            torchLight = rows.addChild(CycleButton.builder(TorchLightMode::label, LanternOptions.torchLight())
                .withValues(TorchLightMode.values())
                .withTooltip(value -> Tooltip.create(text("torch_light.tooltip")))
                .create(0, 0, rowWidth, 20, text("torch_light"), (button, value) -> {
                    LanternOptions.setTorchLight(value);
                    refreshValues();
                }));
            torchLight.active = !shaderBlocked;
            water = rows.addChild(CycleButton.builder(WaterMode::label, LanternOptions.water())
                .withValues(WaterMode.values())
                .withTooltip(value -> Tooltip.create(text("water.tooltip." + value.key())))
                .create(0, 0, rowWidth, 20, text("water"), (button, value) -> {
                    LanternOptions.setWater(value);
                    refreshValues();
                }));
            water.active = !shaderBlocked;
            wetGround = addToggle(rows, rowWidth, "wet_ground", LanternOptions.wetGroundEnabled(),
                !shaderBlocked, LanternOptions::setWetGround);
        }
        if (shaderBlocked) {
            addNote(rows, rowWidth,
                Component.translatable("sunsunlantern.settings.disabled.shader", LanternOptions.shaderRenderer()));
        }
        if (!advancedLighting) {
            addNote(rows, rowWidth, text("disabled.advanced"));
        }

        var footer = layout.addToFooter(LinearLayout.horizontal().spacing(6));
        footer.addChild(Button.builder(text("reset"), button -> {
            LanternOptions.reset();
            refreshValues();
        }).width(120).build());
        footer.addChild(Button.builder(CommonComponents.GUI_DONE, button -> onClose()).width(80).build());
        layout.visitWidgets(this::addRenderableWidget);
        repositionElements();
    }

    private MultiLineTextWidget addNote(LinearLayout rows, int rowWidth, Component note) {
        return rows.addChild(new MultiLineTextWidget(note.copy().withStyle(ChatFormatting.GRAY), font)
            .setMaxWidth(rowWidth));
    }

    private CycleButton<Boolean> addToggle(LinearLayout rows, int rowWidth, String name, boolean enabled,
                                           boolean available, Consumer<Boolean> apply) {
        var option = rows.addChild(CycleButton.booleanBuilder(text("on"), text("preset.off"), enabled)
            .withTooltip(value -> Tooltip.create(text(name + ".tooltip")))
            .create(0, 0, rowWidth, 20, text(name), (button, value) -> {
                apply.accept(value);
                refreshValues();
            }));
        option.active = available;
        return option;
    }

    private void refreshValues() {
        var current = LanternOptions.preset();
        preset.setValue(current);
        bounce.setValue(LanternOptions.bounceEnabled());
        direct.setValue(LanternOptions.directEnabled());
        sky.setValue(LanternOptions.skyEnabled());
        if (water != null) {
            torchLight.setValue(LanternOptions.torchLight());
            water.setValue(LanternOptions.water());
            wetGround.setValue(LanternOptions.wetGroundEnabled());
        }
        if (presetDescription != null) {
            presetDescription.setMessage(current.description().copy().withStyle(ChatFormatting.GRAY));
            repositionElements();
        }
    }

    @Override
    protected void repositionElements() {
        layout.arrangeElements();
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    private static Component text(String key) {
        return Component.translatable("sunsunlantern.settings." + key);
    }
}
