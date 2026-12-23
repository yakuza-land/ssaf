package dev.texturemixer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads textures from zip and folder resource packs. */
public final class PackScanner {
	private static final Pattern TEXTURE = Pattern.compile("assets/[a-z0-9_.-]+/(textures/[a-z0-9_./-]+\\.png|sounds/[a-z0-9_./-]+\\.ogg)");
	private static final int MAX_BYTES = 16 * 1024 * 1024;

	private PackScanner() {
	}

	/** @return texture path to the sorted list of packs that contain it */
	public static Map<String, List<Path>> scan(Path packsDir, String excludedName) throws IOException {
		Map<String, List<Path>> result = new TreeMap<>();
		List<Path> packs;
		try (Stream<Path> files = Files.list(packsDir)) {
			packs = files.filter(p -> !p.getFileName().toString().equals(excludedName)).sorted().toList();
		}
		for (Path pack : packs) {
			try {
				for (String texture : list(pack)) {
					result.computeIfAbsent(texture, key -> new ArrayList<>()).add(pack);
				}
			} catch (IOException | RuntimeException e) {
				System.err.println("[TextureMixer] Skipped " + pack + ": " + e);
			}
		}
		return result;
	}

	private static List<String> list(Path pack) throws IOException {
		List<String> names = new ArrayList<>();
		if (Files.isDirectory(pack)) {
			if (!Files.isRegularFile(pack.resolve("pack.mcmeta"))) return names;
			Path assets = pack.resolve("assets");
			if (!Files.isDirectory(assets)) return names;
			try (Stream<Path> walk = Files.walk(assets)) {
				walk.filter(Files::isRegularFile)
						.map(p -> pack.relativize(p).toString().replace('\\', '/'))
						.filter(PackScanner::isTexture)
						.forEach(names::add);
			}
		} else if (pack.toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
			try (ZipFile zip = new ZipFile(pack.toFile())) {
				if (zip.getEntry("pack.mcmeta") == null) return names;
				Enumeration<? extends ZipEntry> entries = zip.entries();
				while (entries.hasMoreElements()) {
					String name = entries.nextElement().getName();
					if (isTexture(name)) names.add(name);
				}
			}
		}
		return names;
	}

	static boolean isTexture(String name) {
		return !name.contains("..") && !name.contains("//") && TEXTURE.matcher(name).matches();
	}

	/** @return file contents, or null when the pack has no such file */
	public static byte[] read(Path pack, String name) throws IOException {
		if (Files.isDirectory(pack)) {
			Path file = pack.resolve(name);
			return Files.isRegularFile(file) && Files.size(file) <= MAX_BYTES ? Files.readAllBytes(file) : null;
		}
		try (ZipFile zip = new ZipFile(pack.toFile())) {
			ZipEntry entry = zip.getEntry(name);
			if (entry == null) return null;
			try (InputStream in = zip.getInputStream(entry)) {
				byte[] data = in.readNBytes(MAX_BYTES + 1);
				if (data.length > MAX_BYTES) throw new IOException("File too large: " + name);
				return data;
			}
		}
	}
}
