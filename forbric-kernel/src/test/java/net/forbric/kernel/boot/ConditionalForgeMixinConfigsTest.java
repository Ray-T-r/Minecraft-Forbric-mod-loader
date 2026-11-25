package net.forbric.kernel.boot;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.zip.*;
import net.forbric.api.*;
import net.forbric.kernel.metadata.forge.ModsTomlParser;
import net.forbric.kernel.mixin.MixinConfigOwners;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

@ResourceLock("ModCatalog")
class ConditionalForgeMixinConfigsTest {
    @TempDir Path root;
    @BeforeEach @AfterEach void reset() {
        ModPresence.publishFabric(List.of()); ModPresence.publishForgeFamily(List.of()); MultiLoaderArbiter.reset();
    }
    @Test void optionalRendererIntegrationWaitsForAllItsProviders() throws Exception {
        var configs = KernelBoot.discoverForgeMixinConfigs(List.of(rendererJar()), "test");
        assertEquals(List.of("fabric_renderer_api_v1", "other"), configs.get(1).requiredMods());
        assertEquals(List.of("common.json"), selected(configs));
        ModPresence.publishFabric(List.of(mod("fabric-renderer-api-v1")));
        assertEquals(1, KernelForgeFamilyMixins.select(configs).size());
        ModPresence.publishFabric(List.of(mod("fabric-renderer-api-v1"), mod("other")));
        assertEquals(List.of("common.json", "optional.json"), selected(configs));
    }

    /**
     * The table shape -Dforbric.nightConfigTables=off hands mods (every [[mixins]] row a plain Map) is not what the
     * mixin condition is read from: the condition is the manifest's, whatever shape a mod's getConfigElement is given.
     */
    @Test @ResourceLock("system-properties")
    void theConditionIsReadWhateverShapeTheTablesAreHandedToMods() throws Exception {
        System.setProperty(ModsTomlParser.NIGHT_CONFIG_TABLES, "off");
        try {
            var configs = KernelBoot.discoverForgeMixinConfigs(List.of(rendererJar()), "test");
            assertEquals(List.of("fabric_renderer_api_v1", "other"), configs.get(1).requiredMods());
            assertEquals(List.of("common.json"), selected(configs), "without its providers the optional config stays out");
        } finally {
            System.clearProperty(ModsTomlParser.NIGHT_CONFIG_TABLES);
        }
    }

    /**
     * A condition naming the platform itself: natively both are mod files in NeoForge's LoadingModList, so FML's
     * getModFileById answers them and the config is applied. MinecraftForge is not loaded here, so a config
     * conditioned on it stays out, as does one on a mod nobody installed.
     */
    @Test void aConditionOnThePlatformItselfIsMet() throws Exception {
        Path jar = root.resolve("platform.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
            zip.write(("modLoader=\"javafml\"\nloaderVersion=\"[4,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"quarrybound\"\nversion=\"1\"\n"
                    + "[[mixins]]\nconfig=\"platform.json\"\nrequiredMods=[\"neoforge\",\"minecraft\"]\n"
                    + "[[mixins]]\nconfig=\"forge.json\"\nrequiredMods=[\"forge\"]\n"
                    + "[[mixins]]\nconfig=\"absent.json\"\nrequiredMods=[\"minecraft\",\"nobody_installed_this\"]\n").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            for (String config : List.of("platform.json", "forge.json", "absent.json")) {
                zip.putNextEntry(new ZipEntry(config)); zip.write("{}".getBytes(StandardCharsets.UTF_8)); zip.closeEntry();
            }
        }
        var configs = KernelBoot.discoverForgeMixinConfigs(List.of(jar), "test");
        assertEquals(List.of("neoforge", "minecraft"), configs.get(0).requiredMods());
        assertEquals(List.of("platform.json"), selected(configs));
    }

    private Path rendererJar() throws Exception {
        Path jar = root.resolve("renderer.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
            zip.write(("modLoader=\"javafml\"\nloaderVersion=\"[4,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"renderer\"\nversion=\"1\"\n"
                    + "[[mixins]]\nconfig=\"common.json\"\n[[mixins]]\nconfig=\"optional.json\"\nrequiredMods=[\"fabric_renderer_api_v1\",\"other\"]\n").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            for (String config : List.of("common.json", "optional.json")) {
                zip.putNextEntry(new ZipEntry(config)); zip.write("{}".getBytes(StandardCharsets.UTF_8)); zip.closeEntry();
            }
        }
        return jar;
    }
    private static List<String> selected(List<KernelForgeFamilyMixins.ForgeMixinConfig> configs) {
        return KernelForgeFamilyMixins.select(configs).stream().map(MixinConfigOwners.Owned::config).toList();
    }
    private static DiscoveredMod mod(String id) {
        return new DiscoveredMod(Ecosystem.FABRIC, id, "1", id, List.of(), List.of(), null, "test.jar");
    }
}
