# b1.7.3 原版生成逻辑（权威参考，不参与编译）

这里放的是 **Java 版 Beta 1.7.3 服务端**的原始文件，逐字节原样搬入，供核对生成逻辑用。

- `*.java` 22 个：MCP 反混淆后的生成器相关源码
- `b173_src.jar`：原版服务端 jar，444 个混淆 class（503100 字节）

## 与本项目实现的对应

| 原版文件 | 本服 `src/starfall/core/StarfallServer.java` |
|---|---|
| `ChunkProviderGenerate.java` 构造器 / `generateTerrain` / `replaceBlocksForBiome` | `B173Generator` 的 `oct` / `simp` / `generateTerrain` / `replaceBlocksForBiome` |
| `ChunkProviderGenerate.java` 的 `populate`（310-452 行） | `B173Generator.populate`（kb100044 起逐条对齐随机源、取样点、装饰全序） |
| `WorldGenMinable.java` | `genMinable` |
| `WorldGenTrees`（jar 内混淆 `h`） | `genTree` |
| `BiomeGenBase.java` / `WorldChunkManager.java` | `biomeType` / `biomeAt` / `simplexField` |
| `MapGenCaves.java` | `carveCaves` |
| `NoiseGeneratorOctaves.java` / `NoiseGeneratorPerlin.java` | `B173Perlin` / `field2` / `field3` |
| `Block.java` 静态注册段 | `Blocks.registerDefaults()`（kb100034 起的独立 ItemDef） |

## 为什么不直接编译这些文件

22 个反混淆 `.java` 不是完整 MCP 源码：缺 `World`、`IChunkProvider`、`Material`、`MathHelper` 等依赖，单独编译不过。
`b173_src.jar` 是完整混淆版，但实例化 `gb`（ChunkProviderGenerate）需要先构造 `dj`（World），会连带拉起整套 Java 版服务端（256 方块静态注册、lang、存档、网络），与 PE 0.14.3 协议层冲突。

因此运行时用的是同算法、同随机序列的适配实现，方块数组由本服自己管理；本目录只作为**逐行核对的权威底本**。
文档口径见 `RELEASE_NOTES.md` 与 `CONTRIBUTING.md`。
