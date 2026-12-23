package dev.texturemixer;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import org.lwjgl.openal.AL10;
import org.lwjgl.stb.STBVorbis;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.libc.LibCStdlib;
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
import org.lwjgl.glfw.GLFW;
import net.minecraft.server.packs.PackType;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.repository.PackRepository;

public final class MixerScreen extends Screen {
	private static final String[] CATEGORIES = {"", "textures/item", "textures/block", "textures/gui", "textures/entity", "sounds"};
	private static final String[] LABELS = {"Все", "Предметы", "Блоки", "Интерфейс", "Существа", "Звуки"};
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

		if (current != null && !current.endsWith(".ogg")) {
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
		String folder = CATEGORIES[category].isEmpty() ? "" : "/" + CATEGORIES[category] + "/";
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
			boolean sound = current.endsWith(".ogg");
			if (sound) button("Слушать", x, y + 14, CARD_W - 4, () -> play(pack));
			else addPreview(pack, x + (CARD_W - 48) / 2, y);
			boolean chosen = name.equals(selection.get(current));
			button(fit((chosen ? "[x] " : "") + name.replace(".zip", ""), CARD_W - 12), x, y + 52, CARD_W - 4, () -> {
				if (chosen) selection.remove(current);
				else selection.put(current, name);
				status = "";
				refresh();
			});
			button("Всё из пака", x, y + 74, CARD_W - 4, () -> takeAll(pack));
			if (!sound) button("Изменить", x, y + 96, CARD_W - 4, () -> {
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

	private int soundSource;
	private int soundBuffer;

	/** Plays an OGG straight from the pack through Minecraft's OpenAL context. */
	private void play(Path pack) {
		stopSound();
		ByteBuffer encoded = null;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			byte[] data = PackScanner.read(pack, current);
			if (data == null) return;
			encoded = MemoryUtil.memAlloc(data.length).put(data).flip();
			IntBuffer channels = stack.mallocInt(1);
			IntBuffer rate = stack.mallocInt(1);
			ShortBuffer pcm = STBVorbis.stb_vorbis_decode_memory(encoded, channels, rate);
			if (pcm == null) {
				status = "Не удалось декодировать звук";
				return;
			}
			soundBuffer = AL10.alGenBuffers();
			AL10.alBufferData(soundBuffer, channels.get(0) == 1 ? AL10.AL_FORMAT_MONO16 : AL10.AL_FORMAT_STEREO16,
					pcm, rate.get(0));
			LibCStdlib.free(pcm);
			soundSource = AL10.alGenSources();
			// Relative to the listener, so the player's position does not matter.
			AL10.alSourcei(soundSource, AL10.AL_SOURCE_RELATIVE, AL10.AL_TRUE);
			AL10.alSourcef(soundSource, AL10.AL_GAIN, 0.6f);
			AL10.alSourcei(soundSource, AL10.AL_BUFFER, soundBuffer);
			AL10.alSourcePlay(soundSource);
		} catch (IOException e) {
			status = "Не удалось прочитать звук";
		} finally {
			MemoryUtil.memFree(encoded);
		}
	}

	private void stopSound() {
		if (soundSource != 0) {
			AL10.alSourceStop(soundSource);
			AL10.alDeleteSources(soundSource);
			AL10.alDeleteBuffers(soundBuffer);
			soundSource = 0;
		}
	}

	/** Dropping your own .png or .ogg onto the window replaces the selected entry. */
	@Override
	public void onFilesDrop(List<Path> files) {
		if (loading || current == null || files.isEmpty()) return;
		String type = current.substring(current.length() - 4);
		Path file = files.get(0);
		if (!file.toString().toLowerCase(Locale.ROOT).endsWith(type)) {
			status = "Нужен файл " + type;
			return;
		}
		try {
			Path pack = minecraft.getResourcePackDirectory().resolve(CUSTOM);
			Path target = pack.resolve(current);
			Files.createDirectories(target.getParent());
			Files.writeString(pack.resolve("pack.mcmeta"),
					"{\"pack\":{\"description\":\"My textures\",\"min_format\":75,\"max_format\":75}}");
			Files.copy(file, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			List<Path> packs = textures.computeIfAbsent(current, key -> new ArrayList<>());
			if (!packs.contains(pack)) packs.add(0, pack);
			selection.put(current, CUSTOM);
			MixStore.save(config, selection);
			variantPage = 0;
			status = "Файл добавлен. Нажмите «Применить»";
			refresh();
		} catch (IOException e) {
			status = "Ошибка: " + e.getMessage();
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
		String path = texture.split("/", 4)[3];
		String name = path.substring(0, path.length() - 4);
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
		stopSound();
		releasePreviews();
	}

	@Override
	public void onClose() {
		back.run();
	}
}

/** Pixel editor. Left button uses the tool, right erases, middle drags the canvas, wheel zooms. */
final class EditorScreen extends Screen {
	private enum Tool {
		PENCIL("Кисть B"), ERASER("Ластик E"), FILL("Залив. F"), PICK("Пипетка I");

		private final String label;

		Tool(String label) {
			this.label = label;
		}
	}

	private static final int[] PALETTE = {
			0xFF000000, 0xFFFFFFFF, 0xFF7F7F7F, 0xFFB02E26, 0xFFF9801D, 0xFFFED83D, 0xFF80C71F, 0xFF5E7C16,
			0xFF3AB3DA, 0xFF3C44AA, 0xFF8932B8, 0xFFF38BAA, 0xFF835432, 0xFF4AEDD9, 0xFF2B1B0E, 0xFFC6C6C6};

	private final Screen parent;
	private final NativeImage image;
	private final Consumer<NativeImage> onSave;
	private final Deque<int[]> undo = new ArrayDeque<>();
	private final Deque<int[]> redo = new ArrayDeque<>();
	private Tool tool = Tool.PENCIL;
	private int color = 0xFF000000;
	private String hex = "000000";
	private boolean grid = true;
	private boolean stroke;
	private int lastX;
	private int lastY;
	private int cell;
	private double originX;
	private double originY;

	EditorScreen(Screen parent, NativeImage image, Consumer<NativeImage> onSave) {
		super(Component.literal("Редактор текстуры"));
		this.parent = parent;
		this.image = image;
		this.onSave = onSave;
	}

	@Override
	protected void init() {
		if (cell == 0) fit();
		int x = width - 110;

		EditBox box = new EditBox(font, x, 22, 104, 18, Component.literal("HEX"));
		box.setMaxLength(6);
		box.setValue(hex);
		box.setResponder(value -> {
			hex = value;
			if (value.matches("[0-9a-fA-F]{6}")) color = 0xFF000000 | Integer.parseInt(value, 16);
		});
		addRenderableWidget(box);

		for (Tool t : Tool.values()) {
			int i = t.ordinal();
			add((tool == t ? "> " : "") + t.label, x + (i % 2) * 53, 104 + (i / 2) * 20, 51, () -> select(t));
		}
		add("Назад ^Z", x, 146, 51, () -> step(undo, redo));
		add("Вперёд ^Y", x + 53, 146, 51, () -> step(redo, undo));
		add("Сетка G", x, 166, 51, () -> grid = !grid);
		add("Центр R", x + 53, 166, 51, this::fit);
		add("Сохранить", x, 190, 104, () -> {
			onSave.accept(image);
			onClose();
		});
		add("Отмена", x, 212, 104, this::onClose);
	}

	private void add(String label, int x, int y, int w, Runnable action) {
		addRenderableWidget(Button.builder(Component.literal(label), b -> action.run()).bounds(x, y, w, 18).build());
	}

	private void select(Tool next) {
		tool = next;
		rebuildWidgets();
	}

	private void setColor(int argb) {
		color = argb;
		hex = String.format("%06X", argb & 0xFFFFFF);
		if (tool == Tool.ERASER || tool == Tool.PICK) tool = Tool.PENCIL;
		rebuildWidgets();
	}

	/** Zooms so the whole texture fits and centers it. */
	private void fit() {
		int areaW = width - 126;
		int areaH = height - 38;
		cell = Math.max(1, Math.min(areaW / image.getWidth(), areaH / image.getHeight()));
		originX = 8 + (areaW - image.getWidth() * cell) / 2.0;
		originY = 22 + (areaH - image.getHeight() * cell) / 2.0;
	}

	private int[] snapshot() {
		int w = image.getWidth();
		int[] pixels = new int[w * image.getHeight()];
		for (int i = 0; i < pixels.length; i++) pixels[i] = image.getPixel(i % w, i / w);
		return pixels;
	}

	private void step(Deque<int[]> from, Deque<int[]> to) {
		int[] pixels = from.pollFirst();
		if (pixels == null) return;
		to.addFirst(snapshot());
		int w = image.getWidth();
		for (int i = 0; i < pixels.length; i++) image.setPixel(i % w, i / w, pixels[i]);
	}

	private boolean inArea(double mouseX, double mouseY) {
		return mouseX >= 8 && mouseY >= 22 && mouseX < width - 118 && mouseY < height - 16;
	}

	private int pixelX(double mouseX) {
		return (int) Math.floor((mouseX - originX) / cell);
	}

	private int pixelY(double mouseY) {
		return (int) Math.floor((mouseY - originY) / cell);
	}

	private boolean inImage(int x, int y) {
		return x >= 0 && y >= 0 && x < image.getWidth() && y < image.getHeight();
	}

	/** Draws a line, so fast mouse moves leave no gaps. */
	private void line(int x0, int y0, int x1, int y1, int value) {
		int steps = Math.max(Math.abs(x1 - x0), Math.abs(y1 - y0));
		for (int i = 0; i <= steps; i++) {
			int x = steps == 0 ? x0 : x0 + Math.round((x1 - x0) * i / (float) steps);
			int y = steps == 0 ? y0 : y0 + Math.round((y1 - y0) * i / (float) steps);
			if (inImage(x, y)) image.setPixel(x, y, value);
		}
	}

	private void fill(int startX, int startY, int to) {
		int from = image.getPixel(startX, startY);
		if (from == to) return;
		Deque<int[]> queue = new ArrayDeque<>();
		queue.add(new int[]{startX, startY});
		while (!queue.isEmpty()) {
			int[] p = queue.poll();
			if (!inImage(p[0], p[1]) || image.getPixel(p[0], p[1]) != from) continue;
			image.setPixel(p[0], p[1], to);
			queue.add(new int[]{p[0] + 1, p[1]});
			queue.add(new int[]{p[0] - 1, p[1]});
			queue.add(new int[]{p[0], p[1] + 1});
			queue.add(new int[]{p[0], p[1] - 1});
		}
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		stroke = false;
		double mx = event.x();
		double my = event.y();
		for (int i = 0; i < PALETTE.length; i++) {
			int x = width - 110 + (i % 4) * 26;
			int y = 44 + (i / 4) * 14;
			if (mx >= x && mx < x + 24 && my >= y && my < y + 13) {
				setColor(PALETTE[i]);
				return true;
			}
		}
		if (!inArea(mx, my)) return super.mouseClicked(event, doubleClick);
		setFocused(null);
		int px = pixelX(mx);
		int py = pixelY(my);
		if (event.button() == 2 || !inImage(px, py)) return true;
		if (tool == Tool.PICK && event.button() == 0) {
			int picked = image.getPixel(px, py);
			if ((picked >>> 24) != 0) setColor(picked);
			return true;
		}
		undo.addFirst(snapshot());
		if (undo.size() > 50) undo.removeLast();
		redo.clear();
		int value = event.button() == 1 || tool == Tool.ERASER ? 0 : color;
		if (tool == Tool.FILL) {
			fill(px, py, value);
		} else {
			image.setPixel(px, py, value);
			stroke = true;
			lastX = px;
			lastY = py;
		}
		return true;
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
		if (event.button() == 2) {
			originX += dragX;
			originY += dragY;
			return true;
		}
		if (stroke) {
			int px = pixelX(event.x());
			int py = pixelY(event.y());
			line(lastX, lastY, px, py, event.button() == 1 || tool == Tool.ERASER ? 0 : color);
			lastX = px;
			lastY = py;
			return true;
		}
		return super.mouseDragged(event, dragX, dragY);
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		if (scrollY == 0 || !inArea(mouseX, mouseY)) return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
		int next = Math.clamp(cell + (scrollY > 0 ? 1 : -1) * Math.max(1, cell / 6), 1, 64);
		// Keep the pixel under the cursor in place.
		originX = mouseX - (mouseX - originX) * next / cell;
		originY = mouseY - (mouseY - originY) * next / cell;
		cell = next;
		return true;
	}

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (getFocused() instanceof EditBox) return super.keyPressed(event);
		boolean control = (event.modifiers() & (GLFW.GLFW_MOD_CONTROL | GLFW.GLFW_MOD_SUPER)) != 0;
		int key = event.key();
		if (control && key == GLFW.GLFW_KEY_Z) step(undo, redo);
		else if (control && key == GLFW.GLFW_KEY_Y) step(redo, undo);
		else if (key == GLFW.GLFW_KEY_B) select(Tool.PENCIL);
		else if (key == GLFW.GLFW_KEY_E) select(Tool.ERASER);
		else if (key == GLFW.GLFW_KEY_F) select(Tool.FILL);
		else if (key == GLFW.GLFW_KEY_I) select(Tool.PICK);
		else if (key == GLFW.GLFW_KEY_G) grid = !grid;
		else if (key == GLFW.GLFW_KEY_R) fit();
		else return super.keyPressed(event);
		return true;
	}

	@Override
	public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
		super.render(graphics, mouseX, mouseY, delta);
		graphics.drawCenteredString(font, title, width / 2, 7, 0xFFFFFFFF);
		graphics.drawString(font, "ПКМ: стереть  Колесо: масштаб  СКМ: двигать", 8, height - 11, 0xFFAAAAAA);

		graphics.enableScissor(8, 22, width - 118, height - 16);
		int hoverX = pixelX(mouseX);
		int hoverY = pixelY(mouseY);
		for (int x = 0; x < image.getWidth(); x++) {
			for (int y = 0; y < image.getHeight(); y++) {
				int left = (int) originX + x * cell;
				int top = (int) originY + y * cell;
				graphics.fill(left, top, left + cell, top + cell, (x + y) % 2 == 0 ? 0xFF555555 : 0xFF777777);
				graphics.fill(left, top, left + cell, top + cell, image.getPixel(x, y));
				if (grid && cell >= 6) {
					graphics.fill(left, top, left + cell, top + 1, 0x40000000);
					graphics.fill(left, top, left + 1, top + cell, 0x40000000);
				}
				if (x == hoverX && y == hoverY && inArea(mouseX, mouseY)) {
					graphics.fill(left, top, left + cell, top + cell, 0x60FFFFFF);
				}
			}
		}
		graphics.disableScissor();

		for (int i = 0; i < PALETTE.length; i++) {
			int x = width - 110 + (i % 4) * 26;
			int y = 44 + (i / 4) * 14;
			graphics.fill(x, y, x + 24, y + 13, PALETTE[i] == color ? 0xFFFFFF55 : 0xFF222222);
			graphics.fill(x + 2, y + 2, x + 22, y + 11, PALETTE[i]);
		}
		// Current color
		graphics.fill(width - 110, 4, width - 6, 18, 0xFF222222);
		graphics.fill(width - 108, 6, width - 8, 16, color);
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
