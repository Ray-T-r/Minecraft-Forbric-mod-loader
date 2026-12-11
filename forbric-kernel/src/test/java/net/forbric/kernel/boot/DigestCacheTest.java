/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import net.fabricmc.api.EnvType;
import net.forbric.api.CompatibilityFindings;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

/**
 * Arbitration fingerprints every jar by its SHA-256 (NestedCandidateInventory), and the selection is checked again
 * against those digests once discovery has run (NestedCandidatePlan.verify). Before the digest cache every launch
 * hashed every byte of every jar in {@code mods/}, every nested jar it carries and every extracted copy of those,
 * and the check hashed the selected ones again: about 590 MB through SHA-256 for a 97-jar pack whose jars had not
 * changed since the last launch.
 *
 * <p>Measured from outside, by what the JVM reads from the files (JFR's {@code jdk.FileRead}), so the measurement
 * does not depend on how the kernel counts. A launch here is what a real one does: {@code arbitrate} (the scan)
 * and then {@code arbitrateNested} (the check) with the nested files discovery reached.
 */
@ResourceLock("ModCatalog") @ResourceLock("system-properties")
class DigestCacheTest {
	/** Incompressible, so the jars that carry it are at least this big and hashing one reads all of it. */
	private static final int PAYLOAD = 1 << 20;

	@TempDir Path root;

	@BeforeEach @AfterEach void reset() {
		DuplicateModArbiter.reset(); MultiLoaderArbiter.reset(); CompatibilityFindings.reset();
		System.clearProperty("forbric.digestCache");
	}

	@Test void aSecondLaunchOverUnchangedJarsReadsNoneOfThemWhole() throws Exception {
		install();
		long first = bytesRead(this::launch), second = bytesRead(this::launch);
		assertTrue(first >= 3L * PAYLOAD, "the measurement must see the first launch read the jars: " + first + " bytes");
		assertTrue(second < PAYLOAD / 4, "a launch over the same jars read " + second + " bytes (the first read " + first
				+ "): their digests were computed again");
	}

	@Test void aJarWhoseFileChangedIsFingerprintedAgainAndOnlyThatJar() throws Exception {
		install();
		launch(); launch();
		Path other = mods().resolve("other.jar");
		Files.setLastModifiedTime(other, FileTime.from(Instant.now().minus(Duration.ofDays(2))));
		long third = bytesRead(this::launch);
		assertTrue(third >= Files.size(other), "a jar with another modification time must be read again: " + third + " bytes");
		assertTrue(third < Files.size(other) + PAYLOAD / 4, "only that jar is read again, not the others: " + third + " bytes");
		assertDigestsAreTheBytes();
	}

	@Test void replacedContentGetsItsOwnDigestWhateverTheCacheHeld() throws Exception {
		install();
		launch(); launch();
		Path other = mods().resolve("other.jar");
		String before = DuplicateModArbiter.currentPlan().inventory().nodes().get(other.toAbsolutePath()).digest();
		// A different size first, then the same size with the modification time put back: what a copy that keeps
		// timestamps (cp -p, an unzip) does. Both must be seen.
		Files.write(other, fabric("other", "2", Map.of(), payload(7, PAYLOAD + 4096)));
		launch();
		String bigger = assertDigestsAreTheBytes().get(other.toAbsolutePath());
		assertNotEquals(before, bigger);
		byte[] sameSize = Files.readAllBytes(other); sameSize[sameSize.length / 2] ^= 1;
		FileTime biggerStamp = Files.getLastModifiedTime(other);
		Files.write(other, sameSize); Files.setLastModifiedTime(other, biggerStamp);
		launch();
		String flipped = assertDigestsAreTheBytes().get(other.toAbsolutePath());
		if (other.getFileSystem().supportedFileAttributeViews().contains("unix")) {
			// The inode's change time cannot be put back, so it tells this rewrite from the last.
			assertNotEquals(bigger, flipped);
		}
	}

	@Test void anExtractedNestedJarThatIsGoneIsExtractedAgain() throws Exception {
		install();
		launch();
		Path nested = DuplicateModArbiter.currentPlan().nestedFiles().getFirst();
		Files.delete(nested);
		launch();
		NestedCandidatePlan plan = DuplicateModArbiter.currentPlan();
		assertEquals(List.of(nested), plan.nestedFiles());
		assertTrue(Files.isRegularFile(nested), "the nested jar must be extracted again");
		assertEquals(plan.inventory().nodes().get(nested).digest(), NestedCandidateInventory.digest(nested));
		assertTrue(plan.verify(plan.nestedFiles()));
	}

	@Test void aNestedDigestIsTakenOnlyWithItsCopyOnDisk() throws Exception {
		install();
		launch();
		Path file = root.resolve(".forbric-kernel/candidates").resolve(DigestCache.FILE);
		List<String> lines = new ArrayList<>(Files.readAllLines(file));
		int nested = 0;
		for (int i = 0; i < lines.size(); i++) if (lines.get(i).startsWith("E\t")) {
			// A record whose digest names bytes nobody extracted: it must not be what the scan settles on.
			lines.set(i, lines.get(i).substring(0, lines.get(i).length() - 64) + "f".repeat(64)); nested++;
		}
		assertEquals(1, nested, String.join("\n", lines));
		Files.write(file, lines);
		launch();
		assertDigestsAreTheBytes();
		assertTrue(Files.readAllLines(file).stream().noneMatch(line -> line.endsWith("f".repeat(64))), "the record is put right");
	}

	@Test void switchedOffEveryLaunchReadsEveryJarAgain() throws Exception {
		install();
		System.setProperty("forbric.digestCache", "off");
		long first = bytesRead(this::launch), second = bytesRead(this::launch);
		assertTrue(second >= 3L * PAYLOAD, "with the cache switched off a launch reads the jars as before: " + second
				+ " bytes (the first read " + first + ")");
	}

	// ---- the cache on its own ----

	@Test void aDigestIsKeptForTheNextLaunchUnderItsStamp() throws Exception {
		Path jar = jar("kept.jar", 11);
		DigestCache first = DigestCache.in(root.resolve("cache"));
		assertEquals(NestedCandidateInventory.digest(jar), first.digest(jar));
		assertEquals(Files.size(jar), first.bytesRead());
		first.save();
		DigestCache second = DigestCache.in(root.resolve("cache"));
		assertEquals(NestedCandidateInventory.digest(jar), second.digest(jar));
		assertEquals(0, second.bytesRead(), "an unchanged file is known by its stamp");
	}

	@Test void aFileChangedTooRecentlyForItsClockToTellIsReadAgain() throws Exception {
		// A FAT volume's two-second clock, and a change in the tick the read starts in: a second change in the same
		// tick would carry the same time, so the stamp proves nothing.
		long tick = 2_000_000_000L, changed = 1_764_150_000L * 1_000_000_000L;
		assertEquals(tick, DigestCache.granularity(changed));
		assertFalse(DigestCache.settled(changed, changed + tick - 1));
		assertTrue(DigestCache.settled(changed, changed + tick));
		assertEquals(1, DigestCache.granularity(changed + 123_456_789L), "a nanosecond clock");
		assertEquals(1_000, DigestCache.granularity(changed + 123_456_000L), "a microsecond clock");
		assertTrue(DigestCache.settled(changed + 123_456_789L, changed + 123_456_790L));
		// A file whose time is ahead of the read (the next even second): not kept, read again next launch.
		Path jar = jar("recent.jar", 12);
		long ahead = (System.currentTimeMillis() / 2000 + 2) * 2000;
		Files.setLastModifiedTime(jar, FileTime.fromMillis(ahead));
		DigestCache first = DigestCache.in(root.resolve("cache"));
		first.digest(jar); first.save();
		DigestCache second = DigestCache.in(root.resolve("cache"));
		assertEquals(NestedCandidateInventory.digest(jar), second.digest(jar));
		assertEquals(Files.size(jar), second.bytesRead());
	}

	@Test void anotherFormatOrKernelStartsTheFileAfreshAndBadLinesAreDropped() throws Exception {
		Path jar = jar("format.jar", 13), cache = root.resolve("cache");
		DigestCache first = DigestCache.in(cache); first.digest(jar); first.save();
		Path file = cache.resolve(DigestCache.FILE);
		List<String> lines = new ArrayList<>(Files.readAllLines(file));
		assertEquals(2, lines.size(), String.join("\n", lines));
		lines.add("F\tnot a record");
		lines.add("E\t" + "0".repeat(64) + "\t1\t2\t3\tname\tnot-a-digest");
		Files.write(file, lines);
		DigestCache kept = DigestCache.in(cache);
		assertEquals(NestedCandidateInventory.digest(jar), kept.digest(jar));
		assertEquals(0, kept.bytesRead(), "the good line still counts");
		kept.save();
		assertEquals(lines.subList(0, 2), Files.readAllLines(file), "the bad lines are not written back");
		lines.set(0, lines.getFirst() + "-another-kernel");
		Files.write(file, lines);
		DigestCache other = DigestCache.in(cache);
		assertEquals(NestedCandidateInventory.digest(jar), other.digest(jar));
		assertEquals(Files.size(jar), other.bytesRead(), "a file another format or kernel wrote is not read");
	}

	@Test void onlyWhatThisLaunchUsedIsWrittenBack() throws Exception {
		Path kept = jar("kept.jar", 14), removed = jar("removed.jar", 15), cache = root.resolve("cache");
		DigestCache first = DigestCache.in(cache); first.digest(kept); first.digest(removed); first.save();
		Path file = cache.resolve(DigestCache.FILE);
		assertEquals(3, Files.readAllLines(file).size());
		Files.delete(removed);
		DigestCache second = DigestCache.in(cache); second.digest(kept); second.save();
		List<String> lines = Files.readAllLines(file);
		assertEquals(2, lines.size(), String.join("\n", lines));
		assertTrue(lines.get(1).endsWith(DigestCache.escape(kept.toAbsolutePath().normalize().toString())));
		FileTime written = Files.getLastModifiedTime(file);
		DigestCache third = DigestCache.in(cache); third.digest(kept); third.save();
		assertEquals(written, Files.getLastModifiedTime(file), "nothing new: the file is left as it is");
	}

	@Test void namesWithTabsAndNewlinesSurviveTheFile() {
		String name = "odd\tname\nwith\\escapes\r.jar";
		assertEquals(name, DigestCache.unescape(DigestCache.escape(name)));
		assertFalse(DigestCache.escape(name).contains("\t"));
		assertFalse(DigestCache.escape(name).contains("\n"));
	}

	// ---- helpers ----

	private Path jar(String name, long seed) throws Exception {
		Path jar = Files.createDirectories(root.resolve("loose")).resolve(name);
		Files.write(jar, payload(seed, 64 * 1024));
		Files.setLastModifiedTime(jar, FileTime.from(Instant.now().minus(Duration.ofHours(1))));
		return jar;
	}

	private Path mods() throws Exception { return Files.createDirectories(root.resolve("mods")); }

	/** A Fabric mod that carries a Fabric library, and one that carries nothing; each with an incompressible payload. */
	private void install() throws Exception {
		byte[] library = fabric("library", "1", Map.of(), payload(1, PAYLOAD));
		write("host.jar", fabric("host", "1", Map.of("META-INF/jars/library.jar", library), payload(2, PAYLOAD)));
		write("other.jar", fabric("other", "1", Map.of(), payload(3, PAYLOAD)));
	}

	private void write(String name, byte[] bytes) throws Exception {
		Path jar = Files.write(mods().resolve(name), bytes);
		// Put down an hour ago, as a pack's jars are by the time it is launched.
		Files.setLastModifiedTime(jar, FileTime.from(Instant.now().minus(Duration.ofHours(1))));
	}

	/** One launch: the scan, then the check against what discovery reached, as KernelBoot drives them. */
	private void launch() throws Exception {
		DuplicateModArbiter.reset(); MultiLoaderArbiter.reset(); CompatibilityFindings.reset();
		DuplicateModArbiter.arbitrate(mods(), EnvType.CLIENT);
		NestedCandidatePlan plan = DuplicateModArbiter.currentPlan();
		assertNotNull(plan);
		assertEquals(1, plan.nestedFiles().size());
		DuplicateModArbiter.arbitrateNested(EnvType.CLIENT, plan.nestedFiles());
		assertEquals(List.of(), CompatibilityFindings.all().stream().filter(f -> f.id().startsWith("arbitration:")).toList(),
				"the selection must check out against the files on disk");
	}

	/** Every node's digest is the SHA-256 of the bytes on disk now. */
	private Map<Path, String> assertDigestsAreTheBytes() throws Exception {
		Map<Path, String> digests = new LinkedHashMap<>();
		for (var node : DuplicateModArbiter.currentPlan().inventory().nodes().values()) {
			assertEquals(NestedCandidateInventory.digest(node.path()), node.digest(), "digest of " + node.path());
			digests.put(node.path(), node.digest());
		}
		return digests;
	}

	private interface Launch { void run() throws Exception; }

	/** Bytes the JVM read from files under the test's directory while {@code launch} ran. */
	private long bytesRead(Launch launch) throws Exception {
		Set<String> prefixes = new LinkedHashSet<>(List.of(root.toAbsolutePath().toString(), root.toRealPath().toString()));
		Path dump = Files.createTempFile("digest-cache-test", ".jfr");
		try (Recording recording = new Recording()) {
			recording.enable("jdk.FileRead").withThreshold(Duration.ZERO).withoutStackTrace();
			recording.start();
			launch.run();
			recording.stop();
			recording.dump(dump);
			long total = 0;
			for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
				String path = event.getString("path");
				if (path == null || prefixes.stream().noneMatch(path::startsWith)) continue;
				long read = event.getLong("bytesRead");
				if (read > 0) total += read;
			}
			return total;
		} finally {
			Files.deleteIfExists(dump);
		}
	}

	private static byte[] payload(long seed, int size) {
		byte[] bytes = new byte[size]; new Random(seed).nextBytes(bytes); return bytes;
	}

	private static byte[] fabric(String id, String version, Map<String, byte[]> children, byte[] payload) throws Exception {
		Map<String, byte[]> all = new TreeMap<>(children);
		all.put("assets/" + id + "/payload.bin", payload);
		String jars = String.join(",", children.keySet().stream().map(name -> "{\"file\":\"" + name + "\"}").toList());
		all.put("fabric.mod.json", ("{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"" + version
				+ "\",\"jars\":[" + jars + "]}").getBytes(StandardCharsets.UTF_8));
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (var entry : all.entrySet()) {
				ZipEntry part = new ZipEntry(entry.getKey()); part.setTime(0);
				zip.putNextEntry(part); zip.write(entry.getValue()); zip.closeEntry();
			}
		}
		return bytes.toByteArray();
	}
}
