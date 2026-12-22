package dev.texturemixer;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.client.gui.screens.packs.PackSelectionScreen;
import net.minecraft.network.chat.Component;

public final class TextureMixerClient implements ClientModInitializer {
	private Screen optionsScreen;

	@Override
	public void onInitializeClient() {
		ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
			if (screen instanceof OptionsScreen) optionsScreen = screen;
			// The same screen class is used for data packs, so check the title.
			if (!(screen instanceof PackSelectionScreen)
					|| !screen.getTitle().getString().equals(Component.translatable("resourcePack.title").getString())) {
				return;
			}
			Screens.getButtons(screen).add(Button.builder(Component.translatable("texturemixer.button"), button -> {
				// Commit pending changes first, or the old screen would overwrite ours later.
				screen.onClose();
				Screen last = optionsScreen;
				client.setScreen(new MixerScreen(() -> openPackScreen(client, last)));
			}).bounds(width - 116, 6, 110, 20).build());
		});
	}

	/** A fresh pack menu: the old one holds a stale list and would drop the mixed pack. */
	private static void openPackScreen(Minecraft client, Screen last) {
		client.setScreen(new PackSelectionScreen(client.getResourcePackRepository(), repository -> {
			client.options.updateResourcePacks(repository);
			client.setScreen(last);
		}, client.getResourcePackDirectory(), Component.translatable("resourcePack.title")));
	}
}
