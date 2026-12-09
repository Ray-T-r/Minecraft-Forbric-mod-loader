/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.boot;

import java.nio.file.Path;
import java.util.*;
import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.kernel.discovery.EarlyServiceJars;
import net.forbric.kernel.util.Caught;

/** One selection, consumed by both actual discoveries; verification never chooses another winner. */
public final class NestedCandidatePlan {
	private final NestedCandidateInventory inventory;
	private final JointCandidateSelector.Result selection;
	private final net.forbric.kernel.fabric.NestedFabricRequirements.Resolution<Path> oneModPerId;

	NestedCandidatePlan(NestedCandidateInventory inventory, JointCandidateSelector.Result selection,
			net.forbric.kernel.fabric.NestedFabricRequirements.Resolution<Path> oneModPerId) {
		this.inventory = inventory; this.selection = selection; this.oneModPerId = oneModPerId;
	}
	public NestedCandidateInventory inventory() { return inventory; }
	public Set<Path> selected() { return selection.selected(); }
	public JointCandidateSelector.Result selection() { return selection; }
	/**
	 * The nested Fabric mods arbitration selected that Fabric Loader's one mod per id leaves out, with what then goes
	 * with them (what only they bundle, what only they satisfied), over every arbitration round (none of it is in
	 * {@link #selected}); and those it would leave out but an anchored mod keeps back (still selected).
	 * {@code FabricUniqueIds}.
	 */
	public net.forbric.kernel.fabric.NestedFabricRequirements.Resolution<Path> oneModPerId() { return oneModPerId; }
	/**
	 * Uses selected parent edges, never the digest directory's name, as display provenance.
	 *
	 * <p>A mod whose only carrier is an early-service jar of {@code mods/} ({@link EarlyServiceJars}) is the player's own:
	 * that jar declares no mod of its own, so the mod it carries is what the player installed, as genuine FML lists it.
	 */
	Optional<String> bundledBy(Path file) {
		Path path = file.toAbsolutePath().normalize();
		var node = inventory.nodes().get(path);
		if (node == null || !selected().contains(path)) return Optional.empty();
		if (node.root()) return Optional.of("");
		Set<String> owners = new LinkedHashSet<>(); Set<Path> visited = new HashSet<>();
		boolean wrapped = false;
		Deque<Path> pending = new ArrayDeque<>(); pending.add(path);
		while (!pending.isEmpty()) {
			Path child = pending.removeFirst(); if (!visited.add(child)) continue;
			for (var edge : inventory.edges()) if (edge.child().equals(child) && selected().contains(edge.parent())) {
				var parent = inventory.nodes().get(edge.parent());
				if (parent.claim() != null && !parent.claim().modIds().isEmpty()) owners.addAll(parent.claim().modIds());
				else if (parent.root() && EarlyServiceJars.located(parent.path())) wrapped = true;
				else pending.add(edge.parent());
			}
		}
		if (owners.isEmpty() && wrapped) return Optional.of("");
		return Optional.of(owners.size() == 1 && !wrapped ? owners.iterator().next() : KernelModCatalog.UNKNOWN_PARENT);
	}

	/**
	 * The selected jars that carry a mod on behalf of the early-service jar {@code root}: its nested jars, reached through
	 * jars without a mod of their own, up to and including the first that has one. Empty for any other jar — a jar with a
	 * mod of its own answers for itself.
	 */
	List<Path> carriedFor(Path root) {
		Path start = root.toAbsolutePath().normalize();
		var node = inventory.nodes().get(start);
		if (node == null || !node.root() || !selected().contains(start) || !EarlyServiceJars.located(start)) return List.of();
		List<Path> carried = new ArrayList<>(); Set<Path> visited = new HashSet<>();
		Deque<Path> pending = new ArrayDeque<>(); pending.add(start);
		while (!pending.isEmpty()) {
			Path parent = pending.removeFirst(); if (!visited.add(parent)) continue;
			for (var edge : inventory.edges()) if (edge.parent().equals(parent) && selected().contains(edge.child())) {
				var child = inventory.nodes().get(edge.child());
				if (child.claim() != null && !child.claim().modIds().isEmpty()) { if (!carried.contains(child.path())) carried.add(child.path()); }
				else pending.add(child.path());
			}
		}
		return List.copyOf(carried);
	}
	public List<Path> nestedFiles() {
		return inventory.nodes().values().stream().filter(n -> !n.root() && selected().contains(n.path()))
				.map(NestedCandidateInventory.Node::path).toList();
	}

	/**
	 * All selected files are checked again, and every selected nested digest must reach actual discovery. A file is
	 * read again only when the file system no longer describes it as the scan found it (DigestCache): its size,
	 * times and inode are compared every time.
	 */
	public boolean verify(List<Path> actualNested) {
		// Each discrepancy is filed under the mod whose file it concerns, never under the first jar in mods/.
		Map<String, List<String>> discrepancies = new LinkedHashMap<>();
		Set<String> expected = new HashSet<>(), observed = new HashSet<>();
		Set<String> allSelected = new HashSet<>();
		for (Path path : selected()) {
			var node = inventory.nodes().get(path); allSelected.add(node.digest());
			if (!node.root()) expected.add(node.digest());
			try { if (!node.digest().equals(inventory.digestOf(path))) note(discrepancies, path, "selected jar changed: " + path); }
			catch (Exception unavailable) { Caught.expected(unavailable); note(discrepancies, path, "selected jar unavailable: " + path); }
		}
		for (Path path : actualNested) {
			try {
				String digest = inventory.digestOf(path); observed.add(digest);
				if (!allSelected.contains(digest)) note(discrepancies, path, "unselected jar reached discovery: " + path);
			} catch (Exception unavailable) { Caught.expected(unavailable); note(discrepancies, path, "discovered jar unreadable: " + path); }
		}
		for (String digest : expected) if (!observed.contains(digest)) {
			Path missing = selected().stream().filter(p -> inventory.nodes().get(p).digest().equals(digest)).findFirst().orElse(null);
			note(discrepancies, missing, "selected nested digest missing: " + digest);
		}
		inventory.fingerprinted("re-checked");
		if (discrepancies.isEmpty()) return true;
		for (var owner : discrepancies.entrySet()) {
			CompatibilityFindings.record(new CompatibilityFinding("arbitration:materialization", owner.getKey(),
					"Selected mod files", "arbitration:materialization", CompatibilityFinding.Confidence.CONFIRMED, true,
					"The discovered files differ from the jointly selected candidates", owner.getValue()));
		}
		return false;
	}

	private void note(Map<String, List<String>> discrepancies, Path path, String detail) {
		discrepancies.computeIfAbsent(ownerOf(path), ignored -> new ArrayList<>()).add(detail);
	}

	/** The mod a physical file belongs to: its own claim, else the nearest claimed bundling parent, else "forbric". */
	String ownerOf(Path file) {
		if (file == null) return "forbric";
		Deque<Path> pending = new ArrayDeque<>(List.of(file.toAbsolutePath().normalize())); Set<Path> visited = new HashSet<>();
		while (!pending.isEmpty()) {
			Path path = pending.removeFirst(); if (!visited.add(path)) continue;
			var node = inventory.nodes().get(path); if (node == null) continue;
			if (node.claim() != null && !node.claim().modIds().isEmpty()) return node.claim().modIds().getFirst();
			for (var edge : inventory.edges()) if (edge.child().equals(path)) pending.add(edge.parent());
		}
		return "forbric";
	}
}
