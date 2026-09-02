package net.vulkanmod.config;

import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;

/** The Right Shift menu. */
public class VulkanModSettingsScreen extends Screen {

    private static final int ID_LAZY = 0;
    private static final int ID_SHADOWS = 1;
    private static final int ID_DONE = 2;

    // Wide enough for the longest label, which is the OFF line of lazy chunk loading.
    private static final int WIDE = 310;

    private ButtonWidget lazyButton;
    private ButtonWidget shadowsButton;

    @Override
    public void init() {
        this.buttons.clear();

        int x = this.width / 2 - WIDE / 2;
        int y = this.height / 4 + 24;

        lazyButton = new ButtonWidget(ID_LAZY, x, y, WIDE, 20, lazyLabel());
        shadowsButton = new ButtonWidget(ID_SHADOWS, x, y + 28, WIDE, 20, shadowsLabel());

        this.buttons.add(lazyButton);
        this.buttons.add(shadowsButton);
        this.buttons.add(new ButtonWidget(ID_DONE, this.width / 2 - 100, this.height - 40, "Done"));
    }

    private String lazyLabel() {
        return "Lazy Chunk Loading: " + VulkanModConfig.lazyChunkLoading.display();
    }

    private String shadowsLabel() {
        return "Shadows: " + (VulkanModConfig.shadows ? "ON" : "OFF");
    }

    @Override
    protected void buttonClicked(ButtonWidget button) {
        if (!button.active) return;

        switch (button.id) {
            case ID_LAZY:
                VulkanModConfig.lazyChunkLoading = VulkanModConfig.lazyChunkLoading.next();
                lazyButton.message = lazyLabel();
                VulkanModConfig.save();
                break;
            case ID_SHADOWS:
                VulkanModConfig.shadows = !VulkanModConfig.shadows;
                shadowsButton.message = shadowsLabel();
                VulkanModConfig.save();
                break;
            case ID_DONE:
                this.client.openScreen(null);
                break;
            default:
                break;
        }
    }

    @Override
    public void render(int mouseX, int mouseY, float tickDelta) {
        this.renderBackground();
        this.drawCenteredString(this.textRenderer, "VulkanMod", this.width / 2, 20, 0xFFFFFF);
        super.render(mouseX, mouseY, tickDelta);
    }

    /** Opened mid-game, so the world should keep running behind it. */
    @Override
    public boolean shouldPauseGame() {
        return false;
    }
}
