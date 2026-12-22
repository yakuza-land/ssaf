package dev.texturemixer;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.Deque;
import java.util.ArrayDeque;
import java.nio.file.Files;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.server.packs.PackType;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.repository.PackRepository;
import org.lwjgl.glfw.GLFW;

public final class MixerScreen extends Screen {
	private static final String[] CATEGORIES = {"", "item", "block", "gui", "entity"};
	private static final String[] LABELS = {"Все", "Предметы", "Блоки", "Интерфейс", "Существа"};
	private static final int CARD_W = 100;
	private static final int CARD_H = 122;
	private static final String CUSTOM = "texturemixer_custom";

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

		if (current != null) {
			button("С нуля 16x16", width - 180, 2, 86, () -> edit(null, 16));
			button("Из ванили", width - 90, 2, 84, () -> {
				try {
					byte[] data = vanillaBytes(current);
					if (data == null) status = "В ванили нет этой текстуры";
					else edit(data, 0);
				} catch (IOException e) {
					status = "Не удалось прочитать ванильную текстуру";
				}
			});
		}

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
				addVanilla();
				selection.putAll(result.selection());
				loading = false;
				status = textures.isEmpty() ? "Паки не найдены в папке resourcepacks" : "";
			}
			if (minecraft.screen == this) refresh();
		}, minecraft);
	}

	private void addVanilla() {
		minecraft.getVanillaPackResources().listResources(PackType.CLIENT_RESOURCES, "minecraft", "textures", (id, data) -> {
			if (id.getPath().endsWith(".png")) {
				textures.computeIfAbsent("assets/minecraft/" + id.getPath(), key -> new ArrayList<>());
			}
		});
	}

	private byte[] vanillaBytes(String texture) throws IOException {
		String[] parts = texture.split("/", 3);
		var supplier = minecraft.getVanillaPackResources().getResource(PackType.CLIENT_RESOURCES,
				Identifier.fromNamespaceAndPath(parts[1], parts[2]));
		if (supplier == null) return null;
		try (var in = supplier.get()) {
			return in.readAllBytes();
		}
	}

	/** Opens the editor on a blank canvas (base == null) or on a copy of an existing texture. */
	private void edit(byte[] base, int size) {
		String texture = current;
		try {
			NativeImage image;
			if (base == null) {
				image = new NativeImage(size, size, true);
			} else {
				try (NativeImage source = NativeImage.read(new ByteArrayInputStream(base))) {
					int w = source.getWidth();
					// Only the first frame of an animation strip is edited.
					int h = source.getHeight() > w && source.getHeight() % w == 0 ? w : source.getHeight();
					if (w > 128 || h > 128) {
						status = "Редактор работает с текстурами до 128x128";
						return;
					}
					image = new NativeImage(w, h, true);
					for (int x = 0; x < w; x++) {
						for (int y = 0; y < h; y++) image.setPixel(x, y, source.getPixel(x, y));
					}
				}
			}
			minecraft.setScreen(new EditorScreen(this, image, edited -> saveCustom(texture, edited)));
		} catch (IOException | RuntimeException e) {
			status = "Не удалось открыть текстуру";
		}
	}

	private void saveCustom(String texture, NativeImage image) {
		try {
			Path pack = minecraft.getResourcePackDirectory().resolve(CUSTOM);
			Path file = pack.resolve(texture);
			Files.createDirectories(file.getParent());
			Files.writeString(pack.resolve("pack.mcmeta"),
					"{\"pack\":{\"description\":\"My textures\",\"min_format\":75,\"max_format\":75}}");
			image.writeToFile(file);
			List<Path> packs = textures.computeIfAbsent(texture, key -> new ArrayList<>());
			if (!packs.contains(pack)) packs.add(0, pack);
			selection.put(texture, CUSTOM);
			MixStore.save(config, selection);
			variantPage = 0;
			status = "Сохранено. Нажмите «Применить»";
		} catch (IOException e) {
			status = "Ошибка сохранения: " + e.getMessage();
		}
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
			button("Изменить", x, y + 96, CARD_W - 4, () -> {
				try {
					byte[] data = PackScanner.read(pack, current);
					if (data != null) edit(data, 0);
				} catch (IOException e) {
					status = "Не удалось прочитать текстуру";
				}
			});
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
		return name + " (" + textures.get(texture).size() + ")";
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

/**
 * Small pixel editor.
 *
 * Tools: pencil, eraser, fill, picker. The right mouse button always erases,
 * whatever tool is active. Keyboard: B/E/G/I switch tools, Ctrl+Z undo,
 * Ctrl+Y (or Ctrl+Shift+Z) redo, Ctrl+S save, +/- and the mouse wheel zoom.
 */
final class EditorScreen extends Screen {
	private enum Tool { PENCIL, ERASER, FILL, PICK }

	private static final String[] TOOL_KEYS = {"К", "Л", "З", "П"};
	private static final int[] PALETTE = {
			0xFF000000, 0xFFFFFFFF, 0xFF7F7F7F, 0xFFB02E26, 0xFFF9801D, 0xFFFED83D, 0xFF80C71F, 0xFF5E7C16,
			0xFF3AB3DA, 0xFF3C44AA, 0xFF8932B8, 0xFFF38BAA, 0xFF835432, 0xFF4AEDD9, 0xFF2B1B0E, 0xFFC6C6C6};
	private static final int PANEL_X = 110; // distance from the right edge
	private static final int HINT_Y_OFFSET = 12;

	private final Screen parent;
	private final NativeImage image;
	private final Consumer<NativeImage> onSave;
	private final Deque<int[]> undo = new ArrayDeque<>();
	private final Deque<int[]> redo = new ArrayDeque<>();
	private Tool tool = Tool.PENCIL;
	private int color = 0xFF000000;
	private String hex = "000000";
	private int cell;
	private int originX;
	private int originY;
	private int zoom = 1;
	private int lastX;
	private int lastY;
	private boolean dragging;

	EditorScreen(Screen parent, NativeImage image, Consumer<NativeImage> onSave) {
		super(Component.literal("Редактор текстуры"));
		this.parent = parent;
		this.image = image;
		this.onSave = onSave;
	}

	@Override
	protected void init() {
		layout();
		int x = width - PANEL_X;

		EditBox box = new EditBox(font, x, 22, 104, 18, Component.literal("HEX"));
		box.setMaxLength(6);
		box.setValue(hex);
		box.setResponder(value -> {
			hex = value;
			if (value.matches("[0-9a-fA-F]{6}")) color = 0xFF000000 | Integer.parseInt(value, 16);
		});
		addRenderableWidget(box);

		Tool[] tools = Tool.values();
		for (int i = 0; i < tools.length; i++) {
			Tool t = tools[i];
			add(TOOL_KEYS[i], x + i * 26, 44, 25, () -> setTool(t));
		}
		add("Отменить", x, 170, 51, this::undo);
		add("Вернуть", x + 53, 170, 51, this::redo);
		add("Сохранить", x, 194, 104, this::save);
		add("Отмена", x, 218, 104, this::onClose);
	}

	/** Fits the canvas to the window and recenters it; panel occupies the right 122 px. */
	private void layout() {
		int base = Math.max(1, Math.min((width - 130) / image.getWidth(), (height - 28) / image.getHeight()));
		cell = Math.max(1, Math.min(base * zoom, 64));
		int maxW = Math.max(1, (width - 140) / image.getWidth());
		int maxH = Math.max(1, (height - 32) / image.getHeight());
		cell = Math.min(cell, Math.min(maxW, maxH));
		int canvasW = image.getWidth() * cell;
		int canvasH = image.getHeight() * cell;
		originX = 8 + Math.max(0, (width - 130 - canvasW) / 2);
		originY = 22 + Math.max(0, (height - 36 - canvasH) / 2);
	}

	private void add(String label, int x, int y, int w, Runnable action) {
		addRenderableWidget(Button.builder(Component.literal(label), b -> action.run()).bounds(x, y, w, 20).build());
	}

	private void setTool(Tool t) {
		tool = t;
	}

	private void setColor(int argb) {
		color = argb;
		hex = String.format("%06X", argb & 0xFFFFFF);
		rebuildWidgets();
	}

	private int[] snapshot() {
		int w = image.getWidth();
		int[] pixels = new int[w * image.getHeight()];
		for (int i = 0; i < pixels.length; i++) pixels[i] = image.getPixel(i % w, i / w);
		return pixels;
	}

	private void restore(int[] pixels) {
		int w = image.getWidth();
		for (int i = 0; i < pixels.length; i++) image.setPixel(i % w, i / w, pixels[i]);
	}

	private void undo() {
		int[] previous = undo.pollFirst();
		if (previous == null) return;
		redo.addFirst(snapshot());
		restore(previous);
	}

	private void redo() {
		int[] next = redo.pollFirst();
		if (next == null) return;
		undo.addFirst(snapshot());
		restore(next);
	}

	private void save() {
		onSave.accept(image);
		onClose();
	}

	private void zoom(int step) {
		zoom = Math.clamp(zoom + step, 1, 8);
		layout();
	}

	private boolean onCanvas(double mouseX, double mouseY) {
		return mouseX >= originX && mouseY >= originY
				&& mouseX < originX + image.getWidth() * cell && mouseY < originY + image.getHeight() * cell;
	}

	private int pixelX(double mouseX) {
		return (int) (mouseX - originX) / cell;
	}

	private int pixelY(double mouseY) {
		return (int) (mouseY - originY) / cell;
	}

	/** Paints with the tool color; the right button (1) always erases. */
	private int valueFor(int button) {
		if (button == 1) return 0;
		return tool == Tool.ERASER ? 0 : color;
	}

	private void pick(int px, int py) {
		int picked = image.getPixel(px, py);
		if ((picked >>> 24) != 0) setColor(picked);
	}

	/** Bresenham line so fast strokes do not leave gaps between drag events. */
	private void line(int x0, int y0, int x1, int y1, int value) {
		int dx = Math.abs(x1 - x0);
		int dy = -Math.abs(y1 - y0);
		int sx = x0 < x1 ? 1 : -1;
		int sy = y0 < y1 ? 1 : -1;
		int err = dx + dy;
		while (true) {
			image.setPixel(x0, y0, value);
			if (x0 == x1 && y0 == y1) break;
			int e2 = 2 * err;
			if (e2 >= dy) {
				err += dy;
				x0 += sx;
			}
			if (e2 <= dx) {
				err += dx;
				y0 += sy;
			}
		}
	}

	private void fill(int startX, int startY, int from, int to) {
		if (from == to) return;
		Deque<int[]> queue = new ArrayDeque<>();
		queue.add(new int[]{startX, startY});
		while (!queue.isEmpty()) {
			int[] p = queue.poll();
			if (p[0] < 0 || p[1] < 0 || p[0] >= image.getWidth() || p[1] >= image.getHeight()) continue;
			if (image.getPixel(p[0], p[1]) != from) continue;
			image.setPixel(p[0], p[1], to);
			queue.add(new int[]{p[0] + 1, p[1]});
			queue.add(new int[]{p[0] - 1, p[1]});
			queue.add(new int[]{p[0], p[1] + 1});
			queue.add(new int[]{p[0], p[1] - 1});
		}
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		double mx = event.x();
		double my = event.y();
		for (int i = 0; i < PALETTE.length; i++) {
			int x = width - PANEL_X + (i % 4) * 26;
			int y = 68 + (i / 4) * 22;
			if (mx >= x && mx < x + 24 && my >= y && my < y + 20) {
				setColor(PALETTE[i]);
				return true;
			}
		}
		if (onCanvas(mx, my)) {
			int px = pixelX(mx);
			int py = pixelY(my);
			if (tool == Tool.PICK) {
				pick(px, py);
				return true;
			}
			undo.addFirst(snapshot());
			if (undo.size() > 50) undo.removeLast();
			redo.clear();
			int value = valueFor(event.button());
			if (tool == Tool.FILL) fill(px, py, image.getPixel(px, py), value);
			else image.setPixel(px, py, value);
			lastX = px;
			lastY = py;
			dragging = true;
			return true;
		}
		return super.mouseClicked(event, doubleClick);
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
		if (onCanvas(event.x(), event.y())) {
			int px = pixelX(event.x());
			int py = pixelY(event.y());
			if (tool == Tool.PICK) {
				pick(px, py);
				return true;
			}
			if (dragging && (tool == Tool.PENCIL || tool == Tool.ERASER) && (px != lastX || py != lastY)) {
				line(lastX, lastY, px, py, valueFor(event.button()));
				lastX = px;
				lastY = py;
				return true;
			}
		}
		return super.mouseDragged(event, dragX, dragY);
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		dragging = false;
		return super.mouseReleased(event);
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		if (scrollY != 0 && (onCanvas(mouseX, mouseY) || mouseX > width - 122)) {
			zoom(scrollY > 0 ? 1 : -1);
			return true;
		}
		return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
	}

	private static boolean matches(KeyEvent event, int glfwKey) {
		return InputConstants.getKey(event) == InputConstants.getKey(glfwKey);
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		boolean ctrl = (event.modifiers() & GLFW.GLFW_MOD_CONTROL) != 0;
		if (ctrl) {
			if (matches(event, GLFW.GLFW_KEY_Z)) {
				if ((event.modifiers() & GLFW.GLFW_MOD_SHIFT) != 0) redo();
				else undo();
				return true;
			}
			if (matches(event, GLFW.GLFW_KEY_Y)) {
				redo();
				return true;
			}
			if (matches(event, GLFW.GLFW_KEY_S)) {
				save();
				return true;
			}
			return super.keyPressed(event);
		}
		// Do not steal plain keys while the HEX field is focused.
		if (getFocused() instanceof EditBox) return super.keyPressed(event);
		if (matches(event, GLFW.GLFW_KEY_B)) {
			setTool(Tool.PENCIL);
			return true;
		}
		if (matches(event, GLFW.GLFW_KEY_E)) {
			setTool(Tool.ERASER);
			return true;
		}
		if (matches(event, GLFW.GLFW_KEY_G)) {
			setTool(Tool.FILL);
			return true;
		}
		if (matches(event, GLFW.GLFW_KEY_I)) {
			setTool(Tool.PICK);
			return true;
		}
		if (matches(event, GLFW.GLFW_KEY_EQUAL) || matches(event, GLFW.GLFW_KEY_KP_ADD)) {
			zoom(1);
			return true;
		}
		if (matches(event, GLFW.GLFW_KEY_MINUS) || matches(event, GLFW.GLFW_KEY_KP_SUBTRACT)) {
			zoom(-1);
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
		super.render(graphics, mouseX, mouseY, delta);
		graphics.drawCenteredString(font, title, width / 2, 7, 0xFFFFFFFF);
		for (int x = 0; x < image.getWidth(); x++) {
			for (int y = 0; y < image.getHeight(); y++) {
				int left = originX + x * cell;
				int top = originY + y * cell;
				// Checkerboard shows transparent pixels.
				graphics.fill(left, top, left + cell, top + cell, (x + y) % 2 == 0 ? 0xFF555555 : 0xFF777777);
				graphics.fill(left, top, left + cell, top + cell, image.getPixel(x, y));
			}
		}
		// Highlight the active tool button.
		int tx = width - PANEL_X + tool.ordinal() * 26;
		graphics.fill(tx, 42, tx + 25, 44, 0xFFFFFF55);
		graphics.fill(tx, 64, tx + 25, 66, 0xFFFFFF55);
		graphics.fill(tx, 42, tx + 2, 66, 0xFFFFFF55);
		graphics.fill(tx + 23, 42, tx + 25, 66, 0xFFFFFF55);
		for (int i = 0; i < PALETTE.length; i++) {
			int x = width - PANEL_X + (i % 4) * 26;
			int y = 68 + (i / 4) * 22;
			graphics.fill(x, y, x + 24, y + 20, PALETTE[i] == color ? 0xFFFFFF55 : 0xFF222222);
			graphics.fill(x + 2, y + 2, x + 22, y + 18, PALETTE[i]);
		}
		graphics.fill(width - PANEL_X, 158, width - 6, 166, color);
		graphics.drawCenteredString(font, fit("B/E/G/I — инструменты · ПКМ — стереть · Ctrl+Z/Y — отмена/повтор · колесо, +/- — масштаб", width - 8),
				width / 2, height - HINT_Y_OFFSET, 0xFFAAAAAA);
	}

	private String fit(String text, int max) {
		return font.width(text) <= max ? text : font.plainSubstrByWidth(text, max - font.width("...")) + "...";
	}

	@Override
	public void removed() {
		// The screen is never reopened after it closes, so free the native memory.
		image.close();
	}

	@Override
	public void onClose() {
		minecraft.setScreen(parent);
	}
}
