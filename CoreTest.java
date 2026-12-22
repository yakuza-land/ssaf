import dev.texturemixer.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

public class CoreTest {
	public static void main(String[] args) throws Exception {
		Path dir = Files.createTempDirectory("packs");
		String a = "assets/minecraft/textures/item/apple.png";
		String b = "assets/minecraft/textures/block/stone.png";
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(dir.resolve("Пак A.zip")))) {
			for (String name : new String[]{"pack.mcmeta", a, b, "assets/../textures/x.png"}) {
				zip.putNextEntry(new ZipEntry(name));
				zip.write("A".getBytes());
			}
		}
		Path folder = dir.resolve("B");
		Files.createDirectories(folder.resolve(a).getParent());
		Files.writeString(folder.resolve("pack.mcmeta"), "{}");
		Files.writeString(folder.resolve(a), "B");
		Files.writeString(folder.resolve(a + ".mcmeta"), "anim");

		var found = PackScanner.scan(dir, MixStore.PACK_NAME);
		check(found.size() == 2 && found.get(a).size() == 2, "scan");

		var selection = Map.of(a, "B", b, "Пак A.zip");
		MixStore.build(dir, selection);
		MixStore.build(dir, selection);
		Path out = dir.resolve(MixStore.PACK_NAME);
		check(Files.readString(out.resolve(a)).equals("B"), "folder source");
		check(Files.readString(out.resolve(b)).equals("A"), "zip source");
		check(Files.readString(out.resolve(a + ".mcmeta")).equals("anim"), "animation");
		check(PackScanner.scan(dir, MixStore.PACK_NAME).get(a).size() == 2, "own pack excluded");

		Path config = dir.resolve("c.properties");
		MixStore.save(config, selection);
		check(MixStore.load(config).equals(selection), "config");
		System.out.println("ALL TESTS PASSED");
	}

	private static void check(boolean ok, String name) {
		if (!ok) throw new AssertionError(name);
	}
}
