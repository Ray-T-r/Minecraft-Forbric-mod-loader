# Forbric —— 架构与内部实现

[English](introduction.md) | 简体中文

写给 mod 开发者和加载器开发者。本文求精确，不求浅显：按 Forbric 实际执行的顺序讲清它做了什么，并直接写出真实的类型名和文件名。本文描述的是 **`main` 分支**，而不是某个发布版；想了解发布版包含什么、玩家如何安装，请读 [README](README.zh-CN.md)。

> **本文描述的是哪份代码。** 仓库里有两代实现。`forbric-kernel/`，即*自主内核*，`main` 分支交付的、`forbric-kernel-installer/` 安装的都是它，它也是本文的主题。`forbric-loader/` 是第一代（*焊接方案*：以真正的 fabric-loader/Knot 为宿主，同时驱动 FML 和 FancyModLoader）。它在安装好的实例里已不再运行，也不再构建内核运行所依赖的任何东西；它还保存着一些测试输入，见 [§14](#14-forbric-loader-还有什么用)。
>
> **MinecraftForge 已经移除。** Forbric 在 NeoForge 26.2.0.93 自己打过补丁的游戏上运行 Fabric 和 NeoForge mod。在“移除 MinecraftForge”的第 4 阶段之前，它还运行传统 MinecraftForge mod，所用的是一个把两个 Forge 系的补丁放进同一个 jar 的*合并基底*；这个基底、构建它的工具、MinecraftForge 载体，以及所有只为 MinecraftForge 或只为合并而存在的修复都已删除。只能以 MinecraftForge mod 身份加载的 jar 会被点名拒绝（§5.3）。最后一份带 MinecraftForge 的代码是标签 `tri-eco-26.2-final`；第 4 阶段删了什么、留了什么、量了什么，逐项记录在 `forbric-kernel/run/compat/reports/2026-10-30-forge-removal-baseline/`。部分标识符仍沿用旧名（`MergedBase…`、`ForbricMergedBaseCompatTransformer`、“Forge-family”）；改名是后续步骤，本文提到这些名字时，指的是它们现在的样子。

术语：

| 术语 | 在本文中的含义 |
| --- | --- |
| **生态（ecosystem）** | Fabric、NeoForge，对应 `net.forbric.api.Ecosystem.FABRIC` / `NEOFORGE`。jar 也可以*声明*传统 MinecraftForge（`META-INF/mods.toml`），那是 `LoaderKind.MINECRAFTFORGE`：一种没有生态的加载器类型，读它只是为了拒绝它（§5.3） |
| **Forge 系（Forge family）** | 代码里对 `mods.toml` 方言一侧的旧叫法：NeoForge mod，加上拒绝时要读的 MinecraftForge 清单。日志仍用这个词（“N Forge-family mod(s)”）；它计入的每个 mod 都是 NeoForge mod |
| **基底（base）** | `patched-mc-neoforge-26.2.jar`：打上 NeoForge 26.2.0.93 二进制补丁的 Minecraft 26.2，由 NeoFormRuntime 按 NeoForge 自己的方式构建（§2.3）。旧文本和部分标识符里叫“合并基底”：第 4 阶段之前，基底是两个 Forge 系打过补丁的游戏合并而成的 |
| **载体（carrier）** | NeoForge 的运行时 jar（`neoforge-runtime.jar`），作为被动的 ABI 提供者加载：它的类存在，但它的加载器生命周期从不运行 |
| **原版参照（vanilla reference）** | `vanilla-reference-26.2.jar`，只含资源的旁挂 jar，记录基底改过的每个类在原版里是怎么编译的；§7.4 原生方法体的 Fabric 那一半（§2.3） |
| **引导侧 / 游戏侧（boot side / game side）** | 前者指由系统类加载器加载的代码，后者指由 `ForbricClassLoader` 定义的代码 |
| **第三方（guest）** | 凡是属于第三方 mod 的东西（第三方 mixin、第三方 jar） |
| **原生（native）** | mod 在自己的加载器上得到的东西：Fabric mod 是 Fabric Loader 下的原版 26.2，NeoForge mod 是 NeoForge 自己打过补丁的 26.2。每一项修复都以它为准来评判（§16.1） |

---

## 1. 要解决的问题

两个加载器都默认整个进程归自己管。把它们的 mod 放在一起跑，会以五种相互独立的方式出问题；内核的每个部分都在应对其中一种。

1. **启动权。** Fabric 启动 Knot；NeoForge 启动自己的启动器，外加一个 JPMS 模块层。两个转换型类加载器，意味着每个游戏类都有两份定义。
2. **一个类，两种形状。** NeoForge 给 `net.minecraft` 类打补丁、插入自己的钩子，而一个 JVM 里每个类只能有一个版本。游戏用的是 NeoForge 打过补丁的那一份，所以对着原版写的 Fabric mod 会碰到被 NeoForge 改过形状的方法。（第 4 阶段之前问题更大：MinecraftForge 和 NeoForge 都改同一批类，合并基底得把两边的编辑放进同一个方法体。）
3. **生命周期与注册窗口。** 每个生态都有自己的阶段、自己的总线、自己那段允许写注册表的窗口，对冻结何时发生也各有各的看法。
4. **可见性。** 每个加载器都维护自己的 mod 列表。一个 mod 问自己的加载器“装了 Sodium 吗？”或“我在哪个平台上？”，得到的答案在单加载器实例里成立，放到这里就错了。
5. **为另一个游戏写的第三方字节码。** Fabric mixin 是对着原版字节码写的。到了 NeoForge 打过补丁的游戏上，锚点挪了位置，方法被拆开，字段改了类型，lambda 重新编号。

在 26.2 上，命名空间*不在*上面这几条之列：游戏发布时用的就是 Mojmap 名称，26.2 的 NeoForge mod 按 Mojmap 编译，Fabric 的 mod 也一样（`KernelMappingResolver` 的 javadoc 记录了一次对 fabric-api 和 Jade 的常量池扫描，没有发现任何 intermediary 符号）。内核采用恒等映射：`TransformContext(…, "named")`，`KernelMappingResolver` 对每次查询都原样返回输入。

mod API 同样不在其列。Forbric 不重新实现 Fabric API 或 NeoForge API：mod 调用的是装进来的那个真正的 Fabric API mod，以及载体里真正的 NeoForge 类。内核掌管的是原本由加载器掌管的部分：类加载、发现、生命周期、注册窗口，以及 Fabric Loader 自己的 API（§5.1）；此外还有让 Fabric mod 能在 NeoForge 的游戏上运行的适配。其中有一类是复现原有行为，而不是调用它：NeoForge 的 coremod 改写，由内核自己执行（§5.2）。

## 2. 方案总览

一个 JVM，一个转换型类加载器，一个生命周期，一次注册表冻结。任何真正的加载器生命周期都不会启动：没有 Knot，没有 ModLauncher，没有 FancyModLoader 的发现流程，也没有模块层。

```
system class loader  (BOOT side)
 ├─ forbric-kernel.jar            net.forbric.kernel.{boot,classloading,discovery,fabric,transform,mixin,
 │                                 access,metadata,mapping,interop,ui,util,soak,linkcheck}, net.forbric.api,
 │                                 vendored net.fabricmc.api / net.fabricmc.loader surface
 └─ its dependencies               ASM, sponge-mixin, SAT4J, NightConfig, tiny-remapper, class-tweaker, mapping-io
     │  new ForbricClassLoader(owned, parent)
     ▼
ForbricClassLoader  (GAME side — the only loader that defines game/ecosystem classes)
 owned jars, in this order (KernelOwnedClasspath.compose):
   1. patched-mc-neoforge-26.2.jar         --gameJar
   2. neoforge-runtime.jar                  --runtimeJar   (the carrier)
   3. Minecraft's own libraries             --libraryPath  (owned: mods mixin into DataFixerUpper & co.)
   4. kernel-bundled: mixinextras-fabric.jar, forbric-kernel-runtime.jar   (extracted to .forbric-kernel/lib/)
   5. guest mod jars: NeoForge, then Fabric, nested jars included; newest version first within one mod id
 read, never owned: vanilla-reference-26.2.jar  --nativeReference  (resources only, §2.3)
```

### 2.1 引导侧与游戏侧

`forbric-kernel.jar` 由父加载器加载，不引用任何游戏类型。凡是引用 `net.minecraft.*`、`net.neoforged.*` 或 `net.fabricmc.fabric.*` 的代码，都放在三个游戏侧源码集里——`src/runtime/java`（`net.forbric.kernel.runtime` 包及其 `soak`/`transfer` 子包，共 92 个文件）、`src/modmenuPlugin/java`（内核自己的 Mod Menu 入口点，`net.forbric.kernel.runtime.modmenu`，1 个文件）和 `src/modmenuApi/java`（Mod Menu API 的替身，`com.terraformersmc.modmenu`，6 个文件）：针对暂存的游戏产物编译，打包成 `forbric-kernel-runtime.jar`（Mod Menu 替身只以资源的形式放在 `META-INF/forbric/modmenu-api/` 下，从不作为类，§11），内嵌在引导 jar 的 `META-INF/jars/` 下，启动时由 `KernelBundledJars` 解出，再作为托管 jar 加载。

引导侧通过*字符串*访问游戏侧（`Class.forName`、`getMethod`、ASM owner 名）。`KernelRuntimeClasses` 登记了所有这样的字符串；启动时（在 Fabric `preLaunch` 入口点之后，§3.2 第 20 步），`KernelRuntimeClasses.verify(loader)` 会经由已经组装好的流水线把整条接缝加载一遍。这样一来，如果引导 jar 构建时缺了游戏侧那一半，或者游戏侧某个方法改了名，就会在游戏开始之前失败，而不是等到某个 mod 构造到一半才失败。游戏侧代码全部是编译而来：以前唯一在运行时生成的类（`KernelHudLayer`，给 Fabric HUD 桥用）已随那座桥一起退役。

### 2.2 `ForbricClassLoader` 与委派表

`classloading.ForbricClassLoader` 是一个扁平的、不涉及 JPMS 的 `URLClassLoader`。`loadClass` 按以下顺序查询 `DelegationPolicy`：

- **ALWAYS_PARENT**：JDK、ASM（`org.objectweb.asm.`）、Mixin（`org.spongepowered.asm.`）、log4j/slf4j、NightConfig（某个载体自带一份未做 shade 的旧版本，否则它会按子优先规则胜出）、`net.fabricmc.api.`、`net.fabricmc.loader.api.`、`FabricLoaderInternals` 里列出的 Fabric Loader 内部类（按精确名称匹配）、`net.forbric.api.`，以及内核的引导包（`boot`、`classloading`、`transform`、`mixin`、`access`、`mapping`、`metadata`、`discovery`、`fabric`、`util`、`interop`）。整个 JVM 恰好只有一份。
- **ALWAYS_GAME**：平台自己的包：`net.minecraft.`、`com.mojang.blaze3d.`、`net.minecraftforge.`、`net.neoforged.`、`net.forbric.kernel.runtime.`、`com.llamalad7.mixinextras.`（由内核捆绑）以及 Mixin 的合成包。要么在这里定义，要么根本不定义。任何 mod 的包都不在这里，fabric-api 的也不在：它的类照样由下面的子优先规则在这里定义，因为这个加载器托管着它的 jar；而 `MixinFit` 正是靠这张表判断一个目标属于平台还是属于别的 mod，所以注入 fabric-api 的 mixin 和注入其他任何 mod 的 mixin 一样评判。
- **其余情况走子优先**：哪个托管 jar 里有这个类就在这里定义，否则交给父加载器。

`tryDefineGameClass` 读取字节，先跑 Mixin 前的转换链（`setTransformer`），再跑 Mixin 阶段（`setMixinTransformer`），最后带着一个真实的 `ProtectionDomain` 调用 `defineClass`（以该 jar 作为代码来源，JourneyMap、spark 等 mod 就是靠它找到自己的 jar）。这个加载器的其他职责：

- **Mixin 前的字节。** `getPreMixinClassBytes` 给 Mixin 提供走完转换链、尚未织入的字节；如果给的是织入后的字节，织入器就会把自己的输出再织入一遍。
- **生成的类。** `putGeneratedClass` 存放由转换器合成的类（class-tweaker 枚举扩展）；如果读到 `null` 且没有对应的生成条目，Mixin 就知道该由自己来合成。
- **备援 jar。** `setRescueJars` 设定的是在跨 jar 仲裁中被取代的那些 jar；*只有*在没有任何托管 jar 含有该类时才会查它们，因此它们无法遮蔽胜出方（§4.3）。
- **jar 所属生态。** `setJarFamilies` 记录每个 mod jar 被仲裁归入了哪个生态；`familyOfClass` / `familyOfResource` 为环境剥离器和加载器探测改写器提供依据。
- **可重入的定义。** 在 Mixin 第一次 `select()` 期间构造的第三方配置插件，可能会去加载当前正在定义的类；`define` 会取回已经完成的那份定义，而不是因重复定义抛出 `LinkageError` 而失败。
- **包清单。** 定义包时会带上所属 jar 的清单属性，因为真正的 FML 会读取 `Package.getImplementationVersion()`。

### 2.3 三个游戏产物

它们都不在仓库里，也不在任何 Forbric 下载包里：其中两个嵌有 Mojang 和 NeoForge 的代码，第三个是从 Mojang 的 jar 量出来的。它们在哪台机器上运行，就在哪台机器上构建：给玩家用的由安装器构建（§13），给开发者用的由 `tools/dev.py prepare` 构建（走的是安装器自己的流水线，`DevPrepare`，§16）。

| 产物 | 说明 |
| --- | --- |
| `patched-mc-neoforge-26.2.jar` | 基底：打上 NeoForge 26.2.0.93 二进制补丁的原版 26.2，由 NeoFormRuntime 生成（`NfrtRunner`，结果 `gameJarNoRecomp`：二进制补丁，不反编译，不跑 `javac`），与原生 NeoForge 实例运行的游戏完全相同。以 `net.forbric:patched-mc-neoforge:26.2-26.2.0.93` 暂存 |
| `neoforge-runtime.jar` | 载体：NeoForge 的 `-universal` jar 加上它的 userdev 配置声明的库，合并成一个 jar（`NeoForgeRuntimeBuilder`），zip 条目时间固定，所以两次构建逐字节相同 |
| `vanilla-reference-26.2.jar` | 只含资源、没有类（`VanillaReference`）：`META-INF/forbric/native-reference/FABRIC/index.tsv` 按 SHA-256 列出原版 jar 的每个类，基底改过的类另存一份原版字节 `.class.bin`。内核靠它读到 Fabric mod 当初所针对的方法体（`NativeGameReferences`，即 §7.4 所说的原生方法体）；它从不被定义。它记录了量它时所用原版 jar 和基底的 SHA-1，过期的会被重建。以 `--nativeReference` 传入 |

载体是*被动*的：它的类会被定义，它的事件总线也会被使用，但 NeoForge 的发现、排序和生命周期从不运行。内核只提供它的代码会查询的身份信息（`PassiveSeeder`，§3.2）。

### 2.4 编辑拼接（已退役）

第 4 阶段之前，基底是 `patched-mc-merged-26.2.jar`：原版、MinecraftForge 和 NeoForge 打过补丁的游戏，由 `forbric-loader` 里的 `MergedBaseBuilder` 按字节合并；其中的*编辑拼接*在能证明安全时把两边的编辑保留在同一个方法体里，*合并丢失棘轮*（`MergedBaseHookLossRatchetTest`）则把合并丢掉的平台调用数限制在上限之内。现在基底就是 NeoForge 自己打过补丁的游戏，没有合并，没有拼接，也没有钩子因合并而丢失：合并工具、棘轮及其 CI 步骤都已删除。它们的说明见标签 `tri-eco-26.2-final` 下的本文。

## 3. 启动顺序

### 3.1 入口

`boot.KernelClientLaunch.main` 和 `boot.KernelServerLaunch.main` 都只有一行：

```java
int code = CompatibilityLaunchBoundary.run(() -> KernelBoot.launch(KernelBoot.Side.CLIENT, args));
if (code != 0) System.exit(code);
```

兼容性拒绝只会在 `CompatibilityLaunchBoundary` 这一处变成进程退出（退出码 `78`，§12.4），安装损坏而被拒绝的启动也只在这里退出（退出码 `2`，§3.2 第 0 步）。其他任何离开引导过程的异常都会先在这里写进 `latest.log`（消息和堆栈），然后原样重新抛出，因为启动器展示的是这个文件，而不是 stderr。`KernelBoot.launch` 自己处理 `--gameJar`、`--runtimeJar`（可重复，一个值里也可以用路径分隔符连接多个 jar —— PCL2 这类启动器遇到重复的参数只保留最后一个）、`--libraryPath` 和 `--nativeReference`（原版参照，§2.3）；其余参数，以及 `--` 之后的全部内容，都转给游戏的 `Main.main`。专用服务器不接受 `--gameDir`，所以 `KernelBoot` 在服务端会把它去掉。游戏版本从基底 jar 的 `version.json` 读取（读不到时回退为 `26.2`）。

### 3.2 `KernelBoot.launch` 的执行顺序

0. **启动输入** —— `LaunchInputCheck.require(gameJars, runtimeJars)`，按内容判断，并且在从这些 jar 里读取任何东西之前进行：基底的 `Block` 必须实现 NeoForge 的 `IBlockExtension`（即 NeoForge 打过补丁的游戏）；每个 `--runtimeJar` 必须完整携带 NeoForge（加载器 SPI、`ModContainer`、`FMLLoader`、`FMLEnvironment` 和它的 `neoforge.mods.toml`；只有清单的 jar 会被报告为一个 NeoForge mod）；NeoForge 必须由这次启动拥有的某个 jar 携带。不通过时，每个问题和修复办法（重新运行安装器，*Built artifacts* 留空）都写进日志，并以退出码 `2` 停止；`-Dforbric.launchInputCheck=off` 只发出警告。这个内核在 Forbric 0.3.x 或更早版本（或移除 MinecraftForge 之前的 0.4.0-dev 构建）做的安装上启动时，那个安装会先被认出来，依据三个纯字符串信号中的任意一个——基底的 `Block` 实现了 `net/minecraftforge/` 下的接口、基底内嵌 `META-INF/forbric/native-reference/FORGE/index.tsv`、某个 `--runtimeJar` 是完整的 MinecraftForge 载体——并以退出码 `2` 拒绝，提示“对同一个游戏目录重新运行新安装器”，开关关掉时也一样。随后 `NativeGameReferences.configure` 决定从哪里读原版方法体（`--nativeReference` 旁挂 jar），并用一行日志说明。Issue #13：空的"运行时" jar 曾经在后面每一步都得到一个合法的空结果，最后在 `KernelRuntimeClasses.verify` 里死在 stderr 上，`latest.log` 里只有五行 INFO。这项检查只看条目名，不看每一个类；它留给后续步骤处理的情况列在该类的 javadoc 里。
1. **跨 jar 仲裁预扫描** —— `DuplicateModArbiter.arbitrate(mods/, envType)` 清点所有根候选和内嵌候选，在任一生态的发现开始之前先定下唯一的选择（§4.3）。
2. **载体版本** —— `EcosystemVersions.record(runtimeJars)`，这样一旦某个 mod 的 `versionRange` 载体满足不了，发现它的当下就能报出来。
3. **NeoForge 发现**（`discoverForgeFamilyModJars`）—— 所有以 NeoForge 身份加载的 `mods/*.jar`（只能以 MinecraftForge 身份加载的 jar 在这里被拒绝，§5.3），再加上仲裁方案选中的 JarJar 子 jar（`META-INF/jarjar/`），后者取自该方案在 `.forbric-kernel/candidates/` 下按内容寻址解压出的副本（旧的解压器写入 `.forbric-kernel/jarjar/`，只在仲裁关闭时运行）。
4. **在场信息** —— `ModPresence.publishForgeFamily(…)` 必须在构建 Fabric 侧之前调用，因为 Fabric 侧会把它读回去。
5. **Fabric 发现** —— `KernelFabricEcosystem.scan`，然后对所有内嵌 jar 的并集再做一轮仲裁（`DuplicateModArbiter.arbitrateNested`）；落败方从两份列表中都移除。
6. **Mixin 配置声明** —— NeoForge 配置，来源包括 mod jar、内嵌 mod jar、声明了 `FMLModType: GAMELIBRARY` / `LIBRARY` 的 jar（`-Dforbric.gameLibraryManifestMixins=off`）*以及载体*（NeoForge 自己的 `neoforge.mixins.json`）。
7. **构建 Fabric 生态** —— `KernelFabricEcosystem.build` 创建 `FabricLoader` 视图（§5.1）。
8. **托管 classpath** —— `KernelOwnedClasspath.compose`（顺序见 §2）。
9. **静态审计** —— 在加载任何东西之前扫一遍所有第三方 jar：`PortingLayerAudit`（自带 `net.neoforged.*`/`net.minecraftforge.*` 的 Fabric jar，同时收集落选移植层 `net.neoforged.*` 类的候选字节码供 `PortingLayerMethodMerger` 使用，§6）、`FabricApiModuleLossAudit`、`FieldDriftAudit`、`MergedBaseUncalledMethods.scanGuests`、`AbiLinkAudit`（jar 里引用了、却在任何载体、基底或已安装的 jar 中都不存在的 Forge 系类）。
10. **类加载器** —— `new ForbricClassLoader(owned, bootLoader)`、备援 jar、jar 家族、`LoaderProbePolicy.bindGuestLoader`、`KernelFabricLauncher.install`（mod 的 `addToClassPath` 最终落到这里）。
11. **转换链** —— 101 个 `chain.register(…)` 调用点（§6）。
12. `loader.setTransformer((name, bytes) -> chain.applyBeforeMixin(name, bytes, ctx))`；上下文类加载器换成游戏类加载器；绑定 `KernelLifecycle` 和 `LootTableEventDispatch`；`KernelLoadReport` 和 `CrashAttribution` 拿到运行目录（以及各自的关闭钩子）。
13. **加载器身份，先于 Mixin** —— `PassiveSeeder.seedNeoForgePaths`、`seedNeoForgeLoader`。这一步必须早于第一个经过 Mixin 转换器的类，因为 Mixin 会在那一刻构造所有第三方 `IMixinConfigPlugin`，而这些配置插件会在 `<clinit>` 里读取 `FMLPaths`/`FMLLoader`。随后是 `KernelFabricEcosystem.constructLanguageAdapters()`：Fabric mod 声明的每个语言适配器都在这里构造，和 Fabric Loader 的 `freeze()` 一样早于 `FabricMixinBootstrap.init`（§5.1）。
14. **Mixin** —— 先放 Fabric 配置，再追加 NeoForge 配置（§7.1）；注册之前先调用 `MixinConfigOwners.publish`；`KernelMixinBootstrap.init`。
15. `PassiveSeeder.reportDependencies()` —— 放在 Mixin 之后，因为它要报告的内容有一半（写给另一个 mod、却没有挂上的 mixin）是在 Mixin 解析配置时才记录下来的。
16. `PassiveSeeder.seedAll` —— NeoForge 的 `FMLLoader`、`ModList`、路径（幂等）。
17. 审计报告（其中有 `MixinOverlapLint`，§7.6）、`KernelLoadReport.writeEvidence()`，然后是 `CompatibilityDecision.requireContinuation(isClient)` —— 进入游戏之前的决策点（§12.4）。
18. `NeoGraphicsBootstrappers.run` —— NeoForge 的 `GraphicsBootstrapper` 服务（按 SPI 自己的规则：`mods/` 顶层、被加载为 NeoForge 的 jar 在 `META-INF/services/…earlywindow.GraphicsBootstrapper` 里列出的提供者），在真正的 FML 运行它们的位置运行：最先，在游戏创建窗口之前。Sodium 的 NeoForge 构建把它的启动前检查、显卡探测和驱动 workaround 都放在这里。提供者抛异常只连累它所在的 jar（记 ERROR，该 jar 的每个 mod 标为 FAILED），不终止启动；`-Dforbric.graphicsBootstrappers=off`。NeoForge 的 `FMLConfig` 回答 `earlyWindowControl=false`，和关掉早期窗口的真正 NeoForge 一样：Forbric 启动时不开早期窗口。如果 mod 加载在游戏还没有窗口时就停下，`NeoFatalErrorWindow` 只在那时打开 NeoForge 本该有的早期窗口，让 NeoForge 自己的错误界面像原生那样显示这次失败（`-Dforbric.fatalErrorWindow=off` 则保留 NeoForge 的消息框兜底；§3.4）。
19. `KernelFabricEcosystem.runPreLaunch()` —— Fabric `preLaunch` 入口点，在 Mixin 之后、任何游戏类之前运行。
20. `KernelRuntimeClasses.verify(loader)` —— 让内核自己的游戏侧过一遍已经搭好的流水线。放在 `preLaunch` 之后，是因为证明一个类能链接会解析它公开方法里提到的每个类型，因此会定义大约 40 个 Minecraft 类；一个按 Fabric 允许的方式在 `preLaunch` 里注册 mixin 配置的 mod，会发现自己的目标类已经被定义了（Essential 遇到的是 `MixinTargetAlreadyLoadedException`）。紧随其后、加载 `Main` 之前，`KernelModLoader.preSeedModList(loader, activeModJars)` 先向 `ModList` 预置真正的 NeoForge `ModContainer` 并缓存 `Prepared` 中的 `NeoIdentity` 实例，后续 `prepareMods` 直接复用同一批 `ModContainer` 与 `IEventBus`（`-Dforbric.earlyModListContainers=off`），使 `Bootstrap.bootStrap()` / `BuiltInRegistries.<clinit>` 期间运行的 mixin 能查到 `ModList.get().getModContainerById(id)`。
21. 加载入口类（`net.minecraft.server.dedicated.DedicatedServer` / `…client.gui.screens.TitleScreen` 是普查标志点；实际调用的是游戏的 `Main`）。如果 `LifecycleHookInjector` 没找到它的触发点，**内核拒绝启动**（`missedRequiredExcision()`）。
22. `Main.main(gameArgs)` —— 原版启动流程，其中真正的加载器触发点已被重定向。

### 3.3 被重定向的触发点

游戏的两个入口点都会调用 NeoForge 的加载器。`transform.LifecycleHookInjector` 在每个入口点里重定向一条 `invokestatic`（改 owner 和 name，描述符不变）：

| 侧 | 基底中真正的调用 | 现在调用 |
| --- | --- | --- |
| 服务端 | `net.neoforged.neoforge.server.loading.ServerModLoader.load(Z)V`，位于 `net.minecraft.server.Main.main`，在 `Bootstrap.bootStrap()` 之后 | `KernelLifecycle.onServerModLoading(boolean)`，随后跟一次 Fabric 的 `Hooks.startServer(null, null)` 标记（`-Dforbric.fabricHooks=off` 会省掉它） |
| 客户端 | `net.neoforged.neoforge.client.loading.ClientModLoader.begin()V`，位于 `net.minecraft.client.main.Main.main`，在 `Bootstrap.validate()` 之后、`new Minecraft` 之前 | `KernelLifecycle.onClientModLoading()` |

客户端稍后对 NeoForge `ClientModLoader` 的调用（`finish`、`completeModLoading`）由 `MethodBodyNeuter` 替换成存根；`setupModResourcePacks` 则改为重定向到 `KernelLifecycle.onClientResourcePacks`（§9.2）。（合并基底还保留了 MinecraftForge 自己的加载器调用，得一个个清空；NeoForge 的基底没有这些。）

在客户端，同一个注入器还让 `Main.logEarlyException` 先调用 `KernelLifecycle.onEarlyStartupFailure`。这是原版给 `Main.main` 开头三步（检测版本、构造参数解析器、解析参数）准备的处理器：它只打印到 stderr，随后 `main` 直接退出（249、252、251）而不抛出异常，所以没有这个钩子时，结束游戏的那个错误永远到不了 `latest.log`。

### 3.4 原生注册窗口 —— `KernelLifecycle.driveNativeRegistration`

两侧走的是同一套步骤（源码注释里给它们编了号）：

- **0c** 在客户端加载载体的内置翻译（`CarrierLanguages`）。
- **1** 注册 NeoForge 的基线注册表（`PassiveSeeder.seedNeoForgeRegistries`）；应用 NeoForge 自己的注册表修改（同步标志、回调）。
- **2** `registerNeoForgeContent` —— 注册窗口本身：
  1. 在内核创建的总线和容器上构造 `NeoForgeMod`（`KernelModContainerFactory`）；
  2. 在 NeoForge 自己的 `modloading-worker` 线程池上构造每一个 NeoForge `@Mod`（`KernelModLoader.constructMods`，§5.2），每个 mod 等它要等的 mod 完成后再开始（`NeoParallelDispatch`，与原生 `ModLoader.dispatchParallelTask` 的做法一致）；
  3. 注册第三方 `@EventBusSubscriber` 类（`KernelEventSubscribers.registerAll`）；
  4. 发布 `FMLConstructModEvent`；
  5. **解冻**（`openRegistrationWindow`）；发布 `NewRegistryEvent`；
  6. 经由 NeoForge 自己的 `GameData.postRegisterEvents`，按 NeoForge 的注册顺序为每个注册表触发 `RegisterEvent`；Fabric `main` 入口点在它的分发循环结束处运行，此时 `minecraft:root` 是打开的（在客户端，只有 `-Dforbric.fabricMainInConstructor=off` 时才在这里运行；见 §3.5），这样循环之后 NeoForge 发布的那些尾部步骤（属性、生成位置规则等）能看到 Fabric mod 注册的内容。分发期间在分发线程上被要求计算缓存的方块状态会先被扣住，在循环结束处、Fabric main 之前统一算一次（`DeferredStateCacheInjector`、`KernelDeferredStateCaches`；`-Dforbric.deferredStateCaches=off`）：fabric-registry-sync 的方块添加回调会对每个加进来的方块（包括 NeoForge mod 的方块）当场算缓存，于是 mod 的 `getShape` 在同一个事件稍后才注册的兄弟 `DeferredHolder` 还没绑定时就被调用（Occultism、Ecliptic Seasons 因此让服务端起不来）；NeoForge 自己是在注册结束后才算这些缓存的；
  7. `closeRegistrationWindow`（在 `finally` 里，加载已停止时除外）：补上还没关联的方块物品（正常情况下没有；§9.4），**冻结**，重做方块状态缓存以及 mod 针对晚注册内容的整表处理，重新排序 NeoForge 的创造模式物品栏标签页。

  mod 的构造函数、订阅类或监听器在其中任何一步抛异常，都会像原生 NeoForge 26.2.0.93 那样停止启动：`RegistrationStop` 用 NeoForge 自己的 `ModLoader.waitForTask` 构造 `ModLoadingException`，让它从被重定向的 `ServerModLoader.load` / `ClientModLoader.begin` 调用处出去，由游戏自己的处理器写崩溃报告并退出（服务端退出码 1；客户端此时还没有游戏窗口，显示 NeoForge 的致命错误窗口）。内核驱动的之后每个阶段也都一样——初始化、IMC、加载完成、网络锁定、Fabric `main`/`client`/`server` 入口点（`KernelNeoClientStop` 是客户端在 `Minecraft.<init>` 内停止时的收尾）。这里有两处和原生不同：客户端有了游戏窗口之后，NeoForge 退回到一个消息框，而原生会在游戏窗口里画出错误；Fabric 阶段的停止让专用服务器以退出码 `1` 结束，原生 Fabric 是 `0`（§19）。Fabric 阶段的停止不写 NeoForge 的崩溃文件：服务端由 Main 记进日志，客户端以 Minecraft 的崩溃报告结束（§12.4）。除了 NeoForge 的“Config loading”监听器、Fabric `preLaunch` 入口点（§5）和冻结点被移走后在那里抛异常的 Fabric 注入（§3.5）仍被兜住（§19）以外，不会兜住任何失败，停止之后也不会加载世界。
- **2b–2c2** 在客户端构造 `ClientNeoForgeMod`；在 `ModList` 中发布 NeoForge 基线；加载 STARTUP/COMMON 配置（客户端上还有 CLIENT）；接上载体自己的 `@EventBusSubscriber` 类。
- **3a** 声明数据包注册表（`DataPackRegistryEvent.NewRegistry`，Fabric 动态注册表双向镜像）—— 在客户端会推迟到 Fabric 入口点之后（`DatapackRegistryDeclaration`）。
- **3a2** 启动游戏总线（`startGameBuses`）—— 必须在初始化阶段之前，因为在尚未启动的总线上调用 `IEventBus.post` 会静默返回。
- **3b**（服务端）向 NeoForge mod 发布初始化生命周期（`fireModSetupLifecycle`），每个阶段都和第 2 步一样在工作线程池上运行：通用初始化、专用服务器初始化、NeoForge 的 `RegistrationEvents.init()`（逐步执行，见 `RegistrationEventSteps` —— 它会发布 `RegisterCapabilitiesEvent` 和 `RegisterDataMapTypesEvent`）、IMC 入队/处理、加载完成；各阶段之间，延迟任务在 NeoForge 的 `modloading-sync-worker` 上运行（`NeoDeferredWork`；失败由 `DeferredWorkFailures` 读回）。随后写出 `load-report.txt`，并再次询问 `CompatibilityDecision.requireContinuation` —— 这是加载结束时的决策点。在客户端，这些阶段（包括通用初始化）全部推迟到 `onNeoClientSetup`（§3.5），因为此时 `Minecraft.getInstance()` 还是 null。
- **3b2** 打开晚注册的配置（在构造或初始化期间注册的）。
- **3c**（服务端）关闭 NeoForge 的负载注册阶段（`setupNeoForgeNetwork`）。这一步必须放在初始化之后：mod 会在 `FMLCommonSetupEvent` 里注册负载。

注册窗口只有一个，冻结也只有一次。焊接方案撞上的那堵“Tags not bound”墙（两个生态轮流重新冻结）在这里不可能出现。与原生不同的是：一个 mod 的必需依赖失败后，它后面的阶段仍会运行（原生此时已经停止启动了）。

装了 Fabric mod 时，内置注册表在 Fabric 的注册表冻结点（§3.5）之前一直可写，和 fabric-api 从 `Bootstrap` 一直开到入口点之后的约定一致：`MappedRegistry.validateWrite` 先问 `KernelFabricRegistryWindow`，窗口开着时被冻结的内置注册表会重新打开。没有这一点时，NeoForge mod 过早唤醒某个 Fabric mod 的类（Cold Sweat 的 `NewRegistry` 监听器初始化了 `RegistryDataLoader`，进而初始化了 WorldWeaver 的数据包入口点），那个 Fabric mod 就会往已冻结的注册表里写，`GameData.postRegisterEvents` 回滚到原版并停止服务端。冻结点之前的冻结——客户端在 NeoForge 注册窗口关闭时的那一次——也不再因为未注册的 intrusive holder 抛出“Some intrusive holders were not registered”，而是把它们带过去：NeoForge 的属性事件会在那之前遍历 `ENTITY_TYPE`，某个 Fabric mod 挂在那里的 mixin 可能读它实体类的字段，这个类的初始化又建了一个要等该 mod 的 `onInitialize` 才注册的 `EntityType`（Better Nether 的 `naga_projectile`），以前 `GameData.freezeData()` 会因此做到一半就停。这些 holder 仍然留在列表里，注册它的入口点会把它移走，到了 Fabric 冻结点，剩下的照样抛异常，和 Fabric 一样。专用服务端在它唯一的那次冻结之前就关上这个窗口，只有 NeoForge mod 的游戏从不打开它（`FabricRegistryWindowInjector`；`-Dforbric.fabricRegistryWindow=off` 两者一起关掉）。在窗口开启期间，`FabricRegistryWindowInjector` 还挂钩 `DeferredRegister.register(String, Function)`（记录归属注册器）、`DeferredHolder.value()` 中 `holder == null` 的冷分支（已绑定热路径零开销）以及 `DeferredRegister.addEntries`（`-Dforbric.foreignShimRegistries.onDemandBind=off`）：若 `DeferredHolder` 在 `RegisterEvent` 监听器运行前就被解引用，则经由 `Registry.register` 按需绑定，保持 `DeferredRegister.entries` / `getEntries()` 完整，并在稍后 `addEntries` 执行时跳过已按需绑定的重复条目。

### 3.5 `Minecraft.<init>` 里的客户端专用钩子

Fabric 和 NeoForge 在构造函数里需要的状态正好相反，所以内核设了两个锚点：

- `ClientEntrypointHookInjector` → `KernelLifecycle.onClientEntrypoints()`，在 `Options` 存在之前：重新打开注册表，先运行 Fabric `main` 再运行 `client` 入口点（即 Fabric `Hooks.startClient` 的顺序），重新关闭并重新冻结，打开晚注册的 CLIENT 配置，然后声明数据包注册表。Fabric `main` 或 `client` 入口点抛异常会停止启动（`RegistrationStop.fabric`），和 NeoForge mod 的加载失败一样（§3.4）。这次冻结前后就是 Fabric 的注册表冻结点：有 Fabric mixin 推迟冻结时（按推迟冻结的那个重定向 `Bootstrap` 里 `bootStrap()` 调用的形状识别，不管是谁声明的——fabric-registry-sync 就是这样做的），Fabric mod 挂在 `BuiltInRegistries.freeze()` 头尾、或 `bootStrap()` 里调用 `freeze()` 前后的 `@Inject` 在这里运行（`FabricFreezeHookMixinAdapter`），也就是原生 Fabric 冻结的地方——入口点之后，`Minecraft.getInstance()` 已经有值。LiquidBounce 用这样的注入建它的创造模式标签页，留在 `Bootstrap` 里时拿不到客户端，直接崩溃。在这里抛异常的注入仍被兜住：记一条日志，同一个挂点上后面的注入被跳过，启动继续（§19）。
- `NeoClientSetupHookInjector` 挂在基底自己调用 `ClientModLoader.finish()` 的位置 → `KernelLifecycle.onNeoClientSetup()`，在 `options` 赋值之后：`fireClientSetupLifecycle`：通用初始化、客户端初始化、`RegistrationEvents.init()`、IMC、加载完成 —— 和真正的 NeoForge 一样，此时注册表处于冻结状态，也和原生一样在第一次资源重载之前（合并基底曾在这里为 MinecraftForge mod 预加载客户端资源，这个预加载已退役）—— 接着写出 `load-report.txt` 并做加载结束时的决策（`requireClientContinuation`），再处理晚注册的配置，最后关闭负载注册阶段。这些步骤中的停止都交给 `KernelNeoClientStop`，它做的就是原生 `ClientModLoader.finish` 自己的处理器做的事，只是显示出来的是 NeoForge 退回的消息框，而原生会在游戏窗口里画出错误（§19）。

## 4. 发现与仲裁

### 4.1 读取清单

- `discovery.ForbricModDiscoverer` 按描述文件给 jar 分类 —— `fabric.mod.json`、`META-INF/mods.toml`、`META-INF/neoforge.mods.toml` —— 并报告一个 jar 携带的*每一份*清单。最终加载哪一份由策略决定（§4.2）；读 MinecraftForge 清单只是为了让拒绝逻辑判断这个 jar（§5.3）。
- `metadata.forge.ModsTomlParser`（净室实现；TOML 词法分析用 NightConfig），配合 `ForgeModsToml`、`ForgeModEntry`、`ForgeDependency`；`ForgeVersionRangeTranslator` 把 Maven 版本范围转成 Fabric 风格的谓词，所以 `net.forbric.api.UnifiedDependency` 只有一种写法（由 `VersionPredicate` 求值）。`UnifiedDependency` 还保留了 Fabric 里没有对应说法的两个维度：顺序（`BEFORE`/`AFTER`）和适用的侧。
- `fabric.FabricModMetadataParser` 是完整的 `fabric.mod.json` v1 读取器（入口点，包括适配器形式；`jars`；按侧区分的 `mixins`；`accessWidener`；`custom`）。`fabric.FabricModDiscovery` 会顺着 Fabric JiJ 继续发现（解压缓存在 `.forbric-kernel/jij/`）；`environment` 排除了当前侧的 mod 会被跳过，和 Fabric 上一样。
- 内嵌的 Fabric mod 按 fabric-loader 0.19.5 的 `ModSolver` 的规则决定加不加载（`fabric.NestedFabricRequirements`，由 `NestedCandidateInventory` 执行；没有选择计划时由 `FabricModDiscovery` 执行）：对 `minecraft` 或 `java` 的 `depends` 不包含当前版本，或者 `breaks` 包含当前版本，它就不加载；硬依赖只能由这些被排除的 mod 满足、或者只被它们内嵌的内嵌 mod 也一起不加载。实例是 ViaFabric：它在 `viafabric-mc26-2` 旁边还内嵌了 `viafabric-mc26-1`（`minecraft >=26.1 <=26.1.2`），原生只加载 `viafabric-mc26-2`。（Fabric 的"每个 id 只加载一个 mod，provides 也算"在仲裁之后决定，见下一条。）只判定 Fabric mod 在自己的 `jars` 里声明的 jar。NeoForge mod 内嵌的 jar 不判定，哪怕里面只有一个 `fabric.mod.json`，因为 Fabric Loader 从不打开没有 `fabric.mod.json` 的 jar。父 jar 的 `META-INF/jarjar/metadata.json` 声明过的子 jar 归 FML 管，FML 把它当成父 mod 的库加载；只是放在 `META-INF/jars/` 或 `META-INF/jarjar/` 里、在这个文件里没有条目的 jar，没有任何原生加载器会加载，内核保留它是因为内核对 NeoForge mod 的遍历一直都会走这两个目录。两条路都能走到的 jar 保留，不管遍历先走了哪条。有一处和原生不同：内核要加载的某个 mod 硬依赖某个 id，而会加载的 mod 里没有一个满足这条要求时，被排除的副本中满足要求的那些会被留下，连同把它一路内嵌到某个已加载父 mod 的那些 jar，并打一行 WARN：`[Forbric/JiJ] nested <id> <version> in <parent> loaded although Fabric Loader would leave it out (<原因>): <依赖方> requires <id> <范围>, and nothing else installed meets that`。如果已安装的副本没有一个满足要求，而且会加载的 mod 里根本没有这个 id，就留下所有被排除的副本（规则加入之前内核本来就加载它们），WARN 的结尾换成 `<依赖方> requires <id> <范围>; no installed build meets that, and no other <id> would load`。依赖方在 `mods/` 里时原生会拒绝启动；内核在缺依赖时也照样加载这种 mod，所以把提供者排除掉只会让它少一个依赖。最终仍被排除的每个 mod 都打一行 `[Forbric/JiJ] nested <id> <version> in <parent> left out: <原因>`，它内嵌的 mod 也一样：被排除的 jar 仍会被打开，这样已加载的 mod 需要其中某个 jar 时才看得见。`mods/` 里的 jar 从不在这里判定；`fabricloader`/`mixinextras` 的范围、读不懂的范围、以及没有任何已安装 mod 能满足的依赖都不会让任何东西被排除。没有选择计划时（`-Dforbric.crossJarArbitration=off`），`FabricModDiscovery` 只走 `mods/` 和 Fabric 的 `jars`，所以 `KernelBoot.scanFabricMods` 把它读不到的 jar 的硬依赖交给它：NeoForge mod 的，以及它们 JarJar 里那些 jar 的 Fabric 清单的（这些 jar 在这条路上不是 Fabric 容器，但在 classpath 上）。`-Dforbric.nestedRequirements=off` 恢复为全部加载；`off:<id>,<id>` 只放过这几个 id。Fabric 自己的 `config/fabric_loader_dependencies.json` 在这里和原生一样生效：内核读每个 `fabric.mod.json` 时都套用它和 `-Dfabric.debug.replaceVersion`（`fabric.FabricMetadataOverrides`），所以这条规则判定的是覆盖之后的依赖。
- 每个 id 只加载一个 Fabric mod，`provides` 也算（`fabric.FabricUniqueIds`，作用在选择结果上：`DuplicateModArbiter` 在 `ReachableCandidateSelector` 之后调用，没有选择计划时由 `FabricModDiscovery` 调用）。Fabric Loader 把每个候选按自己的 id 和它 provides 的每个 id 建索引（`ModPrioSorter.sort`），每个 id 最多加载一个（`UNIQUE_ID`）。`mods/` 里的 jar 只有在它是自己某个 id 的唯一持有者时才强制加载（`ROOT_FORCELOAD_SINGLE`）；其余候选的权重都是 `-2^(n - 优先级)`，所以选择结果是 `ModPrioSorter` 顺序上的字典序最优（`mods/` 里的 jar 在前，然后按 id，再按版本从高到低；和前面某个 mod 共用 id 且版本更高的会被挪到它前面）：按这个顺序，每个 mod 在前面的 mod 都定下之后能加载就加载；内嵌 mod 需要一个会加载的父 mod，每个 mod 的每条硬依赖都要有会加载的提供者；硬依赖没有任何已安装 mod 能满足的直接关掉（`HARD_DEP_NO_CANDIDATE`）。内核用 SAT 求解器求同一个最优解。实例是 owo-sentinel：需要 owo-lib 的 mod 会内嵌它，让它在缺 owo-lib 时提示玩家去装，它 provides `owo` 和 `owo-lib`；装了 owo-lib 时原生从不加载它，内核以前两个都加载。两个共用 id 的内嵌 mod 通常是 Fabric 排在前面的那个胜出，但如果有一个排在它们两个前面的 mod 需要另一个，就留下另一个：这个 mod 是另一个内嵌的，或者依赖另一个。这一步只在仲裁选中的 jar 之间决定，绝不提前：被仲裁丢掉的构建（另一个生态更优先的副本、别处更新的副本、只被一个落选的库内嵌的副本）不会把它的对手挤掉，对这个共用 id 的依赖也不会左右仲裁留下某个 mod 的哪个构建。之后每个在争夺中落选的 mod 都被排除，同 id 的其他构建如果也会以同样方式输给 `mods/` 里的 jar 就一起排除（所有 owo-sentinel 构建一次排完）；只有当被排除的东西（落选者，或跟着它走的）还有别的构建可以顶上时，仲裁才再跑一轮：owo-sentinel 和 owo-lib 同装时只跑一轮，日志是 `one mod per id: decided in <n> arbitration round(s)`。只是跟着落选者走的 mod 每轮重新判定；需要落选者的 mod 在后面的轮次里也照样不加载。同一个 mod 的多个构建永远不是对手，只共用一个别名时也一样（每个 `mixinextras-fabric` 副本都 provides `com_github_llamalad7_mixinextras`）。只有 Fabric Loader 自己的索引参与：`mods/` 里的 Fabric jar，以及 Fabric Loader 自己能走到、没有被 `off:<id>` 豁免的内嵌 Fabric mod；它们的硬依赖由索引里的 mod 满足，和在 Fabric 上一样左右选择。其余的（NeoForge mod、被 JarJar 声明或 NeoForge 遍历带进来的 Fabric mod、被豁免的 mod、没有 `fabric.mod.json` 的库）只要有一个父 mod 加载就加载，跟着父 mod 走，从不左右胜负，也不为 Fabric 的选择满足任何依赖；它们自己的需求 Fabric Loader 看不到，只在 Fabric 的选择定下之后，靠把本该落选的 mod 留下来满足。落选者打 `left out: it answers to '<id>', as <胜者> <版本> [in mods/] does, and Fabric Loader loads one mod per id, provides included`；跟着它走的打 `left out: only mods left out bundle it`；依赖只有落选者能满足的 mod 打 `left out: it requires <id> <范围>, and every installed build of that is left out`。内核比原生宽松的地方：`mods/` 里的 jar 全部加载（对手拿走了它的所有 id、而它没有任何一个 id 被自己独占时，原生会丢掉它，例如 Sodium provides `indium` 时旁边的 Indium；两个被强制加载的 jar 冲突时原生拒绝启动）；硬依赖没有任何会加载的 mod 能满足的内嵌 mod，在求原生的选择时当作已关掉，之后再连同跟着它的 mod 一起放回来，只要不挤掉原生会加载的任何 mod，所以它让出所有共用的 id，没人争时照样加载；`mods/` 里的 Fabric jar 或 Fabric 索引之外的 mod 需要某个本该落选的 mod（按它的 id 或它 provides 的 id，或者它内嵌的 mod），而会加载的 mod 里没有别的能满足时，这个落选者被留下，连同把它一路内嵌到某个会加载的父 mod 的那些 mod、以及它带来的（它内嵌的 mod、需要它的 mod），胜者也照样加载，打 `loaded although Fabric Loader would leave it out (<原因>): <mod> requires <id> <范围>, and nothing else that loads meets that` WARN（因为它内嵌的东西被需要而留下时是 `it bundles <mod> (...)`）（需要它的是 `mods/` 里的 jar 时，如果胜出的 `mods/` jar 没有被自己的某个 id 强制加载，原生会丢掉它，否则拒绝启动；来自 Fabric 索引之外的需求原生根本看不到）。Fabric 判定的内嵌 Fabric mod 不会让任何 mod 被留下：和原生一样，它自己不加载。被留下的是仲裁为这个 id 选中的那个构建；另一个不需要被留下的已安装构建不会被尝试；胜者是内嵌 mod 而不在 `mods/` 里时，每轮只排除落选者 id 的一个构建。不参与权衡的：mod 之间的 `recommends` 和 `breaks`，以及在 `provides` 里列出自己 id 或把某个别名写两次的 mod（原生永远不加载它）。没有选择计划时没有仲裁：同一个 id 的多个副本一次权衡一个，最先发现的先权衡（也就是 `KernelFabricLoader.register` 会保留的那个）；一个副本在争夺中落选，就连同只有它内嵌的 mod 一起不加载，再权衡下一个副本。`forbric.nestedRequirements` 的开关同样适用。在本地语料（70 个 `mods/` 目录）里只有两种情况：owo-sentinel 和 owo-lib 同装；voxy 的 `dummyprovider`（只在服务端，provides `sodium`，而 Sodium 只在客户端，两者永远不会同时出现）。
- `discovery.ModAnnotationScanner` 按字节码描述符查找 `@Mod` 类；`ModFileScanner` 按 NeoForge 的形态（枚举成员为 `EnumHolder`）构建完整的 `ModFileScanData`，因为 JEI、Jade、Sophisticated Core 和 Sodium 都通过 `ModList.getAllScanData()` 找自己的插件。一个 jar 声明的多个 NeoForge mod 共用这个 jar 的同一个 `ModFile`，和原生 FML 一样，所以索引里这个 jar 只出现一次（`KernelModFile.sharedFor`；`-Dforbric.modFilePerJar=off` 让每个 mod 各有一个文件，即第 4 阶段之前的做法）。
- `discovery.LoaderPluginJudge`：声明了 `FMLModType: GAMELIBRARY` 或 `LIBRARY` 的早期服务 jar 仍可贡献清单里声明的 `MixinConfigs`（`-Dforbric.gameLibraryManifestMixins=off`）；而携带或引用 `net/fabricmc/loader/impl/FabricLoaderImpl` 的跨生态桥接早期服务 locator/reader jar 会被按字节码结构隔离并拒绝（`-Dforbric.isolateForeignBridgeServices=off`），避免劫持 Forbric 自己的 Fabric 加载器实现。
- `net.forbric.api.DiscoveredMod` 是唯一的 mod 模型。

`--scan` 模式（`boot.Main --scan --mods <dir> --report out.json`）只运行发现，并写出确定性的 JSON；`run/diff-oracle.sh` 用一个独立的 Python 读取器解析同样的清单，与它交叉核对。

### 4.2 一个 jar，多份清单 —— `MultiLoaderArbiter`

通用 jar 为每个加载器各带一份清单和一个胶水类。如果不仲裁，两个生态都会初始化它。`MultiLoaderArbiter.ownerOf(jar)` 按偏好挑出一个 —— 默认是 **NeoForge、Fabric**（`-Dforbric.multiLoaderPreference=…`；其中的 `minecraftforge` 会被警告并忽略）。NeoForge 排在前面，是因为它的基线在基底上始终存在，而 jar 的 Fabric 一侧通常依赖玩家不一定装了的 fabric-api。如果一个 jar 带着某个加载器残留的清单、却没有对应的实现，就不会交给那个加载器。MinecraftForge 那一半从不是候选：有可用 Fabric 或 NeoForge 一半的 jar 只在这两者之间选（Forge+Fabric 的 jar 现在以 Fabric 加载并说明这一点），别的都没有的 jar 被拒绝（`JarClaim.Refused`，§5.3）。jar 仍然留在 classpath 上；这里只决定它的身份。

### 4.3 两个 jar，同一个 mod id —— `DuplicateModArbiter`

把一个 Fabric 整合包和一个 NeoForge 整合包合在一起，同一个 id 下就会出现两个*文件*。落败方必须**移出** classpath（否则按“第一个 URL 胜出”的规则，它可能遮蔽胜出方，还会带进自己的 mixin 配置）。

- **清点** —— `NestedCandidateInventory` 遍历每一个根 jar 和内嵌 jar（深度 ≤ 8，有防 zip 炸弹的字节上限，不限归档数量），构建出一张由候选和父→子边组成的图；内嵌 jar 解压到 `.forbric-kernel/candidates/` 下，以 SHA-256 为键。
- **选择** —— `ReachableCandidateSelector` 为整个实例构建一个布尔模型（内嵌候选只能经由被选中的父 jar 存在），并用 SAT4J 求解；`JointCandidateSelector` 提供子句：硬依赖/软依赖、`breaks`/`incompatible` 互斥，以及来自 `CandidateContractScanner` 的符号契约（只采用强到足以约束选择的证据 —— 例如某个 mixin 必需的成员）。搜索按工作量设限，从不按时钟设限（`CONFLICT_BUDGET`、`VARIABLE_LIMIT`、`-Dforbric.arbitrationMaxNodes`，默认 100 000），所以同一个文件夹在任何机器上都会选出同样的 jar。
- **偏好** —— 顶层重复：`-Dforbric.dupeIdPreference`，未设置时回退到 `multiLoaderPreference`。内嵌重复：`-Dforbric.nestedDupePreference`，默认 NeoForge、Fabric —— 之所以这样排，是因为多加载器库针对各加载器的构建会把该加载器缺少的阶段换成存根，而这个顺序能让调用空方法的调用方最少（javadoc 里记录了定下这个顺序的两个案例）。
- **覆盖设置** —— `-Dforbric.modOwner=sodium=fabric,…` 或 `<rundir>/forbric-mods.txt`（每行一条 `<mod id> = <loader>`；实例第一次出现重复时，内核会写出一份带注释的模板）。命令行优先于文件。
- **关掉的 jar** —— `<rundir>/forbric-disabled.txt` 列出 `mods/` 里的 jar 文件名（注释和写错的行与 `forbric-mods.txt` 的处理方式相同）。`DisabledMods` 让这些 jar 不进入扫描，所以它们不会成为声明；它们进入 `Decision.suppressedJars`，但绝不进入 `rescueJars`；`-Dforbric.crossJarArbitration=off` 时仍会缓存一份只含这些 jar 的决定。`load-report.txt` 会列出它们。
- **残留处理** —— 落败的生态会得到一个仅在场的别名，让 `isLoaded(id)` 仍能作答（`Decision.aliases`）；对于已加载的 mod，它在另一个生态的构建可以作为最后手段借出缺失的类（`rescueJars`）；`ArbitratedAwayClasses` 统计落败构建里有、胜出方却缺少的内容；`ArbitratedAwayDispatchers` 补上落败构建带走的那一种行为：只有落败的 Fabric 构建会分发的自定义入口 key（`EntrypointDispatchScan` 从它的字节码读出 key、入口类型、调用的方法和到达分发点的生命周期阶段），在胜出方自己不提到这个 key 时由内核代为分发。从 `main`、`client`、`server` 到达的 key 在该阶段的入口之间分发，位置就是落败构建自己那个入口本来所在的位置：按 Fabric Loader 的顺序，即库的 id 排在哪里（`ArbitratedAwayDispatchers.place`）。落败构建持有某个已声明的 key、而它有一处查询的 key 或类型不是常量时，不去猜，记一条 SUSPECTED finding。`ArbitratedAwayEntrypoints` 处理反方向：落败的 Fabric 构建以别的 mod 会分发的 key 提供给*其他* mod 的入口点（最常见的是 `modmenu`），挂到这个库的在场别名上，用库自己的 id 声明，和原生一样。只限 Fabric Loader 自己不驱动的 key（绝不是 `main`、`client`、`server`、`preLaunch`：胜出方已经用自己的方式初始化了这个库），不是胜出方已经声明的 key，不是库自己的协议，也不是落败构建所依赖的某个框架的 key；而且只限胜出方能满足的入口点——它的类能解析，它在胜出方所带的类上用到的每个成员都以同样的描述符存在，它读取的“只有落败构建才有”的类的字段不能只由永远不运行的代码写入。它能运行什么，从入口点自己的方法出发逐个方法地读，绝不经过落败构建的生命周期入口方法（那些只有 Fabric Loader 会调用）（`-Dforbric.arbitratedAwayEntrypoints=off`）。`MergeReport` 写出 `.forbric-kernel/merge-report.txt`，逐条解释每项决定。
- `-Dforbric.crossJarArbitration=off` 会完全关闭这一机制。

### 4.4 回答“我在哪个加载器上？”和“X 装了吗？”

- `LoaderProbePolicy` + `transform.LoaderProbeRewriter`（COREMOD 阶段）改写单加载器第三方类里的 `Class.forName` 调用点，让平台探测（`FMLLoader`、`FabricLoader`）按该 jar 被仲裁到的生态作答（`-Dforbric.loaderProbes=off`）。
- `net.forbric.api.ModPresence` 给出跨生态的答案。`transform.ForeignModPresenceInjector` 把它以逻辑或并入 NeoForge 的 `ModList.isLoaded`；Fabric 侧把每个 NeoForge mod 注册成仅在场的容器（只有身份 —— 没有入口点、mixin 或资源），让 `FabricLoader.isModLoaded` 能作答；NeoForge 的列表也预置了 Fabric mod（`-Dforbric.crossEcosystemPresence=off` 恢复单加载器的答案）。被拒绝的 MinecraftForge jar 对谁都不在场。`net.forbric.api.ModIds` 负责映射各生态拼写不同的 id（`cloth-config` / `cloth_config`）。
- 一个 mod 自己的 id 优先于别的 mod 用 `provides` 声明的同名别名，不管谁先到：`KernelFabricLoader.register`、`ModConstructionOrder` 和 `ModPresence` 的索引都先收齐所有真实 id，再收别名，和 `DuplicateModArbiter` 从不让别名占用 id 的规则一致。owo-sentinel 嵌在需要 owo-lib 的 mod 里，它 provides `owo`，而且不依赖任何已安装的 mod，所以先注册；结果 owo-lib 本身被当成"重复 id"丢掉，连同它的别名 `owo-impl`。现在装了 owo-lib 时 sentinel 本身也不加载，和 Fabric Loader 的解析器一样（每个 id 只加载一个 mod，provides 也算，见上文）；两者都保留的情况下（`mods/` 里的两个 jar，或被留下的内嵌 mod），仍由真实 id 优先的顺序决定。
- `ModConstructionOrder` 按拓扑顺序构造 NeoForge mod —— 一个 mod 排在它依赖的、以及它声明 `AFTER` 的所有 mod 之后；并列时按字母序；遇到环会点名报出，不会悄悄拆开（`-Dforbric.modOrder=name` 恢复按文件名排序）。只要依赖顺序被用上了，启动日志每次都会给出结论，而不只是在有类被挪动时才说：一行以 `[Forbric/Order] construction order is dependency order` 开头的日志，不管这些类是被重新排过，还是本来就按这个顺序被发现（gate-m9 和 `run/compat/assert.sh` 找的正是这句话；`ConstructionOrderVerdictTest`）；排序被关掉，或者依赖顺序里一个正在构造的类都没提到时，会另有一行说明。还有一种情况仍然一声不响：依赖顺序为空时什么都不写，而 `-Dforbric.crossEcosystemPresence=off` 会让构建这个顺序所用的列表变空，于是这个开关也顺带把 NeoForge 的构造退回到按发现顺序，日志里却没有任何一行提到（未解决，见 §19）。Fabric mod 按 Fabric Loader 自己的顺序初始化，即按 mod id 排序（`FabricLoadOrder`；`-Dforbric.fabricOrder=off` 让它们回到拓扑顺序）。

## 5. 由内核驱动的三个生态

### 5.1 Fabric —— 不运行任何 Fabric Loader 代码

- `fabric.KernelFabricLoader` *就是* `FabricLoader` 单例：它是内核状态的一个视图，入口点索引在 mod 代码运行之前就已冻结。`KernelModContainer` 通过 zip `FileSystem` 暴露每个 jar；`KernelLanguageAdapters` 支持 `languageAdapters`（fabric-language-kotlin）；`KernelObjectShare`、`KernelVersion`、`KernelMappingResolver`（恒等映射）补齐了整套 API。
- 语言适配器在 Mixin 之前全部构造，不管有没有入口点用到它（§3.2 第 13 步），因为 Fabric Loader 的 `freeze()` 就是这么做的：Configured Defaults 在适配器构造函数里复制整合包的默认配置，而且没有任何入口点用到这个适配器。构造时抛异常的适配器会让它所属的 mod 失败，并且不会再构造第二次。`-Dforbric.eagerLanguageAdapters=off` 改回第一次用到时才构造。
- 入口点的值按 Fabric 的 `DefaultLanguageAdapter` 解析（`KernelLanguageAdapters.resolveDefault`，没有适配器的入口点和 `LanguageAdapter.getDefault()` 共用这一份实现）：一个类、一个静态字段、同名的唯一方法（静态方法，或者绑定到一个新实例上的实例方法），以及 `::<init>`（构造函数）。Fabric 拒绝的写法（同名方法有多个、成员是私有的），内核保持宽松：打开访问权限，或者取第一个静态方法。
- 面向 mod 的 API 以原名内置：`src/main/java/net/fabricmc/api`（7 个文件）和 `src/main/java/net/fabricmc/loader`（40 个文件：`loader.api.*`，包括 `EntrypointException`，并在 Fabric Loader 抛它的地方抛出；加上 mod 实际会链接到的那一小部分内部类——`FabricLoaderImpl`、`ModContainerImpl`、`EntrypointStorage`、`Hooks`、`FabricLauncher`/`FabricLauncherBase` 及其旧版视图 `net.fabricmc.loader.launch.common`、`DefaultLanguageAdapter`、`StringUtil`、旧版的 `net.fabricmc.loader.FabricLoader`，以及 mod 在运行时把自己解出的 jar 注册成 Fabric mod 所用的元数据接口：`ModMetadataParser`、`LoaderModMetadata`、`EntrypointMetadata`、`ModCandidateImpl`）。这样的 mod 在启动之后才添加的 mixin 配置，同样按 §7.2 的第三方规则处理，归声明它的那个 jar 所属的 mod。`FabricLoaderInternals` 按确切名称把这些内部类固定交给父加载器；`-Dforbric.fabricImpl=off` 则不提供它们。报告的 API 级别是 `KernelFabricEcosystem.FABRIC_LOADER_API_LEVEL = "0.19.5"`。`FabricLoaderApiSurfaceTest` 拿 Fabric Loader 0.19.5 自己的 jar（本机启动器里的那份或 `build/native-controls`）对照 `net.fabricmc.api` 和 `net.fabricmc.loader.api`：每个公开类、它的父类型，以及每个 public 或 protected 成员的描述符。它接受的差异列在测试里（区间运算那一组，本机 mod 里没有任何一个调用）；出现新的差异就红。和 Fabric 一样，`getEntrypoints` 先把所有入口都构建一遍，结果为 null 的不放进列表，再抛出一个点名第一个失败 mod 的 `EntrypointException`；容器的 `getEntrypoint()` 为它自己的入口抛一个，但构建本身冒出来的 Error（比如类的静态初始化失败）原样抛出。和 Fabric 不同的是，参与的只是能成为所要类型的入口：类型对不上的入口会被跳过，而不是让整个 key 失败。`getGameInstance()` 在客户端返回 `Minecraft` 实例（由 `Hooks.startClient` 在入口点之前交过去），在服务端从专用服务器构造时起返回它，和 Fabric Loader 对服务端入口的补丁一致。
- 内置 mod 是 `minecraft`、`java` 和 `fabricloader`。Fabric Loader 会把它自己 jar 里嵌套的 jar 当作 `fabricloader` 的嵌套 mod 读进来（0.19.5 嵌的是 MixinExtras），内核同样把自己捆绑的、带 `fabric.mod.json` 的 game-side jar 注册成 `fabricloader` 的嵌套 mod（`KernelFabricEcosystem.registerLoaderNested`）：目前就是 `mixinextras`，版本是 0.5.5（与 Fabric Loader 0.19.5 一致）。同 id 或同 alias 的 guest 副本不注册，和 Fabric Loader 一样；`-Dforbric.kernelBundledFirst=off` 时改由 guest 副本回答。`util.PlatformIds` 是唯一一张“依赖永远视为满足”的 id 表：这三个、内核捆绑的 `mixinextras`，以及载体的 `neoforge` 和 `fml`，再加上 `forge`（虽然已不加载任何 MinecraftForge，仍保留）——绝不包括只有某个已安装 mod 才提供的 id（旧版 fabric-api 提供过的 `fabric`，和其他 mod 的 id 一样对待）。
- fabric-api 和其他 mod 一样是一个 mod。内核只通过它的公开 API 接触它——`PayloadTypeRegistry` 的静态访问器（`FabricPayloadRegistries`，按类型读取：协议、方向和 `TypeAndCodec` 映射）、`PacketContext.get()`、`Renderer.get()`/`Renderer.register`、`RegistryEntryAddedCallback.event`、`ResourceCondition.CONDITION_CODEC`、内核自己实现的 `FuelValueEvents.Context`（`KernelFuelValueContext`）——或者看它的代码做了什么（交易引擎、某个注册方法背后的映射：`PublicApiStorage`），从不按它实现里的类名、字段名或 mixin 名。
- 入口点：`preLaunch` 在 Mixin 之后（§3.2 第 19 步）；`main` 在注册窗口内（服务端）或在 `Minecraft.<init>` 里（客户端，默认）；`client` 在 `Minecraft.<init>` 里；`server` 在专用服务器上。每个 mod 的 `main`、`client` 或 `server` 入口点都按 Fabric Loader 的 `invokeEntrypoints` 的方式调用——前一个抛了异常，后面的照样运行，然后整个阶段抛出一个点名第一个失败的异常，这会停止启动（§3.4）——调用时该 mod 对应的 NeoForge `ModContainer` 处于激活状态（`KernelForeignShimContext`），因为 Fabric mod 可能持有某个多加载器库的 NeoForge 构建。`KernelForeignShimContext` 通过 `KernelForeignShimRegistries.wrapBus` 包装每个外部垫片 mod 的合成 `IEventBus`（`-Dforbric.foreignShimRegistries=off`）：当 `KernelFabricRegistryWindow.isOpen()` 为真且有监听器注册到该总线时，通过一次性临时总线同步投递 `RegisterEvent`（覆盖在 `GameData.postRegisterEvents` 结束后的 Fabric `main` 阶段才进行注册的嵌套 NeoForge 库）。`preLaunch` 入口点抛异常仍被兜住：记一条日志，把它的 mod 标成 FAILED，启动继续（§19）。
- Fabric 的访问加宽器 / class tweaker 在 `ACCESS` 阶段运行（`access.ClassTweakerTransformer`）；`@Environment` 剥离在 `ENV_STRIP` 阶段（`EnvironmentStripTransformer`，只作用于仲裁归 Fabric 的 jar 里的类）。

### 5.2 NeoForge

- **身份** —— `PassiveSeeder` 创建当前的 `FMLLoader`、`FMLPaths`，以及根据本次启动选中的 jar 构建的 `LoadingModList` 和 `ModList`——不做发现，没有模块层，不排序。内核发布 NeoForge mod 时（以及构建 mod 总线投递时）还会把 `ModLoader.modList` 绑定到这个 `ModList`；原生只有 `gatherAndInitializeMods` 写这个静态字段。它为 null 时，`ModLoader.dispatchParallelEvent` 第一条指令就抛异常，在重载监听器里自己发并行事件的 mod（AE2）会让客户端第一次资源重载失败。
- **构造** —— `KernelModLoader`：一个由 `BusBuilder` 构建的 `IEventBus`，加上一个内核的 `ModContainer`（`KernelModContainerFactory`）；构造函数参数按类型填充（`IEventBus`、`Dist`、`ModContainer`）。mod 的构造，以及之后每个并行阶段，都在 NeoForge 自己的 `modloading-worker` 线程池上进行，每个 mod 等它要等的 mod 完成后再开始（`NeoParallelDispatch`，§3.4）；载体没有 `ModWorkManager` 时就在调用者线程上运行。同一个 mod 的多个 `@Mod` 类按 NeoForge 的顺序依次构造——`depends()` 少的在前，再是适用端多的在前，和 `FMLJavaModLanguageProvider.loadMod` 的排序一致（`KernelModLoader.nativeClassOrder`；`-Dforbric.modClassOrder=off`）；按类名排序时，只属于客户端的类会抢在通用类前面，而它要读的东西由通用类的构造函数发布（Paraglider）。
- **总线** —— 内核自己发布的 mod 总线事件都走 `KernelLifecycle.postModBusEvent`；初始化阶段走 `runtime.KernelNeoSetup`；延迟任务在 NeoForge 原本运行它的那个线程上运行（`NeoDeferredWork`）。
- **枚举扩展** —— `NeoEnumExtensions` 把每个 jar 的 `META-INF/enumextensions.json` 交给 NeoForge 自己的 `RuntimeEnumExtender`；`NeoEnumExtensionInjector` 在 COREMOD 阶段接近末尾的位置注册（这个位置很关键：它会在那一刻定义 FML 类），而且只在有 mod 声明了扩展时才注册。Fabric class tweaker 的 `extend-enum`（ACCESS 阶段，在它之前）会在枚举常量后面加一个桩常量字段，由 mod 的枚举 mixin 稍后赋值；NeoForge 把开头的枚举字段都当成已构建的常量，于是给自己的常量编号多了一位，写到了 `$values()` 数组末尾之外（Farmer's Delight Refabricated + TofuCraft 在 `RecipeBookType` 上）。现在注入器交给 NeoForge 的枚举不带 `<clinit>` 从不赋值的那些常量字段，事后再放回去（`-Dforbric.enumExtensions.unassigned=off`）。
- **Coremod** —— NeoForge 的 coremod jar 从不加载；`transform.NativeCoremodParity` 代为执行它的改写（花盆 `potted`、生物群系气候/效果、结构设置、`finalizeSpawn`），时机在 Mixin *之后*，和 NeoForge 运行它们的时机一致。`finalizeSpawn` 指向 NeoForge 自己的 `EventHooks.finalizeMobSpawn`。

### 5.3 MinecraftForge —— 拒绝

Forbric 不再加载传统 MinecraftForge mod。classpath 上没有 MinecraftForge 运行时的任何东西，内核里的 MinecraftForge 机制（身份预置、mod 构造、加载状态、capability、枚举扩展、字段 getter、流体类型和实体流体状态、配置、§8 的事件转发）都已删除。剩下的是判定和拒绝：

- **规则**（`discovery.LoaderHalfJudge`，只看 jar 的字节，启动和 `run/compat/Stage3Sweep.java` 得到同一个答案）：只有当 jar 有 MinecraftForge 一半（`META-INF/mods.toml`）、却没有可用的 Fabric 或 NeoForge 一半时才拒绝。一个 NeoForge 一半如果唯一的 `@Mod` 是 MinecraftForge 的，就按 NeoForge 会从中运行什么来判断——它列出的 mixin 及其配置插件（按清单说的位置找配置，包括内嵌 jar，按 Mixin 读取时的宽松程度读；读不出来的算没有），其次是入口类，再次是 `data/`；`lowcodefml` 只豁免入口类。任何一半都没有初始化器的 jar，交给带 mixin 配置的那一半，除非它的 NeoForge 一半通过 `@EventBusSubscriber` 或 NeoForge 服务运行。
- **认领** —— `MultiLoaderArbiter` 给被拒绝的 jar 一个 `JarClaim.Refused`（它的加载器类型是 `LoaderKind.MINECRAFTFORGE`，没有对应的 `Ecosystem`）：对每一边都是被压下的，所以没有加载器构造它、注册它的 mixin 或读它的访问转换器；它也从不被当成普通库。通用 jar 经由它的 NeoForge 一半（优先）或 Fabric 一半加载；它的 MinecraftForge 一半被搁置并记录日志。内嵌在会加载的 mod 里的被拒绝 jar 作为库留在 classpath 上（它的 `@Mod`、mixin、AT、订阅类和包都跳过），和原生 NeoForge 对待一个它不当 mod 读的内嵌 jar 一样。
- **玩家看到什么** —— jar 被点名，并告诉玩家该换哪个构建，用玩家的语言（`DialogLang`，10 张表）：一条 Lost 行、一条 CONFIRMED 的必需发现、加载报告；加载报告里这个 jar 的生态仍是 `FORGE`，`refused` 为 true。它不计入任何生态（“N 个被拒绝”），在 Mods 界面上列在“MinecraftForge”下。客户端会询问；专用服务器或严格模式的启动会停止（退出码 `78`，§12.4）；`-Dforbric.compatibilityPolicy=continue` 照样启动。同一个 mod 的 Forge 构建与 NeoForge 或 Fabric 构建同时存在时只是一条提示。gate-m29 是服务端的拒绝（中英文、严格模式停止、Lost 行），gate-m26 第 2 阶段是客户端的询问。
- **MinecraftForge 构建存下的数据** —— 把一个 mod 的 MinecraftForge 构建换成它的 NeoForge 构建，会丢掉两个构建存储方式不同的东西，原生加载器之间做同样的替换也一样会丢（例如 tombstone 的 `ForgeCaps` 和 MinecraftForge 自己的 `forge:swim_speed` 属性）。Forbric 不做迁移；gate-m59 把这些行钉住（`canary/forge-swap/expected-losses.tsv`），并在它演练的那些 mod 上把 Forbric 自己可能造成的丢失保持为零。文件里的六行中，三行在原生替换上也测到丢失；另外三行没有原生对应行，是按 mod 自己的代码判断的（`NO NATIVE ROW`）。
- **旧安装** —— Forbric 0.3.x 或更早版本写的版本配置点名的是它自己那个版本的内核（v0.3.1-beta2 写的是 `net.forbric:forbric-kernel:0.3.1-beta2`），所以它继续启动那个旧内核，而旧内核从不做这项检查；对同一个游戏目录重新运行新安装器就会替换它，安装器也会清掉旧版本留下的东西（§13）。只有新内核拿到旧安装的游戏基底时（手动换进去的内核 jar，或者移除前后两个共用 `forbric-kernel:0.4.0-dev` 坐标的 0.4.0-dev 构建；gate-m17 的对照 N），启动才以退出码 `2` 被拒绝（§3.2 第 0 步）。

### 5.4 事件之外的跨生态服务

- **网络** —— 在 Fabric API 和 NeoForge 共用同一个原版频道 id 的地方，`interop.PayloadInterop` 按运行时的负载类选择自定义负载编解码器，靠的是 `CustomPayloadInteropSeam`：它让 NeoForge 的 `CustomPacketPayload` 编解码器去问 `PayloadInterop.findCodec`（这是合并基底自带的拼接，NeoForge 自己的基底没有，所以改由内核来做；`-Dforbric.customPayloadInteropSeam=off`）；`CommonNetworkInteropInjector` 仲裁两边都要占用的 `c:version` / `c:register` 频道（`-Dforbric.commonNetworkInterop=off`）；`KernelRegistryRevert` 在断开连接时恢复连接之前的 id（`RegistryRevertInjector` 让 NeoForge 自己的 `RegistryManager.revertToFrozen()` 应用内核的快照，因为冻结由内核而不是 `GameData.freezeData` 掌管），在此之前先调用 mod 的 mixin 加到注册表类上的每个撤销方法（fabric-api 的 `unmap()`，按形状识别：`RegistryRemapContracts`）；`NetworkChannelCensus` 比对已注册的频道和已声明的频道。NeoForge 的 `ServerGamePacketListenerImpl.handleCustomPayload` 调用它的 super，NeoForge 的分发器就在那里；fabric-api 在那个 super 里的处理器只服务配置阶段的监听器，对游玩阶段的会抛 `Unknown addon`，所以 fabric-api 没接的第一个游玩阶段负载会把玩家断开。`FabricCommonPayloadMixinAdapter` 让那个处理器对游玩阶段监听器在开头直接返回，NeoForge 的方法体照原样运行（`-Dforbric.playPayloadFallThrough=off`）。`KernelClientSmoke` 的 `-Dforbric.clientSmokeCarry=<tick>` 演练（用 Carry On 搬一个箱子和一头猪）用游戏自己的键盘和鼠标输入把整条链跑一遍。Fabric 的负载接收方按它实现的公开 `PacketSender` 找出来，交给它的共享负载按 Fabric 自己的编解码器读出（`WirePayloads`）。每条频道声明只交给 fabric-api 的 addon 一次，只列出本阶段已经声明过的频道的 `minecraft:register` 不再重复发送（`-Dforbric.channelDeclarationsOnce=off`）；镜像频道的版本标明它的来源和阶段，而不是方向，所以客户端和服务端对它的看法一致。
- **物品/流体/能量传输** —— `KernelTransferInterop` + `runtime/transfer/` 桥接 Fabric 的传输 API 和 NeoForge 的 `ResourceHandler`，装了 Team Reborn Energy 时也桥接它（`-Dforbric.transferBridge=off`、`-Dforbric.hopperFabricStorage=off`）。只在相关 API 存在时启用，是否存在通过查找资源来判断。传输检出项（桥不会以事务方式驱动的提供者）归给哪个 mod，看的是替这个提供者应答的那个类在谁的 jar 里：提供者自己的类，动态代理则是它的 invocation handler。这个类以 `Class` 的形式传过来（`TransferIssues.Issue.source`），因为 lambda 按名字找不到，而代理类根本不是从 jar 里定义的。jar 由 `util.CodeRoots` 读出（代理、没有保护域的类、JDK 类返回 null；隐藏类返回定义它的那个类的 jar）；不来自任何 mod jar 的类归给 `forbric`，这是一个答案，不算失败。代理类是共用的——JDK 对同一个类加载器、同一组接口只定义一个代理类——所以只要应答的类不是提供者自己的类，运行时“每个检出项只报一次”的键和检出项的 id 都会带上它（`transfer:<code>:<代理类> via <handler>`）；以前只按代理类名去重，第一个上报的 mod 占住了这个检出项，同一组接口背后其他 mod 的 handler 都被丢掉。

## 6. 转换流水线

`transform.TransformPhase` 规定了顺序：`RAW_PATCH`、`DEOBF_REMAP`、`ENV_STRIP`、`ACCESS`、`COREMOD`、`FABRIC_BUILTIN`、`MIXIN`。`TransformChain` 运行链上的阶段（`RAW_PATCH` … `FABRIC_BUILTIN`）；同一阶段内，先按 `predepends` 做拓扑排序，再按 `sortIndex`，最后按注册顺序。`MIXIN` 是终结阶段，不能注册进链里。在 26.2 上，`RAW_PATCH` 和 `DEOBF_REMAP` 里什么都没注册。

`KernelBoot` 注册了什么（101 个调用点，部分有条件）：

| 阶段 | 注册内容 |
| --- | --- |
| `ENV_STRIP` | `EnvironmentStripTransformer` |
| `ACCESS` | `ClassTweakerTransformer`（Fabric），以及由每个 NeoForge mod jar **和载体**的 `META-INF/accesstransformer*.cfg` 构建的 `access.AccessTransformer`——基底和原生一样也需要载体的 AT |
| `COREMOD` | 96 项注册：加载器探测改写器、Mixin 织入器插槽（`FmlContextLoaderRewriter`、`ModuleClassLoaderInitInjector`）、`GuestMixinPluginGuard`、生命周期重定向、`ForbricMergedBaseCompatTransformer`、`VanillaMemberTwinInjector`、`PortingLayerMethodMerger`，以及 `transform/` 里的大部分 `*Injector` 类，每个类要么修复 Fabric 与 NeoForge 游戏之间的一处具名接缝，要么恢复一项原版行为 |
| `FABRIC_BUILTIN` | `RestoredAccessTransformer`（给 COREMOD 恢复出来的成员重新应用访问修饰符）、`MergedBaseFrameRecomputer`（凡是带引用类型栈映射帧的类——不只第三方类，游戏自带库里的类也算——都按实际存在的类文件把帧重算一遍，只有声明的帧与这套继承关系对不上时才采用重算出的类。途中某次汇合需要的类型没有类文件时，用 `java/lang/Object` 顶替这一次汇合，这样推出来的帧绝不采用，类原样交出去：它声明的每个引用帧都比对到了、并且都接得住推断出来的类型时，一声不吭，否则上报给 `Caught`——帧里声明的类型需要查、却读不到，或者继承关系成环、超过遍历上限时，也是原样交出去并上报；见 §19） |

Mixin 后阶段（`KernelMixinBootstrap`）是固定的组合：

```
Mixin (via MixinWeaverSlot) → NativeCoremodParity → PostMixinFixups → RegisterEventsSeam
                           → UncalledValueRelay → InterfaceDefaultConflictRepair
```

按类别列出值得一提的修复（每个类是因为哪个案例写出来的，请看它的 javadoc）：

- **基底不变量** —— `ForbricMergedBaseCompatTransformer`（名字是旧的，里面每项修复都针对 NeoForge 的基底）：把原版的 `KeyMapping.MAP` 作为“按键 → 映射”的视图加回去（`KernelKeyMappingMap`；NeoForge 把这个字段改成了它的 `KeyMappingLookup` 类型，而 LiquidBounce 在打开界面时的每次按键都会读它）；在 NeoForge 重新编译时把参数为 byte 的调用绑到了它扩展接口的 `writeByte(byte)`（这个方法只是转发）的地方，改回调用原版的 `FriendlyByteBuf.writeByte(int)`（10 个网络 `write` 方法里共 14 处；ViaFabricPlus 的能力标志重定向锚定的是原版的调用；`-Dforbric.vanillaWriteByte=off` 关闭）；世界生成的原版一致性——重新编译丢掉的随机源双精度和被折叠的弧度常量、原版会保存的高度图、不等 NeoForge 数据映射的地牢刷怪笼（gate-m31）；按原版和 Fabric 的方式包装 System.out/err（`wrapTheStreamsVanillaWraps`；原生 NeoForge 不包装）；接线 `VanillaMemberTwinInjector` 孪生成员的 PiP 渲染器桥和粒子表的实时视图；mod 自带的特性标志；NeoForge 不肯命名的重载监听器；把 NeoForge 的 PoI 写入方指向实时表、让 Fabric mod 映射 NeoForge 替它映射过的 PoI 状态（`KernelPoiStates`）；以及 §9.4 的资源条件接缝。`WidenedFieldTwinInjector`（改过类型的字段的原版描述符孪生字段）、`MethodBodyNeuter`。除 `vanilla-delegate-twins.txt` 的行之外，`VanillaMemberTwinInjector` 还会剥离载体对原版非 final 类与非私有虚方法新增的 `ACC_FINAL`（`-Dforbric.vanillaMemberTwins.stripAddedFinal=off`），并合成由 `$Builder` 支撑的原版缺失构造器（`Kind.BUILDER_CTOR`，例如 6 参 `CreativeModeTab.<init>`，`-Dforbric.vanillaMemberTwins.builderCtors=off`）。
- **移植层载体嫁接** —— `PortingLayerMethodMerger`（`COREMOD`）以不动点方式将落选 Fabric 移植层 `net.neoforged.*` 类里的额外辅助方法（经由感知继承关系的 `BasicVerifier` 在 `classBytes` 上校验）、无冲突实例字段（剥离 `ACC_FINAL`）以及安全 `<init>` 构造器（路径 A：当载体声明 `<init>()V` 时链式调用 `this(...)` 或将 `super()` 重写为 `this()`；路径 B：同元数子类型拓宽转发 `<init>`；`-Dforbric.portingLayerMethodMerge=off`、`-Dforbric.portingLayerMethodMerge.ctors=off`）嫁接到载体类上。它的 `ClassWriter(COMPUTE_FRAMES)` 覆写了 `getCommonSuperClass`，直接基于 `classBytes` 读取类头（无法解析时安全回退 `java/lang/Object`），避免在父引导类加载器上调用 `Class.forName`。在 Mixin 后阶段，`PostMixinFixups` 会在载体 `<clinit>` / 初始化重新赋值可变静态 `Map` 字段时保留先前已写入的条目。
- **包与数据** —— `DataPackHookInjector`、`ClientPackHookInjector`、`PackMetadataFailSoftInjector`、`PackOverlayMutabilityInjector`、`NullPackGuardInjector`、`RegistryDirectoryOwnerInjector`、`CarrierPackIdMigrationInjector`（旧安装存下的世界用的载体包 id 里带着载体的版本；在原版读取之前就地改写成稳定的 `forbric/carrier/2-neoforge-runtime`，`KernelCarrierPackIds`，世界带着它的包打开，这个旧 id 不会被报缺失；原版记的那一条 `Missing data pack` 警告是预期中的，针对的是 MinecraftForge 载体的包——这样的世界也记着它，而现在已经没有东西提供它）（§9）。
- **UI** —— `ModsButtonRedirector`（NeoForge 的暂停菜单 lambda 打开 `KernelModListScreen`）、`CreativePagerBridgeInjector`（页面状态始终是载体的；没有安装任何 NeoForge mod 时，第三方翻页器画它自己的翻页控件，和原生 Fabric 一样，并通过 Fabric 接口翻载体的页）、`CreativeTabOrderInjector`（Fabric mod 的标签页在 NeoForge 唯一的标签页顺序里按 Fabric 翻页器的规则分页，其他标签页留在 NeoForge 放的位置；`EcosystemTabPlacement`）、`EarlyKeyMappingRegistrationInjector`。创造模式搜索在 NeoForge 的基底上不需要修复（合并基底的 `SessionSearchTrees` 需要；gate-m55 现在按创造界面自己的网格原生地断言搜索）。`-Dforbric.clientSmokeCreativeSearch=<tick>[,query…]` 会在真实的创造模式界面里打字搜索并把结果网格写进日志。
- **把原生形状还回去** —— 让 NeoForge 的方法体恢复原版方法体里的某种形状，使照着它写的 Fabric 注入器像原生一样落点和运行（§7.4）：`VanillaEarlyReturns`（载体把一个守卫并进汇合点、或把方法体拆开的地方，恢复原版编译出的提前 `return`；拆开后的最后一块拿回它所属方法的那些 return）、`LocalRanges`（内核自己的标签追踪改写把对某个局部变量的读取放到它的作用域前面时，让它的局部变量表范围重新覆盖它自己的用处）、`TailLocals`（拆开的方法的尾部重新持有原版尾部持有的基本类型局部变量）、`LambdaInvocationThunkInjector`（把本类的虚方法引用物化成一次确切的调用，供第三方作为目标）、`ScopedClearRelayInjector`（载体把原生的 `field.clear()` 换成删除算出来的一部分 key 时，把它放回去；`ScopedClearView`）。
- **NeoForge 基底上的 Fabric 适配**（各有自己的开关，各自恢复 mod 在原生 Fabric 上的行为）：`FeaturesPerStepRefreshInjector` + `KernelFeaturesPerStep`（Fabric mod 添加世界生成特性时，NeoForge 的结构修改器重新生效：`refreshFeaturesPerStep` 遇到不是 NeoForge 自己 `Lazy` 的 supplier 时重建它，而不是强转；`-Dforbric.featuresPerStepRefresh=off`）；`KernelItemDamage`（Fabric 物品的 `CustomDamageHandler` 经由 `FabricItemDamageMixinAdapter` 在 NeoForge 的 `LivingEntity` 版 `hurtAndBreak` 上运行；`-Dforbric.itemDamageHandler=off`）；`KernelMobShears`（`c:tools/shear` 里的物品按 NeoForge 的 `IShearable` 回答剪羊和雪傀儡，和 BCLib 的标签剪刀在 Fabric 上一样；`-Dforbric.shearsRelayMobs=off`）；`KernelFluidReactions`（Carpet 的可再生黑石和深板岩，以及 fabric-block-api 或 Create Fly 岩浆反应这类 Fabric 流动否决，在邻居变化时也运行——NeoForge 把原版的这个判断挪到了别处；`-Dforbric.fluidReactionNeighbourChange=off`，它的 HEAD 分支 `-Dforbric.fluidReactionNeighbourChange.head=off`）；`ParticleViewTrackerInjector`（fabric-registry-sync 的整数表重映射追踪器不再挂到一个整数键本来就跟着注册表走的粒子表上，重映射不再把它清空；`-Dforbric.particleViewDetach=off`）。Fabric 流体的流体类型：Fabric mod 的流体不声明 NeoForge `FluidType`，所以 `ForeignFluidTypeInjector` / `KernelFluidTypes` 按它的标签给它一个替身（在 `minecraft:water` 里的给水的类型，没有任何赋予意义的标签的给 NeoForge 的空类型）；`OwnFluidTypeClausesInjector` 不让这个替身替流体声明它从没说过的东西——NeoForge 在 `Fluid.entityInside` 里的灭火分句改问流体自己的类型，所以 `minecraft:water` 里的 Fabric 流体不再灭火，和 Fabric 上一样（`-Dforbric.ownFluidTypeClauses=off`）——`EmptyFluidTypeTrackerInjector` 不给 NeoForge 的空类型实体追踪器，所以身体像穿过空气一样落过这种流体，和 Fabric 上一样，而不是像在岩浆里那样移动（`-Dforbric.emptyFluidTypeTracker=off`；它按类型判断，所以用空类型定类型的 NeoForge 流体也会失去追踪器，而原生 NeoForge 会让身体在里面静止：一个已测出的差异，本地没有任何 jar 有这样的流体）。
- **客户端渲染与装备** —— `GlideFreshEquipmentInjector`（载体缓存的滑翔属性还没跟上装备时，`canGlide` 按装备回答，和原生方法一样）。
- **配置** —— `StaleWatchEventInjector`（配置文件监视的处理器只对监视注册之后发生的修改运行，所以配置追踪器在已被监视的目录里新建配置时不再触发重载事件；`StaleWatchGuard`）。
- **空气** —— `VanillaAirRefillInjector` + `KernelAirRefill`（所有者选了原版的规则）。NeoForge 的 `baseTick` 把空气值交给 `CommonHooks.onLivingBreathe`。眼睛在一种不是空气的流体里、而身体在里面不会溺水时——水下呼吸或潮涌能量、溺尸、无敌的玩家、岩浆、mod 的可呼吸流体——这个钩子交给呼吸事件的回气量是 0，所以空气值原地不动。原版除了它的“水里”分支，到处都每 tick 回 4 点直到上限；在“水里”分支里，仅靠鹦鹉螺之息不溺水的身体保持空气值不动。这个分支指的是眼睛在一种会让这个身体溺水的流体里（fabric-api 正是这样让 Fabric 的溺水流体回答原版的“是不是在水里”），内核去问眼睛所在的各个流体类型，每个类型对这个身体回答 `FluidType.canDrownIn`——水的类型说会，岩浆的类型说不会，mod 的类型自己回答——从不按水的标签来问；所以岩浆和身体能在里面呼吸的流体照样回气，和原版一样。钩子里存这个 0 的那一处（按形状找：钩子的签名、它唯一一次构造的 `LivingBreatheEvent(entity, canBreathe, consume, refill)`、紧跟在“能呼吸”局部变量存入 true 之后、往回气量局部变量里存的那个 0）改成原版会给的回气量。原版还只在空气值低于上限时才改它，而钩子对能呼吸的身体做的更新 `setAirSupply(min(air + refill, max))` 每 tick 都把高于上限的空气值拉回上限（原生 NeoForge 也是这样）；这里的 `Math.min` 改成 `KernelAirRefill.refilledAir`，它拿到事件开始时的回气量和结束时的回气量：除非有监听器设置了回气量，否则空气值在上限或以上时原地不动（监听器设成的恰好是事件开始时的那个值时无法分辨，按原版更新）。其他都不变：钩子照样只发一次 `LivingBreatheEvent`，NeoForge 的监听器照样设置数量、决定身体能不能呼吸，和在 NeoForge 上一样。跨宿主谓词岛的受保护判定（像水一样会溺水的 Fabric 流体，§7.4.1）也从同一个回气量开始发事件（`KernelAirRefill.waterRefill`），`VanillaAirRefillInjectorExecutionTest` 在装饰过的钩子里实际执行了岛的前缀。回气量问“会不会溺水”时问的是身体的流体交互，而不是 `isEyeInFluid`：载体自己问原版的那个调用，原生判定岛会当成调用被挪走了，放弃挂在那里的注入器（Create 的潜水装备、fabric-api 的溺水流体）；`NativeDecisionIslandStagedTest` 把两边都钉住了。`-Dforbric.vanillaAirRefill=off`（原名 `forbric.foreignFluidBreathing`，以前只给 Fabric mod 的不溺水流体回气）保留 NeoForge 的规则。
- **插桩** —— `ClientSmokeTickInjector`（除非 `-Dforbric.clientSmoke=true`，否则不起作用）、`ServerTickSamplerInjector`、`CompatibilityPromptTickInjector`、`ServerCompatibilityTickInjector`。
- **加固** —— `ChunkExecutorGuardInjector`（服务器停止后，拒收提交给其区块执行器的任务；`-Dforbric.chunkExecutorGuard=off`）。

承诺会落到某个类上的转换器要声明这个类（`AnchorSet`）；`AnchorLedger` 会报告经过转换器却没有被改动的类（记为一次 **Miss**，立即以 ERROR 级别记日志），并在普查标志点报告从未加载过的类：`[Forbric/Anchor] N of M declared repair(s) landed; …, and H hedge(s) correctly found nothing to do`，随后每个对冲（hedge）一条 INFO，写明它是谁、留着它是为了什么（`hedge <transformer> on <class> found nothing to do; it is kept for: …`），所以对冲的个数能追到它的声明。对冲是声明为“可能空转”的修复；在 NeoForge 的基底上，`9cd04fc1` 上 gate-m1 的零 mod 启动读到 `71 of 107 … 0 hedge(s)`。`RepairDriftCensus`（`run/compat/repair-drift.sh`）把这些声明拿到一个*候选*游戏构建上重放——升级载体时要问的正是这个问题。它和启动时一样先运行 `VanillaMemberTwinInjector`，所以输入的 jar 里需要原版参照旁挂 jar（repair-drift.sh 会传入暂存的那份）；没有它时孪生成员会退让，重放会如实说明（`H hedge(s) stood down`，每个标为 `HEDGED`），而不是打印“全部无误”。

## 7. 合并基底上的 Mixin

这一节的标题和许多说法沿用了合并基底时的叫法：“合并后的方法体”“合并把它挪走了”，以及 `MergedBaseUncalledMethods` 这样的类名。在今天的基底上，它们指的是内核转换链处理之后的 NeoForge 打过补丁的游戏，“合并”指 NeoForge 的补丁（及其重新编译）对原版字节码做的改动；Fabric mod 的原生方法体是原版的。机制本身不变；只在合并了 MinecraftForge 时才成立的说法，会标明是历史。

### 7.1 内核就是 Mixin 服务

`mixin.ForbricMixinService` 通过 `META-INF/services/org.spongepowered.asm.service.IMixinService` 注册（连同 `ForbricMixinServiceBootstrap` 和 `ForbricGlobalPropertyService`）；Mixin 库用的是 Fabric 的分支（`net.fabricmc:sponge-mixin`，版本见 `gradle.properties` 里的 `mixin_version`），MixinExtras 则是内核自带的 `mixinextras-fabric`（放在游戏侧，因为它生成的 `LocalRef` 类必须和游戏共用同一个加载器）。`KernelMixinBootstrap.init` 绑定服务、注册每个配置（对 classpath 上不存在的声明配置资源跳过而非让 Mixin 中止准备；`-Dforbric.skipMissingMixinConfigs=off`）、安装 `KernelMixinErrorHandler`、把织入器装成流水线的最后一级，然后把环境推进到 `INIT` 和 `DEFAULT`。配置的准备（以及插件的构造）发生在 `init` 之后第一个经过转换器的类上，而不是 `init` 本身。

推进阶段之前，每个配置都按 Fabric Loader 的 `MixinConfigDecorator` 的方式打上标记：所属 mod 的 id（`KEY_MOD_ID`，让 Mixin 自己的消息能说出是哪个 mod），以及对 Fabric 拥有的配置，Fabric Loader 会给这个 mod 的 Mixin 兼容级别（`KEY_COMPATIBILITY`，`FabricMixinCompat`）。级别取自该 mod 对 `fabricloader` 的 `depends`/`breaks` 所接受的最低 Fabric Loader 版本，按 Fabric 自己的版本顺序比较（移植自 `SemanticVersionImpl.compareTo`，不用内核做依赖判断的比较器，那个对预发布版本的排序不同），再查 Fabric Loader 0.19.5 的 `FabricMixinVersions` 表（补充了 `0.19.4` → `17004`，这是内核对外报告的版本，这张表的最高级别也正好是内置 Mixin 0.17.4 的最新级别）。它决定初始化器和注入器的应用顺序、局部变量怎么判别、平移后的注入点落在哪里。之前没有这个标记，所有 Fabric mod 都按最新级别运行。在本地语料（997 个不同的 `fabric.mod.json`）上，这份移植和 Fabric Loader 本身对每个 mod 的结果都一致；带 mixin 的 561 个 mod 里有 323 个得到比之前更旧的级别。

不设下限。Fabric 在两种情况下给 0.9.2：mod 能接受的最低 `fabricloader` 版本低于 0.12.0，或者往下不设限（没有 `fabricloader` 依赖、写 `*`、或只有上界）。那 561 个里有 58 个属于这类，大多数是没有声明 `fabricloader` 依赖或没有下界，少数下界低于 0.12.0，例如 WorldEdit 的 `>=0.4.0`。按 mod id 对语料的 jar 清单重新数了一遍（计数口径不同）：带 mixin 的有 620 个，其中 112 个是 0.9.2；这 112 个里，55 个没有依赖，52 个没有下界，5 个下界低于 0.12.0。0.9.2 用的是 Mixin 旧的局部变量查找（`Locals.getLocalsAt092`）。这套查找和 0.10.0 的有一处差别，会碰上内核搬过位置的捕获。两套查找在 label 或行号处读局部变量之前，都会先往前跳过伪指令：0.10.0 的遇到帧就停；0.9.2 的最多走三个节点，走到帧上就把帧读进去。`MixinGuiItemCaptureAdapter` 会把 TAIL 捕获搬到 `INVOKE <结束方法体的那个调用>, AFTER`。如果那个调用直接落进尾部所在的汇合点，AFTER 就是汇合点的 label，0.9.2 的查找会走到汇合点的帧上。没存过这个局部变量的那条路径也会到达汇合点，所以这个帧里没有它：Mixin 判 "LVT ... has incompatible changes"，跳过这个捕获。功能就没了：跳过并打 WARN；如果是 `CAPTURE_FAILEXCEPTION`，则织成一个每次执行到这里都抛 `InjectionError` 的方法。适配器会把自己搬过的捕获从 `CAPTURE_FAILEXCEPTION` 改成 `CAPTURE_FAILSOFT`（和 `MixinLocalsCapture` 对 `CAPTURE_FAILHARD` 的处理一样，受同一个 `forbric.localsFailSoft` 开关控制），所以搬过的捕获即使仍然失败，也只会被跳过，不会抛错。`MixinCaptureLanding` 是一个 Mixin 扩展，在 Mixin 即将把 mixin 应用到某个类时（`preApply`）处理这件事。它只管 Mixin 正在应用到这个类、且级别低于 0.10.0 的 mixin。不包括被配置插件拒掉的 mixin。它从实际应用的 mixin 上读出被搬过的注入点，按 Mixin 的匹配方式找到这个点绑定的调用；如果调用后面的节点是伪指令，就在调用后面紧接着插一个 `NOP`。`NOP` 仍在这个局部变量的作用域内，又不是伪指令，所以查找不用往前走，读到的就是方法体留下的局部变量。任何注入点类型本身都不会选中 `NOP`。同一个调用上的其他 AFTER 现在落在 `NOP` 上而不是 label 上，在代码里是同一个位置。`Shift.BY` 会把每个节点都算进去，插 `NOP` 会让跨过这个调用的 BY 落点挪一位，所以只要有任何一个正在应用的 mixin 在这个方法里用了 BY，这个方法的方法体就保持原样，那里的捕获在 0.9.2 下仍会被跳过，并打 Mixin 的 WARN（0.10.0 下限还在时，这类 mod 会被抬到 0.10.0，捕获是成立的）。真实织入测试套在 0.9.2、0.10.0 和 0.17.0 下全部通过。GUI 物品那个 fixture 在 0.9.2、0.10.0 和 0.17.1 下都能捕获，只有 0.9.2 的织入里有 `NOP`。孪生类 fixture 在 0.9.2 下两份拷贝都能捕获；旁边放一个 `by = 2` 的注入器时，它仍在汇合点 label 之后、每条路径都执行。去掉 BY 检查实测过：插了 `NOP` 它会被挪到 label 之前。`-Dforbric.captureLanding=off` 时，0.9.2 的织入又会跳过这个捕获。在此之前，内核把这类 mod 抬到 0.10.0（`RELOCATION_FLOOR`）。去掉这个下限后，纯 Fabric 服务端 A/B（130 个 mod 各自单跑，再把 159 个 jar 放进一个整包跑 1200 tick）的结果仍和原生 Fabric 一致：两边都通过的 126 个，两边都失败的还是那 4 个，没有只在 Forbric 上失败的。走到 Mixin 的 127 次会话里包括 12 次带有曾被下限抬高的配置，每一次记下的 Mixin 警告和没挂上的注入器都和有下限时完全相同。客户端门禁（gate-m9，其中 13 个配置现在是 0.9.2）的结果和之前一样。本地语料里，得到 0.9.2 的 Fabric mod 没有一个带 TAIL 局部变量捕获，所以这个落点针对的是这种形状，而不是目前见过的某个 mod。在纯 Fabric 服务端整包（126 个 mod、159 个 jar）上，按 Fabric 自己的级别织入、而不是全按最新级别，只改变了 6 个类里字段初始化的顺序（比较的是导出的类，并用同级别的第二次运行作噪声对照），整包运行结果相同。Forge 系的配置保持原样：NeoForge 的 FML 会按声明的 `behaviorVersion` 给自己的配置打标记，低于 0.17.1 直接拒绝加载，所以它能给出的任何级别在内置 Mixin 下都和最新级别表现一样。`-Dforbric.mixinCompat=latest` 让所有 Fabric 配置保持最新级别。

顺序：Fabric 配置按 Fabric Loader 的顺序，NeoForge 配置追加在后面。Mixin 按优先级排序，注册顺序只用来决定同优先级的先后，所以验证最少的那一组会成为最外层，包在已知可靠的栈外面。`MixinWeaverSlot` 让第三方 mod 能按 NeoForge 允许的方式替换织入器（LibJF 包装了 `FMLMixinClassProcessor.transformer`）。

### 7.2 Mixin 读取之前，第三方配置会被怎样处理

`ForbricMixinService` 会改写每个配置的 JSON：

1. **整份配置的拦截** —— `MixinConfigPolicy.isDisabled`：`MergedBaseMixinCompat` 里的内置列表（`-Dforbric.mergedBaseCompat=off` 去掉这份列表；`-Dforbric.enableMixinConfigs` 把某个配置强制加回来），再加上 `-Dforbric.disableMixinConfigs`（逗号分隔，支持末尾的 `*` 通配）。
2. **放宽** —— 名字不以 `forbric` 开头的配置都是第三方配置，一律放宽：`injectors.defaultRequire → 0`、`overwrites.requireAnnotations → false`、`required → false`。单个注入器上的 `require`/`expect` 仍然优先。`-Dforbric.relaxGuestMixins=off` 恢复严格行为；放宽关闭时，`-Dforbric.relaxMixinOverwrites` 会放宽指定的配置；`-Dforbric.mixinDiagnostics` 让注入要求保持严格（这样每一处不匹配都会报出来），同时保留 `required=false`。`required=false` 只在 Mixin 按单个 mixin 屏蔽失败的地方起作用，也就是它自己的应用循环里。MixinExtras 的 late 注入器（`@WrapOperation`、`@WrapWithCondition`、`@ModifyExpressionValue`）在那之后才注入和校验，位置是一个目标类级别的扩展（`LateInjectionApplicatorExtension.postApply`）。上游在这里遇到 `InvalidMixinException` 时会把整个类原样交回：这个类上所有 mod 的 mixin 都没了。会在这里抛出的有两种，玩家的游戏里只会遇到其中一种：late 注入器注入时自己的检查（比如 `@WrapOperation` 的 handler 和它绑到的调用对不上），任何设置下都会发生。另一种是 `mixin.debug.countInjections`（或包含它的 `mixin.debug`）的 `expect` 校验，任何一个注入点都没落上的注入器都会失败；这是调试开关，内核的测试 harness 会打开它，启动器不会。`LateInjectionIsolation` 排在这个扩展正前方，取走这个类的队列，按同样的顺序执行，每一步都套上 Mixin 自己的规则：可选 mixin 的失败放进这个类的 suppressed 列表，像其他失败的可选 mixin 一样上报，队列继续往下走。required 配置的失败、没有指明 mixin 的失败、`Error`（比如 `InjectionError`）和其他异常，抛出的方式和上游一样，但走到它们的方式不总是一样：上游在这个类的第一个失败处就放弃了，队列剩下的部分根本不会执行；这里放过一个失败之后，队列还会继续。所以排在后面、上游根本走不到的 late 注入，如果它的失败上游同样不会容忍——required 配置的失败，或者某个保持严格的 `require`/`allow` 抛出的 `InjectionError`（对被放宽的第三方 mixin，要 `-Dforbric.mixinDiagnostics` 或 `-Dforbric.requireFailSoft=off` 才会保持严格；内核不放宽的配置保留它自己的）——现在会让游戏停下；而上游已经放弃了这个类，只会打一条警告，让这个类原样不织入。放过一个失败之后，如果又有东西抛出队列，Mixin 只上报抛出的那一个，所以之前放过的那些会写进日志，并作为 suppressed 异常挂在抛出的异常上。一条注入也可能只做了一半（不带描述符的 target 同时匹配两个重载：第一个调用被包上了，handler 校验在第二个调用处失败）。这里不做回滚：Mixin 对它放过的可选 mixin 也不回滚任何东西，而且一条注入替换掉的指令，是排在它上面的所有其他注入共用的。包装类注入器也不需要回滚：`@WrapOperation` 和 `@WrapWithCondition` 都是先校验一个调用、再动它，`@WrapOperation` 改写调用时需要的桥接方法也在同一步加进类里。这一点是读 MixinExtras 的代码得出的，不是强制保证的，所以在放过一个失败之前，会先用 ASM 的 `BasicVerifier` 分析这个类的每个方法（检查每个汇合点的栈高度和每个值的基本类型，不是完整的校验）；如果有方法已经分析不通过，就把这个类原样交回，抛出它的第一个失败，结果和上游完全一样。这个分析只在 late 注入失败之后才跑；在一整套客户端整合包的 JVM 定义的 22,250 个类上（其中有 759 个是 Mixin 织入过的）跑了一遍，没有一个分析不通过。这些是 JVM 最终定义的字节，Mixin 的 `ClassWriter` 已经重算过 frame 和 max，不完全等于 `postApply` 那一刻手里的类。`@ModifyExpressionValue` 有一条先插指令、后校验 handler 的路径（在它认为还没被复制过的 `new` 后面插一个 `DUP`）；在 javac 编出来的 `new` 上它什么都不留下，在 javac 编出来的代码上也没有已知的 MixinExtras 0.5.5 注入器会在校验之前改代码。weave 测试覆盖了做到一半的 wrap（保留；被改写的那个调用上的两条注入都按各自的要求生效；类能通过校验）、handler 校验失败的 `@ModifyExpressionValue` 打在条件分支里的 `new` 上（保留，方法里只有 javac 自己的那一个 `DUP`），以及被替身弄得前后不一致的类（原样交回）。隔离读的是 MixinExtras 的私有队列，只接受 MixinExtras 0.5.5 声明的形状（`Map<ITargetClassContext, Map<String, List<Runnable[]>>>`）：安装时检查字段的泛型类型，取走每个条目之前也会检查；形状不对就退下，打一条警告，恢复上游行为。如果某个 guest 自带一份更新的、重定位过的 MixinExtras，并在它的配置插件的 `onLoad` 里启动，它会在隔离安装之后接管：内核那份 applicator 被注销，新的 applicator 有自己的队列，late 注入又会按上游的方式失败。隔离会在 Mixin 的活动扩展列表变化时发现这一点，并打一次警告。在合并基底上实测（带 lambdynamiclights、开 `countInjections`）：spruceui 的 NeoForge `GuiMixin` 包的是 `ClientHooks.extractScreen`，合并后的 `Gui.extractRenderState` 当时已经不调用它了，于是 `Gui` 丢了 fabric-screen-api 的 `GuiExtensions`，`Minecraft.<init>` 在强转处崩溃；balm 的湿度 wrap 也以同样的方式让 `CropBlock` 丢了所有 mixin，因为它在 `CropBlock.getGrowthSpeed` 里包的那次湿度读取，合并基底的两个 `getGrowthSpeed` 重载里都没有。有了隔离，丢的只有这两条 wrap。在 NeoForge 的基底上，`Gui` 经 `ClientHooks.extractScreen` 画屏幕，fabric-screen-api 的屏幕绘制事件在 spruceui 和 JourneyMap 旁边也会触发（§7.4）；balm 的湿度钩子在那里还没有重新测过。不开 `countInjections`（也就是玩家的环境）时，这几组 mod 从来没有走到隔离这一步。`-Dforbric.lateInjectionIsolation=off` 恢复上游行为。作为面向放宽第三方 mixin 的第二道安全网（`-Dforbric.relaxedMixinVerifyRollback=off`），`LateInjectionIsolation` 还会在 `preApply` 对目标 `ClassNode` 做快照（并在 `finally` 中通过 `InsnList.resetLabels()` 重置全部 ASM `LabelNode`，防止下游 `MixinClassWriter(COMPUTE_FRAMES)` 复用被污染的 `Label` 状态）；若 `postApply` 结束时 `suppressedExceptions` 非空且 `BasicVerifier` 在任一方法上失败，则优先剪除无引用的损坏合并 mixin 方法（其余方法通过校验时），否则用 `ClassReader.EXPAND_FRAMES` 将整个 `ClassNode` 干净回滚。
3. **逐个丢弃 mixin** —— 取 `KernelGuestMixinAdapter.unfitMixins`（见下文）、手工列表 `MergedBaseMixinCompat.SUPPRESSED_MIXINS` 和 `-Dforbric.suppressMixins=config:Mixin,…` 三者的并集，再减去 `-Dforbric.keepMixins`。丢弃一个 mixin，也会连带丢弃所有依赖它添加的接口的 mixin。

配置按 Mixin 读它的方式读取（`MixinConfigJson`）：Gson 的宽松解析，所以带注释的配置（Essential 带着它的预处理器写的 `//#if` 行）能得到普通配置能得到的全部适配，而不是一个都没有。mod 声明的配置不管文件叫什么名字都算数。被放宽的子配置所指的 `parent` 配置也一并放宽，因为子配置会继承它没写的注入器选项。外壳 jar 声明的配置，如果它内嵌的 jar 自己就带着，会被静默丢掉。启动之后才注册的配置（在 `preLaunch` 里调用 `Mixins.addConfiguration`，或者运行时加入的 jar）和启动时注册的一样放宽，归声明它的 jar 所属的 mod；配置插件添加的 mixin 在 Mixin 第一次读到它时评判（`-Dforbric.lateMixinJudgment=off` 关闭），这样下面的适配器会像对列出的 mixin 一样替它规划。

`GuestMixinPluginGuard` 包住第三方配置插件的方法。内核此前带的是 Mixin 0.17.3（`IMixinConfigPlugin` 方法为抽象，按 0.17.4 编译的插件可能抛 `AbstractMethodError`）；现已随 Fabric Loader 0.19.5 升级到 Mixin 0.17.4 与 MixinExtras 0.5.5，所有 `IMixinConfigPlugin` 方法均已有默认实现，守卫作为前向兼容保护保留（遇到抽象方法时优先补继承实现或默认实现；`-Dforbric.mixinPluginDefaults=off`）。

### 7.3 `MixinFit` —— 看能否解析，不看出处

`KernelGuestMixinAdapter` 让 `MixinFit.evaluate` 解析第三方 mixin 点名的每个锚点——每个 `@Shadow`、每个注入器的目标方法、每个 `@At(target=…)`——解析对象是合并后目标类经过**转换链之后**的字节：

| 判定 | 含义 | 默认动作 |
| --- | --- | --- |
| `FIT` | 所有锚点都能解析 | 应用 |
| `PARTIAL` | 部分能解析 | **应用**（只有在 `-Dforbric.mixinFit=strict` 下才丢弃）；总会报告 |
| `UNFIT` | 一个都解析不了 | 丢弃 |
| `HAZARD` | 能顺利应用，但 @Shadow 了一个被合并弄成孤立的字段 | 丢弃 |

细化规则：纯 accessor/invoker mixin 永远保留；由另一个 mod 的 mixin 满足的锚点（`ForeignMixinTargets`、`MixinAddedMembers`）算作已解析；`@Group` 注入器按组整体判定；如果一个注入器只绑定在游戏里没有任何地方调用的基底方法上，它就**不算**已解析（活性检查，`MergedBaseUncalledMethods`，`-Dforbric.mixinFit.liveness=off`），除非某个已安装的 mod 调用了这个方法。“没人调用”是在基底、载体和内核上求的不动点，规则和写出 `uncalled-methods.txt` 的普查是同一套：来自本身没人调用的方法、或来自内核屏蔽掉的代码的调用不算调用；私有方法只认点名它自己那个类的调用或句柄，静态方法只认点名它的类、或点名一个没有重新声明它的子类的静态调用，重写方法对自身的 `super` 调用不算调用；一行要成立，还需要 mod 自己的游戏从一个在那里会运行的位置调用这个方法。启动时对已安装 mod 的扫描（`scanGuests`）按同样的规则读它们的调用，`@Invoker` 只算作对它目标类里同名同描述符的那个方法的调用，每一行还会在实际字节上再核对一次。内核把织进去的钩子中继到载体自己位置去运行的方法（`UncalledValueRelay`，§7.4），对它的普查行所列的生态算作在运行。最终只绑在这种方法上的注入器，会被最终类检查报告为从不运行（`CONFIRMED`，非必需：标记该 mod 的条目，不阻止启动）。Create 挂在没人调用的静态方法 `RedStoneWireBlock.shouldConnectTo` 上的钩子（现已由 `UncalledDecisionEntries` 挪到载体的判断上，§7.4）以前被当成在运行；在合并基底上，Physics Mod 挂在当时没人调用的私有 `removeBlock` 重载上的坍塌钩子也一样。只按名字写的 `@Inject` 选择器，如果它绑到的方法（Mixin 取目标类里第一个同名方法）不是 handler 写给的那个（该方法的全部参数再加上与返回类型对应的 callback，或者只有 callback），Mixin 会报 "Invalid descriptor" 拒绝，这种也**不算**已解析（`-Dforbric.mixinFit.handlerFit=off`）：合并基底可能在原版方法的位置上放了载体的重载，不管 mod 属于哪个生态。`MixinOverloadPin` 会钉住的选择器（见 7.4）按它落到的那个重载来判，所以钉住和这条规则不会同时作用在一个注入器上；`@Surrogate` 只按 Mixin 查找它的方式算数——handler 的名字、与绑到方法的 callback 描述符完全一致、注解是可见的。如果这个名字恰好只绑到一个方法、handler 也不抓局部变量，并且它的某个 `@At` 在那个方法里一定能找到注入点（`HEAD`；方法里有返回时的 `RETURN`/`TAIL`；成员确实在方法里、并且数量超过 `ordinal` 的 `INVOKE`、`INVOKE_ASSIGN`、`FIELD`、`NEW`；带 slice 的一律不算），这个缺失就是一次*拒绝*（`MixinFit.Rejection`）：Mixin 在找到的每个注入点上检查 handler，在第一个点上直接抛异常，不看 `require`，异常让这个 mixin 对该类的应用整体失败——排在它后面的注入器全部跟着丢，配置仍是 required 的话整个游戏也停。如果不能确定有注入点，Mixin 可能一个点也找不到，什么也不注入、也不抛异常，所以这种绑定仍按普通缺失处理，日志那一行会写明原因（`-Dforbric.mixinFit.rejectionPoint=off` 恢复旧做法，把这种绑定都当成拒绝）。所以带着拒绝的 mixin——不管是 `PARTIAL`、因为在另一个 mod 的类上有缺失而保留的，还是 `UNFIT` 但因为另一个 mod 的 mixin 也改这个类而保留的——都不会原样保留：如果 mixin 里没有别的代码调用它、它不在 `@Group` 里、也没有哪个目标按原写法绑上它，就在 Mixin 读到 mixin 之前把这一个注入器剪掉（`GuestInjectorPruner`，见 7.4，对 Mixin 实际收到的节点、带着目标类的代码再按同一条规则问一次），mixin 的其余部分照常应用，剪掉的注入器记一条 `CONFIRMED` 发现，作者自己给它定的次数（`require`，没有就看 `defaultRequire`）至少为一时算 required；剪不了就像 `UNFIT` 一样整个丢掉。被内核修复整个顶替的 mixin（`SupersededMixins`）总是整个丢掉，那一行不向玩家发问，看到修复生效后自动消解。按名字保留的 mixin（`MergedBaseMixinCompat.KEPT_MIXINS`、`-Dforbric.keepMixins`）不经判定，原样交给 Mixin。`-Dforbric.guestInjectorPruner.refused=off` 让这种 mixin 照旧交给 Mixin，`PARTIAL` 汇总里也会单独计数。`PARTIAL` 和 `UNFIT` 的 mixin 都会先交给 `MixinRetarget` 问一次，改写后缺的锚点更少、是适配器会保留的 mixin、而且没有多出拒绝，就采用这份计划——`UNFIT` 的改写不能留下任何拒绝（`MixinRetarget.adopt`）。内核按名字压掉的 mixin 根本不判定，既没有判定日志，也不计入 `PARTIAL` 数。`PARTIAL` 的判定会在 mixin 交给 Mixin 时、所有适配器之后再读一遍（`KernelGuestMixinAdapter.judgeAsHanded`）：适配器挪到会运行的方法体上的锚点，从报告里撤回并写明落在哪里，因此变成合适的 mixin 直接消解。`MixinFitReport` 离线执行同样的判定：`MixinFitReport <base.jar> <mods-dir> [--verbose]`。

只有 mod 自己的平台本来有这个成员，缺失才算基底造成的：Fabric mod 的平台是原版 26.2，NeoForge mod 的平台是 NeoForge 打过补丁的 26.2（取声明这个配置的 mod 的生态，`MixinConfigOwners.ecosystemOf`；没有唯一一个 mod 认领的配置一律不问）。基底*就是* NeoForge 的游戏，所以 NeoForge mod 的平台缺的正是基底缺的；这个问题对 Fabric mod 才要紧，它们的原版声明了一些被 NeoForge 补丁删掉或改了类型的方法。如果一个注入器的 `method` 选择器全是普通名字，点名的方法这个平台也全都没有，并且没有任何东西要求它必须注入成功——没有 ≥ 1 的 `require`、配置原本的 `injectors.defaultRequire` 为 0、不在 `@Group` 里、没开 `mixin.debug.countInjections`——那么原生 Mixin 会一声不吭地跳过这个注入器，mixin 的其余部分照常应用（sponge-mixin 0.17.x 和上游 Mixin 0.8.7 都一样：`TargetSelectors.validate` 只在要求次数大于 0 时才抛错；配置的 `required` 只决定这种错误是否致命）。“普通名字”指一个方法名，可以带描述符，可以带目标类自己作为所有者；`@` 开头的动态选择器（MixinSquared 的 `@MixinSquared:Handler` 会解析到另一个 mixin 的处理方法）、`+` 或 `{n,}` 量词（其最小次数不管 `require` 是多少都会抛错）、带点号的所有者、正则和格式不对的描述符一律不回答。`NativeAbsentTargets` 把这样的注入器既不算已解析也不算缺失，只打一行 info 日志，于是 mixin 按其余锚点判定；其余都不缺时整个交给 Mixin —— 不产生发现，不触发策略停止。Not Enough Crashes 对 `BlockEntity.populateCrashReport` 的 `@Inject`（26.2 里叫 `fillCrashReportCategory`）就是这个情况。“平台也没有”由基底的原始字节加上随包分发的差异表 `native-only-methods.txt` 回答：每个平台各有一份，列出它的游戏在原版包里声明、而基底没有声明的方法（原版 636 个；NeoForge 没有，因为基底就是它的游戏），以及只有基底才有、位于原版包里的类（12 个）。这张表是从 NeoForge 自己的基底导出的（第 4 阶段 C4；合并基底的表还有 MinecraftForge 和 NeoForge 的行）。原始类里仍然声明着的方法、`net/minecraft/`/`com/mojang/` 之外的类、别的 mod 的类，一律不会被判成“平台也没有”。这些行只对推导它们的那个基底成立，所以表里还记录了那个基底的成员摘要（原版包里每个类及其方法的名字和描述符，不含方法体）；由摘要不同的 jar 提供的类不回答，并打一条警告说明。`com/mojang/` 下 Minecraft 自己的库（brigadier、DataFixerUpper、authlib 等八个）按它们自己的字节回答：内核把它们放在基底旁边加载，两个平台加载的都是同样的 jar（原版 26.2 的版本 JSON 列出它们，NeoForge 26.2.0.93 的启动器配置继承这份清单，且不额外加任何 `com.mojang` 库），所以表里也记录了这些 jar 各自的成员摘要（`library` 行），恰好由其中之一提供的类按基底的类那样回答；别的版本的库 jar 不回答。这些行对每个平台只描述一个游戏——原版 26.2 和 NeoForge 26.2.0.93 打过补丁的 26.2——表里的 `platform` 行记着这些版本。如果一个 mod 必需的 `minecraft` 范围，或对应平台的 `neoforge` 范围，不包含这个版本，它就不是为这个游戏做的（它自己的加载器在这里会拒绝它，而它面向的更新的游戏可能就有那个方法），所以不回答，并打一行 info 说明是哪条要求；范围读不懂的、内核没有发布其清单（`ModPresence`）的 mod 也不回答。这些情况下缺失都照旧算基底造成的。`-Dforbric.mixinFit.nativeAbsent=off` 让这种注入器重新算作缺失。

更早的规则是看出处，而那是错的：基底就是 NeoForge 打过补丁的 Minecraft，所以“Forge 系的类”说的是这个 jar 的大部分。

### 7.4 适配器 —— 把注入器挪到代码的新位置

当基底把第三方注入器要找的东西挪了位置，内核会把注入器跟着挪过去，而不是丢弃它。每个适配器的适用面都很窄，靠表格或证明驱动：

`MixinRetarget` 和 `MixinStubRebind`（委派存根 → 实际承载方法体的重载；先算出一个参数再转调的存根——`Player.doSweepAttack` 的判定框、`EntityFluidInteraction.update` 的谓词、`Entity.restituteMovementAfterCollisions` 的方块位置——只在承载方法体的重载的其他调用方全都是原版里调用存根签名的方法时才挪，所以 NeoForge 注册表快照直接调用的 `MappedRegistry.register(int, …)` 不会挂上 fabric-registry-sync 的新增条目回调）、`MixinOverloadPin`（只按名字写的 `@Inject`，Mixin 会绑到排在前面的载体重载上时，钉到 handler 唯一对得上的那个重载——只在第一个重载接不住 handler 时才动；钉不了就说明原因）、`MixinAnonymousRetarget` + `MergedBaseAnonymousDrift`（重新编号的 `Outer$N`）、`MixinAtWidenedCall` 和 `MixinWrapOperationShim`（载体加宽过或重排过的调用；`@Redirect` 只跟着复核过的 `REDIRECTABLE` 行里的加宽静态调用走，经一个丢掉追加参数的包装——creativecore 的 `RegistryFriendlyByteBuf.decorator`，此后它建的缓冲区带的是 `ConnectionType.OTHER`，NeoForge 那些看连接类型的 codec 在这些缓冲区上走原版线格式）、`MixinRelocatedCall`、`MixinSubtypeOwnerRetarget`（同一个调用换了 owner：子类型，或载体加宽过的字段的类型——`RangedBowAttackGoal.mob` 让 `Monster.lookAt` 变成了 `Mob.lookAt`；注入点拿到经由该字段那次调用的 ordinal，handler 外面加一道守卫，只在字段装的是原版类型时运行）、`MixinShearsRelay`、`MixinHandlerShim`、`MixinAtShape`（不同 Mixin 分支之间 `at=[…]` 与 `at=…` 的差异）、`MixinLocalsCapture`（`CAPTURE_FAILHARD → CAPTURE_FAILSOFT`）、`InsertedLambdaArgumentShim`、`MergedBaseCalleeSwaps`（其中的 `REPLACED` 行：载体在唯一调用点整个替换掉的原版私有方法，由 `MixinRetarget` 的 R7 跟随——`StructureTemplate.placeEntities` → NeoForge 的 `addEntitiesToWorld`，挪过去的 HEAD handler 从 settings 上读回原版的参数；这类选择器由上面那条 handler 匹配规则发现，这些行只负责挪）、`MergedBaseAbsorbedCalls`、`CarrierHelpers`（表 `carrier-helpers.txt`）、`CarrierRenames`（表 `carrier-renames.txt`：载体把原版方法体整个或分段搬进了它新加的、描述符相同的方法，每一行是随方法体一起搬过去的一个调用或字段访问，以及它在 mod 自己那套游戏的这个方法（参考方法）里出现了几次——Fabric mod 的参考方法是原版的，NeoForge mod 的是载体打过补丁的那个；次数不同时按生态分成几行。`MixinRetarget` 的 R3 只在 mod 自己那套游戏里方法体还在原处、注入器的每个锚点都是这些搬过去的调用之一而且绑定的次数不超过参考方法里的次数（写了 `ordinal` 的锚点要求次数完全一致）、并且合并后的类仍然调用这个改名方法时，才把选择器挪过去——唯一的例外是表里标成 `UNCALLED` 的那一行，挪过去只是为了让注入器绑上。这一行是 NeoForge 的 `ItemStack.addDetailsToTooltipComponents`：原版的 tooltip 方法体，NeoForge 把它留成私有方法、从来不调用（NeoForge 用自己的 appender 画 tooltip）；普查会排除所有不是私有的、或者同一 nest 里有任何代码调用它的改名方法。挪到这里的注入器永远不会运行，而且会如实报告：MixinFit 判它“永远不运行”，最终类检查把它记为一个永远不运行的注入器（CONFIRMED，但不是 required），只会在这个 mod 的那一行做标记，不会阻止启动。malilib 的最后一个 tooltip 钩子（`onGetTooltipComponentsLast`，required）会落到这里；trinkets 作为 Fabric mod 加载时（它是通用 jar，默认按 NeoForge 加载），它的属性行钩子也会落到这里；如果不挪，malilib 的钩子哪里都绑不上，成为一条 CONFIRMED 的 required 损失，严格策略下所有带 malilib（Litematica、MiniHUD、Tweakeroo）的客户端都会被拦下，默认策略下会弹出询问。让这类钩子在 NeoForge 真正生成 tooltip 行的地方运行，目前还没有做。改名方法包含参考方法的全部调用和字段访问、并且每个出现的次数都相同的行是 `RENAME`，否则是 `PIECE`（NeoForge 的 `addDetailsToTooltipTail`、`startSleepInBed` 的 lambda、四个 HUD 层）；挪进片段的只能是只依赖那个调用本身的 handler：不能共享变量、不能捕获局部变量、不能用 slice，要拿方法参数的 handler 只在方法把自己的参数原样交给这个片段、并且之前没有改写过这些参数时才挪。能取消方法的 handler（可取消的 `@Inject`、带 `@Cancellable` 的回调）只在合并后的方法会把片段返回的 `Either` left 原样返回时才挪进片段——表里标成 `LEFT` 的行，并且运行时再按实际字节码核对一遍：NeoForge 的 `startSleepInBed` 把 lambda 的结果交给 `EventHooks.canPlayerStartSleeping`，结果带问题就直接返回——而且这个 handler 所有可能的取消值都必须是 `Either.left(..)`，分析时会跟进它自己 mixin 里的 lambda 和私有辅助方法。apoli-legacy 的鸟类禁睡和 Fabric API 的睡觉朝向否决（`MODIFY_SLEEPING_DIRECTION`）都是这样在 lambda 里取消的，所以 NeoForge 的 `CanPlayerSleepEvent` 会像看到原版的问题一样看到它们的问题，`startSleepInBed` 也会把它返回；apoli 取消时用的是 `Either.left(null)`，NeoForge 的这个钩子读不了它，会在 `startSleepInBed` 里面直接抛异常。走原版 `BedBlock` 这条路径时两边都会失败（apoli 自己的游戏里是 `BedBlock` 对这个 null 调 `message()` 时抛异常），但在 Forbric 上，会判断 null 的其他调用方（别的 mod 的睡袋、自定义床）也会失败；这和加入这张表之前一样。在完整的 `RENAME` 上，共享变量的 handler 只在它所在 mixin 里同一方法上共享同一个变量的 handler 全部一起挪时才挪。只看字节码的时候，R3 曾把注入器挪进形状相同但毫不相干的方法（text_styles 的颜色钩子挪到了阴影颜色上，ViaFabricPlus 的物品使用和快捷栏按键钩子挪进了别的原版方法，goldenpotions 的标签页图标挪进了另一个标签页的 lambda），也挪进过那个没人调用的 tooltip 改名方法体，而且都被判为完全匹配。前四个现在 R3 不再挪：ViaFabricPlus 5.0.2 的那两个是 NeoForge 在原处换掉的调用上的重定向，改由 `ReplacedCallRedirects` 挪（见下）。`-Dforbric.mixinRetarget.renameCensus=off` 恢复只看字节码的做法，`-Dforbric.mixinRetarget.renameCensus.leftExit=off` 让所有能取消的 handler 都不进片段，`-Dforbric.mixinRetarget.renameCensus.uncalled=off` 让所有注入器都不进 `UNCALLED` 的方法体），`FabricClientMixinAnchors`（对载体加宽过的调用的空重定向，按源头契约找出来），以及 `MixinOperationSeamTransport`：Fabric mod 挂在某个调用前后的回调，如果 mod 自己那套游戏在宿主方法里直接做这个调用，而基底的宿主改经一个继承来的网关去做（`Gui.extractRenderState` 的屏幕绘制，NeoForge 的 `Gui` 经 `ClientHooks.extractScreen` 去画），回调方法体原样保留，在网关里面那一次调用前后运行。另一个 mod 的 mixin 往网关里加了东西、但没改变它计算的内容时（spruceui 的 NeoForge mixin 和 JourneyMap 都包了 `ClientHooks.extractScreen`），这个网关仍算载体的（`-Dforbric.operationSeams.additions=off` 则像以前一样拒绝任何改过的方法体）。`NativeCallInlining` 本可以改为内联这个网关时，它对照的是所有已注册配置的 mixin，而不只是到当时为止规划过的那些，所以后面一个配置对被内联调用的包装也能被看到（`-Dforbric.nativeCallInlining.registeredMixins=off`）：装了 spruceui 时调用保留，由接缝提供 fabric-screen-api 的屏幕绘制事件。回调用 MixinExtras `@Local` 取的值，只有在 mod 自己那套游戏里能证明时才一起带过去：要么是宿主方法自己没被改写过的参数，要么正是这次调用的操作数所读的那个槽位，并且载体把这个操作数从网关原样传到调用；回调拿到的就是合并后的宿主交给网关的那个值。LiquidBounce 的整个浏览器菜单就画在这里，画布用 `@Local` 取；`-Dforbric.operationSeams.locals=off` 让这类回调留在原处。还有 `ReplacedCallRedirects`：载体在原处把一个原版调用换成了自己的调用，而 mod 对原版调用的 `@Redirect` 只是在转发原版调用外面加一个条件时，这个重定向挪到载体的调用上、改为转发载体的调用。只沿着表里的行挪，每行写明两者在哪里互相对应、哪些操作数是同一个值以及理由（ViaFabricPlus 的快捷栏按键：`KeyMapping.matches` → `isActiveAndMatches`；物品持续使用：`ItemStack.isSameItem` → `CommonHooks.canContinueUsing`，handler 自己的逻辑仍按原版的参数顺序看两个物品堆；铲子压路：`FLATTENABLES.get` → 方块状态的 `SHOVEL_FLATTEN` 修改）；只对自己那套游戏里做的是原版调用的生态生效；`-Dforbric.replacedCallRedirects=off` 关闭。还有 `MixinTwinRebind`：基底保留了某个原版方法、但游戏里没有任何代码调用它，而载体在它的位置加了一个重载时，按原版签名写的注入器挪到这个重载上。只沿着 `carrier-twins.txt` 的行挪（`CarrierTwinCensusTest` 推导：原版方法对这个 mod 的生态来说没人调用、也不是载体存根；那个重载包含原版的每一个参数，按局部变量名和类型一一对应；该生态自己那套游戏里调用原版方法的每个方法，在合并基底里都改为调用这个重载）。handler 捕获的原版参数在重载里位置不同时会被包一层：外层接重载的参数，再按原版的参数交给原 handler。只在原版方法仍然没人调用（没有已安装的 mod 引用它）时挪；只挪捕获全部原版参数或不捕获参数的 `@Inject`，以及能确定自身参数约定的 `@At` 类注入器（`@ModifyVariable` 不挪）——或者用旧方式捕获局部变量（`locals = CAPTURE_*`）、注入点是两个方法都恰好调用一次的某个 `INVOKE` 的 `@Inject`，前提是捕获的每个局部变量在重载里那个位置都有同名同类型的对应项（挪过去的 handler 以 MixinExtras `@Local` 读取它们；NeoForge 的表里没有哪一行捕获参数之外的局部变量，`TwinCapturedLocalsWeaveTest` 用一个合成的行钉住这条规则）；每个 `INVOKE`/`FIELD` 注入点在两个方法体里出现的次数必须相同。外层 handler 占据被挪 handler 在 mixin 声明顺序里的位置，所以同一注入点上的 handler 按原生顺序运行。NeoForge 给 `ModelBlockRenderer.shouldRenderFace` 加了方块自己的位置参数，并且排在原版那个前面，所以 LiquidBounce 的 X-Ray 面剔除钩子（按名字选择、接原版的四个参数）以前会绑到 NeoForge 的重载上、在那里被拒绝，连带整个方块渲染 mixin 一起失效；`-Dforbric.mixinTwinRebind=off` 关闭。还有 `ThinnedCallOrdinals`：载体把一个原版调用换掉了几处、保留了其余几处，使这个调用出现的次数比原版少时，按原版方法体数出来的 `@At(INVOKE)` ordinal 会改成合并后方法体里对应同一个调用的那一处。只沿着复核过的行改：每行写明原版的每一处对应保留下来的哪一处（或者已经没有），以及每个保留下来的调用后面紧跟的是哪个调用（在两个 jar 上核对过，运行时还会对实际的方法再核对一次）。ViaFabricPlus 的 1.12.2 放置钩子位于 `MultiPlayerGameMode.performUseItemOn` 第三个 `ItemStack.isEmpty()` 之前；NeoForge 把原版对两只手物品的 `isEmpty` 判断换成了 `doesSneakBypassUse`，所以它的方法体只剩下第三个。只对按原版次数编译的生态生效；`-Dforbric.thinnedCallOrdinals=off` 关闭。`GuestInjectorPruner`（COREMOD）在内核接管了某些注入器功能的地方，从第三方 mixin 类里剪掉这些单独的注入器；另外在字节码提供器的适配器全部跑完之后，剪掉判定认定 Mixin 会直接拒绝的注入器（见 7.3）——每个都要在 Mixin 即将拿到的节点上按同一条规则再确认一次，已经被某个适配器挪到合适位置的注入器会留下。有几个适配器会读取 `src/main/resources/net/forbric/kernel/mixin/` 下随包分发的表（`carrier-helpers.txt`、`carrier-renames.txt`、`carrier-stubs.txt`、`carrier-twins.txt`、`lambda-permutations.txt`、`uncalled-methods.txt`、`native-only-methods.txt`）；`CarrierHelperCensusTest`、`CarrierRenameCensusTest`、`CarrierTwinCensusTest`、`UncalledMethodCensusTest` 和 `NativeOnlyMethodsCensusTest` 根据暂存的 jar（`native-only-methods.txt` 读的是基底和原版自己的 jar）重新推导 `carrier-helpers.txt`、`carrier-renames.txt`、`carrier-twins.txt`、`uncalled-methods.txt` 和 `native-only-methods.txt`，并把它们锁定；从第 4 阶段 C4 起它们由 NeoForge 自己的基底导出，没有任何 MinecraftForge 行。把 handler 方法体改名挪到一边、原名换成包装的那几处（`MixinRetarget` 的守卫和 R7、`MixinAtWidenedCall` 的 redirect、`MixinSubtypeOwnerRetarget` 的守卫），改名时会带上 mixin 类的标记，免得同一目标上两个 mixin 的同名 handler 被合并成一个方法体。`MixinFitLivenessCensusStagedTest` 另有一份普查：Fabric mixin 点名的锚点里，在原版 26.2 上能解析、按内核的判定在基底上解析不了的那些。只有 fabric-api 的行有断言（多出一行构建就失败）；`FORBRIC_ANCHOR_PACKS` 指定的其他语料只出报告（`build/reports/vanilla-anchor-census.txt`）——第三方 mod 的行不会让任何东西失败，得有人去读报告。

#### 7.4.1 原生等价 —— 用通用机制取代特判

把注入器挪到基底放代码的地方，还不等于 mod 原生得到的东西。注入器必须落在它在 mod 自己的游戏里落的那条指令上，只在它在那里运行的那些执行里运行，看到它在那里看到的值。下面这些机制做的就是这件事。它们取代了按功能面划分的 Fabric 适配器（`FabricBlockBreakMixinAdapter`、`FabricEntityMixinAnchors`、`FabricEnchantmentMixinAdapter`、`FabricMiningMixinAdapter`、`FabricSoundMixinAdapter`、`FabricServerLanguageMixinAdapter`、`FabricSectionCompilerMixinAdapter`、`FabricFluidFlowMixinAdapter`）、流体交互和呼吸适配器、声音契约改写和全清否决改写，以及所有认某个 mod 的 mixin、handler 或 `@Local` 名字、某个 mod 的字节码模板、或按 SHA-256 认某个库的方法体的适配器。它们都不由名字触发：每一个都比较两个方法体——Mixin 将要拿到的基底方法，和*原生方法体*，即该方法在平台自己那份字节里的样子，平台是 mod 自己所属生态的那个（`MixinConfigOwners`）。Fabric mod 的原生方法体是原版的，从原版参照旁挂 jar 读取（§2.3；合并基底曾把这些目录放在自己里面）；NeoForge mod 自己的游戏就是基底。

- **读两个方法体。** `CodeAlignment` 把每条原生指令映射到合并后方法体里“同一个程序的同一步”的那条指令（被载体删掉或改写的映射为空）；`ReturnAlignment` 说明合并后的哪个 return 对应原生的哪个 return；`HandlerFlow` 按数据流读 handler 计算了什么，所以一份契约对 handler 不管怎么编译都成立，对多做了任何事的 handler 都不成立（按指令条数匹配的模板已经去掉）；`OperandStack`；`MergedSourceRenames` 按 Mixin 给 lambda 和辅助方法起的名字比较被搬运的方法体。
- **注入点落在哪里。** `NativeOccurrences`/`NativeOccurrencePoint` 在原生方法体上数调用、字段、存储或表达式注入点，只选合并后方法体里对应原生那几次的出现，不管载体的代码添加、删掉或重排了多少次（`AddedCallOccurrences` 用同样的方式给没写序号的注入点编号）；`NativeSliceOccurrences` 在载体把某个调用挪出 slice 时，按它的操作数和条件把切片注入点选中的调用重新找出来；`MixinReturnOrdinals` 按“是第几种出口”而不是按位置数 `RETURN` 的 ordinal；`MixinShiftedPoints` 让 `shift = BY` 落在它原生会落的那条指令上；`JoinedReturnExits` / `MixinKeyActionAdapter` 处理载体把几个出口并成最终 return 前一次钩子调用的情况（也能跨过 `VanillaEarlyReturns` 在尾部前面放的 return 块找到汇合点；原版在 `handleGlobalKeyPress` 回答 true 后就返回的全局键——F2、F11——被载体送进自己的钩子时，最终 return 上的钩子不会在它上面运行）。载体换掉了操作数的某个原生出现，按它的值被哪个对齐的消费者使用，和合并后的对应出现配对（Mod Menu 的常量钩子像原生一样包住三个按钮，不再把 NeoForge 的 mods 按钮当成第四个）。
- **代码去了哪里。** `MixinStubRebind`（现在也处理 slice、连同同伴一起挪的共享状态重定向、连同它读取的 HEAD 回调一起挪的 HEAD 参数修改器、用槽位原生持有的值来固定槽位的 `@ModifyVariable`，以及改名并拓宽的转发存根 `-Dforbric.mixinStubRebind.renamed=off`，如 `carrier-stubs.txt` 中的 `Explosion.finalizeExplosion(boolean)`；按 mod 被织入时的 Mixin 级别判断）、`MixinTwinRebind`（见上文）、`MixinRenamedBodyEdges`（挂在被载体改了名的方法体边缘的注入器，也会挂到只转发给它的每个方法上，并在 `-Dforbric.renamedBodyEdges.pieceReturns=off` 控制下将多返回 `RETURN` `@Inject` 路由到 `PIECE` 方法体）、`MixinSplitBodyEdges` + `SplitBodyRuns`（被载体拆成几块的方法，它的开头和结尾分别是第一块的开头和最后一块的结尾，开头处的取消会跳过后面几块）、`NativeCallInlining`（mod 的注入器点名的调用被载体挪进了一个辅助方法时，把这个辅助方法内联回去）、`MixinFieldInitialiserPlacement`（mixin 的字段初始化放回 `super()` 之后）、`MixinExpressionThunks`（内核把某个方法引用改道经过一个 thunk 后，MixinExtras 表达式仍能找到它）。被挪走的 handler 保留它在 mixin 声明顺序里的位置。
- **载体换掉的判断。** `CarrierDecisions`（原版某个判断上的注入器，挪到载体在原处做的判断上，答案的极性双向映射）、`CarrierGuardedPoints`（被载体放到它自己某个分支后面的 `@Inject` 挪回分支前面）、`CarrierDefaultChains`（对载体现在通过继承实现进行的原版调用的 `@Redirect`、`@WrapOperation(INVOKE)` 与 `@ModifyExpressionValue(INVOKE)`——`-Dforbric.carrierDefaultChains.wrap=off` 支持最多 4 层默认链，`-Dforbric.carrierDefaultChains.viaStub=off` 支持穿越转发存根）、`CarrierHelperResults`（原版某个调用上的 `@Inject`，而载体现在在一个辅助方法里做这个调用：在辅助方法的答案被证明能说明“调用是否发生”时，按这个答案运行；在被载体整体改名的方法体里，改名方法体规则优先）、`CarrierReturnedCalls`（对某个调用的包装，而这个调用的答案就是方法的答案）、`CarrierMethodReferences`（原生 lambda 里的重定向，而载体把这个 lambda 换成了一个方法引用；方法引用折进来的值按链自己的规则读，不挪时会说明原因——装了 Origins Legacy 时 fabric-item-api 的附魔检查）、`UncalledDecisionEntries`（合并后的游戏已不再调用的静态判断方法 `HEAD` 上的注入器，在原生游戏问这个方法的每个地方包住载体自己的判断，交给它原生的参数，它的取消就是那里的答案——Create 在 `RedStoneWireBlock.shouldConnectTo` 上的红石连接，NeoForge 在那里改问邻居的 `canRedstoneConnectTo`；两个 mixin 挂在同一个这种判断上的钩子会变成两层包装，所以运行顺序和原生相反，第一个取消时第二个也照样运行）、`ReplacedDecisionValues`（对原版某个判断的 `@ModifyExpressionValue`）、`NativeEntryRelay`（再次调用原生的判断方法，让挂在它入口上的注入器运行）、`NativeDecisionIsland` + `NativeDecisionRelay`（把原生方法的那些判断放回替换了它们的载体钩子前面，并把答案交给载体的代码）、`CallWitness`（被挪走的调用之后重放的 handler，只在这个调用确实发生过时才运行）。
- **值与局部变量。** `NativeValueStores`（载体先往同一个局部变量里存了别的值时，`STORE` 修改器落在原生值的那次存储上）、`NativeConsumerStores`（为局部变量唯一一次原生存储写的修改器，挪到紧接着那次存储的原生读取上）、`NativeDeadValueConsumers` + `NativeValueRelay`（合并后的方法把某个值算出来却没人用时，把第三方改过的值交给载体自己的消费者）、`NativeLocalPins`（按类型取的 `@Local` 指向 mod 自己的加载器会交给它的那个局部变量）、`NativeLocalMaterialization`、`MixinCapturedLocals`（`locals = CAPTURE_*` 的捕获变成读原生局部变量的 `@Local`，并支持穿越转发存根）、`MixinCameraRollAdapter` 的参数列表（参数列表钩子从它的 slice 原生选中的调用，挪到合并后起同样作用的加宽调用上），以及 `MixinDelegationEquivalence`（只用于报告：证明一个找不到调用可挂的参数修改器并没有丢失什么）。
- **没人调用、而载体在别处算它的值的方法。** `UncalledValueRelay` 在 Mixin 之后运行，不改 mixin：普查列为没人调用的原版方法里织进了第三方钩子，而这个方法的值由载体在自己的某个位置算出来时，把织好的方法体复制成同一个类里的中继方法，替换其中三个调用——原始抽样什么也不返回（载体已经抽过了），加工返回载体的值，效果只记下数量而不真正执行——再由载体的那个位置运行它。每个钩子都留在 Mixin 放的位置，按原来的顺序运行。目前只有一份合约：`Block.tryDropExperience`，它的值就是 NeoForge `BlockDropsEvent` 的经验。中继只为“自己的游戏会调用这个方法”的生态的钩子制作（NeoForge 的钩子挂在那里，原生上也是死的，不会因此开始运行）；只在抽样的值直接交给加工时制作；钩子拿到方法的 provider 参数时，交给它的是原生调用方传的那个值（方块的字段、静态字段，或对常量的静态调用，从调用方的原生方法体读出来）。其他情况保持织好的样子，打一条 WARN，最终类检查照样报告。
- **规则把方法体放到旁边时用的名字。** 规则把 mod 的 handler 方法体留作普通方法、外面再包一层时，名字由 handler 名、规则和 mixin 共同决定（`MixinHandlerShim.asideName`；所有规则跑完后，`markAsides` 给每个 `$forbricOriginal` 方法体加上它所属 mixin 的标记）。Mixin 按名字把普通方法合并进目标类：以前两个 mixin 的 handler 同名时会共用一个方法体，第二层包装运行的是第一个 mixin 的方法体（"Method overwrite conflict"；一个可取消、一个不可取消时，游戏方法直接抛异常）。

每个机制都有一个 `-Dforbric.<name>=off` 开关（§17），也都有一个织入测试：让一个名字毫不相干的合成 mod 经过真正的 Mixin 和 MixinExtras，开关打开和关闭各跑一次（`src/test/java/net/forbric/kernel/mixin/weave/`，共 166 个文件）。只有同一个 mod 还通过了 §16.1 的改名实验和原生对比，一个机制才算做完。

### 7.5 归因

`MixinConfigOwners` 在注册前把每个配置映射到它所属的 mod，这样 Mixin 自己报出的失败就会点名那个 mod（`-Dforbric.mixinModIdDecoration` 还会把 mod id 写进生成的 handler 名）。`KernelMixinErrorHandler` 把准备/应用阶段的失败记到该 mod 的那一行上，但不改变 Mixin 的决定。`FinalMixinApplications` 在所有阶段结束后观察每个已定义的类——某个 handler 零引用，就证明它没有挂上。当某个具名的内核修复完成了那个 mixin 做的*全部*事情时，`SupersededMixins` 不让这次失败记到该 mod 的那一行上；在 Mixin 读配置之前就被拿掉、而接手它的修复有见证类的 mixin，在见证类定义之前只是一条 `SUSPECTED` 备注——在见证类里看到修复就 `RESOLVED`，没看到或已无法证明（`LootSourceContracts.disproved`）就 `CONFIRMED`——所以 fabric-loot-api-v3 不再在进第一个世界之前显示“没加载完”；当该 mod 自己的配置插件本来就会拒绝这个 mixin 时，`PluginDeclinedMixins` 也这样处理；`ForeignMixinBreaks` 记录那些专门写来挂到另一个 mod 上、结果没挂上的 mixin。`MixinCompatibility` 让一个 mixin 从预检到应用始终带着同一个身份。

### 7.6 跨 mod 的重叠 —— `MixinOverlapLint`

`MixinFit` 拿一个 mixin 对照基底来判；两个各自都合身的 mod 放在一起仍可能相撞。`MixinOverlapLint` 列出每个 handler 的占用（目标方法、`@At` 调用、ordinal），把不同 mod 的占用两两配对 —— 打包在一个 jar 里的模块算作装进来的那个 jar，同一 mod id 的两个 jar 算作同一个 mod：

| 规则 | 组合 | 类别 |
| --- | --- | --- |
| R1 | 同一方法上的两个 `@Overwrite` —— 只留下一个方法体：优先级高的那个，优先级相同时留先应用的那个 | 冲突 |
| R2 | 同一调用上的两个 `@Redirect`，ordinal 相同或未指定 —— Mixin 只保留一个 | 冲突 |
| R3 | 一个 `@Overwrite`，加上另一个 mod 在该方法里的任意注入器 | 冲突 |
| R4 | 同一调用上的 `@Redirect` 和另一个 mod 的 `@WrapOperation`/`@ModifyExpressionValue` | 提示 |

通配符/正则选择器，或目标类读不到时的裸方法名，不产生占用；slice 不读。启动时（§3.2 第 17 步）它按 `ForbricMixinService` 实际交给 Mixin 的配置来读（内核删掉的 mixin 已不在里面），每个 mod 每条冲突记一条 `SUSPECTED` 发现，id 为 `mixin-overlap:<owner>.<name><desc>[@<at>]`，detail 里点名另一个 mod；日志里记各规则计数和耗时毫秒数（`-Dforbric.mixinOverlapLint=off` 关掉）。崩溃调用栈经过一个记录了冲突的方法时，`CrashAttribution` 会同时点名这两个 mod。离线：`MixinOverlapLint <base.jar> <mods-dir> [--json out]`（递归查找 jar）。

## 8. 事件桥

在合并基底上，这一节的大部分是 MinecraftForge 的：两个 Forge 系的钩子争同一个调用点、合并只保留一个时，落败方的监听器挂在一条没人发事件的总线上，内核为它们重新发出 106 个事件（`GameEventMultiplexer`、各个 `KernelGame*Events` 类、`Forge*Injector` 接缝、“每次原生分发只投递一次”的退让机制，以及它的审计 `HookCallSiteCensus`、`CarrierCallGraph`、`DeadEventAudit`、`MergedBaseLoadTimeView` 和 `EventChainAudit`）。这些在第 4 阶段都随 MinecraftForge 一起删除了：在 NeoForge 的基底上，每个 NeoForge 钩子都在 NeoForge 放的位置，NeoForge 自己发自己的事件；C3 删除那些 NeoForge 在合并基底上自己丢掉的桥（界面打开/关闭、转化 `Post`、物品提示框、燃料、属性）时，都先在真基底上逐一核对过。剩下的是把 Fabric API（它的 mixin 是对着原版写的）接到 NeoForge 游戏实际做这件事的地方：

- **战利品表** —— `LootTableEventBridgeInjector` + `LootTableEventDispatch`：fabric-loot-api 的 `ReloadableServerRegistriesMixin` 套不上 NeoForge 改过形状的加载 lambda，所以夹住战利品加载的那两个调用改走内核，内核先调用 NeoForge 自己的钩子，再从 NeoForge 的 `LootTableLoadEvent` 触发的位置，经由 fabric-loot-api 的公开接口触发 `LootTableEvents`（REPLACE、MODIFY、ALL_LOADED）。
- **燃料** —— `FabricFuelValuesInjector` + `KernelFabricFuel`：服务端（以及连在 NeoForge 服务器上的客户端）在 NeoForge 的 `DataMapHooks.populateFuelValues` 里构建燃料表，从不调用 fabric-content-registries 触发 `FuelValueEvents` 的那个原版 `FuelValues.vanillaBurnTimes`；内核在那里让构建器经过它，挂在 `vanillaBurnTimes` 本身上的 mixin（Create 对它 `build()` 的包装、RETURN 钩子）作用在同一个构建器上（`-Dforbric.fabricFuel=off`、`-Dforbric.fabricFuel.returnHooks=off`）。
- **挖方块的经验** —— NeoForge 在 `BlockDropsEvent` 里算经验，在 `handleBlockDrops` 里弹出一次；Fabric mod 挂的是原版的 `Block.tryDropExperience`，而 NeoForge 的游戏里没人调用它。内核挂在 `LOWEST` 的监听器（由 `KernelServerDutiesInstaller` 装到 NeoForge 的总线上，见下面的“服务器职责”）为那些原生 `spawnAfterBreak` 会问它的方块运行 `tryDropExperience` 的转接（`UncalledValueRelay`，§7.4.1），把事件里的值交给它，并丢掉它本会弹出的经验，所以 Fabric mod 替换或取消的矿石经验只决定一次，就在 NeoForge 弹出的地方。比内核晚注册在 `LOWEST` 的 NeoForge 监听器看到的是转接后的值，比它早注册的看到的是转接前的值。
- **服务器职责** —— `KernelServerDuties` 放的是内核在运行中的服务器上为两个生态做的事：兼容性 tick、专用服务器上的 `FabricLoader.getGameInstance()`（入口自己的 `Hooks.setGameInstance` 的兜底）、进世界后写出加载报告。它们以前搭在 MinecraftForge 的转发里，在 NeoForge 的基底上因为缺类而一起失效；现在无条件装到 NeoForge 的总线上。

## 9. 数据包、资源与数据

### 9.1 服务端数据

真正的加载器会遍历 `ModList` 里的 mod 文件，把每个 mod jar 变成一个包。内核往 `ModList` 发布 mod 时 `modFiles` 是空的，所以这次遍历什么也找不到。由 `DataPackHookInjector` → `KernelLifecycle.onServerDataPacks` → `KernelDataPacks` / `runtime.KernelDataPackSource` 提供每个 NeoForge jar 的 `data/`，载体的也一并提供（`c:` 约定标签、`neoforge:` 伤害类型和数据映射只存在于载体里）。元数据通过 NeoForge 的 `ResourcePackLoader.readWithOptionalMeta` 读取，保留根包的覆盖层。Fabric mod 的数据和在 Fabric 上一样，由 fabric-api 自己的资源加载器提供（`-Dforbric.modDataPacks=off` 会关闭 NeoForge 的包）。每个被提供的 jar 都声明 NeoForge 会声明的已知包（对每个 mod 文件都是 `KnownPack("neoforge", "mod/<ids>", <versions>)`，载体也一样），所以载体里那个数据驱动的伤害类型不会让每个世界都变成实验性的、要求玩家先备份。载体的包 id 是固定的 `forbric/carrier/2-neoforge-runtime`（旧安装把载体文件名连同版本号放进 id；旧安装存下的世界在加载时迁移，见 §6“包与数据”）。

### 9.2 客户端资源

NeoForge 的 `mod_resources` 来源列出的是 NeoForge 自己加载的 mod 文件，而内核的 mod 不在其中。`ClientPackHookInjector` 把 `ClientModLoader.setupModResourcePacks(PackRepository)` 的方法体重定向到 `KernelLifecycle.onClientResourcePacks`，由 `KernelClientPacks` 在第一次资源重载之前添加一个可见、可移动的父包，里面每个生态 jar 各有一个隐藏的子包（兼容性强制设为 `COMPATIBLE`，两个真正的加载器也是这么做的）——这是真正实例里的形状，所以玩家自己的资源包可以放到 mod 资源之上。内核自己的资源（Mods 按钮图标）放在 `forbric-kernel-runtime.jar` 里。

### 9.3 同时写给三个加载器的包元数据

多加载器的 `pack.mcmeta` 为每个加载器各带一节，而在 Forbric 上，三个解析器都会读它。`KernelPackMetadata` + `PackMetadataFailSoftInjector` 防止某个解析不了的外来小节导致整个包被丢弃；`PackOverlayMutabilityInjector`（修复）和 `NullPackGuardInjector`（兜底）处理 NeoForge 合并覆盖层时去修改 fabric-api 已冻结列表的问题（两者的说明都在 `KernelPackRepair` 里）。

### 9.4 条件、注册表、数据映射、世界生成

- **资源条件** —— 有两个求值器，因为 NeoForge 的 `RegistryLoadTask` 会把每个包里的每个数据包注册表元素都交给 NeoForge 的 `ConditionalOps` 解码：`runtime.KernelFabricConditions`（`fabric:load_conditions`，用 fabric-api 公开的 `ResourceCondition.CONDITION_CODEC` 和 `test()` 判断；fabric-api 自己的那两个 mixin 套不上）和 `KernelNeoConditions`：多加载器 mod 的文件里有 NeoForge 不认识的 `neoforge:conditions` 类型时，它防止这个文件失败——解码成一个不否决的条件，元素照常加载，交给另一种方言来决定。这只适用于 Fabric 资源加载器为 Fabric mod 提供的包；在 NeoForge mod 的包、原版的包或世界数据包里，NeoForge 自己的结论成立，文件被跳过，和原生一样。`KernelConditionSources` 告诉解码器文件来自哪个包（`Resource.open()` 把来源包交给它；配方是全部解析完才统一解码的，在每个解码之前再点一次名）；`-Dforbric.neoConditions.fabricPacksOnly=off` 恢复对所有包都宽松（gate-m21 的 `dual_forge` 文件是它的红对照）。
- **注册表目录** —— `RegistryDirectoryOwnerInjector` / `KernelRegistryDirectories`：`registryDirPath` 的返回值与所属生态的做法一致。**别名** —— `KernelRegistryAliases.aliasTargetPresent` 按 NeoForge“先别名”的注册顺序回答 fabric-registry-sync 的别名目标警告（`-Dforbric.aliasPresenceParity=off`）。MinecraftForge 的注册表包装器，以及让它们变 public、能同步、认别名的那些修复，都随 MinecraftForge 一起删除了。
- **方块 → 物品** —— `Block.asItem()` 读的是 `Item.BY_BLOCK`，NeoForge 的物品添加回调在物品加入时填它；在 NeoForge 的基底上每次添加都关联到 `asItem()` 读的地方，和原生一样。（合并基底的 `Items` 是 MinecraftForge 的，填的是一个没人读的映射；那项修复已随 MinecraftForge 退役。）注册窗口关闭时的那次扫描保留作兜底，正常情况下一个也不会补。
- **数据包注册表** —— `KernelLifecycle.registerDataPackRegistries` 发布 `DataPackRegistryEvent.NewRegistry`，并双向镜像 Fabric 的动态注册表。镜像进 Fabric `DynamicRegistries` 的是 NeoForge 的整张列表，跳过 Fabric 已经列出的键（以前只镜像内核自己那次事件加的，mod 通过自己更早的事件声明的注册表进世界时就缺失），一个键被拒绝也不再中断其余的。每个同步的键也会放回 `RegistrySynchronization.NETWORKABLE_REGISTRIES`：Fabric mod 在 main 里调用的 `registerSynced` 会在 NeoForge 声明它的注册表之前复制这个集合，于是这些注册表的元素发出去了、标签一个都没发，客户端带着这样一个注册表的未绑定标签加入时以“Network Protocol Error”结束（Ecliptic Seasons + Promenade）。两者都受 `-Dforbric.datapackRegistryReconcile=off` 控制。
- **数据映射与晚加入重载上下文** —— 会加载 NeoForge 数据映射（`KernelNeoDataMapWatch`、`KernelNeoWorldgen`）。在 `SimpleReloadInstance.startTasks` 中，`PostMixinFixups` + `KernelNeoDataMapWatch` 还会从已注入的 NeoForge `ContextAwareReloadListener` 捕获实时 `(ICondition.IContext, HolderLookup.Provider)` 并传播给晚加入的 `ContextAwareReloadListener`（如包在 Fabric `DataResourceLoader` 内的移植层监听器），在 `allDone.whenComplete` 时清理（`-Dforbric.lateReloadContext=off`）。所有经由 holder 的数据映射查询最后都落在 `Holder.Reference.getData`，它会调 `key()`，而还没注册的值没有 key，于是抛 `Trying to access unbound value`；原版的氧化、打蜡、去皮表对任何方块都能回答。`UnboundHolderDataInjector` 让未绑定的 holder 回答“没有数据”（没有 key 的值不可能出现在任何数据映射里），NeoForge 的钩子因此回落到原版的表——Fabric mod 在初始化里调用它们时期望的就是这样（`-Dforbric.unboundHolderData=off` 可关闭）。这一点和原生 NeoForge 不同：原生在任何时候都会在这里抛错。值所属的注册表还开着时，这个回答是静默的；一旦该注册表的任一 `frozen` 标志被置上（它的 `freeze()` 已经跑过，而 `freeze()` 遇到这样的值会抛 "Some intrusive holders were not registered"），`util.KernelUnboundHolderData` 就对每个这样的值 WARN 一次（最多 64 条，之后再打一行汇总），写明值、注册表和发起查询的调用栈——原生 NeoForge 会抛的那个错仍然被报告出来，只是查询照样回答“没有数据”。这条 WARN 说的是“注册表关闭时它还没注册”，不是“它永远注册不进去”：注册表可以被 unfreeze，Forbric 也会为 Fabric 客户端 entrypoint 重新打开注册表。
- **世界生成** —— NeoForge 的生物群系和结构修改器在它仅有的那一轮修改器处理里运行；`NativeCoremodParity`、`BiomeInfoRebaseInjector`、`BiomeLateWriteInjector` 让修改后的视图能被读到，Fabric mod 添加特性时 NeoForge 的结构修改器会重新生效（`FeaturesPerStepRefreshInjector`，§6）。gate-m31 要求零 mod 时的世界生成在相同种子下，生物群系和结构起点与一个纯原版专用服务器一致。

## 10. 统一 API —— `net.forbric.api`

固定交给父加载器（每个 JVM 只有一份），是内核和两个兼容层共用的语言，免得两两互相翻译：

| 类型 | 作用 |
| --- | --- |
| `Ecosystem`、`Side` | 唯一一套生态与端（side）词汇 |
| `ForeignType` | 49 行，每行写出一个 NeoForge 概念的类名——只有名字。它的 MinecraftForge 一列以及只有 MinecraftForge 读的行都已删除；把它收成普通常量是后续步骤 |
| `DiscoveredMod`、`UnifiedDependency`、`VersionPredicate`、`ModIds` | mod 与依赖模型 |
| `ModPresence`、`ModCatalog` | “X 是否在运行”，以及玩家看到的列表，状态为 `OK` / `DEGRADED` / `FAILED` |
| `OperationSeams`、`CallbackSeams`、`LookupOutcomes`、`VirtualProperties` | §7.4 的适配器写出的代码在运行时调用的东西：在载体网关里一次已证明的调用前后运行回调、把回调带到它已证明的程序点、让查询结果控制调用方的缓存、只经已证明的字段 getter 读属性 |
| `ProtocolExtension`、`ProtocolExtensions` | 可选的协议适配器，以服务形式发布（`META-INF/services/net.forbric.api.ProtocolExtension`），在游戏类加载之前构造 |
| `CompatibilityFinding`、`CompatibilityFindings` | 每次启动的证据账本（§12） |

它不是给 mod 用的稳定 API。

## 11. Mods 界面

`runtime.KernelModListScreen` 取代 NeoForge 的 mod 列表界面（`ModsButtonRedirector`），读取 `ModCatalog`；`ModCatalog` 由 `KernelModCatalog` 根据发现结果填充，并再读一遍每个 jar，取出描述、作者和 logo。每个 `ModCatalog.Entry` 都带有 `status` 和 `statusDetail`；如果它是以内嵌 jar 的形式带进来的，还会写明是哪个 mod 自带了它。
`KernelModConfigScreens` 负责打开 mod 自己的配置界面。

Fabric mod 的配置界面只在一个地方声明：一个实现 Mod Menu 的 `com.terraformersmc.modmenu.api.ModMenuApi` 的 `"modmenu"` 入口点。这个接口属于 Mod Menu 这个 mod，所以没装 Mod Menu 时，入口点类连链接都过不了。找到已安装的 Mod Menu 时照旧问它。否则由 `boot.ModMenuApiStandIn` 把这五个 API 类型及其默认值返回的 `util.NullScreenFactory` 的替身交给 `ForbricClassLoader.putGeneratedClass`（与 Mod Menu 20.0.3 的公开形状完全一致，从 `src/modmenuApi/java` 编译，以 `.class.bin` 资源的形式放在游戏侧 jar 里）。加载器只在所有自有 jar 都找不到这个类之后才定义这些字节，所以真正的 Mod Menu 仍然优先。只在客户端、只有 API 这一个包外加那一个类：`isModLoaded("modmenu")` 仍然是 false，Mod Menu 的其余内部类也仍然不存在。随后 `fabric.ModMenuConfigFactories` 按 Mod Menu 初始化时的方式读取这些入口点：先读每个 mod 自己的工厂：如果它是接口默认值所返回的那个类的实例就跳过（即 Mod Menu 的 `instanceof NullScreenFactory`，所以重写后又退回默认值的 mod 不会出现一个按了没反应的 Config 按钮，问"有没有"时也不需要构建界面）；再用 `putIfAbsent` 合并每个入口点的 `getProvidedConfigScreenFactories()`，和 Mod Menu 一样每次查询都重新合并。坏掉的入口点会被跳过。`-Dforbric.modMenuStandIn=off` 恢复旧行为：Fabric mod 只有装了 Mod Menu 才有 Config 按钮。

列表的行由 `ui.ModListRows` 决定（启动侧、纯逻辑，`KernelModConfigScreens.rows()` 喂给它）：目录里每个装进来的 jar 各占一行，再加上所有只能经由一行才能打开的配置界面。排行这一步对同一个 id 的两条已安装条目会留两行，但目录根本不会交给它两条：`ModCatalog.publish` 先按 id 合并重复（先到的赢），而 `KernelModCatalog` 是在所有加载成功的 mod 之后才追加读不了元数据的 jar（按它失败信息里的 id 进目录）。所以一个读不了的 jar 只要和一个正常加载的 jar 同 id，它就没有自己的行，它的发现反而显示在那个正常 jar 的行上（`CompatibilityFindings.project` 按 id 匹配）——这是一条还开着的缺陷：目录的身份是 mod id，不是 jar。被别的 jar 带在里面的 mod，当且仅当它自己有配置界面（`!installed() && has()`）时才有一行，位置和 Mod Menu 一致：挂在它自己在 `custom.modmenu.parent` 里声明的父级下面（可以是一个 id；也可以是一个对象，若这个 id 在实例上不是任何 mod，就用对象里的名字做一个 `GROUP` 标题行），沿父级一直找到最顶层；没有声明就放在顶层——不挂在携带它的 jar 下面，Mod Menu 不按 jar-in-jar 分组，被两个 mod 同时带着的库也没有唯一的携带者。自己没有配置的被携带 mod，只在它被某个有配置的被携带 mod 声明为父级时才有一行，详情栏也按这个原因写。装进来的 jar 不管声明了什么都留在原位。平台行：游戏本身（`minecraft`；配置是 Fabric 协议对这个 id 的回答——装了 Mod Menu 时就是 Mod Menu 自己的工厂——否则是原版 `OptionsScreen`），以及某个生态的注册表里有、目录里没有、并且在那个生态里有配置界面的容器（NeoForge 上就是 NeoForge 自己的设置）。这种加载器自己的行，只有当目录（装进来的和被携带的 mod，各按赢得它的生态算）里有这个加载器所服务的 mod 时才列出（`ModListRows.serves`）：NeoForge 自己的行（Config 打开 NeoForge 的设置界面）在实例里有 NeoForge mod，或者有被仲裁给 NeoForge 的通用 jar 时出现；纯 Fabric 整包——包括被 Fabric 赢走的通用 jar——没有这一行，被拒绝的 MinecraftForge jar 也不会带出这一行（它列在“MinecraftForge”下，不计入任何生态，§5.3）。NeoForge 本身在每个实例里照样运行，也照样读它自己的设置文件。这一行的名字取自容器自己的显示名；内核的 NeoForge 基线容器（构造 `NeoForgeMod` 用的那个）现在按 NeoForge 自己的 `neoforge.mods.toml` 为它自己声明的 `[[mods]]` 条目来描述，从运行时 jar 里读（`boot.CarrierOwnMod`）：显示名 `NeoForge`、NeoForge 的版本和描述；以前给的是 id（`neoforge`）和 `0.0`。所以凡是读 `ModList.getModContainerById("neoforge").getModInfo()` 的，拿到的都和真正 NeoForge 一样。没有任何运行时 jar 声明它时，名字退回到生态自己的名字（`NeoForge`）。内核构建的 NeoForge `IModInfo` 现在对每个 mod 都从它自己的 `[[mods]]` 条目回答 `getDescription()`，不再一律是 `""`（没声明时仍是 `""`；真正 NeoForge 这时给的是 "MISSING DESCRIPTION"）。列表的 `setSelected` 会通知界面，所以不管什么移动了选中项，Config 按钮都跟着变；测过的是方向键和鼠标，Tab 没测。`ModMenuProtocolExtension` 对“为实例上不存在的 id 代供的工厂”记一次日志。另一个方向是给 Mod Menu 自己的列表用的：客户端上 `fabricloader` 声明内核自己的 `"modmenu"` 入口点（`runtime.modmenu.KernelModMenuPlugin`，单独的源码集，对着替身 API 编译，`KernelRuntimeClasses.Origin.PACKED`），它代供的工厂把“由别的生态加载、Fabric 只当作存在身份持有”的每个 id 映射到那个生态自己的配置界面（最多每 2 秒重建一次）。它对所有读 `"modmenu"` 入口点的东西都提供——Mod Menu、它的分叉、内核自己的替身读取器（在那里无害：内核只对 FABRIC 条目问 Fabric 协议）——所以 Mod Menu 的列表里，被 NeoForge 赢走的通用 jar、以及每个有配置的 NeoForge mod 都有 Config 按钮；`-Dforbric.modMenuForeignScreens=off` 时什么都不提供。Fabric 构建输掉的存在身份，按那份输掉的 `fabric.mod.json` 展示（名字、描述、作者、联系方式、图标：`KernelModMetadata.presenceShownAs`），以前在 Mod Menu 上是一行没有名字、没有图标的 id：通用 jar 的 Fabric 半边和嵌套的输家来自 discovery；顶层 Fabric jar 输给别的生态的 jar 时，直接从那个 jar 里读（discovery 从不读被压制的 jar）；声明的图标如果运行中的 jar 里没有，就从声明它的那个 jar 里读（`KernelModContainer.presence(metadata, loadedFrom, shownFrom)`）。

gate-m56 实际测到的（四个阶段都是必需的；缺 Mod Menu 或 fabric-api 时 SKIP-FATAL、exit 3；用 `M56_PHASES` 只跑一部分时也是 exit 3，绝不是 0）：不装 Mod Menu 时，金丝雀经 Config 按钮打开——两个 Fabric mod 自己的入口点、一个由别的 mod 代供的工厂、两个被携带的 mod（一个在顶层，一个挂在它声明的标题下，位置读自打开的界面里列表控件实际持有的行，并给界面截图）、通用 jar 的 NeoForge 界面、游戏的 `OptionsScreen`，以及 NeoForge 自己的行（因为这一组里有 NeoForge mod 才列出，名字是 `NeoForge`，打开 NeoForge 的 `ConfigurationScreen`），9 行里恰好 8 行打开；只放 Fabric 金丝雀（没有 NeoForge mod）时，列表控件持有的行里没有 NeoForge 行，游戏行照样能打开；无配置金丝雀的按钮隐藏；所有选择和按下都经过 `KeyboardHandler.keyPress` / `MouseHandler.onButton`（从答案相反的行按方向键过来再按回去，其中两次是从没有配置的 mod 到有配置的 mod；单击；每个有配置的行都双击一次）；以及 Mod Menu 的 API 类定义时带的代码来源（没有代码来源，游戏加载器读的 jar 里也都没有它，内核的替身字节在；`-Dforbric.modMenuStandIn=off` 这个对照下则解析不到）。装了 Mod Menu 20.0.3 时，问的是 Mod Menu 的 API：`ModMenu.hasConfigScreen`（它列表里的 Config 按钮读的就是这个）、`ModMenu.MODS` 条目的名字和描述（通用金丝雀的 `neoforge.mods.toml` 里名字不同，读成 NeoForge 的名字就会红）、`ModMenu.getConfigScreen` 建出 NeoForge 的界面；图标是探针自己按 Mod Menu 的查找方式在 Fabric 容器里找到的，不是 Mod Menu 给的答案；游戏行和一个 Fabric 金丝雀的 Config 按钮各恰好经过 Mod Menu 自己的工厂一次、通用金丝雀的则没有；`-Dforbric.modMenuForeignScreens=off` 作为对照。没有任何闸门测到的：Mod Menu 自己的列表界面和真去按它的 Config 按钮、除这个金丝雀以外的 NeoForge mod 在 Mod Menu 里的样子、“代供工厂无对应 id”的日志、2 秒刷新、Tab、只有被携带的 NeoForge mod 时的 NeoForge 行（只有 `ModListRowsTest`；通用 jar 经仲裁器两种结果见 `LoaderRowCatalogueTest`）、顶层 Fabric jar 输给别的生态的 jar（只有 `FabricAliasDisplayTest`，用的是仲裁器真实给出的决定）。

## 12. 兼容性报告与策略

### 12.1 证据

`net.forbric.api.CompatibilityFinding(id, modId, feature, source, confidence, required, detail, evidence)`；`Confidence` 取值为 `SUSPECTED`、`CONFIRMED` 或 `RESOLVED`。只有 `CONFIRMED && required` 能阻止启动；`RESOLVED` 只作为证据保留，从不给 mod 打标记。`CompatibilityFindings` 是每次启动的账本，引导代码、游戏界面和发布检查共用它。写入方包括：依赖审计（`DependencyAudit`，跨生态——没有哪个解析器会处理合在一起的整个集合）、仲裁、Mixin 预检/应用、缺失的桥、延迟任务失败、§3.2 的静态审计、`KernelTransferInterop`，以及服务端/客户端的后期检出项。

### 12.2 文件 —— 都在 `<gameDir>/.forbric-kernel/` 下

| 文件 | 何时写入 |
| --- | --- |
| `load-report.txt` | 在进入游戏前的边界处作为证据写一次，初始化生命周期结束后再写一次，`ServerStartedEvent` 时（世界已就绪；内置服务器也会发布这个事件）以及后期检出项到来时还会再写（`-Dforbric.loadReportRewrite=off` 只保留第一次写入）；如果加载始终没有完成，由关闭钩子写入。使用系统语言 |
| `compatibility-report.json` | 与它放在一起，机器可读的检出项 |
| `merge-report.txt` | 两个 jar 声明同一个 mod id 时（§4.3） |
| `crash-analysis.txt` | 生成崩溃报告之后：调用栈指向哪些 mod，调用栈经过的方法上有 mixin 重叠时同时点名双方（`CrashAttribution`，§7.6；`-Dforbric.crashAnalysis=off`）。Forge 的 `Suspected Mods:` 那一行依赖一个模块层，而内核不构建这个模块层 |
| `crash-suspects.json` | 与它放在一起：`{schema:1, report, clash, suspects:[{modId,name,jar,reason,depth}]}`。下一次客户端启动时，在仲裁之前，`CrashSuspectOffer` 提出不加载这些 jar 启动（冲突时保留第一个被点名的一方），选“不加载启动”就把它们追加进 `<gameDir>/forbric-disabled.txt`；无论怎么回答，都把文件改名为 `crash-suspects.offered.json`。服务器、无显示环境和 `-Dforbric.dependencyDialog=off` 只在日志里写出这些行 |

同一位置还有几个工作目录：`lib/`（解压出来的自带 jar）、`jij/`、`jarjar/`、`candidates/`。

### 12.3 依赖对话框

`ui.DependencyDialog` 向玩家显示未满足的硬依赖和跨 mod 的 mixin 失效。这个窗口是一个**独立的 JVM**（`DependencyDialogMain`，启动时 classpath 里只有内核 jar 这一项），因为在 macOS 上游戏带着 `-XstartOnFirstThread` 运行，AWT 无法和 GLFW 共用第一个线程。父子进程之间只共享 `DependencyReport` 里的制表符分隔文件格式；文案在 `DialogLang` 里（跟随系统语言，`-Dforbric.dialogLanguage=<code>` 可强制指定一种）。`-Dforbric.dependencyDialog=on`（默认）| `off` | `dryRun`（派生真正的子进程，但禁用 AWT——闸门断言的就是它）。带 `-Djava.awt.headless=true` 启动的子进程画不出窗口，给出的正是它被启动来给的答案，不报失败；没被要求却处于 headless 的子进程（比如不在窗口会话里启动的 macOS 客户端）仍然报失败。子进程 10 分钟后超时。确认窗口的退出码：`0` 继续，`4` 退出或关掉窗口，其他任何值（`3` 画不出窗口、启动器自己的 `1`）表示窗口没能让人回答。同一个子进程还有第三种窗口 `--isolation`，即 §12.2 的崩溃嫌疑提示：退出码 `2` 表示不加载它们启动；除了那两个明确的按钮，其他任何情况都按加载全部 mod 启动处理。

### 12.4 策略 —— `-Dforbric.compatibilityPolicy`

`ui.CompatibilityDecision.policy()`：

| 值 | 已确认的必要功能缺失…… |
| --- | --- |
| `ask`（默认） | 在对话框里询问玩家一次（依赖提示也并入其中）；只有明确选择“继续启动”才算批准，选“退出”或关掉窗口算拒绝。客户端上对话框弹不出来时——`java.home/bin/java` 不能执行（FCL 这类安卓启动器）、子进程起不来或画不出窗口、10 分钟没人回答——问题改到游戏里问：不批准任何东西，由 `KernelCompatibilityPrompts` 在标题界面用对话框同样的按钮询问，选“退出”就停止游戏。启动参数要求直接进世界（`--quickPlaySingleplayer`/`Multiplayer`/`Realms`：世界会在游戏能问之前就加载）或设了 `-Dforbric.dependencyDialog=off` 时，照旧不批准。专用服务器没人可问 → 不批准 |
| `continue` | 接受并记录在案；提示仍可能显示 |
| `strict` | 阻止启动；不显示任何窗口 |
| 其他任何值 | 按 `strict` 处理（失败时按拒绝处理） |

这个决定会在进入游戏前的边界处询问一次（§3.2 第 17 步），加载结束时再问一次（服务端在 §3.4 第 3b 步，客户端在 `fireClientSetupLifecycle`），专用服务器还会在 `ServerStartedEvent` 时再问一次（世界加载期间出现的必要功能失败会让服务器按正常流程停机）。拒绝时抛出 `CompatibilityDecision.LaunchStopped`；`CompatibilityLaunchBoundary` 把它转成退出码 **78** 并打印报告路径；在 `Minecraft.<init>` 内部则通过 `SilentInitException` 退出，因此不会作为崩溃上报。策略只决定兼容性发现：mod 在加载时抛异常（它的构造函数、注册或初始化监听器、Fabric `main`/`client`/`server` 入口点）不是发现，也没有哪个策略能让启动越过它继续——它像原生 NeoForge 那样停止游戏（§3.4），专用服务器退出码 `1`；客户端在游戏还没有窗口时显示 NeoForge 的错误界面，有了窗口之后显示一个消息框（§19），Fabric 入口点导致的停止则只有 Minecraft 的崩溃报告。启动之后才出现的检出项从不派生 Swing 进程，也不会退出 JVM：在服务端，它们在一个 tick 完成后的边界处处理（`LateServerCompatibility`）；在客户端，则在渲染线程的某个 tick 上由一个原生 Minecraft 界面处理（`KernelCompatibilityPrompts`、`KernelCompatibilityScreen`）。安装好的版本配置不传任何 JVM 参数，所以玩家得到的是 `ask`；`run/launch-kernel-{client,server}.sh` 默认用 `strict`（客户端脚本还默认 `-Dforbric.dependencyDialog=off`）。

### 12.5 内核吞下继续运行的失败 —— `util.Caught`

内核是容错设计：形状对不上的修复会放弃，另一侧缺失的桥会停用，一个 mod 的监听器抛异常不会连累其他 mod 的监听器。这些都是 `catch`，而 `src/main` 和 `src/runtime` 里的每个 `catch` 要么重新抛出，要么上报给 `Caught`，并且上报必须是 catch 体自己的一条语句（不能放在 `if` 下面）。`EveryCatchIsVisibleTest` 扫描源码，遇到任何其他写法就失败，没有白名单。

- `Caught.warn/error(t, format, args)` —— 内核吞下并继续运行的失败。以对应级别记录，带 `[Forbric/Caught]` 前缀和 catch 所在位置（`Class.method:line`）：某个位置第一次出现时打完整堆栈，之后每次一行。同一位置的同一条消息打印 20 次（`-Dforbric.caught.printedPerSite`）后只计数；该位置没说过的新消息总会打印（每个位置最多 100 种），所以一个转发函数仍然会点名每一个失败的事件。反射的 `InvocationTargetException` 会先剥掉再打印。
- `Caught.expected(t)` —— 这个异常本身就是答案：可选类的存在性探测、识别器的“不是这个形状”、mod 写的文本不是合法值、作为值交给负责上报的代码的异常。只计数，只在 `-Dforbric.debug` 下记录。如果一个“expected”异常的 cause 链里有只有 bug 才会抛的异常（`NullPointerException`、`ClassCastException`、ASM 分析帧之外的越界……），且是 Forbric 自己的代码抛的，就改按失败上报：ASM 的 `Analyzer` 会把解释器抛出的任何异常包进识别器本来就预期的那个 `AnalyzerException` 里。`Caught.Invariant` 同理：注册表发现同一个 key 下已经有一份不同的值时，一律抛它（`RegistryConflictsAreInvariantsTest` 保证这一点）。修复是在自己那个“形状不符”的 catch 里注册的，普通的 `IllegalStateException` 在那里会被悄悄当成放弃。

靠抛异常来放弃的识别器，要给“放弃”一个自己的异常类型（比如一个私有的 `Unproven` 类），先把它按 `expected` 接住，其余异常再走 `warn`：识别器故意抛的 `IllegalArgumentException` 和 bug 抛的，在同一个 catch 里分不出来。

加载结束时和 JVM 退出时各记录一次汇总（`[Forbric/Caught] summary …`，每个失败位置一行，带次数）。用 `FORBRIC_CAUGHT_FILE`（或 `-Dforbric.caught.file`）指定一个文件后，每个失败位置第一次出现时也会追加写进去，退出时再写入次数。

单测和闸门都会读它。`CaughtErrorsExtension`（通过 META-INF/services 对每个单测生效）会让测试期间内核吞下过失败的测试失败，除非测试用 `@ExpectCaught("<失败消息里的文字>")` 说明这是它故意造成的；标在方法上时，列出的每个失败还必须真的发生。`run/lib.sh` 给每个闸门分配自己的 `build/caught/<gate>.<pid>.tsv`，导出给闸门启动的每个 JVM，退出时打印 `[kernel] CAUGHT …`，列出每个位置、消息和次数；`FORBRIC_CAUGHT_STRICT=1` 会让其中任何一条把闸门变红。闸门里再启动的闸门，通过外层闸门汇报：m33、m35、m37、m38、m39、m40 启动服务端的方式是在 `evidence.py` 下把自己再跑一遍，这个内层运行会连同 `FORBRIC_CAUGHT_GATE`（属主的名字和 pid）一起继承这个文件，往里写，自己什么都不打印；属主已经不在的遗留变量、或者没有属主却被导出的文件，都不算继承（`LibCaughtContractTest`；其中 strict 那个用例在内层仍然自己开文件时也照样通过，因为桩脚本里的外层闸门最后一条命令就是内层运行，退出码直接沿用内层的，所以“外层闸门会因为内层的失败而变红”这一点没有测试守住）。以前每个内层运行都另开一个文件，把自己的 CAUGHT 行打进外层闸门留作证据的服务端日志里，外层闸门则打印 `CAUGHT none`——而 gate-m39 的服务端每次运行都会撞上一个 NPE（在当时的 `main`（f7f4ff92）上也一样；见 §5 的传输归属）。gate-m34 改为等待 `soak-run.py` 结束而不是 exec 成它，所以它的 EXIT trap 照样会跑；soak 客户端（一个 JVM：客户端加上它打开的每个集成服务端）把被吞下的失败写进本次运行的 `evidence/caught.tsv`，`soak-run.py` 再把它追加进闸门的文件，并记进 `acceptance.json`。

活得比闸门久的 JVM 没有人替它汇报，所以闸门停客户端用的是 lib.sh 的 `stop_tree`：整棵进程树，先冻结（STOP，先父后子），再给树里每个进程发 TERM，让 JVM 跑完关闭钩子，宽限期过后还在的用 SIGKILL（`LibStopTreeTest`）。以前有七个客户端闸门只给记下的 pid 和它的直接子进程发信号——服务端那边早已被 `kill_tree` 取代的写法。启动脚本 exec 成 java 时，那个 pid 就是 JVM 本身；gate-m17 却是在子 shell 里以 `tr … | xargs -0 env … java` 运行解析出的命令，在一次高负载的运行里，它的客户端被 launchd 收养后继续活着，闸门已经打印 `CAUGHT none` 并退出，它随后又往闸门的文件里写了两条失败。soak 把它的客户端启动在一个独立的会话里，所以 soak 被叫停时得自己把客户端停掉：`soak-run.py` 把 SIGTERM 和 SIGHUP 当作和 Ctrl-C 一样的中断，让客户端的进程组停下（TERM，等三十秒，再 KILL），并把这次运行如实记成失败。它只被中断一次：以前第二个停止信号会打断“正在停”这个过程本身，留下一个还在跑的客户端，而且没有任何记录；现在后来的信号只计数，不改变任何事（`test_soak.py`）。soak 只能在 POSIX 系统上运行（bash 启动脚本、进程组），而且至今只在 macOS 上跑过：没有任何东西在 Linux 上跑过它。它的自测也在 Windows 上跑，那里代码写的是 SIGTERM 和 SIGBREAK，按代码会用 `taskkill /F /T` 结束客户端的进程树，但这条路径没有在真正的 Windows 上跑过（§19）。

## 13. 安装器 —— `forbric-kernel-installer/`

纯 JDK，无依赖，字节码 release 17，版本 `0.4.0-dev`（写进版本配置里内核坐标、显示在窗口里的版本；发布时在 `build.gradle` 里设定）。

```
java -jar forbric-kernel-installer.jar                     # window (InstallerGui)
java -jar forbric-kernel-installer.jar --dir DIR [options] # headless install
    --mc 26.2  --artifacts DIR  --jdk PATH  --remote  --release TAG  --mirror PREFIX  --offline
java -jar forbric-kernel-installer.jar --doctor [--dir DIR] [--jdk PATH]
```

### 13.1 在玩家的机器上构建游戏产物

`ArtifactBuilder.build` 在 `<mcDir>/.forbric-build/` 下运行，从第一个没做完的步骤继续：

```
neoforge userdev ─┬→ neoforge-runtime
                  └→ NFRT (client jar + server jar seeded) → patched-mc-neoforge   (the game base)

patched-mc-neoforge + neoforge-runtime ──→ link check            (nothing may dangle)
vanilla 26.2.jar + patched-mc-neoforge ──→ vanilla-reference     (resources only, §2.3)
```

- `NeoForgeRuntimeBuilder`（zip 条目时间固定，所以载体每次构建逐字节相同）、`NfrtRunner`（NeoFormRuntime，结果 `gameJarNoRecomp`——二进制补丁，不反编译，不跑 `javac`）、`VanillaReference`（进程内，只用 JDK）。
- **链接检查。** `LinkCheckTool` 把 `forbric-link-check.jar`（内核自己的 `net.forbric.kernel.linkcheck.LinkCheck` 加 ASM 核心；每个安装器构建都把它作为资源带着，精简版也带，因为检查发生在暂存任何 Forbric jar 之前）解到 `.forbric-build/tools/`，运行两次，先判基底的成员，再判载体的，每次都扫两个 jar。它按 JVM 语义判断：类、字段、方法是否存在，从引用方的类能否访问（private 与嵌套伙伴、包、protected、public），对 final 字段的写和对 final 方法的覆写，以及每个 invokedynamic 引导方法和方法句柄常量。每一种违规都计入判定行末尾的那一个数，`[link-check] loaded N classes (...); dangling references: K`。没有基线：NeoForge 打过补丁的游戏和它自己的载体之间没有悬空引用（在 26.2.0.93 上实测两次都是 0），所以**两次都报 0，安装才会成功**。开发者对一次启动组装出的整个游戏的检查（基底和载体经过内核的孪生成员和兼容转换器、内核的游戏侧、生成的辅助类）是 `linkcheck.game.GameLinkCheck`，即 gate-m0 第 4 步。
- `--artifacts DIR`（窗口里的“Built artifacts（留空）”）只给开发者用，会跳过构建。`GameArtifacts` 只从那个目录取两个 jar，并在下载或写入任何东西之前逐个打开检查：基底必须是 Minecraft 26.2，它的类引用 `net/neoforged/`，且不引用任何 MinecraftForge 的东西（引用了的，是 Forbric 0.3.x 及更早版本的合并基底）；运行时必须包含 NeoForge 的核心类和它的 mod 加载器（`FMLLoader`、`IModInfo`），清单主属性 `Implementation-Version` 必须是钉住的版本（`Pins.NEOFORGE`），且不能是 MinecraftForge 运行时。这之后才做链接检查——单靠链接检查，一个不引用自身以外任何东西的 jar 也能通过（issue #13）。原版参照由提供的基底构建。
- `Pins`：`MINECRAFT = "26.2"`（唯一支持的版本）、`NEOFORGE = "26.2.0.93"`、`NFRT = "2.0.18"`、`NFRT_RESULT = "gameJarNoRecomp"`，每个都在源码里写明了理由。`BuildStamp` 只按钉住的版本集给每个缓存产物定键，所以升级钉住的版本不可能从缓存里取到旧东西（旧安装器盖的戳的键里还带着合并工具的摘要，这样的安装会重建一次）。
- `JdkLocator` 要求构建工具用 Java ≥ 21（NeoFormRuntime 是 65 版类文件；链接检查器编译到 21）；依次尝试当前运行的 JVM、启动器自带的运行时、系统里的 JDK，从不下载 JDK。游戏本身需要 Java 25。

### 13.2 版本配置

`Installer` 写出 `versions/26.2-forbric/26.2-forbric.json`：

- `inheritsFrom: "26.2"`、`mainClass: net.forbric.kernel.boot.KernelClientLaunch`，没有 JVM 参数；
- 游戏参数 `--gameJar <patched-mc-neoforge>`、`--runtimeJar <neoforge-runtime>`（一个参数一个值：PCL2 对重复的参数只保留最后一个）、`--libraryPath <本平台的全部原版库>`、`--nativeReference <vanilla-reference>`（单独的参数，绝不当第二个 `--gameJar`）；
- `libraries`：捆绑的 Forbric jar（`net.forbric:forbric-kernel:<安装器版本>`）和内核的第三方依赖（取自内核自己的 `printBootClasspath`），再加上三个产物，暂存为 `net.forbric:patched-mc-neoforge`、`net.forbric:neoforge-runtime` 和 `net.forbric:vanilla-reference`，版本都是 `26.2-26.2.0.93`；
- 一个只含元数据的 `forbric` 块，声明 `net.fabricmc:fabric-loader:0.19.3`，让那些靠搜索 JSON 文本来识别加载器的启动器把这个实例当作装了 mod 的实例（从而给它单独的 mods 文件夹），并列出它的生态 `fabric` 和 `neoforge`。

两个生态的 mod 都放在 `<mcDir>/mods`（在版本隔离的启动器下是 `versions/26.2-forbric/mods`）。

**清理旧安装**（`OldInstallCleanup`，在写完版本配置之后运行，这样新配置也算在“其库要保留”的配置里；它从不让安装失败）：`.forbric-build` 里，只删一份封闭清单——旧安装器写过、这个安装器不再读的东西（合并基底及其冲突列表、MinecraftForge 的运行时、interop 运行时和打过补丁的游戏、MinecraftForge 的工作目录、合并工具 jar、v0.1.0 的 `<mc>-<forge>/` 目录）——从不碰 `out/` 里当前的产物或 NFRT 的缓存；`dl/`（下载缓存）里，凡不是这次安装输入的文件都删（`ArtifactBuilder.downloadInputs`：NeoForge 的 userdev jar、构建 NeoForge 运行时用到的文件——与 `NeoForgeRuntimeBuilder.inputFiles` 交给构建去下载的是同一批名字——以及 server jar），所以旧安装器下载的 MinecraftForge 文件会删，为其他 Minecraft 版本缓存的下载也会删（C6 所有者裁定），需要它们的那次安装会重新下载；拿现成游戏文件安装（`--artifacts`）时不动 `dl/`；`libraries/net/forbric` 里，一个库的版本目录只在没有任何版本配置点名它内部或它上层的任何东西时才删（读每个 `versions/<id>/*.json`，跟着 `inheritsFrom`，凡是写出 `net.forbric` 坐标或 `net/forbric/` 路径的字符串都算，不论大小写、怎么拼接），所以另一个仍在用旧基底的配置会保住它。`net/forbric` 以外的东西一概不碰；符号链接和 junction 从不跟随、从不删除；这次安装自己暂存的东西从不删；删不掉的文件（Windows 上游戏还占着的）点名后留下。每次删除都记日志，用玩家的语言。gate-m17 的 U 阶段在一个由真正的 v0.3.1-beta2 安装器布置出来的安装上实测：删了 63 项，285.8 MB（`dl/` 之外 22 项、258.5 MB；beta2 缓存的 56 个下载里删了 41 个、27.3 MiB，其中 13.3 MiB 是 MinecraftForge 的 jar 和工具），`dl/` 最后正好是这次安装的 17 个输入、内容不变，新安装能进世界并正常退出；在新装好的目录上再装一次，`dl/` 原封不动（每个文件的名字、大小、inode 和时间都不变）。旧版本还会留下约 16 MiB：NFRT 为 26.2.0.88 留的缓存（12.5 MiB）和工作文件（3.1 MiB）（在真实玩家布局上重新测过：17 个文件，15.6 MiB）。`-Dforbric.installerCleanup=off` 什么都不删（U 阶段的反向对照）。

### 13.3 Forbric 自己的 jar 从哪里来

默认构建会把它们捆绑进去（`bundleForbric` 写出带 SHA-1 的 `forbric-kernel-libraries.json`）。`-Pslim` 构建不带它们，在安装时通过 `RemoteSource` 获取：Forbric 的 jar 从 GitHub 发布页取，其他库优先从 Maven 取。`-PreleasePin` 把 `forbric-release.properties`（tag、仓库、`manifestSha256`）编译进 jar——清单的摘要是信任锚点，这就是发布要分两步（`releaseAssets`，然后是钉住版本的精简构建）的原因。`releaseAssets` 只依赖 `bundleForbric`，并且只有在 `run/compat/evidence.py release-check` 确认内核 jar 与被接受的候选逐字节一致时才写出发布资产；证据绑定的发布角色是原版、NeoForge 基底、NeoForge 运行时、内核、内核的游戏侧和原版参照。

### 13.4 `--doctor`

`Doctor.examine` 不写任何东西、不创建任何东西、不下载任何东西：平台、找到的 JVM、基础版本是否已安装、钉住的版本、哪些产物已存在或将要构建、预计磁盘占用（峰值约 480 MB，保留约 470 MB；在 gate-m17 的冷安装上测得：最后一次采样 476,904 KiB，安装过程中占用只增不减），以及一行结论。

## 14. `forbric-loader/` 还有什么用

它不再构建内核运行或编译所依赖的任何东西：安装器不再携带或运行合并工具（`MergedBaseBuilder`、`EditSplicer`、`MergedLinkChecker`、`RuntimeInteropPatcher` 等），也没有东西再为它构建 `:mergeToolsJar`，除了 `forbric-loader` 自己留给第 5 阶段的残余（见下），已经没有东西读链接基线，开发者的暂存目录来自 `tools/dev.py prepare`，而不是 `forbric-loader/run` 下的 shell 流水线。剩下的：

- **测试输入。** `run/livemod-src*`/`testmod-src` 里的金丝雀 mod 源码（`build-testmods.sh`；`tools/dev.py` 用它们构建 NeoForge 金丝雀）、gate-m0 的发现预言机读取的那些运行目录里的 mod 集，以及 `native-controls.py prepare --family fabric` 从它的下载目录里读的 Fabric 服务端启动器 jar。
- **回退。** `forbric-kernel/build.gradle` 的暂存根、`lib.sh` 和 `launch-kernel-*.sh` 在没有给出 `FORBRIC_OLD` / `-Pforbric.stagedRoot` / `.dev` 暂存目录时，仍回退到 `forbric-loader/run`；那样的暂存目录没有戳，检查出处的工具会拒绝它。请把 `FORBRIC_OLD` 设为 `tools/dev.py prepare` 做出的暂存目录。
- **留给第 5 阶段的残余**（第 5 阶段会删掉这个目录）：`run/build-merged-base.sh`（已经没有 CI 步骤运行它；`tools/test_pins.py` 和 `LinkBaselineProvenanceTest` 仍读它）、旧的链接基线（`src/test/resources/merge/link-check-baseline.txt` 及其 `.provenance.json`；`LinkBaselineProvenanceTest` 读这两个文件，CI 的 `build` 作业构建 `forbric-loader` 时会运行这个测试；`build.gradle` 的 `mergeToolsJar` 会把基线打进 jar，`run/build-merged-base.sh` 和 `run/check-merged-links.sh` 把它当作默认的 `LINK_BASELINE`，但这三样已经没有东西运行：`mergeToolsJar` 不属于 `assemble`，也没有 gate 或 CI 步骤调用这两个脚本；只有 `run/test-link-check.sh` 调用 `check-merged-links.sh`，而且用的是它自己的基线，也没有东西运行它），以及 CI 的 `build` 作业，它仍然引导并构建 `forbric-loader`。

它自己的启动路径（Knot 宿主，加上由 `bootstrap.sh` 应用的八个 fabric-loader 底层补丁）内核并不使用。焊接方案的设计记录在 `forbric-loader/README.md` 和 `forbric-loader/run/README.md` 里。`forbric-installer/` 是焊接方案的安装器，不是对外发布的那个。

## 15. 仓库结构

```
Forbric/
├── README.md                      player-facing, describes the latest release
├── introduction.md                this document, describes main
├── LICENSE, NOTICE
├── bootstrap.sh                   clones ./fabric-loader for forbric-loader (not needed by the kernel)
├── MOD_TEST_FAILURES.md           per-mod compatibility results (Chinese)
├── .github/workflows/build.yml    CI: job `build` (bootstrap + forbric-loader), `kernel`, `kernel-prepared`, `development-tools`
│
├── forbric-kernel/                THE KERNEL — own Gradle build and wrapper
│   ├── build.gradle               boot jar (release 21), runtimeJar, transferTest, staged-artifact wiring
│   ├── gradle.properties          ASM, sponge-mixin, MixinExtras, SAT4J, NightConfig … versions
│   ├── src/main/java/net/forbric/api/          the unified API (18 files)
│   ├── src/main/java/net/forbric/kernel/       boot (93), transform (105), mixin (166), fabric (15),
│   │                                           metadata (12), access (7), classloading (8), discovery (7),
│   │                                           interop (21), ui (6), util (13), mapping (2), soak (3),
│   │                                           linkcheck (2: the link checker, §13.1)
│   ├── src/main/java/net/fabricmc/             vendored Fabric API surface (47 files)
│   ├── src/main/resources/                     Mixin service registrations; mixin census tables
│   ├── src/runtime/                            GAME side, net.forbric.kernel.runtime (+ soak/, transfer/)
│   ├── src/modmenuPlugin/                      GAME side, the kernel's own Mod Menu entrypoint (KernelModMenuPlugin)
│   ├── src/modmenuApi/                         GAME side, a stand-in of Mod Menu's API, shipped as resources (§11)
│   ├── src/test/, src/transferTest/            unit tests; transfer-engine tests
│   ├── canary/                                 canary mods the gates build and load
│   └── run/                                    gate-m*.sh, launch-kernel-{client,server}.sh, lib.sh,
│                                               diff-oracle.sh, mixin-inventory.sh, merge-packs.sh,
│                                               build-*-canary.sh, compat/ (sweep and evidence tooling,
│                                               rename-mod.py: the rename experiment, §16.1)
│
├── forbric-kernel-installer/      THE INSTALLER — src/main/java/net/forbric/installer/kernel/, packaging/
│
├── forbric-loader/                first generation; test inputs only, deleted in Stage 5 (§14)
├── forbric-installer/             the first generation's installer
└── fabric-loader/                 gitignored upstream checkout for forbric-loader
```

## 16. 构建与测试

目前的开发入口是 `python3 tools/dev.py client`（Windows 上用 `py tools/dev.py client`）。它借用安装器的产物流水线，在 `forbric-kernel/.dev/` 下准备一套隔离的游戏输入，解析库/资源和锁定的编译 API，然后构建并启动当前的内核。需要 JDK 25+ 和 Python 3.9+。Gradle 提供 `prepareDev`、`runClient`、`runServer` 和 `devDoctor`；准备和启动必须分成两次 Gradle 调用，因为游戏侧的接线在任务运行之前就已配置完毕。命令和配置见[开发指南](forbric-kernel/run/README.md)。

`check` 还会运行开发/证据工具的自测，以及 `installerTest`：它构建 `linkCheckJar`，运行安装器里每个带 `main` 的 `*Test` 类（打包的链接检查的对照也在其中），只要有一个失败或一个都没跑就失败。`integrationTest` 要求暂存好的游戏和传输测试套件齐备，并且不允许任何测试被跳过；普通的 `test` 仍允许本地测试夹具缺失，并打印已执行/已跳过的数量。完整的集成测试套件除了基础游戏，还需要它指名的那些 mod 测试夹具；游戏准备好了，并不等于宣称每个兼容性包或真实实例闸门都已经跑过。测试期间内核吞下失败继续运行的单测会失败，除非标了 `@ExpectCaught`；每个闸门结束时都会打印一行 `[kernel] CAUGHT`（§12.5）。

```sh
cd forbric-kernel
./gradlew --offline jar        # boot jar; nests forbric-kernel-runtime.jar only when the staged artifacts exist
./gradlew --offline test       # unit suite (depends on compileRuntimeJava)
./gradlew --offline check      # + transferTest (real Fabric/NeoForge transaction engines)
./run/gate-m0.sh               # build + suite from the JUnit XML + scan + game link check + discovery oracle
java -cp <boot-cp> net.forbric.kernel.boot.Main --scan --mods <dir> --report out.json
```

- **暂存产物。** 游戏侧编译时依赖暂存根里的 `neoforge-patched/patched-mc-neoforge-26.2.jar` 和 `neoforge-runtime/neoforge-runtime.jar`（`-Pforbric.stagedRoot`，否则 `$FORBRIC_OLD/run`，否则 `tools/dev.py prepare` 做出的 `forbric-kernel/.dev/staged/run`），测试还会读暂存根的 `vanilla-reference/vanilla-reference-26.2.jar`；外加取自本地 Minecraft 安装的 brigadier、datafixerupper 和 gson，传输模块要用的一个 fabric-api jar（`-Pforbric.fabricApi`），以及按 SHA-256 锁定的 Team Reborn Energy 5.0.0（`run/energy-api/energy-5.0.0.jar` 或 `-Pforbric.rebornEnergy`）。没有暂存的 jar 时，`compileRuntimeJava` 会被跳过，`jar` 产出一个没有游戏侧的引导 jar——CI 构建的就是这种 jar。启动时负责发现这种 jar 的是 `KernelRuntimeClasses.verify`。
- **单元测试。** 跑出和跳过多少个测试取决于用哪个暂存根、有哪些夹具（有些测试按夹具逐个生成用例），所以每个数都写明用的是哪个根。在 `bafdbdc8` 上完整跑一遍（`-Pforbric.requireFixtures=all jar cleanTest test --continue`，不用 daemon，JDK 25，用的是从 NeoForge 26.2.0.93 准备出来的 `.stage4` 根；此后提交的内容只改了这两份 introduction），JUnit XML 里是 921 个测试类、6,055 个测试，0 个跳过，5 个失败。同样的跑法在 `6184f46b`（2026-11-21 落到 `main` 上的那个提交）上是 920 个测试类、5,993 个测试，0 个跳过，失败的是同样那 5 个（此前在 `ce423a9d` 和 `14bf179d` 上测到的也是这组数）；两次之间多出的 62 个测试都是帧重算器的（§19）：一个新测试类 61 个，一个已有的测试类多 1 个。在 `2ed53d9e`（50 个 mod 测试的修复，§19；`--rerun test`，不带 `requireFixtures=all`）上，测试是 6,086 个，0 个失败，5 个跳过，跳过的就是这 5 个，`main` 的 `666ce31d` 用同样跑法也是跳过这 5 个。这 5 个都是这台机器已经没有的夹具：三个 LiquidBounce 测试（它的两个 jar 丢了，也没法再下载）和两个需要主动开启的 shared-final 测试；`-Pforbric.requireFixtures=all` 把缺夹具变成失败而不是跳过。很多测试会读取暂存的 jar；gate-m0 只要遇到*任何*一个被跳过的测试就失败，因为在那里跳过意味着测试没有看过真正的基底，所以在这台机器上 gate-m0 会因为那三个 LiquidBounce 测试变红。织入测试（`mixin/weave/`）让名字毫不相干的合成 mod 经过真正的 Mixin 和 MixinExtras，每个都以关掉对应机制作为对照。测试在 JDK 21 上也必须通过（CI 的 unstaged 作业用的就是 JDK 21）。
- **闸门。** 共 61 个脚本（其中一个是两小时的耐久测试 gate-m34；`forbric-kernel/run/gate-m*.sh`），每个都对真实实例的真实日志和文件做断言，大多带有指名的负控制（一个 `-D…=off`，或移除某项输入，必须恰好让指名的那几项检查变红）。`run/compat/gates-all.sh` 按 glob 发现它们；`gates-parallel.py` 依据每个闸门里的 `# GATE-PARALLEL: rundirs=… mem=…` 行让它们重叠运行（61 个里有 60 个带这一行；没有的闸门单独运行），并给每个槽位分配独立的端口段。闸门的时间上限是按一台还有空闲核心的机器定的挂钟秒数，大多从启动脚本开始算起，包括它跑的 Gradle 构建；gate-m22 的客户端窗口则改为从 JVM 自己启动算起。机器一忙，这些上限量到的就是机器本身。把同一组闸门拆成两个 `-j 5` 批次并排跑，一个跑某棵树，一个跑它分出来的那个提交，两边承受的是同一份负载（10 核；每轮负载均值的中位数 28–59，峰值 40–111）：三轮里 m2b、m3、m4 每一轮都在两边一起变红——m2b 和 m3 的服务端在第一行日志之后 136–140 秒和 77–83 秒还没到 `Done`（有一次 m2b 在 138 秒到了，但已经来不及收到 stop），而上限是从启动算起的 150 秒和 90 秒；m4 自己的 stop 投喂器在启动后 150 秒就不再等待，把 `stop` 写进一个还没到 `Done` 的启动过程，控制台把它丢掉了（"An unexpected error occurred while trying to execute that command"；`run/lib.sh` 里的 `server_ready` 正是为这种情况写的，而 m4 没有用它）。在负载均值 44–163 下完整跑一遍 `-j 5`，m8、m17、m18、m40 也因为同一类超时变红。唯一的性能断言 `check_kept_up`（玩家在线期间原版打出的 "Can't keep up!"）同样量到的是机器：负载高的服务端会在玩家进服后一到六秒打出一次，落后 2.0–3.6 秒。把 m12–m16 也按同样的方式拆成两批并排跑（每轮负载中位数 23–39），m12 在三轮里两边每轮都因此变红，m15（之后已删除：它的每项检查 m16 都做）在两边各有两轮变红；在旁边同时跑完整测试套件的 `-j 5` 批次里，变红的是 m12 和 m16。（这几轮跑在合并基底上。）负载下并行跑出来的红闸门，在读过它日志里的启动耗时之前，对内核什么也说明不了。时钟还会按日期出问题：游戏的 log4j 配置在午夜轮转 `logs/latest.log`，有 11 个闸门读这个文件；m9 有一次变红，就是因为它的会话跨过了午夜，它要找的那行资源重载日志被轮转进了归档文件。闸门还必须只读自己这次运行写下的东西：它的日志在 `build/` 下用固定的名字，没有运行的步骤什么也不写，而 `check` 分不清这次的日志和上一次的——gate-m17 就曾在第一次安装因下载失败的一次运行里打出 18 行 PASS。`lib.sh` 的 `discard_earlier_run` 会在闸门写任何东西之前删掉上一次运行留下的 `build/<前缀>*` 文件；gate-m17 的 U 阶段有意拿一份旧安装的副本当目录，所以“这次安装自己的文件”只有在它和旧文件不同、或者带着这次运行写下的 `.pins` 戳时才算数（`run/compat/test_gate_own_files.py`）。目前只有 gate-m17 调用它（§19）。

| 闸门 | 断言内容 |
| --- | --- |
| m0 | 构建、整个测试套件、`--scan`、游戏链接检查（`GameLinkCheck`：基底、载体和内核游戏侧按一次启动组装起来，0 处违规）、发现对照基准、工具自测、`installerTest`、传输测试套件 |
| m1, m3 | 零 mod、不跑真正的生命周期时，基底能到达 `Done`；NeoForge 的基线 + 一个真实的 `@Mod` |
| m2, m2b | 一个真实的 Fabric mod，然后是完整的 fabric-api，全程没有 Fabric Loader |
| m4, m4-canary, m7-neo | 真实的 Fabric 和 NeoForge mod 同在一个服务端，通用 jar 被仲裁给一个生态；纯 NeoForge jar |
| m8, m10 | 多加载器的 `pack.mcmeta` 分段不会删掉或弄坏一个包 |
| m9, m27 | 客户端带着 97 个 jar 的整合包进入世界并干净退出；新渲染出的一帧非黑画面 |
| m11 | 专用服务器上一组由配置驱动的 mod |
| m12–m14, m16 | 客户端↔服务端走真实 socket；Paper 反作弊；纯 Fabric 服务端；NeoForge 的登录/配置阶段握手与按世界的 SERVER 配置同步 |
| m17 | 安装器：它写出的版本配置按启动器的方式启动、它携带的链接检查 jar、带缓存和离线的重装、拒绝旧安装（对照 N），以及 U 阶段——在真正的 v0.3.1-beta2 安装器布置出的安装上升级：恰好删掉没人再用的东西（`-Dforbric.installerCleanup=off` 作反向对照），仍在用旧文件的版本配置保住它们，升级后的安装能进世界 |
| m18, m19, m20 | 跨生态在场；内嵌库只初始化一次；玩家能得知未满足的依赖 |
| m21, m26, m28, m29 | 初始化生命周期送达 NeoForge mod，它们延迟的任务真的运行；客户端注册事件，以及客户端对被拒绝的 MinecraftForge mod 的询问；NeoForge 配置 + 实时文件监视器；MinecraftForge 独占 mod 被点名拒绝，专用服务器因此停止 |
| m22, m23 | 内核 jar 被替换后仍能正常退出（客户端 JVM 从自己启动起有 `M22_READY_SECONDS`（600 秒）进入世界；启动脚本在它之前跑的 Gradle 构建单独计时、单独设上限；负对照：客户端 JVM 一启动就被暂停，以及整合包里唯一的世界读不出来）；鞘翅飞行 |
| m24, m24b, m30 | 一个失败的 mod、一个元数据读不出来的 mod、一个部分失败的 mod，在每个呈现面上都有归因；mod 在加载时抛异常，服务端像原生 NeoForge 那样停止 |
| m24c | 写进 `forbric-disabled.txt` 的 jar 谁都不加载，并在加载报告里点名；服务器对崩溃嫌疑提示只写日志 |
| m24d | 同样的停止发生在客户端，三条路径各测一遍，最后都是 NeoForge 自己的错误报告（它会在桌面上打开客户端窗口） |
| m25, m31, m32 | NeoForge 的生物群系和结构修改器；零 mod 时世界生成与纯原版服务器一致；移除一个 mod 后存档仍能打开 |
| m33, m39, m40, m52 | Fabric 与 NeoForge 之间的物品/流体/能量传输；漏斗向 Fabric 存储输送 |
| m34 | ≥ 7200 s 有玩家在线的模拟 soak 测试，带留存检查；全程在同一个客户端 JVM 里，反复保存、退出、再进入世界。玩家是生存模式玩家，由控制器设成无敌并处于飞行状态；遥测里每一条 `join` 和 `sample` 行（会话在世界里时每秒一行）都带着服务端和客户端各自的游戏模式，写下时就必须是 `survival`（`SoakPlayer`），运行结束后 `soak-run.py` 再核一遍；这些行里还有主世界的天气、雨是否落在玩家身上，以及玩家的生命值和饥饿值。每个已审查的留存根在原生上的复现证据由闸门自己取得（`retention-control.py`；证据缺失、过期或读不出来时重新测）。这项测量要启动一个原生 NeoForge 服务端镜像（`build/native-controls/native/neo`），而闸门里没有任何东西会安装它：没有它，闸门立刻停下，并给出要跑的命令 `run/compat/native-controls.py prepare --family neo`。`M34_FIXTURE` 可以指定默认 97 个 jar 的整合包以外的包。它目前的状况见 §19 |
| m35–m38, m42–m46, m50, m51, m53 | 逐个功能面的行为：mixin 结果、实体回调、附魔、coremod 一致性、方块破坏与战利品、交互、日常操作、存根重新绑定、加载谓词、提示框、加宽的 `NEW` 锚点 |
| m54 | NeoForge mod 在游玩阶段发给服务端的包能送到：装着 fabric-api 的 Carry On 用真实的键盘和鼠标输入搬起并放下箱子和猪；同样的运行关掉修复后必须什么都搬不起来（第三方 jar：`M54_CARRYON`、`M54_FABRIC_API`） |
| m55 | 一个 Fabric mod 用原版方法刷新搜索树之后，创造模式物品栏的搜索仍能搜到物品；以界面自己的物品网格为准 |
| m56 | 不装 Mod Menu 时，Fabric mod 的配置界面能从内核 Mods 界面的 Config 按钮打开（自己的入口点、别的 mod 代供的工厂、两个被 jar 带在里面的 mod——其中一个挂在它声明的标题下，位置读自界面自己的列表控件），通用 jar 的 NeoForge 界面、游戏的选项界面和 NeoForge 自己的设置（这一行名为 `NeoForge`，因为这一组里有 NeoForge mod 才列出）也能打开，全部经由游戏自己的键盘和鼠标处理器驱动（方向键、单击、双击）；`-Dforbric.modMenuStandIn=off` 必须让 Fabric 金丝雀的按钮消失；只放 Fabric 金丝雀时 NeoForge 行必须不在。装了 Mod Menu 时（必需：`M56_MODMENU`/`M56_FABRIC_API`，默认 `run/modmenu/`，缺了就 SKIP-FATAL），Mod Menu 的 API 对通用金丝雀答出 `fabric.mod.json` 的名字和描述、并建出 NeoForge 的界面（没有打开它的列表界面），游戏行由 Mod Menu 自己的工厂回答一次；`-Dforbric.modMenuForeignScreens=off` 是这一阶段的对照。金丝雀从 `canary/modmenu-config` 构建 |
| m57 | NeoForge 游戏上的呼吸、溺水、伤害和液体，对照原生 NeoForge：专用服务器装 NeoForge 金丝雀，跑 53 个场景（NeoForge 的呼吸和溺水监听器在三个优先级上、水下呼吸、只有鹦鹉螺之息时在露天、水里和气泡柱里、猪在 NeoForge 自己的液体里溺水、探针的玩家经伤害链溺水、每种液体放下、舀起、倒出）；每一行都对照同一个 jar 在原生 NeoForge 上的结果（`canary/forge-breath-drown/native-reference.json`，三次一致的原生运行，用 `run/compat/breath-drown.py reference` 重新生成） |
| m58 | 标签 `tri-eco-26.2-final` 处的内核（由 `run/old-kernel.sh` 构建）写下的世界能在这个内核上打开，保住它原有的东西，按文件（`run/compat/world-snapshot.py`）和 mod 自己的 API 判定，服务端和客户端各一遍，带反向对照 |
| m59 | 用某个 mod 的 MinecraftForge 构建写下的世界，换成它的 NeoForge 构建打开后，丢的恰好是原生同样替换会丢的东西（`canary/forge-swap/expected-losses.tsv`），没有任何 Forbric 造成的丢失 |
| m60, m61, m62 | NeoForge 基底上的 Fabric 适配在专用服务器里测，各以关掉开关作红对照：fabric-item-api 的伤害处理、BCLib 的标签剪刀、熔炉剩余物（m60）；fabric-block-api 和 Create Fly 在邻居变化时的流动否决（m61）；Carpet 的 34 项行为检查（m62） |

- **兼容性批量测试。** `run/compat/PROTOCOL.md` 是一套流程：在一台 Windows 机器上通过安装好的版本配置运行随机/热门的 Modrinth mod 组合（`push-and-run.sh`、`win/*.py`、`pick_mods.py`、`evidence.py`），另有静态工具（`abi-audit.py`、`field-drift.py`、`fapi-usage.py`、`hook-worklist.sh`、`repair-drift.sh`、`control-diff.sh`——同一批 Fabric mod 分别跑在原生 Fabric 和 Forbric 上做对比）。
- **CI**（`.github/workflows/build.yml`）：`build` 作业先自举，再构建 `forbric-loader/`（它会和那个目录一起在第 5 阶段删除）。`kernel` 作业（JDK 21，没有游戏文件）在 `forbric-kernel/` 中运行 `./gradlew build -Pforbric.skipBaseline=ci-unstaged`：编译启动侧，运行不需要游戏文件的单元测试。没有游戏文件时约三分之一的测试会跳过，跳过的集合必须与 `src/test/skip-baseline/ci-unstaged.tsv` 逐行一致（`skipRatchet`、`tools/junit_report.py`）：新开始跳过的测试会让作业失败，不再跳过的行必须删掉。运行页面会显示测试数 / 实际执行 / 跳过数和最常见的跳过原因，JUnit 报告作为 `kernel-test-results` 上传；基线可以用该产物里的 `skips-actual-ci-unstaged.tsv` 或 `-Pforbric.writeSkipBaseline` 重新生成。`kernel-prepared` 作业（JDK 25）先在 runner 上用 `tools/dev.py prepare --no-assets` 构建游戏文件（Minecraft 从 Mojang 下载，NeoForge 的产物从它的 maven 下载；NeoForge 打过补丁的游戏、NeoForge 载体、原版参照和 NeoForge 金丝雀在 runner 上构建；只缓存上游下载的文件，派生出的东西一律不上传），再用 `-Pforbric.requireFixtures=staged,game-side,mc-libraries,java-25` 运行同一套测试外加 `transferTest`：除第三方 mod 整合包以外的各类测试夹具在这里都齐全，所以任何其他类别的跳过、或者没有标注类别的跳过，都会在跳过的那个测试上让作业失败。在那里仍然跳过的测试——需要不在本仓库里的第三方 mod 整合包，或需要主动开启——同样由 `ci-prepared.tsv` 卡住（它的产物是 `kernel-prepared-skips`）。之后 kernel-prepared 还在同一批文件上运行四个真实专用服门禁：m1、m36、m46、m53，它们用的 mod 都是从本仓库源码构建的 canary。`development-tools` 作业在 Windows、Linux 和 macOS 上运行 `tools/dev.py tool-test` 和安装器的 `installerTest`（打包的链接检查及其对照）。其余门禁（客户端、第三方整合包、长时间 soak）在开发者的机器上运行；没有任何东西定时跑它们。
### 16.1 以原生游戏为准评判，以及改名实验

测试和闸门证明的是内核做了作者想让它做的事。一个 mod 的行为是否和在它自己的加载器上一样，是另一项测量；每一项针对 mod 行为的修复都要经过三重证明：

1. **合成样本。** 名字毫不相干，经过真正的 Mixin 和 MixinExtras 织入，机制打开和关闭各跑一次（即上面的织入测试）。
2. **改名实验。** `run/compat/rename-mod.py rename` 写出一个 jar，用别的名字做原 mod 做的事：mod 根包下的每个类都挪到另一个包名和类名下（引用、描述符、签名、注解、Mixin 目标、MixinExtras 定义、refmap 和类名字符串都跟着改），它的 mixin 配置、refmap 和访问加宽器换成别的文件名，它的 mod id 在元数据、清单、服务文件和 jar-in-jar 元数据里出现的地方都换成别的 id（只用字母：Forge 的 Mixin 在给合并成员命名时会去掉 mod id 里的数字）。资源命名空间不变，mod 代码里拿来比较名字的字符串也不变；针对这个 mod 编译的探针或附属 mod 跟着一起改（`--dependent`）；按名字和摘要钉住的内嵌 jar 会重新钉住。`verify` 用 `javap` 把改名后的 jar 读回来，检查它是纯粹的改名；`compare` 把改名 jar 的一次运行和原 jar 的一次运行并排——`-Dmixin.debug.export=true` 普查、`Mixing … into …` 行、内核的 `[Forbric/…]` 行和兼容性报告、探针文件——把新名字换回旧名字，列出每一处差异。剩下的差异只是原 jar 跑第二遍也会出现的噪声（时序、出生点、列表顺序），或者由新 id 的形状结构性地带来的（只有带 `-` 的 id 才有的下划线别名行），修复才算通过。按字面 id 查找自己的 mod，改名时保留 id。`ModRename.java` 是其中的 ASM 部分。
3. **原生对比。** 同样的 mod 在原生 Fabric Loader 0.19.5 和原生 NeoForge 26.2.0.93（第 4 阶段之前还有原生 MinecraftForge 26.2-65.0.1）上运行，逐个注入器比对：每个注入器落在哪条指令上（导出普查，以及落点前后的指令）、它所在的方法在游戏里是否运行（调用者，以及内核的 uncalled 表）、游戏内探针报告了什么（每帧的次数、数值、截图），以及警告。同一条指令、在同样的执行里运行、效果相同，才算等价；其余的要么是点名的缺口，要么附有“没有任何结构性触发条件能弥补”的证明。这套逐 mod 的工具放在开发者的机器上，不在仓库里；`rename-mod.py census`/`compare`、`run/compat/control-diff.sh`、`run/compat/native-controls.py`（原生 Fabric 和 NeoForge 两臂，对照从有戳的暂存目录启动的 Forbric 臂；原生 MinecraftForge 只作为一个安装保留，`prepare --family forge`，供 gate-m59 的替换对照和 gate-m57 的参照使用）和 `run/compat/breath-drown.py`（gate-m57 的原生参照：它自己启动原生服务端，只有每个加载器的三次运行在所有存下的字段上都一致时才写出参照，不一致就停下并列出差异）是仓库里的部分。

最近一轮的结果见 §19。

## 17. 系统属性

在 JVM 上用 `-D` 设置。安装好的版本配置一个也不设。`src/main` 和 `src/runtime` 中有 507 个不同的 `"forbric.*"` 字符串字面量，其中 86 个是已退役的名字（`ForbricSwitches.RETIRED`：设置它们什么都不改变，只记一条 WARN 说明原因，所有 MinecraftForge 开关都在其中）；改过名的开关旧名字仍然有效，并记一条 WARN（`ForbricSwitches.RENAMED`）；几乎每项修复都有一个 `-Dforbric.<name>=off` 开关，关掉时会记一条 WARN，说明失去了什么。这些开关是给二分排查和闸门的负控制用的。开发者常用的有：

**策略与报告**

| 属性 | 作用 |
| --- | --- |
| `forbric.compatibilityPolicy` | `ask`（默认）、`continue`、`strict`；其他任何值都按 `strict` 处理 |
| `forbric.dependencyDialog` | `on`（默认）、`off`、`dryRun` |
| `forbric.dialogLanguage` | 强制指定对话框的语言（如 `ja`） |
| `forbric.loadReportRewrite` | `off`：以第一次写入的 `load-report.txt` 为准 |
| `forbric.crashAnalysis` | `off`：不生成 `crash-analysis.txt` |
| `forbric.debug` | 启用 `ForbricLog.debug` 的日志行（以及每个位置第一条 `Caught.expected` 日志） |
| `forbric.caught.printedPerSite` | 同一位置的同一个被吞下的失败打印多少次后只计数（默认 20，§12.5） |
| `forbric.caught.file` | 把每个被吞下的失败位置及其次数也追加写进这个文件；`FORBRIC_CAUGHT_FILE` 作用相同，闸门设的就是它 |

**仲裁与顺序**

| 属性 | 作用 |
| --- | --- |
| `forbric.multiLoaderPreference` | 单个 jar 内的生态优先顺序，默认 `neoforge,fabric`（其中的 `minecraftforge` 会被警告并忽略） |
| `forbric.dupeIdPreference`, `forbric.nestedDupePreference` | 顶层 / 内嵌重复项的跨 jar 优先顺序 |
| `forbric.modOwner` | `id=loader,…` 形式的锁定；也可用 `<rundir>/forbric-mods.txt` |
| `forbric.crossJarArbitration` | `off`：同一个 id 的两个 jar 都会加载 |
| `forbric.nestedRequirements` | `off`：`minecraft`/`java` 范围不包含本游戏的内嵌 Fabric mod，或和 Fabric Loader 更优先的 mod 共用一个 id（provides 也算）的内嵌 Fabric mod，照样加载；`off:<id>,…`：只豁免这几个 id，它们照样加载，也不再把对手挤掉 |
| `forbric.arbitrationMaxNodes` | 选择器的工作量上限（默认 100 000，封顶 1 000 000） |
| `forbric.modOrder` | `name`：按文件名决定构造顺序 |
| `forbric.fabricOrder` | `off`：Fabric mod 按拓扑顺序，而不是按 mod id 顺序 |
| `forbric.fabricMainInConstructor` | `off`：客户端的 Fabric `main` 入口点在 `Minecraft` 之前的窗口里运行 |
| `forbric.eagerLanguageAdapters` | `off`：Fabric 语言适配器在入口点第一次用到时才构造，而不是在 Mixin 之前 |
| `forbric.loaderProbes`, `forbric.crossEcosystemPresence` | `off`：平台探测 / 在场查询按单一加载器的方式作答 |

**Mixin**

| 属性 | 作用 |
| --- | --- |
| `forbric.relaxGuestMixins` | `off`：不放宽第三方配置 |
| `forbric.mixinCompat` | `latest`：所有 Fabric 配置按 Mixin 的最新级别运行，而不是 Fabric Loader 给其 mod 的级别（§7.1） |
| `forbric.captureLanding` | `off`：内核搬到"落进尾部汇合点的调用"之后的 TAIL 捕获，在 0.10.0 以下不再得到落脚的 `NOP`，0.9.2 下 Mixin 会跳过它（§7.1） |
| `forbric.lateInjectionIsolation` | `off`：可选 mixin 里的 MixinExtras late 注入器失败时，按上游行为把整个目标类原样交回（§7.2）；开着时，如果 guest 在安装之后启动了更新的 MixinExtras，也会走同样的路径，日志里会说一次 |
| `forbric.relaxedMixinVerifyRollback` | `off`：关闭 `preApply` `ClassNode` 快照以及放宽 mixin 压下失败后的 `postApply` `BasicVerifier` 孤立坏方法剪除/整类回滚（§7.2） |
| `forbric.skipMissingMixinConfigs` | `off`：classpath 上不存在的声明 mixin 配置资源不再跳过，直接交给 Mixin（§7.1） |
| `forbric.relaxMixinOverwrites` | 要放宽的配置，csv（支持 `*` 通配） |
| `forbric.mixinDiagnostics` | 保持注入要求严格，让每一处不适配都暴露出来 |
| `forbric.mixinFit` | `strict`：连 `PARTIAL` 的 mixin 也丢弃 |
| `forbric.mixinFit.liveness` | `off`：位于无人调用的方法上的注入器也算已解析 |
| `forbric.mixinFit.nativeAbsent` | `off`：mod 自己的平台也没有的注入目标重新算作缺失的锚点 |
| `forbric.mixinFit.nativeAbsent.base` | `<摘要>`：让 `native-only-methods.txt` 改为信任这个基底成员摘要，而不是表里记录的那个（测试里的夹具游戏用） |
| `forbric.mixinOverlapLint` | `off`：启动时不报告跨 mod 的 mixin 重叠（§7.6） |
| `forbric.guestMixinAdapter` | `off`：不做推导出来的丢弃，只用手写清单 |
| `forbric.mergedBaseCompat` | `off`：去掉内置的不兼容清单 |
| `forbric.disableMixinConfigs`, `forbric.enableMixinConfigs` | 要禁用 / 强制启用的配置，csv |
| `forbric.suppressMixins`, `forbric.keepMixins` | 要丢弃 / 保留的 `config:Mixin`，csv |
| `forbric.lateMixinJudgment` | `off`：配置插件添加的 mixin 在 Mixin 第一次读到时不评判 |

**原生等价机制**（§7.4.1、§6；每个设为 `=off` 关掉一个，并记下失去了什么）：`forbric.nativeOccurrences`、`forbric.addedCallOccurrences`、`forbric.nativeSliceOccurrences`、`forbric.returnOrdinals`、`forbric.shiftedPoints`、`forbric.vanillaEarlyReturns`、`forbric.mixinStubRebind`（及 `.renamed`）、`forbric.mixinTwinRebind`、`forbric.renamedBodyEdges`（及 `.pieceReturns`）、`forbric.splitBodyEdges`、`forbric.nativeCallInlining`（及 `.registeredMixins`）、`forbric.operationSeams.additions`、`forbric.mixinFieldInitialisers`、`forbric.expressionThunks`、`forbric.carrierDecisions`、`forbric.carrierGuardedPoints`、`forbric.carrierDefaultChains`（及 `.wrap`、`.viaStub`）、`forbric.carrierHelperResults`、`forbric.carrierReturnedCalls`、`forbric.carrierMethodReferences`、`forbric.replacedDecisionValues`、`forbric.nativeDecisionIsland`、`forbric.placementCallWitness`、`forbric.nativeValueStores`、`forbric.nativeConsumerStores`、`forbric.nativeDeadValueConsumers`、`forbric.nativeLocalPins`、`forbric.nativeLocalMaterialization`、`forbric.capturedLocals`、`forbric.localRanges`、`forbric.tailLocals`、`forbric.scopedClearRelay`、`forbric.uncalledDecisionEntries`、`forbric.uncalledValueRelay`、`forbric.mixinAsideMarks`、`forbric.mixinPrivateDefaults`（第三方 mixin 里会在运行时遮住 NeoForge 接口默认方法的私有方法被改名，`MixinPrivateDefaultCollision`）、`forbric.lambdaShapeEvidence`（`LambdaShapeEvidence`：Fabric mod 那套游戏里 lambda 有、而基底不再给的形状，handler 适配器把 handler 当作为某个活着的 lambda 写的之前，需要这份证据）、`forbric.postMixinFixups.nativeDelegation`（mixin 自己的平台已经委托的地方，委托构造函数重放让路）、`forbric.vanillaMemberTwins`（及 `.stripAddedFinal`、`.builderCtors`；`VanillaMemberTwinInjector`：原版有、基底没有的成员，从原版参照加回去，以及剥离载体新增 `ACC_FINAL` 与合成 `$Builder` 构造器）。

**诊断与测试驱动**

| 属性 | 作用 |
| --- | --- |
| `forbric.clientSmoke`（+ `clientSmokeWorld`、`clientSmokeReadyTicks`、`clientSmokeDisconnectTicks` 等） | 无人值守的客户端运行：进入世界、停留、离开、退出；闸门的演练开关 `clientSmokeMultipart`（+`Types`）和 `clientSmokeTooltipEvent` 只是测试驱动 |
| `forbric.definedClassEvidence` | 存放每个已定义类的内容寻址记录的目录 |
| `forbric.traceClassDefine` | 二进制类名的 csv；每个类第一次被定义时记下调用栈 |
| `forbric.tickSampler` | `off`：不对服务端 tick 耗时采样 |

**部分修复开关**——`forbric.arbitratedAwayEntrypoints`、`forbric.graphicsBootstrappers`、`forbric.channelDeclarationsOnce`、`forbric.creativeTabEcosystemOrder`、`forbric.glideFreshEquipment`、`forbric.staleWatchGuard`、`forbric.commonNetworkInterop`、`forbric.customPayloadInteropSeam`、`forbric.playPayloadFallThrough`、`forbric.chunkExecutorGuard`、`forbric.transferBridge`、`forbric.hopperFabricStorage`、`forbric.earlyConfigs`、`forbric.fabricHooks`、`forbric.fabricImpl`、`forbric.kernelBundledFirst`、`forbric.modDataPacks`、`forbric.modMenuStandIn`、`forbric.ownFluidTypeClauses`、`forbric.emptyFluidTypeTracker`、`forbric.supersededMixins`、`forbric.neoScanData`（`ModFileScanData` 索引，§4.1）、`forbric.modFilePerJar`（§4.1）、`forbric.neoConditions.fabricPacksOnly`（§9.4）、`forbric.fatalErrorWindow`（§3.2）、`forbric.mixinPluginDefaults`（§7.2）、`forbric.modClassOrder` 和 `forbric.enumExtensions.unassigned`（§5.2）、`forbric.deferredStateCaches` 和 `forbric.fabricRegistryWindow`（§3.4）、`forbric.earlyModListContainers`（§3.2）、`forbric.gameLibraryManifestMixins` 和 `forbric.isolateForeignBridgeServices`（§4.1）、`forbric.foreignShimRegistries`（及 `.onDemandBind`，§3.4/§5.1）、`forbric.portingLayerMethodMerge`（及 `.ctors`，§6）、`forbric.lateReloadContext`（§9.4）。

**NeoForge 基底上的 Fabric 适配**（§6；各自恢复 mod 在原生 Fabric 上的行为）——`forbric.itemDamageHandler`、`forbric.shearsRelayMobs`、`forbric.fluidReactionNeighbourChange`（及 `.head`）、`forbric.featuresPerStepRefresh`、`forbric.particleViewDetach`。

**安装器** —— `forbric.installerCleanup`（`off`：升级时什么都不删，§13.2）；`forbric.dialogLanguage` 也决定安装器的语言。`forbric.launchInputCheck=off` 只对启动输入发出警告（§3.2 第 0 步），对旧安装永远不放行。

## 18. 不变量

违反其中任何一条，故障通常都会在离原因很远的地方冒出来。

1. **引导代码不直接引用任何游戏类型。** 它通过字符串访问游戏侧，所有这类字符串都在 `KernelRuntimeClasses` 里。跨边界共享的一律是 `ALWAYS_PARENT`；游戏侧的一律是 `ALWAYS_GAME`。每个 JVM 中每个类只有一份。
2. **`MIXIN` 是末端阶段。** 没有任何东西通过 `TransformChain` 注册到它里面；Mixin 拿到的是 Mixin 前的字节；Mixin 后各阶段的顺序是固定的。
3. **加载器身份在第一个类到达 Mixin 转换器之前就已存在。** Mixin 在它转换的第一个类上构造所有第三方配置插件，而插件会在 `<clinit>` 里读 `FMLPaths`/`FMLLoader`。
4. **一个注册窗口，一次冻结。** 内容注册发生在 `unfreeze` 和 `closeRegistrationWindow` 之间；客户端会为自己的入口点重新打开一次，然后重新冻结。
5. **要么生命周期触发点完成重定向，要么内核不启动。**
6. **游戏总线在各初始化阶段之前启动；负载阶段在这些阶段之后关闭。**
7. **仲裁只决定一次。** 预扫描得出的方案由两次发现共同使用；后续各轮只做核验，绝不重新选择。选择的上限按工作量算，不按时间算。
8. **修复一旦停用，就会明说** —— `AnchorSet`/`AnchorLedger`、每个开关一条 WARN。
9. **归因从不改变结果。** 错误处理器和报告只做记录；Mixin 的决定和 mod 的失败都保持原样。`CompatibilityDecision` 从不退出 JVM；只有启动边界才会退出。
10. **任何带有 Mojang 或 NeoForge 字节的东西都不提交、不分发。** 游戏侧以 `compileOnly` 方式链接暂存的 jar；这些 jar 由安装器在玩家的机器上构建。
11. **没有静默的 catch。** 每个 catch 要么重新抛出，要么上报给 `Caught`（§12.5）；让内核吞下失败继续运行的单测会失败，除非它用 `@ExpectCaught` 说明。
12. **修复不认名字。** 触发修复的是形状——字节码、描述符、继承与接口关系、契约、事件是否投递——绝不是 mod id、mod 的类名或包名、jar 名、mixin 配置名、mixin 类名、handler 名、`@Local` 或 `@Share` 名、mod 的实现类（fabric-api 也是 mod：可以调用它的公开 API，不能点名它的实现）、只针对某个 mod 的字节码模板或方法体哈希。具体 mod 是样本和测试用例，从不是条件（§16.1）。
13. **加载失败会停止。** NeoForge mod 在游戏加载时抛异常，启动就带着 NeoForge 自己的错误停止，和原生 NeoForge 26.2.0.93 一样；除了 NeoForge 的“Config loading”，没有哪个阶段兜住它继续运行（§3.4）。Fabric `preLaunch` 入口点和冻结点被移走后在那里抛异常的 Fabric 注入也仍被兜住（§19；第 4 阶段记录里 STOP 的未决事项 2）。抛异常的 Fabric `main` 入口点也会让运行停止，和原生 Fabric 一样，但专用服务器的退出码是 `1`，原生 Fabric 是 `0`（两边都不会创建世界；第 4 阶段的记录，D87(e)）；这个差异尚未解决（§19）。
14. **MinecraftForge 只被拒绝，从不加载。** jar 只由 `LoaderHalfJudge` 按字节判断，被拒绝的 jar 的认领从不是一个生态，也从不被当成库；这个内核拒绝在旧安装的游戏基底上启动（§5.3）。

## 19. 现状与已知边界

- **仅支持 Minecraft 26.2**，以 Mojmap 为恒等命名空间。没有重映射步骤：针对其他命名空间编译的 jar 不做转换（`kernel/mapping/` 是从焊接方案沿用过来的，不在启动路径上）。
- **NeoForge 自己的游戏，Fabric 适配在上面。** 基底就是 NeoForge 按自己的方式构建的 NeoForge 26.2.0.93 打过补丁的游戏；NeoForge mod 碰到的正是它的原生游戏，内核对它的每一处改动，要么是把 Fabric mod 适配到 NeoForge 挪动了原版代码的地方（§6、§7.4），要么是恢复 NeoForge 重新编译时丢掉的原版行为（世界生成、`System.out`、`writeByte`）。MinecraftForge mod 被拒绝（§5.3）；MinecraftForge 的任何东西都不运行。没修复的会被报告：`FieldDriftAudit`、`AbiLinkAudit`、§7.3 的 mixin 结论和锚点普查。
- **`PARTIAL` 的 mixin 默认应用** —— 宁可保留只应用了一半的结果（并让它可见），也不丢掉还能工作的钩子。
- **一个类，一份副本。** 同一个 mod 的两个生态构建相互竞争时，只有一个胜出；落败的生态看到的是在场别名，而不是该 mod 自己的平台胶水代码。
- **靠实测，不靠承诺。** `MOD_TEST_FAILURES.md` 记录了针对 2026-09-26 的 `main`（`11ca1ffa`，在合并基底上）的逐 mod 测试（每个 jar 只带上它必需的依赖单独运行，进入世界、截图、退出），用的是三组全新随机抽取的 Modrinth mod：平均 89.0% 加载时没有失败行（91.8% 进入了世界；79.1% 在加载报告里没有任何 DEGRADED），同一批 jar 在发布版 v0.2.0 上是 80.5%。这次批量测试还没有在 NeoForge 的基底上重跑。
- **第 4 阶段的实测**（移除 MinecraftForge；每个数字及其日志都在 `forbric-kernel/run/compat/reports/2026-10-30-forge-removal-baseline/`，只有在 `6184f46b` 本身（2026-11-21 落到 `main` 上的那个提交）和它之后的 `bafdbdc8` 上测的除外：一个提交装不下对它自己的测量记录，这些日志保存在仓库之外）：拒绝规则在 1,953 个不同的本地 jar 上拒绝了 90 个，逐个人工核对，0 个误拒；C5 结束时（`394b8804`，不用判定缓存，不含 soak）的完整闸门批量运行除 gate-m0 外全绿，gate-m0 只因三个丢失的 LiquidBounce 夹具变红；在落地的那个提交上以同样的方式跑的那一次，结果也是这样：59 个闸门绿，gate-m0 只红在缺夹具的那一行上，gate-m17 在批量运行里就是绿的（164 项检查），没有任何一个闸门里内核吞下过失败，这也是在现在这份 `run/lib.sh` 和现在这个 gate-m17 上跑的第一次完整批量运行（它之前的那一次，是 C6 验收重跑时在 `ce423a9d` 上的：58 个闸门绿，gate-m0 以同样的原因变红，gate-m17 在批量运行里是红的——它从 Mojang 的下载慢到几乎不动，被手动结束；之后单独跑 gate-m17 是绿的，164 项检查）。在落地的那个提交上，单元测试套件的情况见 §16，`integrationTest` 只红在同样那五个缺夹具的测试上，别处不红，CI 在这个提交上跑过两次，六个作业两次都全绿：一次在 `ci/remove-forge-stage2` 分支上（这个提交先到那个分支、后到 `main`），一次是推送之后在 `main` 上；soak 没有在这个提交上重跑（见下一条）。最近的一次批量运行是在 `bafdbdc8` 上以同样的方式跑的（落地那个提交的内核，加上帧重算器的改动，见下文）：58 个闸门绿，gate-m0 红在缺夹具的那一行上，gate-m17 在批量运行里是红的，红在没有下完的下载上（它的安装器从 NeoForged 的 maven 下载时超时）；之后单独跑 gate-m17 是绿的，164 项检查；没有任何一个闸门里内核吞下过失败。在这个提交上，单元测试套件的情况见 §16，`integrationTest` 只红在同样那五个缺夹具的测试上，别处不红；CI 在它之后的那个提交 `9a3cc817` 上跑过，六个作业全绿（两个提交只差本文和它的英文版）；soak 没有在这里跑过。另外测到的还有：对照原生 Fabric 的纯 Fabric A/B 没有发现合并基底没有的 Forbric 独有差异，原生 NeoForge A/B 3 个全过；旧内核写下的世界完整打开（gate-m58），一个 mod 从 MinecraftForge 构建换到 NeoForge 构建只丢原生替换也会丢的东西（gate-m59），零 mod 世界生成与原版一致（gate-m31），漏斗向 Fabric 存储输送通过（gate-m52）。
- **两小时的 soak（gate-m34）在它的默认夹具上没有通过过**（记录见该目录下的 `stage4-c6-accept-mac.md`、`-ev-native.md`、`-accept-rerun.md`、`-m34-nojm.md`）。默认的 97 个 jar 的整合包上，从来没有记录到过一次发布级通过：JourneyMap 6.0.1 自己的 `MapRenderer` 以相反的顺序拿两把锁，把客户端锁死——在 `ce423a9d` 上的生存模式 soak 跑到 598 秒时出现；2026-09-24 在原生 NeoForge 26.2.0.88 上测到过（装的 mod 只有 JourneyMap 和一个负责传送的驱动），没有在 26.2.0.93 上重测。有记录的两次通过，用的都是去掉 JourneyMap 那个 jar 的同一个包（96 个 jar）：一次在合并基底上，2026-09-24（`COMPATIBILITY_IMPLEMENTATION.md`，运行 162f7bcf）；一次在 NeoForge 基底上，也是那里唯一的一次，在 `43efbd92` 上用 `M34_FIXTURE` 跑出来。后面这一次：RELEASE_PASS，有玩家在线的模拟 7,241.8 秒，19 个会话，全部 7,124 条 `join` 和 `sample` 行里服务端和客户端的玩家都是生存模式（遥测一共 7,698 行，其余的行不带游戏模式），内核没有吞下任何失败，下了一场约 12.7 分钟的雨（其中 122 行雨落在玩家所在的位置）而没有崩溃；切掉已在原生上复现的 Unlit Campfire 那个留存根之后，19 个已停止的服务端里还有 3 个没被回收，都是被 mod 自己保存的状态拿着。C6 验收的第一次 soak（`df1e5a13`，创造模式玩家，默认包）在第一场雨开始时结束，那时它的 JVM 已经启动 4,610 秒（按 soak 遥测的时钟约 4,554 秒）：EnhancedVisuals 的下雨效果要从它的客户端从没加载过的贴图变体里取（见下文），原生 NeoForge 26.2.0.93 上同样崩溃，soak 的玩家也因此改成了生存模式。`43efbd92` 上这次通过说明不了的：雨是服务端的读数（没有任何东西记录客户端画了什么）；没有打雷，也没有“进入世界时雨正落在玩家身上”的情况，而装了 EnhancedVisuals 时后者在原生上同样会崩；玩家是无敌的，所以伤害和饥饿方面什么也没说明；只跑了一次，只在 macOS 上；原生 NeoForge 装同一个包时是否同样留下这三个服务端，没有测；堆最高用到 4 GiB 上限里的 3.76 GiB，每个会话 GC 之后的底线大约上涨 0.07 GiB，所以更长的 soak 能不能撑住并没有得到证明。
- **发布流程演练过，还没有真正跑过**（§13.3）。演练做到上传之前为止，在 `df1e5a13` 上做过一次（记录见 `stage4-c6-accept-mac.md`），在落地的那个提交上又做了一次，每一步的判定都相同：要求跳过某个闸门的发布验收会被拒绝；只跑了 gate-m0 的那次验收被记为未通过（gate-m0 红在缺夹具的那一行上，其余 60 个闸门没有跑），`releaseAssets` 拒收它的证据；换成一个能通过的替身验收后，`releaseAssets` 写出清单和 15 个 jar，发布出来的内核 jar 与证据里记下的那个逐字节相同，按这份清单钉住的精简版安装器从本地的资源服务器装好，悬空引用为 0。落地提交上这次演练的局限：那次安装不是冷装，而是预先放好了东西——下载缓存、工具和 NeoForm 打过补丁的游戏都取自同一提交上 gate-m17 留下的安装；14 个第三方 jar 因为特意让 Maven 连不上，走的是安装器设计好的退路，从发布资源里取——所以钉住的精简版安装器的冷装路径在这个提交上没有测（这个提交上测过的冷装是 gate-m17 的，用的是完整的、没有钉住的安装器）；装好的游戏没有启动；而且这个流程从来没有在一次真正通过的验收上跑过：完整的发布验收没有跑过，只要 gate-m0 还红在丢失的夹具上它也通过不了，`releaseAssets` 接受的那次通过是替身的。
- **原生对比，合并基底上的最后一轮。** 第 4 阶段之前，按 §16.1 的方法（指令级落点、活性、游戏内探针、改名实验）把 27 个 mod 和它们的原生加载器对比：Carpet、Create Fly、C2ME、Lithium（Fabric 和 NeoForge 两个构建）、Physics Mod、Sodium（NeoForge）、Continuity、Iris、Corpse、Shoulder Surfing 加 CustomSkinLoader、fusion、Do a Barrel Roll、Controlify、Just Enough Characters、SpectreLib、Mod Menu、Forge Config API Port、PuzzlesLib、Item Glint Relight、Jade、Essential、fabric-api、Balm、Architectury、Origins Legacy、Better Mount HUD。22 个等价；Lithium（Fabric）和 Forge Config API Port 不等价的原因都已证明无法弥补，Mod Menu、fabric-api 和 Balm 不等价的原因见下文。每个改名实验的结果都和原 mod 相同。这一轮还没有在 NeoForge 的基底上重做；Carpet、Create Fly 的流体反应和 BCLib 在那里由闸门 m60–m62 重新测过，流体中的空气由 gate-m57 对照原生 NeoForge 测过。

**仍然不与原生等价的地方。** 已证明任何结构性触发条件都无法弥补的（证明都保留着）：

- Forge Config API Port 自己的 `config/forgeconfigapiport.toml` 从不写出：读写它的只有这个移植自带的几份载体类副本（`ConfigTracker`、`ConfigurationScreen$TranslationChecker`），它们和 NeoForge 载体里的类同名，永远无法被定义。它的三个选项改为从 `fml.toml` 里的同名项读取。
- 高级提示框（`[1 + 6]`）：这是 NeoForge 原生默认开启的 `attributeAdvancedTooltipDebugInfo` 调试信息，与原生 NeoForge 一致，并非跨生态重复。
- Balm 的作物湿度钩子：载体把湿度判断换成了虚方法 `isFertile` 调用。
- Lithium 的 Fabric 构建：三个漏斗注入器挂不上。NeoForge 把邻居通知挪进了 `markAndNotifyBlock`，查找容器分三步（`ContainerOrHandler`），无法拆成原版的两步（Lithium 自己的 NeoForge 构建也不应用它们）。已证明没有任何结构性触发条件可以闭合，失效的只是漏斗容器缓存这项优化。
- 频道声明（`PayloadInterop` / `CommonNetworkInteropInjector`）：按连接与阶段对 `minecraft:register` 去重（`-Dforbric.channelDeclarationsOnce=off`），过滤掉 NeoForge 以 NUL 分隔频道帧解析出的尾部空路径 `"minecraft:"`，并在 NeoForge 切到游玩阶段后发出阶段边界 `minecraft:unregister` 时先于 Fabric 游玩阶段接收器清理，保证已协商的游玩频道在整个会话期间有效。

已定位、尚未修复的（没有不可能性证明）：

- Mod Menu：`fabricloader` 容器现已报告 `0.19.5`、嵌套的 `mixinextras` 报告 `0.5.5`，与原生 Fabric Loader `0.19.5` 一致（并对 `fabricloader >= 0.19.4` 启用 Mixin 兼容级 `17004`），Mod Menu 不再误报更新提示；容器类型仍保持 `builtin`，因为其代码根路径是内核 jar 而非 mod 资源包。标题界面还多一行 Forbric 自己的品牌行 `forbric-v<版本> (N mods)`，N 是 `mods/` 里的 jar 数（Mod Menu 的数还算上了打包在这些 jar 里的 mod），它让 Mod Menu 那一行上移一格；所有者决定保留。
- Balm 的 `SCREEN_OPEN` 钩子（挂在每次读取 `Gui.screen` 上的修改器）在 NeoForge 载体基底上挂在 3/4 处读取上，与同一基底上的原生 NeoForge 行为一致（载体将其中一次字段读提到了局部变量）。
- fabric-api：`PlayerBlockBreakEvents.AFTER` 在每次方块破坏时干净触发一次，不存在重复或错误路径触发；附魔台的主物品判断走 NeoForge 的 `isPrimaryItemFor`，只证明了它折叠掉的那个析取项等价（游戏内附魔探针与原生相同）；数据生成的 `TagsProviderMixin` 仅在 Fabric 数据生成时相关，当前已正常处理。
- 空气的随机数序列：有氧气加成（水下呼吸附魔，Respiration）的身体在服务端每活着一 tick 就抽一次自己的随机数，原版只在溺水时才抽。NeoForge 的 `baseTick` 一开始就把消耗量 `air - decreaseAirSupply(air)` 交给它的呼吸钩子，而 `OXYGEN_BONUS` 属性大于 0 时 `decreaseAirSupply` 会调 `random.nextDouble()`；原版只在溺水分支里调它（原生 NeoForge 抽法和 Forbric 一样）。空气值和原版相同——消耗量只在身体不能呼吸时才用——但这个实体之后的随机数（移动、声音、粒子）不同。可以用一个取舍来弥补，还没有做，也没有实测：在 `baseTick` 里包住这一次调用，先记下实体随机数的状态、抽值、再把状态恢复，只在钩子真正用到消耗量的地方（事件结束时身体不能呼吸，也就是原版抽值的地方）才像这次调用那样推进随机数。监听器读到的消耗量和 NeoForge 上一样；事件期间没有监听器从实体随机数里抽值时，序列和原版相同。代价：在事件期间从实体随机数里抽值的 NeoForge 监听器，抽到的是消耗量用过的那个值，而在 NeoForge 上是下一个；记下和恢复状态依赖随机数源的具体实现（实体用的是原版的 `LegacyRandomSource`，`nextDouble` 只推进它私有的 `seed`）；从别的随机数源抽值的 `decreaseAirSupply` 重写照样每 tick 都抽。
- 溺水：NeoForge 的呼吸钩子从不广播实体事件 67（客户端不显示那一团溺水气泡），并在服务端为每个气泡从身体的随机数源抽 6 次 `nextDouble`，然后才去向 level 要粒子，而服务端的 level 会忽略这个请求，所以每次溺水之后身体的随机数序列都和原生 Fabric 的不同。原生 NeoForge 也一样；保持原样（这是留给所有者的随机数序列取舍）。
- 经验：`tryDropExperience` 的转接（§7.4.1）会带一条 WARN 拒绝读或改原始抽样、或替换 `popExperience` 调用的钩子，并且只在原生调用方交给提供者的东西能读出来时（一个字段、一个静态字段、一个以常量为参数的静态调用）才为该方块运行；比内核早注册在 `LOWEST` 的 NeoForge `BlockDropsEvent` 监听器看到的是转接前的值。从字节码读出、没有实测：NeoForge 的 `handleBlockDrops` 调用的是 `spawnAfterBreak(…, false)`，所以 Fabric mod 自己的方块如果重写 `spawnAfterBreak`、在 `dropXp` 为 true 时弹经验，就一点都不弹。
- 两个 mod 挂在同一个已没人调用的静态判断方法上的 `HEAD` 钩子（`UncalledDecisionEntries`）会变成载体判断外面的两层包装：运行顺序和原生相反，第一个取消时第二个照样运行（由 `UncalledDecisionTwoMixinsWeaveTest` 钉住；测过的 mod 里没有哪个有两个这样的钩子）。
- 只影响报告、行为等价的噪声：Sodium 的 `WindowMixin` “partial 3/4”，Sodium 与 fabric-rendering 的 `MixinOverlap` R3 警告，Continuity 过时的 “partial (kept)”，Shoulder Surfing 加 CustomSkinLoader 的争用调用点警告，Create 的 `FuelValuesMixin` `SUSPECTED` 和渲染线程上对 `EntityMixin` 的第二次预检。挂在加载器下的 `mixinextras.init.mixins.json`（没有 mixin，只有 MixinExtras 的初始化）在每个包里都会应用，和 Fabric Loader 一样。
- 没有测到的：Controlify 的手柄功能（没有手柄）；Sodium 的 NVIDIA/AMD/Intel workaround 分支（只有 Apple 硬件；两边的代码路径相同）；SpectreLib 下 Fabric 消费者的服务端配置的加载时点（`ServerAboutToStart`，而不是 `SERVER_STARTING`，两者都在世界加载之前；按字节码论证，没有这样的消费者可以实际运行）。
- 有意的差异：真正的 NeoForge 26.2.0.88 渲染 Corpse 的尸体时曾经崩溃（`NoSuchFieldError NeoForgeMod.NAMETAG_DISTANCE`）；`ZeroNameTagMigrationInjector` 先证明这个字段只用来设成 0，再改读 `Attributes.NAME_TAG_DISTANCE`，所以尸体能正常渲染、不显示名牌。

**第 4 阶段以来**（NeoForge 自己的基底）：

- `System.out`/`err` 按原版和 Fabric 的方式包装；原生 NeoForge 不包装。
- 漏斗按 NeoForge 的语义工作；向 Fabric 存储输送时走传输桥（gate-m52）。
- 客户端资源预加载去掉之后（和原生一样），EnhancedVisuals 在客户端初始化期间、第一次资源重载之前，会记 21 行 "Could not find any resources"（它的 20 种视觉效果，其中一种记了两次），CreativeCore 记 "Could not load default style"；原生 NeoForge 26.2.0.93 在同一个位置记下同样的日志（2026-11-20 的原生 A/B：只装 EnhancedVisuals 1.8.29 和 CreativeCore，20 次运行，分 12 组（原生和 Forbric 各 6 种条件），每种条件下原生和 Forbric 的结果都一致）。这些日志并非无害。EnhancedVisuals 只在它为玩家画 HUD 的那一帧才重新加载贴图，而整合包里的 `doEffectsInCreative=false` 让它对创造模式玩家永远不画；于是玩家身上有雨、它的下雨效果第一次触发时，就以 `IllegalArgumentException: bound must be positive` 让客户端崩溃；进入世界时雨正落在玩家身上的话，测过的每种游戏模式都崩了，因为雨中的 tick 排在第一帧 HUD 之前。这是这个 mod 在 NeoForge 上自己的行为，内核在这里没有修任何东西；合并基底的构建在 mod 初始化之前就预加载了资源，所以没有这些日志。
- 合并基底也有的已知缺口：better-nether 只在放置时生效的 `bn_shouldSpreadLiquid`（它的 handler 在方法里面捕获局部变量，所以邻居变化时的包装服务不了它）；挂在 `ItemStack.useOn` 上的 Fabric TAIL `@Inject` 在服务端很可能从不运行，因为 NeoForge 的服务端路径在原版的尾部之前就从 `CommonHooks.onPlaceItemIntoWorld` 返回了（只看了字节码，没有实测）。
- 像原生那样停止，仍未解决的：抛异常的 Fabric `main` 入口点现在让专用服务器以退出码 `1` 结束，原生 Fabric 则以退出码 `0` 结束（两边都不会创建世界；纯 Fabric A/B 里，同样四个 mod 的 Forbric 特征从 `POLICY_STOP:78` 变成 `EXIT:1`，判定不变；要不要保留这个行为是留给所有者的问题）；必需依赖失败的 NeoForge mod 仍会运行它后面的阶段（原生此时已停止启动）；其他加载失败都会停止，但这几处仍被兜住：NeoForge 的“Config loading”监听器、Fabric `preLaunch` 入口点（它的 mod 被标成 FAILED）和冻结点被移走后在那里抛异常的 Fabric 注入（记日志，同一挂点上后面的注入被跳过；第 4 阶段记录里 STOP 的未决事项 2，那里没有实测）；游戏内的停止显示一个消息框，而原生 NeoForge 在游戏窗口里画出错误；崩溃报告的 mod 列表是空的，“Complete loading of N”的数也偏少；在 Fabric `main` 于 `Minecraft.<init>` 里运行的客户端上，数据包注册表声明在冻结之后才处理；NeoForge 的 mod 构造在内核层面分三轮，注册在调用者线程上。这些都由所有者决定，记录在第 4 阶段的记录里。
- 第 4 阶段 C6 验收留下的未解决问题，内核部分，此后已在 macOS 上关闭：装了 Better Nether 26.201.2 时（Windows 上的验收运行），每次客户端启动都记了一条 `Caught` WARN：NeoForge 的 `GameData.freezeData()` 因为一个没人注册的 intrusive holder（`entity.betternether.naga_projectile`）抛了异常，于是 NeoForge 自己的冻结做到一半就停了，`entity_type` 之后的注册表都没冻结；合并基底上的旧内核、落地的内核（`6184f46b`）和 `bafdbdc8` 都记了这条。让这个类提前初始化的是 NeoForge 的属性事件遍历 `ENTITY_TYPE`；现在 Fabric 冻结点之前的冻结会把这个 holder 带过去（§3.4），下面 50 个 mod 测试里装着 Better Nether 的客户端运行都没有这条 WARN；Windows 上没有重跑。在落地的那个内核上，凡是不在 macOS 上的客户端，每次启动都记一条 `Caught` WARN：`[Forbric/Frames] cannot prove a frame repair for com.mojang.text2speech.Narrator`，带着调用栈，两次 `Caught` 汇总里也各占一行：这是在 Windows 上实测的，`6184f46b` 上也一样；Linux 是按 Minecraft 的库规则推断的，那里没有跑过任何客户端；专用服务端不会加载这个类（Windows 上的服务端日志里没有这一行）。它是一条误报。`MergedBaseFrameRecomputer`（§6）会给每个带引用类型栈帧的类重算栈帧；`Narrator.getNarrator()` 里有一个分支构造的是 macOS 上的复述实现 `NarratorMac`，它的父类来自 Minecraft 只在 macOS 的库清单里列出的一个库；在别的系统上，重算器当时走不通这个类的继承链，于是保留交到它手里的字节，并把这次放弃当成一次被吞下的失败上报。在 macOS 上拿掉那个库后复现了（复现时让这个类提前加载，因为缺了那个库的 macOS 客户端还没走到复述功能就结束了）：异常相同，从继承链遍历到类加载器的 24 层调用栈与 Windows 上的逐行相同（Windows 上再往下的 9 层是游戏走到复述功能的路径，macOS 上这次复现走不到那里），交给 JVM 的类与 jar 里的逐字节相同；库在的时候什么都不会被记下。“除此之外没有任何差别”这一点在 macOS 上是实测，在 Windows 上是推断。这一行早于第 4 阶段：背后是两个提交，一个（2026-10-08）让重算器从“只看引用了合并时丢掉的四个祖先之一的类”变成每个带引用类型栈帧的类都看，另一个（2026-10-17）把它的放弃从一条普通警告改成了向 `Caught` 上报，两个提交从 2026-10-23 起就在 `main` 上；那台 Windows 机器上的旧内核比这两个提交都早，所以它的日志里没有这一行；也没有任何一个发布版包含它们。它没有让任何闸门变红：闸门只在 `FORBRIC_CAUGHT_STRICT=1` 时、或者遇到说明实体属性事件没有跑完的那三种消息时（`run/lib.sh` 的 `caught_report`）才会因为 `Caught` 的上报变红，客户端闸门都在 macOS 上跑（那里有这个库），CI 的 Linux 和 Windows 作业不启动客户端。此后重算器已经改过，这个类不再上报。推断某次汇合需要的类型没有类文件时，现在用 `java/lang/Object` 顶替这一次汇合，把推断做完。Object 在这次汇合任何可能的答案之上，所以这样推出来的帧只能说明“没有什么要修”，不能说明“有东西要修”，也绝不写出去。类原样交出去；它声明的每个引用帧都比对到了、并且都接得住推断出来的类型时，不上报：`Narrator` 的帧声明的就是这个接口自己，接口接得住任何对象。下面这些情况仍然上报：有一个声明的帧接不住推断出来的类型；有一个声明的引用帧没法比对（它所在的方法带不可达代码，帧计算会改写这种代码；或者这个帧所在的位置没有任何跳转指向，帧计算在那里不出帧）；帧里声明的类型需要查、却读不到；继承关系成环，或者超过遍历的上限。这些之所以仍算上报，是因为在那里什么都没有证明：一个声明为普通类的帧碰上了顶替值，JVM 的校验器要检查它，同样只能去加载那个缺席的类型。为这次改动实测过的，用的都是在 `bafdbdc8` 上构建的内核。单元测试：对合成的类形状做了 61 次调用，不报的和仍报的形状各用两套互不相干的名字，每个形状同时交给 JVM 自己的校验器（带游戏夹具时是 HotSpot 25，不带夹具的克隆上是 HotSpot 21）：不报的形状在那里都能链接，仍报的都链接失败，只有一个例外，它报的是解析器自己抛了异常；另有一个测试把游戏真实的 text2speech 库按 Windows 或 Linux 启动时的样子交给重算器，不带 macOS 的那个桥：类原样返回，什么都没有被记下，而改动之前的内核在这里上报。普查：把游戏的库按三个操作系统各自的清单逐类交给重算器（用的是 jar 里原本的字节；嵌套的 jar 没有展开，运行中的游戏找得到的一些类型在这里是缺的，所以它报出来的是上限）：三份清单上各报 6 个类，改动之前是 9 个（macOS）、10 个和 10 个；再加上一个 97 个 mod 的包的 jar，三份各报 20 个，改动之前是 33、34 和 34 个——这 20 个里 15 个走的是以前那条上报，一字未改，5 个走的是新的那条，它会点出缺的类型和接不住的帧；一个类都没有改写，没有哪个类是以前不报、现在才报的，Windows 和 Linux 两份清单的结果逐字节相同，`Narrator` 不在任何一份里。macOS 客户端，拿掉桥并让这个类提前加载（就是上面那种复现方式）：什么都没有被记下，交给 JVM 的类仍与 jar 里的逐字节相同，加 `-Dforbric.debug=true` 时有一行说明没有类文件给出 `ca/weblite/objc/NSObject`、没有什么要修；桥在的时候什么都不会被记下，也没有这一行，客户端一直走到声音引擎启动；把落地的那个内核放回同样的布置里，它的那条 WARN 又出现了。在玩家的 Windows 机器上，用的都是隔离的副本：三个 mod 的 push-and-run 37 条断言全部通过，客户端日志里没有任何 `Caught` 行，两次汇总都没有，而落地的那个内核在这里是 1 处失败、1 个位置；加 `-Dforbric.debug=true` 再跑一次，上面那一行出现了一次；把落地的那个内核换回这份副本，那条 WARN 和两次汇总都回来了；玩家的 14 个 mod 连同它们的配置，从装好的版本 profile 启动到标题画面、再从那里退出，最后是 `1 failure(s) caught at 1 site(s)`，就是上面 Better Nether 的那一条，而落地的那个内核在同一份副本上以同样的方式启动，最后是 2 处失败、2 个位置。去掉时间、地址和行号之后，每一对运行的 WARN 和 ERROR 行只差 Narrator 的那几行和统计它们的汇总，别的一行不差。这个提交上的完整单元测试见 §16，闸门批量运行见上文；客户端闸门都在 macOS 上跑，那里桥是在的，所以这两样只说明别的地方没有跟着变，不是这个修复的证明。没有测的：Linux，那里没有跑过任何客户端，依据只有普查和单元测试；在 Windows 上，由 PCL2 启动，以及标题画面之后的任何东西（14 个 mod 的那两次用的是离线账号，没有进世界），还有玩家这个包上的 debug 行；复述功能本身出不出声，哪一次运行都没有试；以及 soak。CI 在这次改动上跑过，就是上面说的 `9a3cc817`：不带游戏文件的那个作业跳过了新加的、要读游戏语音库的那一个测试，和这次改动给它的跳过基线加的那一行一致；带游戏文件的那个作业跑了这个测试，没有任何失败。那台机器上玩家自己的安装没有被写过：里面仍是落地的那个内核，在装上更新的内核之前，它还会记这一行。已知的局限。那些只是碰巧报对了的上报，和这条误报一起没有了。这次改动之后不再上报的类，仍然可能因为重算器从不读的东西而链接不了：不存在的 `catch` 类型、指令的操作数、它自己的某个父类型不存在，或者帧里声明的类型有一个不存在的父接口——最后这一种，JVM 就是在被比对过的那个帧上失败的。以前的上报并没有点出这些原因，它之所以出现，只是因为同一个缺席的类型恰好也参与了某次汇合，同样的毛病出在没有这种汇合的类里，以前也从来不报；这样的类真被链接时，JVM 自己会点名缺的是哪个类，和原生一样。普查里，带那个包的 Windows 清单上不再上报的 14 个类中，有两到三个在那份类路径上能链接（类路径上带着内核自己的 jar 时是三个，其中一个类需要的类型在这个 jar 里），`Narrator` 是其中之一，其余的都以上面这几种方式之一在那里链接失败；仍然上报的 20 个在那里一个也链接不了（JVM 的这些结论是设计这次改动时在同样的清单上测的；构建出来的内核上报的是同一批类）。在实测过的真实客户端上，重算器报过的只有 `Narrator`，没有别的类。留下来的上报也可能比校验器需要的多：在发生过顶替的类里，声明为接口的帧所在的方法带不可达代码时，或者有一个引用帧位于没有跳转指向的指令上时（哪怕它声明的是接口、Object，或者它的值确实属于的那个类），JVM 能链接而重算器仍报（声明为接口的帧遇到成环或太深的继承关系也仍报，这一点和改动之前一样）；普查里没有哪个类是仅仅因为有帧没比上才上报的。没有发生顶替时，帧计算不出帧的位置上声明的帧仍然不比对，也什么都不说：实测过的一种是声明为普通类、来源的继承链读不到，改动前后都不上报，而 JVM 在那里链接失败。同一个类里另有一处真要修的帧时，一个读得到的接口与一个没有类文件的类型汇合，算不算顶替取决于哪个分支先到汇合点，于是一种顺序下类被修好，另一种顺序下被上报，这一点也和改动之前一样。数组仍然被当成能赋给任何接口，而 JVM 只接受 `Cloneable` 和 `Serializable`。重算器会留下它变换过的类的类头，所以一个自己没有类文件的类先被变换还是后被变换，仍然会改变另一个类的判定。“声明为 Object 时 JVM 什么都不加载”是实测到的 HotSpot 行为，不是规范条文（声明为接口时是规范条文）。这条误报背后有一个还没有找到实例的弱点（从代码读出，没有实测），这次改动没有碰它：同一套继承链遍历还有另外三个调用方（`NativeCallInlining`、`NativeDecisionIsland`、`SpawnPositionCallsInjector`），遇到解析不出来的类型时，它们会把自己的改写丢掉。它们会把算出来的帧写进类里，所以顶替值不给它们。`-Dforbric.crossEcosystemPresence=off` 还会顺带关掉按依赖顺序构造，而且日志里没有任何一行说明（§4.4）：gate-m18 的对照启动里有两个 NeoForge `@Mod` 类（它只构造了一个，另一个只属于客户端），gate-m19 的对照启动构造了两个，两边都没有写顺序那一行。在玩家 Windows 上的整合包里（fabric-api 0.161.0），进入世界之后加载报告仍然把 fabric-loot-api-v3 列为没有完成加载，尽管那次运行里战利品桥已经把它的事件送到了（提供了 3,087 张战利品表）：`ReloadableServerRegistries` 被定义出来的样子，让取代那个被去掉的 mixin 的修复 "can no longer be proved"（§7.5）；原因没有再查，旧内核在这个包上的运行也是这样报的。落地的这个内核已经在玩家的 Windows 机器上跑过（2026-11-21，`6184f46b`）：从安装器的窗口装到默认目录，装在验收时留下的那份安装之上；由玩家自己的 PCL2 启动，用的是玩家自己的设置，命令行里没有任何 `-Dforbric.*` 开关；进的是一份真实存档的副本，在世界里待了 3 分 36 秒（内核的 tick 采样最后一次读数是 3,100 个 tick，约 155 秒的模拟；刚进世界时游戏自己暂停过一次，原版在窗口失去焦点时就会这样——这多半是原因，但没有确证——离开前又开过一次暂停菜单）；干净退出，没有崩溃报告。push-and-run 在一份隔离的副本上，用三个 mod 的小包（fabric-api 0.161.0、Jade 和 Sodium 的 NeoForge 构建），37 条断言全部通过，其中包括构造顺序那一条——在内核改成每次都写顺序那一行（§4.4）之前，这一条在那里一直是失败的；这次隔离运行用的 NeoForge 运行时是在 Mac 上构建的，安装器在 Windows 上构建的那一份只在 PCL2 那次启动里跑到。上面两条 `Caught` WARN 在 PCL2 那次运行里都在（三个 mod 的那次没有 Better Nether，只有 Narrator 那一条），加载报告也照旧点了 fabric-loot-api-v3 的名。这次运行里新看到、还没有查的：进入世界大约两分半钟后，服务端线程打了两行 WARN：`[Forbric/Mixin] shared source root proof declined: source view is not ready` 和 `shared source predicate leaf was not executed; native leaf retained`——这是设计之内的放弃，不是向 `Caught` 的上报；是什么触发的没有查，更早的内核会不会打这两行也不知道（打这两行的源码在 `df1e5a13` 上是一样的，而那次 Windows 运行进世界不到半分钟就退出了；没有让更早的内核在这台机器上、用这个包、在这个世界里待同样久来对照；macOS 上 `df1e5a13` 和 `43efbd92` 的两次 soak 待得久得多，用的是别的包、别的世界，它们的客户端日志里没有这两行）。这个提交在 Windows 上没有测的：冷装（三个游戏产物沿用了上一次安装的，所以什么都没有下载、也没有构建）；清理旧安装（这次没有东西可删，0 个文件；那台机器上被删掉的 86 个文件是 `df1e5a13` 的安装器删的）；游戏还占着某个文件时安装器怎么处理（§13.2；在 Windows 上只在 `df1e5a13` 测过，此后安装器的源码没有改动）；以及 BCLib 的默认选项。Windows 运行中另有两项属于 mod 自身行为而非内核问题：BCLib 的 `world-fixer` 跨渲染线程断言（`Rendersystem called from wrong thread`）来自原版线程检查与 BCLib/WunderLib 自身线程误用；快捷栏缺失贴图是该物品自带贴图即缺失。
- **从 `enhance/mod-loading` 合入 `main` 的新增机制汇总（66 个修复单元 + 结构化 Fabric 加载与 Mixin 兼容性增强）**：
  - **安装器（`#19`）**：`InProcessJavaTool` + `NeoFormInProcess` 在 `ProcessBuilder.start()` 抛 `IOException`（如 FCL/Android 等禁止 `exec` 的宿主）时自动回退到进程内执行并校验 `Pins.BASE_SHA1`；`InstallerText` 补齐全部玩家可见文本的中英文双语输出（保留机器可读标签与 `RESULT:` 前缀）。
  - **发现、拓扑与跨生态运行时**：早期服务 jar 身份识别与类加载器拓扑、NeoForge locator/transformer/language-loader SPI 执行、具体类型 FML `IModInfo`/`IModFileInfo`/`IModFile` 描述符与内置载体容器、按生态过滤的 `data/` 视图、`ForeignScanData` + `KernelFabricLoader` 跨生态插件发现桥（`#20`，惰性 `ModList.getAllScanData()` + 同包唯一 `TYPE` 注解启发式）、`showAsResourcePack`/`showAsDataPack` 独立客户端资源包、Fabric 依赖覆盖与原生依赖审计规则、串行注册表窗口阶段、NeoForge mod 构造线程与窗口内致命错误展示、jar 摘要缓存。
  - **Mixin 预检、适配与语义账本**：`MixinFit` 原生合并成员/@Shadow/全大写 accessor 与选择器语法规则、匿名类漂移身份、载体桩/拓宽调用/默认链/值中继适配器、W3 已编辑方法栈帧重算、抑制与外源保留成员级精度、语义账本审计（`#59`），以及 Fabric Loader `0.19.5` / `sponge-mixin 0.17.4+mixin.0.8.7` / `MixinExtras 0.5.5` / 兼容级 `17004` 整体升级（`#64`，含 `At[]`/`Slice[]` 数组形状兼容、`SharedFinalSourceCertifier` 对 `INVOKEVIRTUAL` handler 调用的认证及 `Hooks.startServer` 等内部 ABI 覆盖）。
  - **结构化 Fabric 加载与 Mixin 兼容性增强（`0fa69397`）**：`VanillaMemberTwinInjector` 的原版表面一致性修复（剥离载体新增 `ACC_FINAL` 与合成 `$Builder` 构造器）、`KernelForeignShimRegistries` + `FabricRegistryWindowInjector` 在 Fabric 开放注册表窗口内的 `RegisterEvent` 同步投递与 `DeferredHolder` 按需绑定、`Bootstrap` 前 `ModList` 容器预置、`GAMELIBRARY`/`LIBRARY` 清单 `MixinConfigs` 发现与外部 Fabric-on-Forge 桥接服务隔离、缺失 mixin 配置跳过、`LateInjectionIsolation` 的 `ClassNode` 快照/`LabelNode` 重置/`BasicVerifier` 孤立坏方法剪除与回滚、`PortingLayerMethodMerger` 结构化字段/构造器/辅助方法嫁接（含无类加载栈帧计算与可变静态 `Map` 保留）、`SimpleReloadInstance` 向晚加入 `ContextAwareReloadListener` 传播实时重载上下文，以及解锁通用 Mixin 通道（`CarrierDefaultChains` `@WrapOperation`/`@ModifyExpressionValue` 与跨存根、改名转发存根与跨存根局部变量捕获、`PIECE` 多返回 `RETURN` `@Inject` 路由）。
  - **`sweep300-20261211` 300-mod 严格 A/B 实测（NeoForge `26.2.0.93` 服务端，macOS）**：主 mod 通过率从 `220/300 (73.3%)` 提升至 `235/300 (78.3%)`（净增 +15；365/365 活动模块全部 `OK`，0 `CAUGHT`，0 `mixin_fail`，0 `ERROR`，`exit=0`）；其中 Fabric 主 mod 从 `91/150 (60.7%)` 提升至 `105/150 (70.0%)`（新增 14 个通过、0 回退），NeoForge 从 `129/150 (86.0%)` 提升至 `130/150 (86.7%)`。该次批量测试中仍未闭合的类别包括：暂缓实现的 `ItemAbility`（`ItemStack.is(Items.SHEARS)` → `canPerformAction`）剪刀能力桥接、载体深度重构方法上的深层 Mixin 改写、跨生态软依赖类探测（Fabric mod 探测到 NeoForge 版软依赖 mod id 后链接缺失的 Fabric API 类）、外部桥接 mod（如 Connector / Forgified Fabric API）及 mod 自身缺陷。
- **闸门框架未决**：没有任何东西限制一个闸门整体能跑多久：一次下得极慢的下载把一轮批量运行拖住了 49 分钟，直到手动结束那个闸门。停止信号如果正好落在 soak 启动客户端之后、进入受保护的等待之前，客户端仍然会被留下继续运行（窗口只有几毫秒；从代码读出，没有实测）。检查过“会不会靠上一次运行留下的文件通过”的只有 gate-m17，其余 60 个闸门都没有查。soak 停止路径里的 Windows 分支（`taskkill /F /T`）只在测试里以模拟的 `subprocess.run` 运行过，从没有在真正的 Windows 上跑过。`retention-control.py` 自己的信号处理器仍然对每个停止信号都抛异常，所以它正在停服务端时再来一个信号，可能把那个服务端留下继续运行（从代码读出，没有实测）。`build/verification/m34-soak/last-release.json` 记的是最近一次发布级运行，不管用的是哪个包，所以它现在指向 96 个 jar 的那次通过；只有 manifest 里的 `fixture` 说明用的是哪个包。
- **50 个 mod 测试的实测**（2026-11-22，macOS；运行记录放在仓库外）：Modrinth 上 26.2 的玩法类 mod，只挑 26.2 版本只有一个加载器的，25 个 Fabric、25 个 NeoForge，外加 16 个必需前置库，一起放进同一个游戏：专用服务端生成世界，客户端再用 quick play 进这个世界，跑 400 tick，打开 Mods 界面，然后离开。在 `main` 的 `666ce31d` 上整包起不来；二分这些运行，找到七个让服务端或客户端加入停下的内核缺陷（其中一个要等其他几个修好后才显出来），每个都用上文的一条通用机制修掉：插件默认方法（§7.2），扣住方块状态缓存与 Fabric 注册表窗口（§3.4），枚举桩常量计数、`@Mod` 类顺序和 `ModLoader.modList`（§5.2），可联网集合（§9.4）；上面那次做到一半的冻结也是在同一批运行里找到的。修好后，除 Silent Gear 外的 49 个 mod 能一起加载：服务端到 Done，客户端干净地进入并离开，没有协议错误，没有冻结 WARN。Better Nether + Silent Gear 仍然加载数据包失败：Silent Gear 在运行期调用 `VanillaRegistries.createLookup()`，而 fabric-api 的 `NetherBiomes` 已经把 Better Nether 的生物群系键塞进了原版的构建器（“Unreferenced key”）；这是根据字节码判定为两个 mod 之间的冲突，没有在原生 Fabric 上跑过。这次测试留下的未解决问题：数据包加载失败之后专用服务端不会退出（night-config 的 `FileWatcher` 线程池不是守护线程，而内核的退出守护只挂在正常停服的路径上；`main` 上也一样）；注册表窗口重新打开后的写入没有防并发写的保护（从代码读出，没有实测）；非崩溃类的发现仍在——Terrestria 自带的 terraform-dirt 挂在基底上没人调用的 `placeBlockAt` 上；Friends & Foes 必需的 `onFinalizeSpawn` 注入器没挂上，ResourcefulLib 方块轮廓的 `@At(NEW)` 对不上；NeoForge 的战利品修改器管理器读了 Ube's Delight 的 Fabric jar 里给它 NeoForge 版准备的文件；客户端初始化时找不到 CreativeCore 的默认界面样式（疑似，没有做原生客户端对照）；fabric-loot-api-v3 被报为 DEGRADED，同上。
- 旧安装写下的旧世界第一次打开时，会记一条 `Missing data pack` 警告，针对的是 MinecraftForge 载体的包（`forbric/carrier/1-forge-runtime…`），现在已经没有东西提供它；NeoForge 载体的旧 id 是就地改名的，不会被报缺失（§6；这两点都由 gate-m58 守着）。预期之中，只有一次。（已经不再安装的 mod，它的包也会同样被报缺失。）
- **版本。** `forbric-kernel/build.gradle` 写的是 `0.1.0-SNAPSHOT`；安装器是 `0.4.0-dev`，这条版本线的第一个发布版就是第一个不带 MinecraftForge 的版本。`net.forbric.api` 是内部 API，随时可能变动，不另行通知。

## 20. 延伸阅读

- [`forbric-kernel/README.md`](forbric-kernel/README.zh-CN.md) —— 内核自己的概述和闸门说明
- [`forbric-kernel/run/compat/PROTOCOL.md`](forbric-kernel/run/compat/PROTOCOL.md) —— 兼容性批量测试的流程
- [`forbric-kernel/run/compat/reports/2026-10-30-forge-removal-baseline/README.md`](forbric-kernel/run/compat/reports/2026-10-30-forge-removal-baseline/README.md) —— 移除 MinecraftForge 的逐阶段记录，含每项测量和决定
- [`forbric-loader/README.md`](forbric-loader/README.zh-CN.md)、[`forbric-loader/run/README.md`](forbric-loader/run/README.md) —— 第一代，以及它以前的产物流水线
- [`forbric-loader/CREDITS.md`](forbric-loader/CREDITS.md)、[`forbric-loader/MAPPINGS.md`](forbric-loader/MAPPINGS.md) —— 净室边界与在映射上的立场
- 类的 javadoc。`net.forbric.kernel` 下几乎每个类的开头都写着它是为了哪个故障而存在的。

Forbric 与 Mojang、FabricMC、MinecraftForge、NeoForged 均无关联。
