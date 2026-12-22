package dev.texturemixer;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.Stream;

/** Saves the selection and builds the generated resource pack. */
public final class MixStore {
	public static final String PACK_NAME = "texturemixer_generated";
	private static final String MCMETA = """
			{"pack":{"description":"Texture Mixer","min_format":75,"max_format":75}}
			""";

	private MixStore() {
	}

	/** @return texture path to source pack file name */
	public static Map<String, String> load(Path config) throws IOException {
		Map<String, String> result = new TreeMap<>();
		if (!Files.exists(config)) return result;
		Properties properties = new Properties();
		try (Reader reader = Files.newBufferedReader(config, StandardCharsets.UTF_8)) {
			properties.load(reader);
		}
		properties.stringPropertyNames().forEach(k -> result.put(k, properties.getProperty(k)));
		return result;
	}

	public static void save(Path config, Map<String, String> selection) throws IOException {
		Properties properties = new Properties();
		properties.putAll(selection);
		try (Writer writer = Files.newBufferedWriter(config, StandardCharsets.UTF_8)) {
			properties.store(writer, "Texture Mixer selection");
		}
	}

	/** Rebuilds the generated pack in a staging folder, then swaps it in. */
	public static void build(Path packsDir, Map<String, String> selection) throws IOException {
		Path staging = packsDir.resolve(PACK_NAME + ".tmp");
		delete(staging);
		Files.createDirectories(staging);
		Files.writeString(staging.resolve("pack.mcmeta"), MCMETA);
		for (Map.Entry<String, String> entry : selection.entrySet()) {
			String name = entry.getKey();
			Path source = packsDir.resolve(entry.getValue());
			if (!PackScanner.isTexture(name) || !Files.exists(source)) continue;
			byte[] texture = PackScanner.read(source, name);
			if (texture == null) continue;
			write(staging.resolve(name), texture);
			byte[] animation = PackScanner.read(source, name + ".mcmeta");
			// An empty mcmeta blocks a lower pack's animation from applying to a static texture.
			write(staging.resolve(name + ".mcmeta"), animation != null ? animation : "{}".getBytes(StandardCharsets.UTF_8));
		}
		Path target = packsDir.resolve(PACK_NAME);
		delete(target);
		try {
			Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(staging, target);
		}
	}

	private static void write(Path file, byte[] data) throws IOException {
		Files.createDirectories(file.getParent());
		Files.write(file, data);
	}

	private static void delete(Path root) throws IOException {
		if (!Files.exists(root)) return;
		try (Stream<Path> walk = Files.walk(root)) {
			for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
				Files.delete(path);
			}
		}
	}
}
