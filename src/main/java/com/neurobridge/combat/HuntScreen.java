package com.neurobridge.combat;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class HuntScreen extends Screen {
    HuntScreen() { super(Component.literal("NeuroBridge · Автоохота")); }

    private static Component mode() {
        return Component.literal(AutoHunt.all ? "Все мобы, включая мирных" : "Только враждебные");
    }

    @Override protected void init() {
        int x = width / 2 - 110, y = height / 2 - 36;
        addRenderableWidget(Button.builder(mode(), button -> {
            AutoHunt.all = !AutoHunt.all;
            button.setMessage(mode());
        }).bounds(x, y, 220, 20).build());
        addRenderableWidget(new RadiusSlider(x, y + 24));
        addRenderableWidget(Button.builder(Component.literal("Включить на 60 с"), b -> {
            onClose();
            AutoHunt.start();
        }).bounds(x, y + 50, 136, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Отмена"), b -> onClose())
                .bounds(x + 140, y + 50, 80, 20).build());
    }

    private static final class RadiusSlider extends AbstractSliderButton {
        RadiusSlider(int x, int y) {
            super(x, y, 220, 20, Component.empty(), (AutoHunt.radius - 4) / 28.0);
            updateMessage();
        }

        @Override protected void updateMessage() {
            setMessage(Component.literal("Радиус от старта · " + AutoHunt.radius + " блоков"));
        }
        @Override protected void applyValue() { AutoHunt.radius = HuntPolicy.radius(value); }
    }

    @Override public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        renderBackground(g);
        g.drawCenteredString(font, title, width / 2, height / 2 - 60, 0xFFFFFF);
        g.drawCenteredString(font, "Любая клавиша или клик — стоп", width / 2, height / 2 + 46, 0xCCCCCC);
        super.render(g, mouseX, mouseY, partialTick);
    }
}
