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
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.maven.artifact.versioning.InvalidVersionSpecificationException;
import org.apache.maven.artifact.versioning.VersionRange;

import net.forbric.kernel.metadata.forge.FmlDeclaredValues;
import net.forbric.kernel.util.Caught;
import net.neoforged.fml.loading.moddiscovery.ModFile;
import net.neoforged.fml.loading.moddiscovery.ModFileInfo;
import net.neoforged.neoforgespi.language.IConfigurable;
import net.neoforged.neoforgespi.language.IModFileInfo;
import net.neoforged.neoforgespi.language.IModInfo;

/**
 * The {@code IModFileInfo} a kernel-constructed mod reports as its owning file.
 *
 * <p>It exists because NeoForge's error path dereferences it: when ANY mod-bus event listener throws,
 * {@code ModContainer.acceptEvent} → {@code ModLoadingIssue.withAffectedMod} walks
 * {@code getOwningFile().getFile().getFilePath()}. Against a null owning file that walk NPEs and MASKS the real
 * listener error — caught empirically on the client's {@code RegisterKeyMappingsEvent}, where the actual cause
 * was invisible until this chain existed.
 *
 * <p>Three of this interface's ten methods were named by the proxy this replaces; the other seven fell through
 * to a default. The version string now follows the carriers' first-mod contract as well: a null there prevented
 * Player Animation Library from constructing when it checked whether its own version contained "dev".
 *
 * <p>{@link #getConfig()} was null here, while {@code IModInfo.getConfig()} on the very same mod was carefully
 * non-null, and it was left that way until a reader was established. There is more than one. Not Enough Crashes
 * builds its description of every mod it names from {@code getOwningFile().getConfig().getConfigElement(
 * "issueTrackerURL")} and threw on the null, and NeoForge's own mod-loading crash report asks the same object for
 * the same key.
 *
 * <p>It is FML's own {@code ModFileInfo}, allocated without its constructor, for the reason {@link KernelModInfo} gives;
 * every public method {@code ModFileInfo} declares is answered here. {@link #getLicense()}, {@link #getIssueURL()},
 * {@link #showAsResourcePack()} and {@link #showAsDataPack()} answer the file's {@code license},
 * {@code issueTrackerURL}, {@code showAsResourcePack} and {@code showAsDataPack}, as the constructor this skips would
 * have read them.
 */
public final class KernelModFileInfo extends ModFileInfo {
	private String modId;
	private KernelModFile file;
	private IModInfo[] owner;
	private IConfigurable config;
	/** Whether this is the one file info of a jar's shared file, which lists every NeoForge mod of the jar. */
	private boolean shared;
	private String license;
	private URL issueURL;
	private List<IModFileInfo.LanguageSpec> languageSpecs;
	private boolean showAsResourcePack;
	private boolean showAsDataPack;

	/**
	 * The owning file of the mod {@code owner} will hold.
	 *
	 * <p>When {@code neoForge} is true and there is a jar, the jar's ONE file info, shared with every other NeoForge
	 * declaration of the jar, as FML builds one {@code ModFileInfo} per jar ({@link KernelModFile} has the carrier's
	 * bytecode for it). Otherwise — a jar-less alias, a Fabric mod the kernel describes ({@code KernelDeclarationReaders}
	 * passes false, so a universal jar's Fabric half never joins its NeoForge half's file), or any mod under
	 * {@code -Dforbric.modFilePerJar=off} — the mod's own file and file info, as the kernel built them before Stage 4.
	 *
	 * @param owner    a one-slot holder back-filled with the {@link KernelModInfo} once it exists. The two types
	 *                 refer to each other — a mod info has an owning file, and that file's {@code getMods()} must
	 *                 return the mod info — so one of them has to be constructed second. NeoForge's title-screen
	 *                 version check is what reads it back: {@code getModFileById(id).getMods().get(0)}.
	 * @param config   the file's top level, or null with {@code -Dforbric.fileConfigElements=off}. A shared file
	 *                 keeps the first declaration's; every mod of a jar reads it from the same manifest.
	 * @param neoForge whether {@code owner} is a NeoForge declaration of {@code jar}
	 */
	static KernelModFileInfo forMod(String modId, Path jar, IModInfo[] owner, IConfigurable config, boolean neoForge) {
		if (jar == null || !neoForge || !KernelModFile.perJar()) {
			return create(modId, KernelModFile.of(modId, jar), owner, config, false);
		}
		KernelModFile file = KernelModFile.sharedFor(modId, jar);
		return file.join(modId, owner, () -> create(modId, file, owner, config, true));
	}

	/** Never run: every instance is allocated without a constructor ({@link #create}), see {@link KernelModInfo}. */
	private KernelModFileInfo() {
		super(null, null, null);
		throw new AssertionError("allocated, never constructed");
	}

	private static KernelModFileInfo create(String modId, KernelModFile file, IModInfo[] owner, IConfigurable config,
			boolean shared) {
		KernelModFileInfo self = KernelContainers.allocateDescriptor(KernelModFileInfo.class);
		self.modId = modId;
		self.file = file;
		self.owner = owner;
		self.config = config;
		self.shared = shared;
		self.license = self.<Object>getConfigElement("license").orElse(null) instanceof String declared ? declared : "";
		self.issueURL = FmlDeclaredValues.url(self.getConfigElement("issueTrackerURL").orElse(null)).orElse(null);
		self.languageSpecs = parseLanguageSpecs(self);
		self.showAsResourcePack = self.<Object>getConfigElement("showAsResourcePack").orElse(null) instanceof Boolean flag && flag;
		self.showAsDataPack = self.<Object>getConfigElement("showAsDataPack").orElse(null) instanceof Boolean flag && flag;
		file.setModFileInfo(self);
		return self;
	}

	private static List<IModFileInfo.LanguageSpec> parseLanguageSpecs(KernelModFileInfo self) {
		Object rawLoader = self.<Object>getConfigElement("modLoader").orElse(null);
		if (!(rawLoader instanceof String loader) || loader.isBlank()) return List.of();
		Object rawVersion = self.<Object>getConfigElement("loaderVersion").orElse(null);
		String spec = rawVersion instanceof String s && !s.isBlank() ? s.strip() : "[1,)";
		VersionRange range;
		try {
			range = VersionRange.createFromVersionSpec(spec);
		} catch (InvalidVersionSpecificationException malformed) {
			Caught.expected(malformed);
			try {
				range = VersionRange.createFromVersionSpec("[1,)");
			} catch (InvalidVersionSpecificationException impossible) {
				throw new AssertionError(impossible);
			}
		}
		return List.of(new IModFileInfo.LanguageSpec(loader.strip(), range));
	}

	/** FML's {@code ModFile}, as {@code ModFileInfo} declares it: a mod casting down to it gets one. */
	@Override
	public ModFile getFile() {
		return file;
	}

	/**
	 * The mod this file info was built for. A jar's shared one lists every NeoForge mod of the jar instead, in the
	 * order of its {@code [[mods]]} entries, as {@code ModFileInfo.getMods()} does — so each of them finds itself
	 * walking up from its file, and {@code getMods().get(0)} is the jar's first mod, not whichever was built first.
	 */
	@Override
	public List<IModInfo> getMods() {
		if (shared) return file.mods();
		IModInfo own = file.published(owner);
		return own != null ? List.of(own) : List.of();
	}

	/** Hands {@code info} to the slot this file info lists it from ({@link KernelModFile#publish}). */
	void publish(IModInfo[] slot, IModInfo info) {
		file.publish(slot, info);
	}

	/**
	 * The file's {@code license}, or {@code ""} when it declares none (or with {@code -Dforbric.fileConfigElements=off}):
	 * {@code ModListScreen.updateCache} reads it straight into the info pane, so it is never null.
	 */
	@Override
	public String getLicense() {
		return license;
	}

	/**
	 * The file's {@code issueTrackerURL}, or null, as {@code ModFileInfo}'s constructor parses it. It was unreachable
	 * while this class was only an {@code IModFileInfo}: architectury, CatoAPI and Puzzles Lib read it behind
	 * {@code instanceof ModFileInfo}, and took the other branch for every kernel mod.
	 */
	@Override
	public URL getIssueURL() {
		return issueURL;
	}

	/** As {@code ModFileInfo}'s: the checksum of the file's contents, when it has any. */
	@Override
	public Optional<String> getCodeSigningFingerprint() {
		return file.getContents() == null ? Optional.empty() : file.getContents().getChecksum();
	}

	/**
	 * {@code ModFileInfo} is itself an {@code IConfigurable} over the file's top level, which is {@link #getConfig()}:
	 * empty with {@code -Dforbric.fileConfigElements=off}.
	 */
	@Override
	public <T> Optional<T> getConfigElement(String... key) {
		return config == null ? Optional.empty() : config.getConfigElement(key);
	}

	@Override
	public List<? extends IConfigurable> getConfigList(String... key) {
		return config == null ? List.of() : config.getConfigList(key);
	}

	// --- answered the way the proxy's defaultReturn answered them -----------------------------------------

	/**
	 * The top level of the mod's {@code neoforge.mods.toml}, answered as NeoForge's {@code NightConfigWrapper} over the
	 * parsed file answers it; native {@code ModFileInfo.getConfig()} is the file itself, which delegates to that
	 * wrapper. {@code issueTrackerURL} and {@code license} are here, and so is any top-level table one mod addresses to
	 * another. Null only with {@code -Dforbric.fileConfigElements=off}, as it always was before.
	 */
	@Override
	public IConfigurable getConfig() {
		return config;
	}

	/**
	 * NeoForge reports the first mod's resolved version, not the raw jar manifest's version. The owner is
	 * back-filled before this file info is published, and already carries discovery's TOML/manifest substitutions.
	 */
	@Override
	public String versionString() {
		return getMods().getFirst().getVersion().toString();
	}

	/** The {@code modLoader} and {@code loaderVersion} declared by this file's manifest, or empty when absent. */
	@Override
	public List<IModFileInfo.LanguageSpec> requiredLanguageLoaders() {
		return languageSpecs != null ? languageSpecs : List.of();
	}

	/** Empty, as before. */
	@Override
	public Map<String, Object> getFileProperties() {
		return Map.of();
	}

	/** Empty, as before. */
	@Override
	public List<String> usesServices() {
		return List.of();
	}

	/**
	 * Whether the file's top-level {@code neoforge.mods.toml} declares {@code showAsResourcePack = true}, defaulting to
	 * {@code false} (and {@code false} for non-boolean values or with {@code -Dforbric.fileConfigElements=off}), as
	 * {@code ModFileInfo}'s constructor reads it.
	 */
	@Override
	public boolean showAsResourcePack() {
		return showAsResourcePack;
	}

	/**
	 * Whether the file's top-level {@code neoforge.mods.toml} declares {@code showAsDataPack = true}, defaulting to
	 * {@code false} (and {@code false} for non-boolean values or with {@code -Dforbric.fileConfigElements=off}), as
	 * {@code ModFileInfo}'s constructor reads it.
	 */
	@Override
	public boolean showAsDataPack() {
		return showAsDataPack;
	}

	@Override
	public String toString() {
		return "KernelModFileInfo[" + (shared ? file.getId() : modId) + "]";
	}
}
