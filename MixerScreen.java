package dev.texturemixer;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.repository.PackRepository;

public final class MixerScreen extends Screen {
	private static final String[] CATEGORIES = {"", "item", "block", "gui", "entity"};
	private static final String[] LABELS = {"Все", "Предметы", "Блоки", "Интерфейс", "Существа"};
	private static final int CARD_W = 100;
	private static final int CARD_H = 100;

	private record Preview(Identifier id, int x, int y, int width, int height, int textureWidth, int textureHeight) {
	}

	private record Loaded(Map<String, List<Path>> textures, Map<String, String> selection) {
	}

	private final Runnable back;
	private final Path config = FabricLoader.getInstance().getConfigDir().resolve("texturemixer.properties");
	private final Map<String, String> selection = new TreeMap<>();
	private final List<Preview> previews = new ArrayList<>();
	private Map<String, List<Path>> textures = Map.of();
	private boolean started;
	private boolean loading = true;
	private List<String> filtered = List.of();
	private String search = "";
	private String current;
	private String status = "";
	private int category;
	private int listPage;
	private int variantPage;
	private int leftWidth;
	private int rows;

	public MixerScreen(Runnable back) {
		super(Component.translatable("texturemixer.button"));
		this.back = back;
	}

	@Override
	protected void init() {
		if (!started) load();
		leftWidth = Math.max(130, width * 2 / 5);
		rows = Math.max(1, (height - 108) / 20);

		EditBox box = new EditBox(font, 6, 22, leftWidth - 86, 18, Component.literal("Поиск"));
		box.setMaxLength(100);
		box.setValue(search);
		box.setResponder(value -> {
			if (value.equals(search)) return;
			search = value;
			listPage = 0;
			refresh();
			setFocused(children().stream().filter(c -> c instanceof EditBox).findFirst().orElse(null));
		});
		addRenderableWidget(box);
		button(LABELS[category], leftWidth - 76, 21, 76, () -> {
			category = (category + 1) % CATEGORIES.length;
			listPage = 0;
			refresh();
		});

		filter();
		int pages = Math.max(1, (filtered.size() + rows - 1) / rows);
		listPage = Math.clamp(listPage, 0, pages - 1);
		for (int i = 0; i < rows && listPage * rows + i < filtered.size(); i++) {
			String texture = filtered.get(listPage * rows + i);
			String mark = texture.equals(current) ? "> " : selection.containsKey(texture) ? "* " : "";
			button(fit(mark + shortName(texture), leftWidth - 14), 6, 44 + i * 20, leftWidth - 6, () -> {
				current = texture;
				variantPage = 0;
				refresh();
			});
		}
		button("<", 6, height - 52, 20, () -> turnList(-1));
		button(">", leftWidth - 20, height - 52, 20, () -> turnList(1));

		buildCards();

		int w = (width - 24) / 3;
		button("Применить", 6, height - 26, w, this::applyMix);
		button("Сбросить всё", 12 + w, height - 26, w, () -> {
			if (loading) return;
			selection.clear();
			status = "Выбор очищен, нажмите «Применить»";
			refresh();
		});
		button("Назад", 18 + 2 * w, height - 26, w, this::onClose);
	}

	/** Scans packs off the render thread so large packs do not freeze the game. */
	private void load() {
		started = true;
		status = "Сканирование паков...";
		Path packsDir = minecraft.getResourcePackDirectory();
		CompletableFuture.supplyAsync(() -> {
			try {
				return new Loaded(PackScanner.scan(packsDir, MixStore.PACK_NAME), MixStore.load(config));
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}).whenCompleteAsync((result, error) -> {
			if (error != null) {
				// Stay in the loading state so an empty selection cannot overwrite the saved one.
				status = "Ошибка чтения: " + error.getMessage();
			} else {
				textures = result.textures();
				selection.putAll(result.selection());
				loading = false;
				status = textures.isEmpty() ? "Паки не найдены в папке resourcepacks" : "";
			}
			if (minecraft.screen == this) refresh();
		}, minecraft);
	}

	private void filter() {
		String needle = search.toLowerCase(Locale.ROOT).trim();
		String folder = CATEGORIES[category].isEmpty() ? "" : "/textures/" + CATEGORIES[category] + "/";
		filtered = textures.keySet().stream()
				.filter(t -> t.contains(folder) && t.contains(needle))
				.toList();
	}

	private void buildCards() {
		releasePreviews();
		if (current == null) return;
		List<Path> packs = textures.getOrDefault(current, List.of());
		int left = leftWidth + 8;
		int columns = Math.max(1, (width - left) / CARD_W);
		int cardRows = Math.max(1, (height - 98) / CARD_H);
		int perPage = columns * cardRows;
		int pages = Math.max(1, (packs.size() + perPage - 1) / perPage);
		variantPage = Math.clamp(variantPage, 0, pages - 1);
		for (int i = 0; i < perPage && variantPage * perPage + i < packs.size(); i++) {
			Path pack = packs.get(variantPage * perPage + i);
			String name = pack.getFileName().toString();
			int x = left + (i % columns) * CARD_W;
			int y = 44 + (i / columns) * CARD_H;
			addPreview(pack, x + (CARD_W - 48) / 2, y);
			boolean chosen = name.equals(selection.get(current));
			button(fit((chosen ? "[x] " : "") + name.replace(".zip", ""), CARD_W - 12), x, y + 52, CARD_W - 4, () -> {
				if (chosen) selection.remove(current);
				else selection.put(current, name);
				status = "";
				refresh();
			});
			button("Всё из пака", x, y + 74, CARD_W - 4, () -> takeAll(pack));
		}
		if (pages > 1) {
			button("<", left, height - 52, 20, () -> turnVariants(-1));
			button(">", width - 26, height - 52, 20, () -> turnVariants(1));
		}
	}

	/** Takes every texture of the pack that matches the current search and category. */
	private void takeAll(Path pack) {
		int count = 0;
		for (String texture : filtered) {
			if (textures.get(texture).contains(pack)) {
				selection.put(texture, pack.getFileName().toString());
				count++;
			}
		}
		status = "Выбрано текстур: " + count;
		refresh();
	}

	private void addPreview(Path pack, int x, int y) {
		try {
			byte[] data = PackScanner.read(pack, current);
			if (data == null) return;
			NativeImage image = NativeImage.read(new ByteArrayInputStream(data));
			int w = image.getWidth();
			int h = image.getHeight();
			// Animation strips: show only the first square frame.
			int frame = h > w && h % w == 0 && PackScanner.read(pack, current + ".mcmeta") != null ? w : h;
			Identifier id = Identifier.fromNamespaceAndPath("texturemixer", "preview/" + previews.size());
			minecraft.getTextureManager().register(id, new DynamicTexture(id::toString, image));
			int size = Math.max(w, frame);
			previews.add(new Preview(id, x, y, Math.max(1, 48 * w / size), Math.max(1, 48 * frame / size), w, h));
		} catch (IOException | RuntimeException e) {
			status = "Не удалось показать текстуру из " + pack.getFileName();
		}
	}

	private void applyMix() {
		if (loading) return;
		try {
			Path packsDir = minecraft.getResourcePackDirectory();
			MixStore.save(config, selection);
			MixStore.build(packsDir, selection);

			PackRepository repository = minecraft.getResourcePackRepository();
			repository.reload();
			String id = "file/" + MixStore.PACK_NAME;
			List<String> selected = new ArrayList<>(repository.getSelectedIds());
			selected.remove(id);
			if (!selection.isEmpty()) selected.add(id); // last = highest priority
			repository.setSelected(selected);

			List<String> before = List.copyOf(minecraft.options.resourcePacks);
			minecraft.options.updateResourcePacks(repository);
			// Same pack list but new contents: Minecraft will not reload by itself.
			if (before.equals(minecraft.options.resourcePacks)) minecraft.reloadResourcePacks();
			status = "Применено: " + selection.size();
		} catch (IOException e) {
			status = "Ошибка: " + e.getMessage();
		}
	}

	private void button(String label, int x, int y, int w, Runnable action) {
		addRenderableWidget(Button.builder(Component.literal(label), b -> action.run()).bounds(x, y, w, 20).build());
	}

	private void refresh() {
		rebuildWidgets();
	}

	private void turnList(int step) {
		listPage += step;
		refresh();
	}

	private void turnVariants(int step) {
		variantPage += step;
		refresh();
	}

	private String shortName(String texture) {
		int start = texture.indexOf("/textures/") + "/textures/".length();
		String name = texture.substring(start, texture.length() - ".png".length());
		return name.substring(name.lastIndexOf('/') + 1) + " (" + textures.get(texture).size() + ")";
	}

	private String fit(String text, int max) {
		return font.width(text) <= max ? text : font.plainSubstrByWidth(text, max - font.width("...")) + "...";
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		if (scrollY == 0 || mouseX > leftWidth) return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
		turnList(scrollY > 0 ? -1 : 1);
		return true;
	}

	@Override
	public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
		super.render(graphics, mouseX, mouseY, delta);
		graphics.drawCenteredString(font, title, width / 2, 7, 0xFFFFFFFF);
		int pages = Math.max(1, (filtered.size() + rows - 1) / rows);
		graphics.drawCenteredString(font, (listPage + 1) + "/" + pages, leftWidth / 2, height - 46, 0xFFAAAAAA);
		if (current != null) {
			graphics.drawString(font, fit(current.replace("assets/", ""), width - leftWidth - 12), leftWidth + 8, 27, 0xFFAAAAAA);
		}
		for (Preview p : previews) {
			int frameHeight = p.textureHeight > p.textureWidth && p.height <= p.width ? p.textureWidth : p.textureHeight;
			graphics.blit(RenderPipelines.GUI_TEXTURED, p.id, p.x, p.y, 0, 0, p.width, p.height,
					p.textureWidth, frameHeight, p.textureWidth, p.textureHeight);
		}
		graphics.drawCenteredString(font, status, width / 2, height - 38, 0xFFFFFF55);
	}

	private void releasePreviews() {
		previews.forEach(p -> minecraft.getTextureManager().release(p.id));
		previews.clear();
	}

	@Override
	public void removed() {
		releasePreviews();
	}

	@Override
	public void onClose() {
		back.run();
	}
}
