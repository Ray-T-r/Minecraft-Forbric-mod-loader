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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.maven.artifact.versioning.ArtifactVersion;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;

import net.forbric.api.DiscoveredMod;
import net.forbric.api.Ecosystem;
import net.forbric.kernel.boot.ModLanguageServices;
import net.forbric.kernel.metadata.forge.FmlConfigElements;
import net.forbric.kernel.metadata.forge.FmlDeclaredValues;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.loading.moddiscovery.ModFileInfo;
import net.neoforged.fml.loading.moddiscovery.ModInfo;
import net.neoforged.neoforgespi.language.IConfigurable;
import net.neoforged.neoforgespi.language.IModFileInfo;
import net.neoforged.neoforgespi.language.IModInfo;
import net.neoforged.neoforgespi.language.IModLanguageLoader;
import net.neoforged.neoforgespi.language.ModFileScanData;
import net.neoforged.neoforgespi.locating.ForgeFeature;

/**
 * The {@code IModInfo} a kernel-constructed {@code ModContainer} carries.
 *
 * <p>Fourteen of this interface's fifteen methods were named by the {@link java.lang.reflect.Proxy} this replaces.
 * That proxy was, by a distance, the most careful of the four — three of its answers carry a comment naming the
 * exact crash that taught it — which is precisely why it is worth having as a class: those lessons are attached
 * to a method signature now, so a rename in a future NeoForge is a build failure rather than a silent return to
 * the crash.
 *
 * <p>Its one unnamed method was {@link #getLoader()}, which the fallback answered with null. It still does.
 *
 * <h2>FML's own class, not just its interface</h2>
 *
 * <p>NeoForge's API promises more than {@code IModInfo}: {@code ModInfo.getOwningFile()} returns {@code ModFileInfo},
 * {@code ModFileInfo.getFile()} returns {@code ModFile}, {@code ModList.fileById} is a {@code Map<String, ModFileInfo>}
 * ({@code javap}, staged carrier). Natively every descriptor a mod meets through {@code ModList} is one, so mods cast
 * down: Better ModList's {@code NeoforgeMod.<init>} casts {@code getOwningFile()} to {@code ModFileInfo} and threw
 * {@code ClassCastException} out of its {@code @Mod} constructor against this class while it implemented the interface
 * alone; architectury guards the same cast with {@code instanceof} and silently lost every mod's issue tracker. So this
 * class, {@link KernelModFileInfo} and {@link KernelModFile} extend FML's {@code ModInfo}, {@code ModFileInfo} and
 * {@code ModFile}, the classes {@code PassiveSeeder} already allocates for the seeded {@code LoadingModList}.
 *
 * <p>FML's constructors are not run: {@code ModInfo}'s re-parses and VALIDATES the metadata, refusing an id or a version
 * outside its patterns (see {@code PassiveSeeder.buildLoadingModList}), and {@code ModFile}'s runs FML's discovery. Each
 * instance is allocated without one ({@link KernelContainers#allocate}) and fills its OWN fields, so every private field
 * of the FML class stays null — which is why every public method FML declares is answered here, never inherited
 * ({@code KernelContainersConcreteTypesTest} holds all three classes to that, so a carrier that adds one fails a test).
 *
 * <h2>What the mod declared</h2>
 *
 * <p>The typed accessors answer the keys of the mod's own {@code neoforge.mods.toml} by NeoForge's rules
 * ({@link FmlDeclaredValues}), computed once here as {@code ModInfo}'s constructor computes them: {@code logoFile},
 * {@code logoBlur}, {@code updateJSONURL}, {@code modUrl}, {@code [[dependencies.<id>]]} and {@code [features.<id>]}.
 * They answered "declares nothing" for every mod, while {@link #getConfig()} answered the very keys. A declared
 * {@code updateJSONURL} now reaches NeoForge's {@code VersionChecker}, which asks for it over the network when
 * {@code versionCheck} is on in {@code fml.toml}, as it does natively.
 */
public final class KernelModInfo extends ModInfo {
	private String modId;
	private KernelModFileInfo owningFile;
	private IConfigurable config;
	private String displayName;
	private String description;
	private ArtifactVersion version;
	/** What the mod's own jar declared, or null to describe it from ModPresence alone. */
	private DiscoveredMod declared;
	private Optional<String> logoFile;
	private boolean logoBlur;
	private Optional<URL> updateURL;
	private Optional<URL> modURL;
	private List<KernelModVersion> dependencies;
	private List<ForgeFeature.Bound> features;
	private IModLanguageLoader loaderView;

	/** Never run: every instance is allocated without a constructor ({@link #build}), as {@code PassiveSeeder}'s are. */
	private KernelModInfo() {
		super(null, null);
		throw new AssertionError("allocated, never constructed");
	}

	public static KernelModInfo of(String modId, Path jar) {
		return of(modId, jar, null);
	}

	/**
	 * @param declared the mod's own {@code [[mods]]} entry, read from {@code jar} — the only description there is
	 *                 of a mod nested inside another mod's jar. See {@code KernelModMetadata.resolve}.
	 */
	public static KernelModInfo of(String modId, Path jar, DiscoveredMod declared) {
		return build(modId, jar, declared, false);
	}

	/**
	 * A NeoForge mod's info: the one {@link KernelContainers} builds for every container and for
	 * {@code KernelContainers.modInfo}. Its owning file is its jar's one file, shared with the jar's other NeoForge
	 * mods ({@link KernelModFileInfo#forMod}; a file of its own under {@code -Dforbric.modFilePerJar=off}); the public
	 * factories, which {@code KernelDeclarationReaders} uses for the Fabric mods it describes, always give a mod its
	 * own.
	 *
	 * @param declared as {@link #of(String, Path, DiscoveredMod)}; one that names another ecosystem is not a NeoForge
	 *                 declaration, and gets a file of its own
	 */
	static KernelModInfo neoForge(String modId, Path jar, DiscoveredMod declared) {
		return build(modId, jar, declared, declared == null || declared.getEcosystem() == Ecosystem.NEOFORGE);
	}

	private static KernelModInfo build(String modId, Path jar, DiscoveredMod declared, boolean neoForge) {
		KernelModInfo self = KernelContainers.allocateDescriptor(KernelModInfo.class);
		self.modId = modId;
		self.declared = declared;
		boolean answers = FmlConfigElements.enabled();
		Map<String, Object> entry = answers ? KernelModMetadata.configElementsOf(modId, declared) : Map.of();
		Map<String, Object> file = answers ? KernelModMetadata.fileConfigElementsOf(modId, declared) : Map.of();
		self.config = answers ? new KernelConfigurable(modId, entry) : new KernelConfigurable(modId);
		self.displayName = KernelModMetadata.displayNameOf(modId, declared);
		self.description = KernelModMetadata.descriptionOf(modId, declared);
		self.version = new DefaultArtifactVersion(KernelModMetadata.versionOf(modId, declared));
		self.logoFile = FmlDeclaredValues.logoFile(entry, file);
		self.logoBlur = FmlDeclaredValues.logoBlur(entry, file);
		self.updateURL = FmlDeclaredValues.url(entry, "updateJSONURL");
		self.modURL = FmlDeclaredValues.url(entry, "modUrl");
		self.dependencies = dependenciesOf(self, file);
		self.features = featuresOf(self, file);

		// The owning file's getMods() has to return THIS object, so it is handed a slot to read back from — filled
		// last, once nothing about this object is still being decided, and under the file's lock (see publish).
		IModInfo[] slot = new IModInfo[1];
		self.owningFile = KernelModFileInfo.forMod(modId, jar, slot, answers ? new KernelConfigurable(modId, file) : null,
				neoForge);
		self.owningFile.publish(slot, self);
		self.loaderView = buildLoaderView(self.owningFile);
		return self;
	}

	private static IModLanguageLoader buildLoaderView(KernelModFileInfo fileInfo) {
		List<IModFileInfo.LanguageSpec> specs = fileInfo.requiredLanguageLoaders();
		if (specs.isEmpty()) return null;
		String declaredName = specs.getFirst().languageName();
		ModLanguageServices.Provider discovered = ModLanguageServices.provider(declaredName);
		String name = discovered != null ? discovered.name() : declaredName;
		String version = discovered != null ? discovered.version() : "1";
		return new KernelLanguageLoaderView(name, version);
	}

	/** Thin {@link IModLanguageLoader} view reporting the mod's declared/discovered language provider metadata. */
	private static final class KernelLanguageLoaderView implements IModLanguageLoader {
		private final String name;
		private final String version;

		KernelLanguageLoaderView(String name, String version) {
			this.name = name;
			this.version = version;
		}

		@Override
		public String name() {
			return name;
		}

		@Override
		public String version() {
			return version;
		}

		@Override
		public ModContainer loadMod(IModInfo info, ModFileScanData modFileScanResults, ModuleLayer layer) {
			throw new UnsupportedOperationException("Forbric constructs NeoForge mods directly without invoking "
					+ "IModLanguageLoader.loadMod for language '" + name + "'");
		}

		@Override
		public String toString() {
			return "KernelLanguageLoaderView[" + name + "@" + version + "]";
		}
	}

	private static List<KernelModVersion> dependenciesOf(KernelModInfo owner, Map<String, Object> file) {
		List<KernelModVersion> out = new ArrayList<>();
		for (Map<String, Object> table : FmlDeclaredValues.dependencies(file, owner.modId)) {
			KernelModVersion dependency = KernelModVersion.of(owner, table);
			if (dependency != null) out.add(dependency);
		}
		return List.copyOf(out);
	}

	private static List<ForgeFeature.Bound> featuresOf(KernelModInfo owner, Map<String, Object> file) {
		List<ForgeFeature.Bound> out = new ArrayList<>();
		FmlDeclaredValues.features(file, owner.modId)
				.forEach((name, bound) -> out.add(new ForgeFeature.Bound(name, bound, owner)));
		return List.copyOf(out);
	}

	@Override
	public String getModId() {
		return modId;
	}

	@Override
	public String getNamespace() {
		return modId;
	}

	/** The name discovery read out of the mod's own metadata, or the id when it declares none. */
	@Override
	public String getDisplayName() {
		return displayName;
	}

	/**
	 * The {@code description} of the mod's own {@code [[mods]]} entry, line endings as NeoForge's {@code ModInfo} leaves
	 * them; {@code ""} when it declares none (genuine NeoForge says "MISSING DESCRIPTION" there, which this does not copy).
	 */
	@Override
	public String getDescription() {
		return description;
	}

	/**
	 * Never null: {@code ModListScreen.init} renders each mod's version through
	 * {@code MavenVersionTranslator.artifactVersionToString(getVersion())}, which calls {@code toString()}
	 * unguarded. A null crashed the Mods screen the instant it opened, and then its tick NPE'd on the half-built
	 * modList. "0.0" is the conventional unknown-version placeholder, and it is now only the fallback: the real
	 * version comes from the mod's own metadata, which discovery has already parsed.
	 */
	@Override
	public ArtifactVersion getVersion() {
		return version;
	}

	/**
	 * Never null: {@code ModListScreen.updateCache} runs from the screen's TICK — so on every frame the Mods list
	 * is open — and calls {@code getConfig().getConfigElement(...)} unguarded. A null crashed the client the
	 * moment that list was shown again, which is what closing a mod's config screen with Done does.
	 *
	 * <p>It answers from the mod's own {@code [[mods]]} entry, as NeoForge's {@code ModInfo} does. It used to answer
	 * nothing, and every mod that describes another mod from this seam — Not Enough Crashes' {@code authors}, Puzzles
	 * Lib's {@code authors}/{@code credits}/{@code displayURL} — read a mod that declares none.
	 */
	@Override
	public IConfigurable getConfig() {
		return config;
	}

	/**
	 * Never null: NeoForge's error path {@code ModContainer.acceptEvent} → {@code ModLoadingIssue.withAffectedMod}
	 * walks {@code getOwningFile().getFile().getFilePath()} whenever a mod-bus listener throws. Against a null
	 * that walk NPEs and MASKS the real listener error.
	 *
	 * <p>FML's {@code ModFileInfo}, as {@code ModInfo} declares it: a mod casting down to it gets one.
	 */
	@Override
	public ModFileInfo getOwningFile() {
		return owningFile;
	}

	/** {@code ModInfo} is itself an {@code IConfigurable} over its {@code [[mods]]} entry; {@link #getConfig()}'s. */
	@Override
	public <T> Optional<T> getConfigElement(String... key) {
		return config.getConfigElement(key);
	}

	@Override
	public List<? extends IConfigurable> getConfigList(String... key) {
		return config.getConfigList(key);
	}

	@Override
	public Map<String, Object> getModProperties() {
		return KernelModMetadata.propertiesOf(modId, declared);
	}

	// --- what the mod's own manifest declares (FmlDeclaredValues) -----------------------------------------

	/** Its {@code [[dependencies.<id>]]} entries, in file order. Answered, not enforced: the resolver has decided. */
	@Override
	public List<? extends IModInfo.ModVersion> getDependencies() {
		return dependencies;
	}

	/** Its {@code [features.<id>]} bounds. Answered, not enforced: no kernel-built mod is refused over them. */
	@Override
	public List<? extends ForgeFeature.Bound> getForgeFeatures() {
		return features;
	}

	/** Its entry's {@code updateJSONURL}. */
	@Override
	public Optional<URL> getUpdateURL() {
		return updateURL;
	}

	/** Its entry's {@code modUrl} (not {@code displayURL}, which only {@link #getConfig()} answers, as natively). */
	@Override
	public Optional<URL> getModURL() {
		return modURL;
	}

	/** Its entry's {@code logoFile}, else its file's. */
	@Override
	public Optional<String> getLogoFile() {
		return logoFile;
	}

	/** Its entry's {@code logoBlur}, else its file's, else true. */
	@Override
	public boolean getLogoBlur() {
		return logoBlur;
	}

	/**
	 * A thin {@link IModLanguageLoader} view reporting the mod's declared language loader name and discovered version
	 * (when the owning file declares a {@code modLoader}), or {@code null} when none is declared. Its {@code loadMod}
	 * throws {@link UnsupportedOperationException} because Forbric constructs mods directly.
	 */
	@Override
	public IModLanguageLoader getLoader() {
		return loaderView;
	}

	@Override
	public String toString() {
		return "KernelModInfo[" + modId + "]";
	}
}
