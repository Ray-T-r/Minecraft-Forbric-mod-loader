/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import net.forbric.kernel.util.Caught;
import net.forbric.kernel.util.ForbricBranding;

/**
 * The SHA-256 of every jar arbitration fingerprints, kept from one launch to the next.
 *
 * <p>Arbitration knows a jar by its digest (NestedCandidateInventory), and checks the selection against the files
 * once more after discovery (NestedCandidatePlan.verify). Computed afresh, that read every byte of every jar in
 * {@code mods/}, every nested jar they carry and every extracted copy of those, then the selected ones again: about
 * 590 MB through SHA-256 on each launch of a 97-jar pack whose jars had not changed.
 *
 * <p>Two kinds of record, both in {@code .forbric-kernel/candidates/digests.tsv}:
 * <ul>
 * <li>a file's digest, under its path and a stamp of what the file system says about it: size, modification time,
 *     change time where there is one (it cannot be set back, so a rewrite that restores the modification time is
 *     still seen), creation time and file key (the inode). Any of them different and the file is read again.
 * <li>a nested jar's digest, under its parent's digest and what the parent's central directory says about the entry
 *     (CRC-32, sizes, name). Used only while the copy extracted from it is still on disk with that digest, so the
 *     scan always ends on real bytes.
 * </ul>
 *
 * <p>A file whose last change is too recent for its file system's clock to tell a later change from it (a FAT
 * volume rounds to two seconds) is not trusted by its stamp: it is read again next time, as Git treats a racily
 * clean index entry. The first line names the format and the kernel's version; a different one and the file is
 * started again. Written through a temporary file moved into place, and only with what this launch used, so it
 * holds the instance's current jars and nothing else. {@code -Dforbric.digestCache=off} reads every jar every time.
 */
final class DigestCache {
	static final String SWITCH = "forbric.digestCache";
	static final String FILE = "digests.tsv";
	/** What a line means; bumped when that changes. With the kernel's version, the file's first line. */
	private static final String FORMAT = "forbric-digests\t1";
	private static final Pattern SHA_256 = Pattern.compile("[0-9a-f]{64}");

	private record Known(String stamp, String digest) { }
	/** {@code changed}: the later of the modification and change times, in nanoseconds since the epoch. */
	private record Stat(String stamp, long changed) { }

	private final Path file;
	private final boolean on;
	private final Map<String, Known> files = new HashMap<>();
	private final Map<String, String> entries = new HashMap<>();
	private final Set<String> usedFiles = new HashSet<>(), usedEntries = new HashSet<>();
	/** The files looked up since the last summary: one asked about twice is counted once. */
	private final Set<String> counted = new HashSet<>();
	/** What the file holds is not what this launch would write. */
	private boolean stale;
	private long fileLookups, fileHits, entryLookups, entryHits, bytesRead;
	private long reportedFiles, reportedFileHits, reportedEntries, reportedEntryHits, reportedBytes;

	private DigestCache(Path file, boolean on) {
		this.file = file; this.on = on;
	}

	/** The digests kept in {@code directory} ({@code null}: this launch only). */
	static DigestCache in(Path directory) {
		boolean on = !"off".equalsIgnoreCase(System.getProperty(SWITCH, "on"));
		DigestCache cache = new DigestCache(on && directory != null ? directory.resolve(FILE) : null, on);
		cache.load();
		return cache;
	}

	/** The SHA-256 of {@code path}'s bytes, read whole: what every digest here stands for. */
	static String sha256(Path path) throws IOException {
		return sha256(path, new long[1]);
	}

	/** {@code path}'s digest: the one recorded when its stamp is the same, else read and recorded. */
	synchronized String digest(Path path) throws IOException {
		String key = path.toAbsolutePath().normalize().toString();
		boolean first = counted.add(key);
		if (first) fileLookups++;
		if (!on) return read(path);
		Stat before = stat(path);
		Known known = files.get(key);
		if (known != null && known.stamp().equals(before.stamp())) {
			if (first) fileHits++;
			usedFiles.add(key);
			return known.digest();
		}
		long from = epochNanos(Instant.now());
		String digest = read(path);
		// Changed while it was read, or too recently for its clock: not to be known by this stamp.
		if (before.equals(stat(path)) && settled(before.changed(), from)) {
			files.put(key, new Known(before.stamp(), digest)); usedFiles.add(key);
			stale = true;
		} else if (files.remove(key) != null) {
			stale = true;
		}
		return digest;
	}

	/** The digest of {@code entry} in the jar whose bytes digest to {@code parent}, as an earlier read found it; or null. */
	synchronized String entry(String parent, ZipEntry entry) {
		entryLookups++;
		String key = on ? entryKey(parent, entry) : null;
		return key == null ? null : entries.get(key);
	}

	/** {@link #entry(String, ZipEntry)}'s answer was used: its copy is still there. */
	synchronized void reused(String parent, ZipEntry entry) {
		String key = entryKey(parent, entry);
		if (key == null) return;
		entryHits++; usedEntries.add(key);
	}

	/** {@code entry} of the jar whose bytes digest to {@code parent} was read, and its bytes digest to {@code digest}. */
	synchronized void entry(String parent, ZipEntry entry, String digest, long bytes) {
		bytesRead += bytes;
		String key = on ? entryKey(parent, entry) : null;
		if (key == null) return;
		usedEntries.add(key);
		if (!digest.equals(entries.put(key, digest))) stale = true;
	}

	/** What was fingerprinted since the last summary, for the log. */
	synchronized String summary() {
		long jars = fileLookups - reportedFiles, nested = entryLookups - reportedEntries;
		long cached = fileHits - reportedFileHits + entryHits - reportedEntryHits, bytes = bytesRead - reportedBytes;
		reportedFiles = fileLookups; reportedEntries = entryLookups; reportedFileHits = fileHits; reportedEntryHits = entryHits;
		reportedBytes = bytesRead; counted.clear();
		return String.format(Locale.ROOT, "%d jar file(s)%s: %d from the digest cache, %.1f MB read%s", jars,
				nested == 0 ? "" : " and " + nested + " nested jar(s)", cached, bytes / 1048576.0, on ? "" : " (-D" + SWITCH + "=off)");
	}

	/** Bytes read to compute digests, since this cache was opened. */
	synchronized long bytesRead() {
		return bytesRead;
	}

	/** Writes what this launch used, when that is not what the file already holds. Never throws. */
	synchronized void save() {
		if (file == null) return;
		if (!stale && usedFiles.containsAll(files.keySet()) && usedEntries.containsAll(entries.keySet())) return;
		StringBuilder out = new StringBuilder(header()).append('\n');
		for (String key : new TreeSet<>(usedFiles)) {
			Known known = files.get(key);
			if (known != null) out.append("F\t").append(escape(known.stamp())).append('\t').append(known.digest()).append('\t')
					.append(escape(key)).append('\n');
		}
		for (String key : new TreeSet<>(usedEntries)) {
			String digest = entries.get(key);
			if (digest != null) out.append("E\t").append(key).append('\t').append(digest).append('\n');
		}
		Path temporary = null;
		try {
			Files.createDirectories(file.getParent());
			temporary = Files.createTempFile(file.getParent(), ".digests-", ".tmp");
			Files.writeString(temporary, out, StandardCharsets.UTF_8);
			try {
				Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException unsupported) {
				Caught.expected(unsupported);
				Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
			}
			files.keySet().retainAll(usedFiles); entries.keySet().retainAll(usedEntries);
			stale = false;
		} catch (IOException unwritable) {
			Caught.warn(unwritable, "[Forbric/Digests] could not keep the jar digests in %s; the next launch reads every jar again", file);
		} finally {
			if (temporary != null) {
				try { Files.deleteIfExists(temporary); }
				catch (IOException leftOver) { Caught.expected(leftOver); }
			}
		}
	}

	private void load() {
		if (file == null || !Files.isRegularFile(file)) return;
		List<String> lines;
		try {
			lines = Files.readAllLines(file, StandardCharsets.UTF_8);
		} catch (IOException unreadable) {
			// Nothing is known then, and the file is written afresh.
			Caught.expected(unreadable);
			stale = true;
			return;
		}
		if (lines.isEmpty() || !lines.getFirst().equals(header())) { stale = true; return; }
		for (String line : lines.subList(1, lines.size())) {
			String[] field = line.split("\t", -1);
			if (field.length == 4 && field[0].equals("F") && SHA_256.matcher(field[2]).matches()) {
				files.put(unescape(field[3]), new Known(unescape(field[1]), field[2]));
			} else if (field.length == 7 && field[0].equals("E") && SHA_256.matcher(field[1]).matches()
					&& SHA_256.matcher(field[6]).matches()) {
				entries.put(String.join("\t", Arrays.asList(field).subList(1, 6)), field[6]);
			} else {
				stale = true;
			}
		}
	}

	private static String header() {
		return FORMAT + "\t" + Objects.requireNonNullElse(ForbricBranding.version(), "dev");
	}

	private String read(Path path) throws IOException {
		long[] count = new long[1];
		String digest = sha256(path, count);
		bytesRead += count[0];
		return digest;
	}

	private static String sha256(Path path, long[] count) throws IOException {
		MessageDigest sha = sha256();
		try (InputStream in = Files.newInputStream(path)) {
			byte[] buffer = new byte[65536];
			for (int n; (n = in.read(buffer)) >= 0;) { sha.update(buffer, 0, n); count[0] += n; }
		}
		return HexFormat.of().formatHex(sha.digest());
	}

	static MessageDigest sha256() {
		try { return MessageDigest.getInstance("SHA-256"); }
		catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
	}

	/** Null when the entry cannot be keyed: a parent of unknown content, or sizes the central directory does not give. */
	private static String entryKey(String parent, ZipEntry entry) {
		if (parent == null || !SHA_256.matcher(parent).matches() || entry.getCrc() < 0 || entry.getSize() < 0
				|| entry.getCompressedSize() < 0) return null;
		return parent + "\t" + Long.toHexString(entry.getCrc()) + "\t" + entry.getSize() + "\t" + entry.getCompressedSize()
				+ "\t" + escape(entry.getName());
	}

	private static Stat stat(Path path) throws IOException {
		boolean unix = path.getFileSystem().supportedFileAttributeViews().contains("unix");
		Map<String, Object> attributes = Files.readAttributes(path,
				unix ? "unix:size,lastModifiedTime,ctime,creationTime,fileKey" : "size,lastModifiedTime,creationTime,fileKey");
		long modified = nanos(attributes.get("lastModifiedTime")), changed = modified;
		Object ctime = attributes.get("ctime");
		if (ctime instanceof FileTime) changed = Math.max(changed, nanos(ctime));
		String stamp = attributes.get("size") + "/" + modified + "/" + (ctime instanceof FileTime ? nanos(ctime) : "-") + "/"
				+ (attributes.get("creationTime") instanceof FileTime ? nanos(attributes.get("creationTime")) : "-") + "/"
				+ Objects.toString(attributes.get("fileKey"), "-");
		return new Stat(stamp, changed);
	}

	private static long nanos(Object time) {
		return ((FileTime) time).to(TimeUnit.NANOSECONDS);
	}

	private static long epochNanos(Instant instant) {
		return ChronoUnit.NANOS.between(Instant.EPOCH, instant);
	}

	/**
	 * Whether a file last changed at {@code changed} and read from {@code from} on can be known by its stamp: whether
	 * a change after the read would show as another time. Its clock's tick is no coarser than what the time is a
	 * multiple of, so the read must start at least that long after the change.
	 */
	static boolean settled(long changed, long from) {
		return from - changed >= granularity(changed);
	}

	/** The coarsest tick {@code nanos} can have been rounded to: 1 ns, 10 ns, ... 1 s, or 2 s (FAT). */
	static long granularity(long nanos) {
		long tick = 1;
		for (long next = 10; next <= 1_000_000_000L; next *= 10) {
			if (nanos % next != 0) return tick;
			tick = next;
		}
		return nanos % 2_000_000_000L == 0 ? 2_000_000_000L : tick;
	}

	static String escape(String text) {
		StringBuilder out = new StringBuilder(text.length());
		for (char c : text.toCharArray()) {
			switch (c) {
				case '\\' -> out.append("\\\\");
				case '\t' -> out.append("\\t");
				case '\n' -> out.append("\\n");
				case '\r' -> out.append("\\r");
				default -> out.append(c);
			}
		}
		return out.toString();
	}

	static String unescape(String text) {
		StringBuilder out = new StringBuilder(text.length());
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (c != '\\' || i + 1 == text.length()) { out.append(c); continue; }
			char next = text.charAt(++i);
			out.append(switch (next) { case 't' -> '\t'; case 'n' -> '\n'; case 'r' -> '\r'; default -> next; });
		}
		return out.toString();
	}
}
