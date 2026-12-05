/*
 * Copyright 2026 The Forbric Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.forbric.kernel.runtime;

import java.net.URL;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.apache.maven.artifact.versioning.InvalidVersionSpecificationException;
import org.apache.maven.artifact.versioning.VersionRange;

import net.forbric.kernel.metadata.forge.FmlDeclaredValues;
import net.forbric.kernel.util.Caught;
import net.neoforged.neoforgespi.language.IModInfo;

/**
 * One {@code [[dependencies.<modId>]]} entry of a kernel-built {@link KernelModInfo}, as {@code IModInfo.getDependencies()}
 * lists it.
 *
 * <p>NeoForge's own {@code ModInfo$ModVersion} is package-private, so this answers the same keys the same way
 * ({@code javap}, staged carrier): {@code modId}; {@code type} upper-cased into {@code DependencyType}, else
 * {@code REQUIRED}; {@code reason}; {@code versionRange} as a Maven range, else {@code IModInfo.UNBOUNDED};
 * {@code ordering}, else {@code NONE}; {@code side}, else {@code BOTH}; {@code referralUrl} through
 * {@code StringUtils.toURL}. NeoForge refuses the whole file over a value it cannot read; the kernel has loaded the mod,
 * so such a value answers as if it were absent. Two differences, both toward what the kernel itself already did with the
 * entry: {@code ordering} and {@code side} are upper-cased like {@code type} (NeoForge would refuse {@code "after"}; the
 * kernel's resolver read it as {@code AFTER} and ordered the mod so), and the range is parsed by Maven directly rather
 * than through {@code MavenVersionAdapter}, which logs at FATAL before it throws (discovery has already refused a mod
 * whose range does not parse, so none reaches here).
 *
 * <p>Answering, not enforcing: the kernel's resolver has already decided what loads, and these are only what a mod
 * reading another mod's declared dependencies (a mod list, a dependency viewer) is told.
 */
final class KernelModVersion implements IModInfo.ModVersion {
	private final String modId;
	private final VersionRange versionRange;
	private final IModInfo.DependencyType type;
	private final Optional<String> reason;
	private final IModInfo.Ordering ordering;
	private final IModInfo.DependencySide side;
	private final Optional<URL> referralUrl;
	private volatile IModInfo owner;

	private KernelModVersion(IModInfo owner, String modId, Map<String, Object> declared) {
		this.owner = owner;
		this.modId = modId;
		this.type = parsed(declared.get("type"), text -> IModInfo.DependencyType.valueOf(text.toUpperCase(Locale.ROOT)),
				IModInfo.DependencyType.REQUIRED);
		this.reason = declared.get("reason") instanceof String text ? Optional.of(text) : Optional.empty();
		this.versionRange = rangeOf(declared.get("versionRange"));
		this.ordering = parsed(declared.get("ordering"),
				text -> IModInfo.Ordering.valueOf(text.toUpperCase(Locale.ROOT)), IModInfo.Ordering.NONE);
		this.side = parsed(declared.get("side"),
				text -> IModInfo.DependencySide.valueOf(text.toUpperCase(Locale.ROOT)), IModInfo.DependencySide.BOTH);
		this.referralUrl = FmlDeclaredValues.url(declared.get("referralUrl"));
	}

	/** The dependency {@code declared} describes, or null for a table that names no mod (NeoForge refuses it). */
	static KernelModVersion of(IModInfo owner, Map<String, Object> declared) {
		return declared.get("modId") instanceof String id && !id.isBlank() ? new KernelModVersion(owner, id, declared) : null;
	}

	/**
	 * The declared range, else {@code IModInfo.UNBOUNDED} — read only then: initialising {@code IModInfo} runs
	 * {@code MavenVersionAdapter}'s, which wants log4j, and a declared range needs neither.
	 */
	private static VersionRange rangeOf(Object declared) {
		VersionRange range = parsed(declared, KernelModVersion::range, null);
		return range != null ? range : IModInfo.UNBOUNDED;
	}

	private static VersionRange range(String spec) {
		try {
			return VersionRange.createFromVersionSpec(spec);
		} catch (InvalidVersionSpecificationException unreadable) {
			throw new IllegalArgumentException(unreadable.getMessage(), unreadable);
		}
	}

	private static <T> T parsed(Object declared, Function<String, T> parse, T absent) {
		if (!(declared instanceof String text)) return absent;
		try {
			return parse.apply(text);
		} catch (RuntimeException unreadable) {
			// NeoForge would refuse the file over this value; the kernel has loaded the mod, so it reads as absent.
			Caught.expected(unreadable);
			return absent;
		}
	}

	@Override
	public String getModId() {
		return modId;
	}

	@Override
	public VersionRange getVersionRange() {
		return versionRange;
	}

	@Override
	public IModInfo.DependencyType getType() {
		return type;
	}

	@Override
	public Optional<String> getReason() {
		return reason;
	}

	@Override
	public IModInfo.Ordering getOrdering() {
		return ordering;
	}

	@Override
	public IModInfo.DependencySide getSide() {
		return side;
	}

	@Override
	public void setOwner(IModInfo owner) {
		this.owner = owner;
	}

	@Override
	public IModInfo getOwner() {
		return owner;
	}

	@Override
	public Optional<URL> getReferralURL() {
		return referralUrl;
	}

	@Override
	public String toString() {
		return "KernelModVersion[" + modId + " " + type + " " + versionRange + "]";
	}
}
