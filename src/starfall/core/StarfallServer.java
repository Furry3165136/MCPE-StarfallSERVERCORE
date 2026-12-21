package starfall.core;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;

/**
 * 星落核心 (StarfallCORE) · Alpha v0.0.2
 *
 * 从零编写的 Java 8 服务端骨架。单文件多静态内部类，便于 audit / 重编。
 *
 * 目录约定（相对 user.dir，即 server.jar 所在目录）：
 *   core/                 语言 / 物品 / 生成器参数（r24 起不含任何原版源码/拆包原件）
 *   worlds/<世界名>/level.dat
 *   worlds/<世界名>/Players/<玩家ID>.dat
 *   worlds/<世界名>/region/r.<rx>.<rz>.mca
 *   server.properties
 *
 * 网络层：同端口 TCP 文本会话 + UDP 发现/会话层。
 *   UDP：UNCONNECTED_PING/PONG（列表可见）、0x05/0x07 握手、0x80 Frame Set、
 *        0x09 Connection Request → 0x10 Accepted、0x13、Connected Ping/Pong、
 *        0x8f GAME_LOGIN → 0.14.3 登录序列（PlayStatus / StartGame / 区块）。
 *   TCP：连上后发一行 "LOGIN <玩家ID>"，断开即退出。
 * 游戏包字段按 0.14 协议文档构造，真机端到端进服仍待验证，边界见 README。
 */
public final class StarfallServer {

    /** r19：状态行是否打印控制台（Cfg.load 之后按 console-status 生效）。 */
    private static final java.util.concurrent.atomic.AtomicBoolean CONSOLE_STATUS =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** r12：日志落盘开关（Cfg.load 之后按 log-file 生效）。 */
    private static final java.util.concurrent.atomic.AtomicBoolean LOG_FILE =
            new java.util.concurrent.atomic.AtomicBoolean(true);
    private static java.io.PrintWriter LOG_OUT;

    public static final String NAME = "星落核心";
    /** 产品英文名（r13 定稿，横幅 / MANIFEST / 文档统一取它）。 */
    public static final String NAME_EN = "StarfallCORE";
    /** kb100066：生存测试第一阶段 —— 只加在「启动横幅 / 关于信息」的展示名后面，
     *  NAME_EN 本身不动（线程名 / MANIFEST / 发现层协议字段仍用旧值）。 */
    public static final String DISPLAY_NAME_EN = NAME_EN + "(生存测试第一阶段)";
    public static final String VERSION = "Alpha v0.0.3";
    /** 对客户端宣称的 MC 版本（服务器列表 / 欢迎语 / 横幅统一用它）。 */
    public static final String MC_VERSION = "0.14.3";
    public static final int PROTOCOL = 70;
    public static final int MAX_HEIGHT = 128;
    public static final int SEA_LEVEL = 64;
    /** kb100021：保留作兼容常量（r45 时代的钦定快捷栏）。
     *  现服务端物品表由 Blocks.known 驱动，此处不再参与任何发包或放置判定。 */
    static final int[] HOTBAR_IDS = {7, 2, 3, 4, 1};


    public static final int DEFAULT_MAX_PLAYERS = 20;

    /** RakNet OFFLINE_MESSAGE_DATA_ID，16 字节固定值。 */
    static final byte[] RAKNET_MAGIC = new byte[]{
            0x00, (byte) 0xff, (byte) 0xff, 0x00,
            (byte) 0xfe, (byte) 0xfe, (byte) 0xfe, (byte) 0xfe,
            (byte) 0xfd, (byte) 0xfd, (byte) 0xfd, (byte) 0xfd,
            0x12, 0x34, 0x56, 0x78
    };

    private static final int EXIT_STOP = 0;
    private static final int EXIT_REBOOT = 2;         // /reboot 正常重启（同 JVM 内软重启）
    /** kb100028：/reboothelp 列出的三条彻底/定向重启。软重启留在 JVM 内，
     *  这三条由主循环收尾后拉起独立子进程，父 JVM 正常退出。 */
    private static final int EXIT_REBOOT_FULL = 3;    // /rebootb
    private static final int EXIT_REBOOT_DEBUG = 4;   // /reboot debug
    private static final int EXIT_UPDATE = 5;         // /reboot updata

    private StarfallServer() {}

    /** r56：控制台编码通道。start.bat 用 chcp 把真实代码页放进
     *  STARFALL_CONSOLE_CODEPAGE（936 / 65001 / …）；boot 面板的 Cjk.consoleCharset()
     *  同一套开关。此前主类无条件写死 UTF-8，936 下三字节汉字被拆读成「鐗堟湰」。
     *  文件日志 / 配置 / 语言文件 / 网络字节仍独立走 UTF-8，不受这里影响。 */
    private static java.nio.charset.Charset CONSOLE_CS = StandardCharsets.UTF_8;
    private static String CONSOLE_ENC = "UTF-8";

    private static String cfgGet(String envKey, String propKey) {
        String v = System.getenv(envKey);
        if (v == null || v.trim().isEmpty()) v = System.getProperty(propKey);
        return v == null ? null : v.trim();
    }
    /** 代码页 → Java charset；与 Cjk 的口径一致：936=GBK、65001=UTF-8。 */
    private static String codePageCharset(String cp) {
        int v;
        try { v = Integer.parseInt(cp.trim()); } catch (Exception e) { return null; }
        switch (v) {
            case 65001: return "UTF-8";
            case 936:   return "GBK";
            case 54936: return "GB18030";
            case 950:   return "Big5";
            case 932:   return "Shift_JIS";
            case 949:   return "EUC-KR";
            case 437: case 850: case 852: case 855: case 866: case 1250:
            case 1251: case 1252: return "windows-1252";
            default: return null;
        }
    }
    private static void initConsole() {
        String enc = cfgGet("STARFALL_CONSOLE_ENCODING", "starfall.console.encoding");
        String ascii = cfgGet("STARFALL_ASCII", "starfall.ascii");
        String cp = cfgGet("STARFALL_CONSOLE_CODEPAGE", "starfall.console.codepage");
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if ("1".equals(ascii)) enc = "US-ASCII";
        else if (enc == null || enc.isEmpty()) {
            String byCp = (cp == null || cp.isEmpty()) ? null : codePageCharset(cp);
            if (byCp != null) enc = byCp;
            else if (win) enc = "GBK";      // 没点 bat / 老控制台：中文 Windows 默认 936
            else enc = "UTF-8";             // Linux / Termux / Android / 云面板
        }
        try { CONSOLE_CS = java.nio.charset.Charset.forName(enc); CONSOLE_ENC = enc; }
        catch (Exception e) { CONSOLE_CS = StandardCharsets.UTF_8; CONSOLE_ENC = "UTF-8"; }
        try {
            System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, CONSOLE_ENC));
            System.setErr(new PrintStream(new FileOutputStream(FileDescriptor.err), true, CONSOLE_ENC));
        } catch (Exception ignored) {}
    }
    /** GBK / Cp1252 下个别装饰符（→ ⚠ ✗ ① …）不可映射，输出侧换成 ASCII 等价；
     *  文件日志仍写原文，横幅本身全是 GBK 可编码字符，逐字不变。 */
    private static void consoleLine(String s) {
        String t = s;
        if (!CONSOLE_CS.equals(StandardCharsets.UTF_8)) {
            java.nio.charset.CharsetEncoder e = CONSOLE_CS.newEncoder();
            StringBuilder sb = new StringBuilder(s.length() + 8);
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (e.canEncode(ch)) { sb.append(ch); continue; }
                switch (ch) {
                    case '\u2192': sb.append("->"); break;
                    case '\u2190': sb.append("<-"); break;
                    case '\u2191': sb.append("^");  break;
                    case '\u26A0': sb.append("[!]"); break;
                    case '\u2717': sb.append("[X]"); break;
                    case '\u2713': sb.append("[OK]"); break;
                    case '\u2460': sb.append("1)"); break;
                    case '\u2461': sb.append("2)"); break;
                    case '\u2462': sb.append("3)"); break;
                    default: sb.append('?');
                }
            }
            t = sb.toString();
        }
        System.out.println(t);
        System.out.flush();
    }

    public static void main(String[] args) {
        // r56：控制台按真实代码页走；Linux / Termux / Android / 管道仍是 UTF-8。
        initConsole();
        // 打印一次总横幅；软重启不重复刷屏。
        // r53：用户贴的最终版 —— 收尾分隔线独立成行，整块横幅纯文案无时间戳
        //（worldLine 进控制台 + server.log，但不加 [HH:mm:ss]），
        // 语言设定行在 Lang 加载后单独输出，带一个前导空格。
        worldLine("=================================================");
        worldLine(" " + DISPLAY_NAME_EN);
        worldLine("版本: " + VERSION);
        worldLine("开发者: 悠寒是只狼owo");
        worldLine("QQ群: 439565955");
        worldLine("支持版本: PE" + MC_VERSION + "(协议: " + PROTOCOL + ")");
        worldLine("=================================================");
        // 向导与控制台指令共用同一个 stdin reader，避免各自新建 BufferedReader
        // 互相抢缓冲、把 /reboot 之后的输入吞掉。
        BufferedReader stdin = new BufferedReader(
                new InputStreamReader(System.in, CONSOLE_CS));
        int code;
        int round = 0;
        do {
            code = runOnce(++round, stdin);
        } while (code == EXIT_REBOOT);
        log("[星落核心] 进程退出，code=" + code);
        afterExit(code);
    }

    /** kb100028：/reboothelp 里后三条命令的落地。
     *  /rebootb 与 /reboot debug 都是「彻底重启」——拉起一个全新的引导层 JVM
     *  （server.jar → Launcher → upgradeCheck → bootMenu → 核心），父 JVM 随即退出。
     *  /reboot updata 先在当前终端跑更新程序的方向键菜单，等它结束后再彻底重启。
     *
     *  kb100029 真机修正：Termux / bionic + OpenJDK 17 上，从 JVM 内部用
     *  ProcessBuilder 去 exec java.home/bin/java 必报
     *  「Cannot run program …: error=0」，父进程退出后没人重启（截图实证）。
     *  这条路径依赖启动脚本设好的 LD_LIBRARY_PATH / JAVA_HOME / PATH，
     *  Java 侧拼不出同样的环境。改由 start_A.sh / start_L.sh 的循环接管：
     *  脚本导出 STARFALL_SCRIPT_LOOP=1 时，这里只把 3/4/5 原样 System.exit，
     *  由脚本用同一个 $JAVA_BIN 重新拉起。
     *  旧脚本 / 网页面板 / Windows 没有该标记 → 保留原 ProcessBuilder 兜底。
     *  STARFALL_REBOOT_JAVA 可指定 java 可执行文件（与启动脚本的 $JAVA 同口径）。 */
    private static void afterExit(int code) {
        if (code != EXIT_REBOOT_FULL && code != EXIT_REBOOT_DEBUG && code != EXIT_UPDATE) return;
        if ("1".equals(System.getenv("STARFALL_SCRIPT_LOOP"))) {
            log(code == EXIT_REBOOT_DEBUG ? "[星落核心] 正在重启进入调试模式"
                    : code == EXIT_UPDATE ? "[星落核心] 正在进入更新程序…"
                    : "[星落核心] 正在彻底重启");
            System.exit(code);   // 交给启动脚本循环，用原 $JAVA_BIN 重新起服
            return;
        }
        String java = System.getenv("STARFALL_REBOOT_JAVA");
        if (java == null || java.trim().isEmpty()) {
            File jh = new File(System.getProperty("java.home", ""), "bin");
            File exe = new File(jh, "java.exe");
            if (!exe.isFile()) exe = new File(jh, "java");
            java = exe.isFile() ? exe.getAbsolutePath() : "java";
        }
        if (code == EXIT_UPDATE) {
            boolean win = System.getProperty("os.name", "").toLowerCase().contains("win")
                    || "1".equals(System.getenv("STARFALL_WEB"))
                    || "1".equals(System.getenv("STARFALL_BOOT_MENU"));
            String ui = win ? "starfall.boot.WinUpgrade" : "starfall.boot.UpgradeProgram";
            try {
                ProcessBuilder up = new ProcessBuilder(java, "-cp", "boot/Upgrade_Program", ui);
                up.redirectInput(ProcessBuilder.Redirect.INHERIT);
                up.redirectOutput(ProcessBuilder.Redirect.INHERIT);
                up.redirectError(ProcessBuilder.Redirect.INHERIT);
                int rc = up.start().waitFor();
                log("[星落核心] 更新程序结束，rc=" + rc + "，正在重新启动");
            } catch (Exception e) {
                log("[星落核心] ✗ 无法进入更新程序：" + e);
            }
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(java, "-jar", "server.jar", "nogui");
            pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            if (code == EXIT_REBOOT_DEBUG) {
                // BootTrigger：STARFALL_BOOT_MENU=1 直接打开调试菜单（不用 1.5s 抢键）；
                // STARFALL_BOOT_DEBUG=1 同时兜住 interactive 判定。
                pb.environment().put("STARFALL_BOOT_MENU", "1");
                pb.environment().put("STARFALL_BOOT_DEBUG", "1");
            }
            pb.start();
            log(code == EXIT_REBOOT_DEBUG ? "[星落核心] 正在重启进入调试模式"
                    : "[星落核心] 正在彻底重启");
        } catch (Exception e) {
            log("[星落核心] ✗ 重启失败：" + e);
        }
    }

    /** 一次完整运行；返回 EXIT_STOP / EXIT_REBOOT。 */
    private static int runOnce(int round, BufferedReader stdin) {
        // r21：本轮启动耗时起点 —— 含向导 / 配置 / 世界生成 / mca 落盘 / 端口绑定。
        // 每轮独立计时，/reboot 软重启的第二轮不会把第一轮时间累计进去。
        long tBoot = System.nanoTime();
        File root = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        // 首次启动向导：只在没有 setup-done 标记时执行，/reboot 不重复问。
        SetupWizard.run(root, stdin);
        Cfg cfg = Cfg.load(new File(root, "server.properties"));
        About.load(root);              // r54：首次启动时间（跨 /reboot 与进程重启保留）

        Layout dirs = new Layout(root, cfg.worldName);
        dirs.ensure();
        resolveSeed(cfg, dirs);        // r63：种子以 level.dat 为准，必须在 World 构造前定好

        Lang lang = new Lang(dirs.langDir);
        Blocks blocks = new Blocks(dirs.itemsDir);
        GenParams genParams = new GenParams(dirs.genDir, blocks);

        World world = new World(dirs, cfg, blocks, genParams);
        // kb100071：world.loadOrCreate() 移到三个 bind 之后。首次启动生成出生点
        // 地形在真机上耗时约 54s，旧顺序下这段时间 TCP 25565 根本没监听，
        // Alpha 客户端点 Connect 后一直停在 "Logging in..."（gn 构造即显示该行，
        // 并不代表 TCP 已连上）。端点先监听，加载期间只回 0x01 + 英文提示，
        // 地形就绪后再补 0x0d 定位与 0x32/0x33 区块。

        SessionHub hub = new SessionHub(dirs, cfg, lang, world);
        Discovery discovery = new Discovery(cfg, hub);
        hub.discovery = discovery;
        // kb100067：Java Alpha 1.0.15 TCP 端点，端口读 core/java-alpha.conf（补丁不带）。
        JavaAlphaEndpoint javaAlpha = new JavaAlphaEndpoint(hub,
                JavaAlphaEndpoint.readPort(root, 25565), cfg.ip);
        hub.javaAlpha = javaAlpha;
        int exit;
        try {
            hub.bind();
            discovery.bind();          // UDP 同端口：服务器列表可见
            javaAlpha.bind();          // TCP 独立端点：Java Alpha 1.0.15
            world.loadOrCreate();      // kb100071：慢的地形加载放到监听之后
            javaAlpha.worldReady = true;
            // r19：这是唯一保留的启动状态行 —— 一次性、不刷屏，且验证/运维靠它判断端口已监听。
            // 括号里的「TCP 文本会话 + UDP 发现层，第 N 次运行」说明和下面那行 MC/人数上限
            // 都按用户要求收进 status()（默认不进控制台），控制台不再重复横幅信息。
            log("[星落核心] 监听 " + cfg.ip + ":" + cfg.port);
            // r21：用户钦定的启动完成文案（纯文案、无时间戳、一次性，与横幅/世界加载同级）。
            // 端口已绑定、主循环未接管，语义上就是「启动完成」；耗时三位小数。
            worldLine(String.format(Locale.ROOT,
                    "服务器启动完成 (耗时%.3f 秒) 需要帮助，请输入 \"help\"",
                    (System.nanoTime() - tBoot) / 1000000000.0));
            status("[星落核心] 第 " + round + " 次运行（TCP 文本会话 + UDP 发现层 + Java Alpha TCP 端点）");
            status("[星落核心] 世代互通：PE 0.14.3/协议70 ↔ Java Alpha 1.0.15（默认英文，共用同一世界，双向同步）");
            status("[星落核心] MC " + MC_VERSION + " (协议 " + PROTOCOL + ") | 人数上限 "
                    + cfg.maxPlayers + " | 输入 /help 查看指令");
            exit = hub.loop(stdin);
        } catch (IOException e) {
            log("[星落核心] ✗ 网络启动失败：" + e);
            exit = EXIT_STOP;
        } finally {
            // kb100055：关服前把在线会话的坐标/物品/快捷栏刷进 players 再落盘
            if (discovery != null) discovery.syncAllPlayerStates();
            discovery.close();
            javaAlpha.close();
            hub.shutdown("服务器关闭");
            world.saveAll();
            world.saveDirty();
            world.writeLevelDat();
        }
        return exit;
    }

    // =====================================================================
    // r52：首次启动语言设定
    // 不写进 server.properties（那 8 行是钦定的唯一配置入口），单独落
    // core/lang/language.conf；文件存在即视为已设定，之后启动不再问。
    // 管道 / 云面板 / 无控制台时自动用默认 zh_CN 并落标记，绝不阻塞开服。
    // =====================================================================
    static final class LanguageSetup {
        static final String FILE = "language.conf";
        static final String DEFAULT = "zh_CN";

        static File marker(File langDir) { return new File(langDir, FILE); }

        /** 已设定的语言代码；缺文件 / 坏值一律回退 zh_CN。 */
        static String read(File langDir) {
            Properties p = new Properties();
            File f = marker(langDir);
            if (f.isFile()) {
                InputStreamReader r = null;
                try {
                    r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8);
                    p.load(r);
                } catch (Exception ignored) {} finally { close(r); }
            }
            String c = p.getProperty("lang", DEFAULT).trim();
            return normalize(c);
        }

        static String normalize(String c) {
            if (c == null) return DEFAULT;
            String v = c.trim();
            if (v.equals("1") || v.equalsIgnoreCase("zh") || v.equalsIgnoreCase("zh_CN")) return "zh_CN";
            if (v.equals("2") || v.equalsIgnoreCase("en") || v.equalsIgnoreCase("en_US")) return "en_US";
            return DEFAULT;
        }

        static String display(String code) {
            return "en_US".equals(code) ? "English" : "简体中文";
        }

        static void write(File langDir, String code) {
            try {
                if (!langDir.isDirectory()) langDir.mkdirs();
                Files.write(marker(langDir).toPath(),
                        ("lang=" + code + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) { log("[首次启动] ✗ 写语言设定失败：" + e); }
        }

        static void run(File root, BufferedReader stdin) {
            File langDir = new File(new File(root, "core"), "lang");
            if (marker(langDir).isFile()) return;       // 已设定过，含 /reboot 软重启
            String code = DEFAULT;
            boolean forced = "1".equals(System.getenv("STARFALL_LANG_SETUP"));
            boolean skip = "1".equals(System.getenv("STARFALL_PIPE"))
                    || "1".equals(System.getenv("STARFALL_NO_LANG_SETUP"));
            // System.console()==null = 管道 / 云面板 / MT 点执行，没有可输入终端。
            // 这类场景不等待，直接落默认，保持「零延迟直接开服」不被破坏。
            boolean interactive = !skip && (forced || System.console() != null);
            if (interactive) {
                log("[首次启动] 请选择语言 / Select language:");
                log("[首次启动]   1) zh_CN  简体中文（直接回车用默认）");
                log("[首次启动]   2) en_US  English");
                log("[首次启动] 输入序号或语言代码后回车：");
                String line = SetupWizard.readLine(stdin);
                if (line == null) {
                    log("[首次启动] 未检测到可交互输入框，语言设定用默认 zh_CN 简体中文");
                } else {
                    String raw = line.trim();
                    if (raw.isEmpty()) code = DEFAULT;
                    else {
                        code = normalize(raw);
                        boolean known = raw.equals("1") || raw.equals("2")
                                || raw.equalsIgnoreCase("zh") || raw.equalsIgnoreCase("en")
                                || raw.equalsIgnoreCase("zh_CN") || raw.equalsIgnoreCase("en_US");
                        if (!known)
                            log("[首次启动] ⚠ 未识别「" + raw + "」，已用默认 zh_CN 简体中文");
                    }
                }
                log("[首次启动] 语言设定 → " + code + " " + display(code));
            }
            // 非交互（管道 / 云面板 / MT 点执行）不打印任何 [首次启动] 行，
            // 保持「零延迟直接开服」与历史「不弹向导」口径；结果由横幅收尾行呈现。
            write(langDir, code);
        }
    }

    // =====================================================================
    // r54：/ver · /version 「关于信息」
    // 首次启动时间落 core/first-launch.conf（运行期生成，包内不预置），
    // 跨 /reboot 软重启与进程重启都保留；运行时长只算本次进程 uptime。
    // CPU / 内存全部用纯 Java 文件读 + 环境变量 + MXBean 反射取得，
    // 不调用 Runtime.exec / 不起任何外部进程（core 零 Linux 命令这条不破）。
    // =====================================================================
    static final class About {
        static final long PROCESS_START = System.currentTimeMillis();
        private static volatile long firstStart = 0;
        // r64：Build 水位，前缀随服务端版本、后 6 位随补丁包提升，落 core/build
        private static volatile String build = null;
        /** 缺文件 / 坏值时的纠正基线（v0.0.3 主包发布口径）。 */
        static final String RELEASE_BUILD = "3.100021";

        static void load(File root) {
            // kb100021-r2：Build 每次运行都重新读 core/build，包括 /reboot 软重启。
            // 旧版这句 early-return 让补丁装完软重启后 About.build 仍是旧值，
            // /ver 的「关于信息」末行就跟不上磁盘水位（真机反馈「没同步」）。
            refreshBuild(new File(root, "core"));
            if (firstStart != 0) return;                 // 首次启动时间不重复读写
            synchronized (About.class) {
                if (firstStart != 0) return;
                File dir = new File(root, "core");
                File f = new File(dir, "first-launch.conf");
                long t = 0;
                if (f.isFile()) {
                    InputStreamReader r = null;
                    try {
                        Properties p = new Properties();
                        r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8);
                        p.load(r);
                        t = Long.parseLong(p.getProperty("first-start", "0").trim());
                    } catch (Exception ignored) { t = 0; }
                    finally { close(r); }
                }
                long now = System.currentTimeMillis();
                // 缺文件 / 坏值 / 时钟回拨成未来 → 以当前时间为首次启动
                if (t <= 0 || t > now + 86400000L) t = now;
                if (!f.isFile() || t == now) {
                    try {
                        if (!dir.isDirectory()) dir.mkdirs();
                        Files.write(f.toPath(),
                                ("first-start=" + t + "\n").getBytes(StandardCharsets.UTF_8));
                    } catch (Exception ignored) {}
                }
                firstStart = t;
            }
        }

        /** kb100036：Build 水位唯一入口，文件改为 core/build.prop（两行）。
         *  version: <core/version 的版本行> / build: <前缀>.<6 位 kb>。
         *  /ver 与更新程序（starfall.boot.BuildProp）都以这里的 build: 行为准：
         *  更新程序装包时比较 version.ini 的 kb 是否高于当前 build 后 6 位。
         *  兼容旧机器：无 build.prop 时读旧 core/build 纯数字并迁移；
         *  缺文件 / 坏值 / 被旧版更新程序写成 3.100000 时按发布基线纠正落盘。 */
        private static void refreshBuild(File dir) {
            File bf = new File(dir, "build.prop");
            String b = buildPropValue(bf);
            if (b == null) {
                String legacy = readTrim(new File(dir, "build"));   // 旧包迁移
                b = (legacy != null && legacy.matches("\\d+\\.\\d{6}")) ? legacy : null;
            }
            boolean bad = b == null || !b.matches("\\d+\\.\\d{6}") || b.equals(baseline());
            if (bad) b = RELEASE_BUILD;
            build = b;
            if (bad || !bf.isFile()) writeBuildProp(dir, bf, b);
            // 旧更新程序装完补丁仍会写一份纯数字 core/build；起服时以
            // build.prop 为准，清掉残留避免两份水位并存造成误读。
            File legacy = new File(dir, "build");
            if (bf.isFile() && legacy.isFile()) {
                try { Files.deleteIfExists(legacy.toPath()); } catch (Exception ignored) {}
            }
        }

        /** 读 build.prop 的 build: 行；旧纯数字内容也认。 */
        private static String buildPropValue(File f) {
            String t = readTrim(f);
            if (t == null) return null;
            for (String line : t.split("\\r?\\n")) {
                String s = line.trim();
                if (s.startsWith("build:")) {
                    String v = s.substring(6).trim();
                    return v.length() == 0 ? null : v;
                }
            }
            return t;
        }

        private static void writeBuildProp(File dir, File f, String b) {
            String ver = readTrim(new File(dir, "version"));
            if (ver == null || ver.length() == 0) ver = VERSION;
            try {
                if (!dir.isDirectory()) dir.mkdirs();
                Files.write(f.toPath(), ("version: " + ver + "\nbuild: " + b + "\n")
                        .getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
        }

        /** v0.0.3 -> 3.100000（缺 core/build 时的兜底）；包内基线按发布口径预置。 */
        private static String baseline() {
            String[] p = VERSION.replaceAll("[^0-9.]+", " ").trim().split("[. ]+");
            int n = 0;
            for (int i = p.length - 1; i >= 0; i--) {
                if (p[i].length() == 0) continue;
                try { n = Integer.parseInt(p[i]); } catch (Exception ignored) {}
                break;
            }
            if (n <= 0) n = 1;
            return n + ".100000";
        }
        private static String readTrim(File f) {
            if (!f.isFile()) return null;
            try {
                String t = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                return t.length() == 0 ? null : t;
            } catch (Exception e) { return null; }
        }

        static String[] lines() {
            long first = firstStart > 0 ? firstStart : PROCESS_START;
            String when = new SimpleDateFormat("yyyy年MM月dd日 HH:mm:ss")
                    .format(new Date(first));
            return new String[]{
                "========关于信息========",
                DISPLAY_NAME_EN,
                "版本: " + VERSION,
                "协议: PE" + MC_VERSION + "_" + PROTOCOL,
                "服务器首次启动时间: " + when,
                "服务器运行时长: " + uptime(System.currentTimeMillis() - PROCESS_START),
                "CPU/CPU核心数: " + cpuModel() + " " + cpuLayout(),
                "内/存: " + size(ramBytes()) + " RAM+" + size(romBytes()) + " ROM",
                "Build: " + (build != null ? build : baseline())
            };
        }

        private static String uptime(long ms) {
            long sec = Math.max(0L, ms) / 1000L;
            long d = sec / 86400L; sec %= 86400L;
            long h = sec / 3600L;  sec %= 3600L;
            long m = sec / 60L;    sec %= 60L;
            return String.format(Locale.ROOT, "%02d天%02d:%02d:%02d", d, h, m, sec);
        }

        /** 型号：Linux/Android 读 /proc/cpuinfo；Windows 用 PROCESSOR_IDENTIFIER；再兜底 os.arch。 */
        private static String cpuModel() {
            File f = new File("/proc/cpuinfo");
            if (f.isFile()) {
                BufferedReader r = null;
                try {
                    r = new BufferedReader(new InputStreamReader(
                            new FileInputStream(f), StandardCharsets.UTF_8));
                    String line, hardware = null, processor = null;
                    while ((line = r.readLine()) != null) {
                        int c = line.indexOf(':');
                        if (c < 0) continue;
                        String k = line.substring(0, c).trim();
                        String v = line.substring(c + 1).trim();
                        if (v.isEmpty()) continue;
                        if (k.equalsIgnoreCase("model name")) return v;
                        if (k.equalsIgnoreCase("Hardware") && hardware == null) hardware = v;
                        if (k.equalsIgnoreCase("Processor") && processor == null) processor = v;
                    }
                    if (hardware != null) return hardware;
                    if (processor != null) return processor;
                } catch (Exception ignored) {} finally { close(r); }
            }
            String pi = System.getenv("PROCESSOR_IDENTIFIER");
            if (pi != null && !pi.trim().isEmpty()) return pi.trim();
            return System.getProperty("os.arch", "unknown");
        }

        /** 核/线程：能从 /proc/cpuinfo 解析出物理核与逻辑数时给 NcNt，否则只给 Nc。
         *  Java 8 拿不到可靠的 c/t 拆分，Android 上多数只列在线核心，故用兜底口径。 */
        private static String cpuLayout() {
            int logical = Math.max(1, Runtime.getRuntime().availableProcessors());
            int phys = 0;
            File f = new File("/proc/cpuinfo");
            if (f.isFile()) {
                BufferedReader r = null;
                try {
                    r = new BufferedReader(new InputStreamReader(
                            new FileInputStream(f), StandardCharsets.UTF_8));
                    String line;
                    int procLines = 0, coresPer = 0;
                    Set<String> ids = new HashSet<String>();
                    while ((line = r.readLine()) != null) {
                        int c = line.indexOf(':');
                        if (c < 0) continue;
                        String k = line.substring(0, c).trim();
                        String v = line.substring(c + 1).trim();
                        if (k.equalsIgnoreCase("processor")) procLines++;
                        else if (k.equalsIgnoreCase("cpu cores")) {
                            try { coresPer = Integer.parseInt(v); } catch (Exception ignored) {}
                        } else if (k.equalsIgnoreCase("physical id")) ids.add(v);
                    }
                    if (procLines > 0) logical = Math.max(logical, procLines);
                    if (coresPer > 0) phys = Math.max(1, ids.size()) * coresPer;
                } catch (Exception ignored) {} finally { close(r); }
            }
            if (phys > 0 && phys != logical) return phys + "c" + logical + "t";
            return logical + "c";
        }

        /** 物理内存：Linux/Android 读 MemTotal；Windows/HotSpot 走 MXBean 反射；拿不到给「未知」。 */
        private static long ramBytes() {
            File f = new File("/proc/meminfo");
            if (f.isFile()) {
                BufferedReader r = null;
                try {
                    r = new BufferedReader(new InputStreamReader(
                            new FileInputStream(f), StandardCharsets.UTF_8));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (!line.startsWith("MemTotal:")) continue;
                        String[] a = line.trim().split("\\s+");
                        if (a.length >= 2) return Long.parseLong(a[1]) * 1024L;
                    }
                } catch (Exception ignored) {} finally { close(r); }
            }
            try {
                Class<?> c = Class.forName("com.sun.management.OperatingSystemMXBean");
                java.lang.reflect.Method m = c.getMethod("getTotalPhysicalMemorySize");
                Object v = m.invoke(java.lang.management.ManagementFactory.getOperatingSystemMXBean());
                if (v instanceof Number && ((Number) v).longValue() > 0)
                    return ((Number) v).longValue();
            } catch (Exception ignored) {}
            return -1L;
        }

        /** 存储总容量：工作目录所在分区的 getTotalSpace()。 */
        private static long romBytes() {
            try {
                long t = new File(System.getProperty("user.dir", "."))
                        .getAbsoluteFile().getTotalSpace();
                return t > 0 ? t : -1L;
            } catch (Exception ignored) { return -1L; }
        }

        private static String size(long bytes) {
            if (bytes <= 0) return "未知";
            double g = bytes / 1073741824.0;
            // 容器 / overlayfs 常把总空间报成 1EB 之类的虚拟容量，
            // 超过 100TB 一律视为无效，别在面板上打出「1048576GB ROM」。
            if (g > 100000.0) return "未知";
            if (g >= 1.0) return Math.round(g) + "GB";
            return Math.round(bytes / 1048576.0) + "MB";
        }
    }

    // =====================================================================
    // 首次启动向导：服务器名称 → 端口 → 渲染与模拟距离 → 正式开服
    // =====================================================================
    static final class SetupWizard {

        static void run(File root, BufferedReader stdin) {
            cleanupLegacySetupTxt(root);       // 旧版遗留件：只清本包生成的那份
            LanguageSetup.run(root, stdin);    // r52：首次启动语言设定（独立标记，不碰 8 行配置）
            File props = new File(root, "server.properties");
            if (hasSetupDone(props)) return;   // 已配置过（含 /reboot 软重启）→ 直接开服

            log("[首次启动] ===================================================");
            log("[首次启动] 欢迎使用 " + NAME + " " + VERSION + "，先做 3 步设置");
            log("[首次启动] ===================================================");

            // 唯一配置入口是 server.properties；不再读取、不再生成 setup.txt。
            String name = null, portRaw = null, rangeRaw = null;

            // 有输入框（桌面控制台 / MT 终端）：逐项交互
            log("[首次启动] ① 请输入服务器名称（任意字符，回车确认）：");
            String l1 = readLine(stdin);
            if (l1 == null) {
                log("[首次启动] 未检测到可交互输入框（管道 / 无终端 / MT 点执行），用默认值直接开服");
                log("[首次启动] 要改名 / 改端口 / 改距离：用文本编辑器改 server.properties 后重启即可");
            } else {
                name = l1.trim();
                log("[首次启动] ② 请输入服务器端口（默认 19132，回车用默认）：");
                String l2 = readLine(stdin);
                portRaw = (l2 == null) ? "" : l2.trim();
                log("[首次启动] ③ 请输入渲染与模拟距离（默认 16，范围 1-16）：");
                String l3 = readLine(stdin);
                rangeRaw = (l3 == null) ? "" : l3.trim();
            }

            // 名称：任意字符，只要求非空；不做字符过滤，中文/空格/符号都原样保留
            String serverName = (name == null || name.trim().isEmpty()) ? NAME : name.trim();
            int port = 19132;
            if (portRaw != null && !portRaw.isEmpty()) {
                try {
                    int v = Integer.parseInt(portRaw);
                    if (v < 1 || v > 65535) throw new NumberFormatException();
                    port = v;
                } catch (Exception e) {
                    log("[首次启动] ⚠ 端口「" + portRaw + "」不合法，已用默认 19132");
                }
            }
            int range = 16;
            if (rangeRaw != null && !rangeRaw.isEmpty()) {
                try {
                    int v = Integer.parseInt(rangeRaw);
                    if (v < 1 || v > 16) throw new NumberFormatException();
                    range = v;
                } catch (Exception e) {
                    log("[首次启动] ⚠ 距离「" + rangeRaw + "」不合法，已用默认 16");
                }
            }

            // 手写 UTF-8 写回：Properties.store() 会把中文转成 Unicode 转义序列，
            // 这里保持中文可读，服主用记事本/MT 文本编辑器能直接看懂改。
            // r42：向导也只写这 8 行，与交付配置同形；不再写注释 / 协议旋钮 / setup-done。
            StringBuilder sb = new StringBuilder();
            sb.append("server-name=").append(serverName).append("\n");
            sb.append("chunk-render-simulation-range=").append(range).append("\n");
            sb.append("server-port=").append(port).append("\n");
            sb.append("server-ip=0.0.0.0\n");
            sb.append("max-players=").append(DEFAULT_MAX_PLAYERS).append("\n");
            sb.append("chunk-length-prefix=int\n");
            sb.append("world-name=world\n");
            sb.append("level-seed=\n");
            try {
                Files.write(props.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                log("[首次启动] ✗ 写 server.properties 失败：" + e);
            }

            // 配置唯一落点：server.properties。不再生成 setup.txt。
            log("[首次启动] 配置已写入 server.properties（唯一配置入口）");

            log("[首次启动] 设置完成 → 名称=" + serverName + " | 端口=" + port
                    + " | 渲染与模拟距离=" + range + " | 人数上限=" + DEFAULT_MAX_PLAYERS
                    + " | MC " + MC_VERSION + " (协议 " + PROTOCOL + ") → 正式开服");
            log("[首次启动] ===================================================");
        }

        /** 只移除本包旧版自动生成的 setup.txt；服主自建文件一律保留并提示忽略。 */
        private static void cleanupLegacySetupTxt(File root) {
            File f = new File(root, "setup.txt");
            if (!f.isFile()) return;
            try {
                List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
                if (!lines.isEmpty() && lines.get(0).startsWith("# 星落核心首次设置")) {
                    if (f.delete()) {
                        log("[首次启动] 已移除旧版自动生成的 setup.txt（配置统一走 server.properties）");
                    }
                } else {
                    log("[首次启动] 检测到 setup.txt（非本包生成），已忽略并保留；配置请直接改 server.properties");
                }
            } catch (Exception e) {
                log("[首次启动] 检测到 setup.txt，已忽略并保留；配置请直接改 server.properties");
            }
        }

        /** r42：配置随包写好，只要文件里带 server-name 就视为已配置，直接开服。
         *  旧版靠 setup-done=true 判定，而那一行已从交付配置里去掉 —— 不改的话
         *  每次启动都会重弹向导、并把 8 行覆盖回旧版全量配置。旧包残留标记仍兼容。 */
        private static boolean hasSetupDone(File props) {
            if (!props.isFile()) return false;
            try {
                for (String l : Files.readAllLines(props.toPath(), StandardCharsets.UTF_8)) {
                    String t = l.trim();
                    if (t.equals("setup-done=true")) return true;
                    if (t.startsWith("server-name=") && t.length() > 12) return true;
                }
            } catch (Exception ignored) {}
            return false;
        }

        private static String readLine(BufferedReader stdin) {
            try { return stdin.readLine(); } catch (IOException e) { return null; }
        }
    }

    // =====================================================================
    // 配置
    // =====================================================================
    static final class Cfg {
        String serverName = "星落核心";
        int renderRange = 16;             // r42：与交付配置一致（半径，单位区块；上限 16）
        int port = 19132;
        String ip = "0.0.0.0";
        int maxPlayers = DEFAULT_MAX_PLAYERS;

        // ---- 游戏设置（kb100066：生存测试第一阶段，默认生存）----
        /** 0 生存 / 1 创造 / 2 冒险；kb100066 起默认生存。
         *  server.properties 的 gamemode=0 是唯一权威入口（缺省也按 0 走）。 */
        int gamemode = 0;
        /** kb100066：Allow-survival-mode-to-have-all-items —— true=生存模式下
         *  仍下发 0x79 全套创造菜单（41 项），false=生存不下发，只能靠破坏取物。 */
        boolean allowSurvivalAllItems = true;
        /** 玩家实体 ID：0.14.3 登录序列文档写 -1；真机若进世界后没实体可改 1。 */
        long entityId = -1L;
        int difficulty = 1;                 // 0 和平 / 1 简单 / 2 普通 / 3 困难
        boolean allowFlight = true;         // 创造模式飞行
        boolean commandsEnabled = true;
        int worldTime = 6000;               // 白天
        /** r19：默认关。1=打印 UDP↓帧 / UDP↓ / 封装 / 区块 逐包诊断（真机定位用）。
         *  之前默认 true，开服就刷屏；用户明确要求「不要显示」。 */
        boolean debugUdp = false;
        /** r19：默认关。1=状态行（20TPS/自动保存/区块/会话/皮肤…）也打印控制台；
         *  0=只写 logs/server.log，控制台不显示。错误/横幅/指令回执不受影响。 */
        boolean consoleStatus = false;
        boolean extraPackets = true;        // 补 SetHealth / SetDifficulty / 创造背包等
        /** 是否在登录回包里就推区块；0x8e 修好后默认 true，0xc8 到达仍补发 PlayStatus(3)。 */
        boolean pushOnLogin = true;
        /** 0.14+ 的 0x8e 包封装前缀（Nukkit-Retro RakNetInterface 实证）；设 0 可回退裸包。 */
        boolean wrapper8e = true;
        /** 初始/最小区块渲染半径。Nukkit-Retro Player.java:3660 实证 Math.max(5, ...)。 */
        int chunkRadius = 5;
        /** 20TPS 主循环每个连接每 tick 最多补几个区块（唯一持续补发点）。 */
        int chunksPerTick = 6;
        /** 玩家实体同步（PlayerList / AddPlayer / SetEntityData / MovePlayer 广播）。 */
        boolean playerSync = true;
        /** r14：1=回显客户端 LoginPacket 上传的真实皮肤/UUID（默认）/ 0=全用内置兜底皮肤。 */
        boolean useClientSkin = true;
        /** r15：0=皮肤 alpha 原样透传（默认，修黑块）/ 1=强制全不透明（旧行为，排查用）。 */
        boolean skinForceOpaque = false;

        // ---- r12：基础运行 / 玩法 ----
        boolean timeFlow = true;             // 世界时间随 20TPS 流动
        int timeBroadcastSeconds = 20;       // 每 N 秒向在线 PE 玩家同步 SetTime
        int autosaveSeconds = 60;            // 每 N 秒保存玩家 / 脏区块 / level.dat
        /** 0=只清半开会话、已登录不自动登出；>0 = N 秒无上行包自动登出（默认 30）。
         *  正常客户端每 5s 发 Connected Ping，30s 足够宽容；杀 APP 不发 0x15 也能清掉。 */
        int sessionTimeout = 30;
        boolean logFile = true;              // 同步落 logs/server.log
        boolean chatEnabled = true;          // 游戏内聊天 + 游戏内指令
        boolean buildEnabled = true;         // 破坏 / 放置方块
        /** 1=区块用 b1.7.3 生成器真实地形（默认）/ 0=旧平坦模板。 */
        boolean realTerrain = true;
        boolean timeFromLevel = false;       // 内部：world-time 为默认值时从 level.dat 恢复

        // ---- 协议兼容旋钮（真机仍卡时逐个翻，不用重出包）----
        /** r17：0xbf 区块包是否带 order 字节（layered 写 1 / columns 写 0）。 */
        boolean chunkOrderByte = true;
        /** r17：layered = Nukkit-Retro 0.13~0.15 官方 ORDER_LAYERED（83204 字节，默认）；
         *  columns = 旧 0.12 的 83200 列式 / subchunk = 1.2+ 8 子区块式（排查回退）。 */
        String chunkFormat = "layered";
        /** 区块 data 前长度前缀：auto(modern→varint/其余→int) / int / short / varint / none。 */
        String chunkLengthPrefix = "int";
        /** 整套游戏包编码：nukkit(Nukkit-Retro v0_14_3=70 源码，BE int) / modern(VarInt/LE，1.1+ 写法) / legacy(r5 旧 BE)。 */
        String packetLayout = "nukkit";

        String worldName = "world";
        long seed = 0L;
        /** r63：server.properties 里 level-seed 的原始文本。空 = 随机 / 沿用 level.dat，
         *  非空 = 新建世界时指定的种子。世界身份一律以 level.dat 的 RandomSeed 为准，
         *  不再把随机种子回写进配置（那 8 行保持钦定形态）。 */
        String seedRaw = "";
        /** seedRaw 非空时配置里指定的种子；仅用于「已有世界沿用 level.dat」的提示判定。 */
        long seedFromCfg = 0L;
        /** 副标题（服务器列表第二行 / 欢迎语第二行），不含服务器名称。
         *  r42：motd 不再写进 server.properties，默认值直接对齐旧版文件里的
         *  "0.14.3 · Alpha v0.0.2"，删键后列表副标题不退化。 */
        String motd = MC_VERSION + " · " + VERSION;

        /** r42：旧版「全量配置」模板，已不再写入 server.properties ——
         *  这 28 个键的值与 Cfg 字段默认值逐项相同，留空走内存默认即可。
         *  保留本方法仅作默认值清单，不再被向导 / 补齐路径调用。 */
        static void appendGameSettings(StringBuilder sb, Cfg c) {
            sb.append("# ---- 游戏设置 ----\n");
            sb.append("# gamemode: 0 生存 / 1 创造 / 2 冒险（默认生存）\n");
            sb.append("gamemode=").append(c.gamemode).append("\n");
            sb.append("Allow-survival-mode-to-have-all-items=")
              .append(c.allowSurvivalAllItems ? "true" : "false").append("\n");
            sb.append("# 玩家实体 ID：文档写 -1；进世界后没实体/不能动就改 1\n");
            sb.append("player-entity-id=").append(c.entityId).append("\n");
            sb.append("difficulty=").append(c.difficulty).append("\n");
            sb.append("allow-flight=").append(c.allowFlight ? 1 : 0).append("\n");
            sb.append("commands-enabled=").append(c.commandsEnabled ? 1 : 0).append("\n");
            sb.append("world-time=").append(c.worldTime).append("\n");
            sb.append("# 1=打印 UDP↓帧 / UDP↓ / 封装 / 区块 / 玩家 逐包诊断（真机定位用）；\n"
                    + "# 0=全部静音（默认）：不影响区块下发与玩家同步\n");
            sb.append("debug-udp=").append(c.debugUdp ? 1 : 0).append("\n");
            sb.append("# r19：1=状态行（20TPS/自动保存/区块/会话/皮肤…）也打印控制台；\n"
                    + "#     0=只写 logs/server.log（默认），控制台保持干净\n"
                    + "# 错误 / 横幅 / 指令回执 / 入服提示不受这两项影响\n");
            sb.append("console-status=").append(c.consoleStatus ? 1 : 0).append("\n");
            sb.append("extra-packets=").append(c.extraPackets ? 1 : 0).append("\n");
            sb.append("# 区块推送时机：1=登录即推（默认，0xc8 仍补发 PlayStatus(3)）/ 0=只等 0xc8\n");
            sb.append("push-chunks-on-login=").append(c.pushOnLogin ? 1 : 0).append("\n");
            sb.append("# 0.14+ 每个游戏包前的 0x8e 封装前缀（Nukkit-Retro 实证，根因修复项）\n");
            sb.append("packet-wrapper-8e=").append(c.wrapper8e ? 1 : 0).append("\n");
            sb.append("# 初始/最小渲染半径：Nukkit 0.14 源码至少 5（11x11=121 区块）\n");
            sb.append("chunk-radius=").append(c.chunkRadius).append("\n");
            sb.append("# 每个客户端包最多补发几个区块（按需加载节流）\n");
            sb.append("chunks-per-tick=").append(c.chunksPerTick).append("\n");
            sb.append("# 玩家实体同步：1=双方可见（默认）/ 0=只渲染世界\n");
            sb.append("player-sync=").append(c.playerSync ? 1 : 0).append("\n");
            sb.append("# r14：1=PlayerList 回显客户端登录上传的真实皮肤与 UUID（默认，修漆黑实体）\n"
                    + "#      0=所有人用内置兜底皮肤（排查用）\n");
            sb.append("use-client-skin=").append(c.useClientSkin ? 1 : 0).append("\n");
            sb.append("# r15：0=皮肤 alpha 原样透传（默认，第二层透明像素保持透明，不会变黑块）\n"
                    + "#      1=强制全不透明（r14 旧行为；若真机反而出现透明/黑影可翻回）\n");
            sb.append("skin-force-opaque=").append(c.skinForceOpaque ? 1 : 0).append("\n");
            sb.append("# ---- r12 基础运行 ----\n");
            sb.append("# 1=世界时间随 tick 流动（20TPS，每 tick +1，满 24000 归零）\n");
            sb.append("time-flow=").append(c.timeFlow ? 1 : 0).append("\n");
            sb.append("# 每 N 秒把世界时间同步给在线 PE 玩家\n");
            sb.append("time-broadcast-seconds=").append(c.timeBroadcastSeconds).append("\n");
            sb.append("# 每 N 秒自动保存玩家数据 / 修改过的区块 / level.dat\n");
            sb.append("autosave-seconds=").append(c.autosaveSeconds).append("\n");
            sb.append("# 0=不自动踢；>0 = N 秒无任何上行包自动登出（真机建议 90）\n");
            sb.append("session-timeout=").append(c.sessionTimeout).append("\n");
            sb.append("# 1=同步落 logs/server.log（关服/重启不丢）\n");
            sb.append("log-file=").append(c.logFile ? 1 : 0).append("\n");
            sb.append("# 游戏内聊天与游戏内指令 / 破坏放置方块 / b1.7.3 真实地形\n");
            sb.append("chat-enabled=").append(c.chatEnabled ? 1 : 0).append("\n");
            sb.append("build-enabled=").append(c.buildEnabled ? 1 : 0).append("\n");
            sb.append("real-terrain=").append(c.realTerrain ? 1 : 0).append("\n");
            sb.append("# ---- 协议兼容（真机仍卡时按顺序逐个翻，每次重启点一次）----\n");
            sb.append("# ① 区块体格式：layered(0.14 官方 ORDER_LAYERED 83204 字节，默认，修「生成地形中」卡住)\n"
                    + "#    / subchunk(1.2+ 8 子区块式) / columns(旧 0.12 的 83200 列式，排查回退)\n");
            sb.append("chunk-format=").append(c.chunkFormat).append("\n");
            sb.append("# ② 区块 data 长度前缀：auto / int / short / varint / none\n");
            sb.append("chunk-length-prefix=").append(c.chunkLengthPrefix).append("\n");
            sb.append("# ③ 区块包是否带 order 字节（layered=ORDER_LAYERED 1 / columns=ORDER_COLUMNS 0）\n");
            sb.append("chunk-order-byte=").append(c.chunkOrderByte ? 1 : 0).append("\n");
            sb.append("# ④ 整套游戏包编码：nukkit(Nukkit-Retro 0.14.3 源码，默认) /\n"
                    + "#    modern(VarInt/LE，1.1+ 写法，已知不兼容 0.14.3) / legacy(r5 旧 BE)\n");
            sb.append("packet-layout=").append(c.packetLayout).append("\n");
        }

        static Cfg load(File f) {
            Cfg c = new Cfg();
            Properties p = new Properties();
            if (f.isFile()) {
                FileInputStream in = null;
                try {
                    // 先保证 server-name 在文件里最多一行，再读，避免 Properties 取到旧值
                    dedupeServerName(f);
                    in = new FileInputStream(f);
                    p.load(new InputStreamReader(in, StandardCharsets.UTF_8));
                } catch (Exception e) {
                    log("[配置] ⚠ 读取失败，用默认值：" + e);
                } finally { close(in); }
            }
            c.serverName = p.getProperty("server-name", c.serverName).trim();
            if (c.serverName.isEmpty()) c.serverName = NAME;
            c.renderRange = intOf(p.getProperty("chunk-render-simulation-range"), c.renderRange, 1, 16);
            c.port = intOf(p.getProperty("server-port"), c.port, 1, 65535);
            c.ip = p.getProperty("server-ip", c.ip).trim();
            c.maxPlayers = intOf(p.getProperty("max-players"), c.maxPlayers, 1, 1000);
            c.gamemode = intOf(p.getProperty("gamemode"), c.gamemode, 0, 2);
            // kb100066：键名大小写按用户指定原样读（server.properties 里是混合大小写）。
            c.allowSurvivalAllItems = !"false".equalsIgnoreCase(
                    p.getProperty("Allow-survival-mode-to-have-all-items", "true").trim())
                    && !"0".equals(p.getProperty(
                            "Allow-survival-mode-to-have-all-items", "true").trim());
            c.entityId = longOf(p.getProperty("player-entity-id"), c.entityId);
            c.difficulty = intOf(p.getProperty("difficulty"), c.difficulty, 0, 3);
            c.allowFlight = !"0".equals(p.getProperty("allow-flight", "1").trim());
            c.commandsEnabled = !"0".equals(p.getProperty("commands-enabled", "1").trim());
            c.worldTime = intOf(p.getProperty("world-time"), c.worldTime, 0, 24000);
            c.debugUdp = !"0".equals(p.getProperty("debug-udp", "0").trim());
            c.consoleStatus = "1".equals(p.getProperty("console-status", "0").trim());
            CONSOLE_STATUS.set(c.consoleStatus);
            c.extraPackets = !"0".equals(p.getProperty("extra-packets", "1").trim());
            c.pushOnLogin = !"0".equals(p.getProperty("push-chunks-on-login", "1").trim());
            c.wrapper8e = !"0".equals(p.getProperty("packet-wrapper-8e", "1").trim());
            c.chunkRadius = (int) longOf(p.getProperty("chunk-radius"), c.chunkRadius);
            c.chunksPerTick = (int) longOf(p.getProperty("chunks-per-tick"), c.chunksPerTick);
            c.playerSync = !"0".equals(p.getProperty("player-sync", "1").trim());
            c.useClientSkin = !"0".equals(p.getProperty("use-client-skin", "1").trim());
            c.skinForceOpaque = "1".equals(p.getProperty("skin-force-opaque", "0").trim());
            c.timeFlow = !"0".equals(p.getProperty("time-flow", "1").trim());
            c.timeBroadcastSeconds = Math.max(1,
                    intOf(p.getProperty("time-broadcast-seconds"), c.timeBroadcastSeconds, 1, 3600));
            c.autosaveSeconds = Math.max(1,
                    intOf(p.getProperty("autosave-seconds"), c.autosaveSeconds, 1, 3600));
            c.sessionTimeout = intOf(p.getProperty("session-timeout"), c.sessionTimeout, 0, 3600);
            c.logFile = !"0".equals(p.getProperty("log-file", "1").trim());
            c.chatEnabled = !"0".equals(p.getProperty("chat-enabled", "1").trim());
            c.buildEnabled = !"0".equals(p.getProperty("build-enabled", "1").trim());
            c.realTerrain = !"0".equals(p.getProperty("real-terrain", "1").trim());
            c.timeFromLevel = (c.worldTime == 6000);   // 默认值才允许从 level.dat 恢复 /time 的结果
            LOG_FILE.set(c.logFile);
            c.chunkOrderByte = !"0".equals(p.getProperty("chunk-order-byte", "1").trim());
            c.chunkFormat = p.getProperty("chunk-format", c.chunkFormat).trim().toLowerCase(Locale.ROOT);
            c.chunkLengthPrefix = p.getProperty("chunk-length-prefix", c.chunkLengthPrefix)
                    .trim().toLowerCase(Locale.ROOT);
            c.packetLayout = p.getProperty("packet-layout", c.packetLayout)
                    .trim().toLowerCase(Locale.ROOT);
            c.worldName = p.getProperty("world-name", c.worldName).trim();
            if (c.worldName.isEmpty()) c.worldName = "world";
            String s = p.getProperty("level-seed", "").trim();
            c.seedRaw = s;
            // r63：这里只记「服主填了什么」。空 = 随机（新世界）/ 沿用 level.dat（已有世界）；
            // 种子最终由 resolveSeed() 决定，不再随机落配置、更不把随机值回写那一行。
            c.seed = s.isEmpty() ? 0L : parseSeed(s);
            c.seedFromCfg = c.seed;
            c.motd = p.getProperty("motd", c.motd).trim();

            // r42：缺文件 / 缺项 → 只补这 8 行（用户改过的值保留）。
            // 其余 28 个旋钮不再落盘，一律走 Cfg 字段默认值，行为与旧版 36 行完全一致。
            boolean missing = !f.isFile() || !p.containsKey("server-name")
                    || !p.containsKey("chunk-render-simulation-range")
                    || !p.containsKey("server-port") || !p.containsKey("server-ip")
                    || !p.containsKey("max-players")
                    || !p.containsKey("chunk-length-prefix")
                    || !p.containsKey("world-name")
                    || !p.containsKey("level-seed")
                    || !p.containsKey("gamemode")
                    || !p.containsKey("Allow-survival-mode-to-have-all-items");
            if (missing) {
                // 手写 UTF-8：中文可读，server-name 全文件只出现一次。
                // kb100066：补 gamemode(0生存 1创造) 与 Allow-survival-mode-to-have-all-items，
                // 服主改过的值一律保留（含已存在的 gamemode=1 创造）。
                StringBuilder sb = new StringBuilder();
                sb.append("server-name=").append(c.serverName).append("\n");
                sb.append("chunk-render-simulation-range=").append(c.renderRange).append("\n");
                sb.append("server-port=").append(c.port).append("\n");
                sb.append("server-ip=").append(c.ip).append("\n");
                sb.append("max-players=").append(c.maxPlayers).append("\n");
                sb.append("chunk-length-prefix=").append(c.chunkLengthPrefix).append("\n");
                sb.append("world-name=").append(c.worldName).append("\n");
                sb.append("level-seed=").append(c.seedRaw).append("\n");
                sb.append("# gamemode: 0生存 1创造（kb100066 生存测试第一阶段，默认 0）\n");
                sb.append("gamemode=").append(c.gamemode).append("\n");
                sb.append("Allow-survival-mode-to-have-all-items=")
                  .append(c.allowSurvivalAllItems ? "true" : "false").append("\n");
                try {
                    Files.write(f.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
                    status("[配置] 已写 " + f.getName()
                            + "（10 行 + 模式注释 / level-seed 保持原值）");
                } catch (Exception e) {
                    log("[配置] ⚠ 无法写回：" + e);
                }
            }
            // r63：删掉旧的「空 seed 写回固定值」逻辑。种子不再存 server.properties，
            // 改由 resolveSeed() 落在 level.dat；/reboot 与关服重开都从 level.dat 读回，
            // 同样不会换世界，但那 8 行配置永远保持钦定的空值形态。
            status("[配置] 名称=" + c.serverName + " | MC " + MC_VERSION + " (协议 " + PROTOCOL + ")"
                    + " | 模式=" + c.gamemode + "(" + Discovery.gamemodeName(c.gamemode) + ")"
                    + " | 生存全物品=" + c.allowSurvivalAllItems
                    + " | 人数上限=" + c.maxPlayers + " | 渲染模拟范围=" + c.renderRange
                    + " | " + c.ip + ":" + c.port + " | 世界=" + c.worldName
                    + " | level-seed=" + (s.isEmpty() ? "(空→随机/沿用 level.dat)" : s));
            return c;
        }

        /**
         * 一个配置文件里最多只能有一个服务器名称设置。
         * 若服主手动粘贴出多行 server-name（或旧版写回重复），保留最后一行，
         * 其余删掉并打印警告；motd 里不再夹带名称，避免出现「两个名字」。
         */
        private static void dedupeServerName(File f) {
            try {
                List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
                List<Integer> idx = new ArrayList<Integer>();
                for (int i = 0; i < lines.size(); i++) {
                    String t = lines.get(i).trim();
                    if (t.startsWith("server-name") && t.length() > 11 && t.charAt(11) == '=') {
                        idx.add(i);
                    } else if (t.startsWith("server-name=")) {
                        idx.add(i);
                    }
                }
                if (idx.size() <= 1) return;
                int keep = idx.get(idx.size() - 1);
                List<String> out = new ArrayList<String>();
                for (int i = 0; i < lines.size(); i++) {
                    if (idx.contains(i) && i != keep) continue;   // 只留最后一个
                    out.add(lines.get(i));
                }
                Files.write(f.toPath(), out, StandardCharsets.UTF_8);
                log("[配置] ⚠ 检测到 " + idx.size() + " 行 server-name，已合并为唯一一行："
                        + lines.get(keep).trim());
            } catch (Exception e) {
                log("[配置] ⚠ server-name 去重失败：" + e);
            }
        }

        private static long parseSeed(String s) {
            try { return Long.parseLong(s); } catch (Exception e) { return (long) s.hashCode(); }
        }
    }

    static int intOf(String s, int def, int min, int max) {
        try {
            int v = Integer.parseInt(s.trim());
            return Math.max(min, Math.min(max, v));
        } catch (Exception e) { return def; }
    }

    static long longOf(String s, long def) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return def; }
    }

    // =====================================================================
    // 目录布局
    // =====================================================================
    static final class Layout {
        final File root, coreDir, langDir, itemsDir, genDir;
        final File worldsDir, worldDir, playersDir, regionDir, levelDat;

        Layout(File root, String worldName) {
            this.root = root;
            this.coreDir = new File(root, "core");
            this.langDir = new File(coreDir, "lang");
            this.itemsDir = new File(coreDir, "items");
            this.genDir = new File(coreDir, "generator");
            this.worldsDir = new File(root, "worlds");
            this.worldDir = new File(worldsDir, worldName);
            this.playersDir = new File(worldDir, "Players");
            this.regionDir = new File(worldDir, "region");
            this.levelDat = new File(worldDir, "level.dat");
        }

        void ensure() {
            for (File d : Arrays.asList(coreDir, langDir, itemsDir, genDir,
                    worldsDir, worldDir, playersDir, regionDir)) {
                if (!d.isDirectory() && !d.mkdirs() && !d.isDirectory()) {
                    log("[目录] ⚠ 无法创建 " + d);
                }
            }
        }
    }


    // =====================================================================
    // kb100037：根目录封禁表 ban.txt / ban_ip.txt
    //   用户钦定的块格式，一条封禁一个花括号块：
    //     ban.txt      { ID: <玩家ID> / Reason: <原因> }
    //     ban_ip.txt   { ID: <玩家ID或IP> / Reason: <原因> / IP: <ip> }
    //   空表就是用户给的模板（ID:/Reason:/IP: 三个空字段）。
    //   ban_IP.txt（大写 IP）作为旧名兼容读取，写入统一落 ban_ip.txt。
    // =====================================================================
    /** kb100040：根目录 ops.txt，每行一个玩家ID（带换行），大小写不敏感。
     *  与 BanList 同款「缺文件自动补建空表」，但不做块格式 —— 用户钦定纯行表。 */
    static final class OpList {
        final File file;
        final java.util.List<String> names = new ArrayList<String>();

        OpList(File root) { this.file = new File(root, "ops.txt"); }

        synchronized void load() {
            names.clear();
            String t = readText(file);
            if (t != null) {
                for (String line : t.split("\\r?\\n")) {
                    String id = line.trim();
                    if (id.isEmpty() || id.startsWith("#")) continue;
                    boolean dup = false;
                    for (String n : names) if (n.equalsIgnoreCase(id)) { dup = true; break; }
                    if (!dup) names.add(id);
                }
            }
            if (!file.isFile()) write();          // 空表也落盘，起服即生成
        }

        private static String readText(File f) {
            if (!f.isFile()) return null;
            try { return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8); }
            catch (Exception e) { return null; }
        }

        synchronized boolean isOp(String name) {
            if (name == null) return false;
            for (String n : names) if (n.equalsIgnoreCase(name)) return true;
            return false;
        }
        synchronized void op(String id) {
            for (String n : names) if (n.equalsIgnoreCase(id)) return;
            names.add(id); write();
        }
        synchronized void deop(String id) {
            for (int i = 0; i < names.size(); i++)
                if (names.get(i).equalsIgnoreCase(id)) { names.remove(i); write(); return; }
        }
        private void write() {
            StringBuilder sb = new StringBuilder();
            for (String n : names) sb.append(n).append('\n');
            try { Files.write(file.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8)); }
            catch (Exception e) { log("[管理员] ✗ 写 ops.txt：" + e); }
        }
    }

    static final class BanList {
        static final class Entry {
            String id = "", reason = "", ip = "";
        }
        final File idFile, ipFile, legacyIpFile;
        final java.util.List<Entry> byId = new ArrayList<Entry>();
        final java.util.List<Entry> byIp = new ArrayList<Entry>();

        BanList(File root) {
            this.idFile = new File(root, "ban.txt");
            this.ipFile = new File(root, "ban_ip.txt");
            this.legacyIpFile = new File(root, "ban_IP.txt");
        }

        synchronized void load() {
            byId.clear(); byIp.clear();
            byId.addAll(read(idFile));
            File src = ipFile.isFile() ? ipFile
                    : (legacyIpFile.isFile() ? legacyIpFile : ipFile);
            byIp.addAll(read(src));
            // 空模板也落盘：新装 / 装补丁后起服即生成根目录两个文件
            if (!idFile.isFile()) write(idFile, byId, false);
            if (!ipFile.isFile()) write(ipFile, byIp, true);
        }

        private static java.util.List<Entry> read(File f) {
            java.util.List<Entry> out = new ArrayList<Entry>();
            String t = readText(f);
            if (t == null) return out;
            Entry cur = null;
            for (String line : t.split("\\r?\\n")) {
                String s = line.trim();
                if ("{".equals(s)) { cur = new Entry(); continue; }
                if ("}".equals(s)) {
                    if (cur != null && !cur.id.isEmpty()) out.add(cur);
                    cur = null; continue;
                }
                if (cur == null) continue;
                int p = s.indexOf(':');
                if (p < 0) continue;
                String k = s.substring(0, p).trim(), v = s.substring(p + 1).trim();
                if ("ID".equalsIgnoreCase(k)) cur.id = v;
                else if ("Reason".equalsIgnoreCase(k)) cur.reason = v;
                else if ("IP".equalsIgnoreCase(k)) cur.ip = v;
            }
            if (cur != null && !cur.id.isEmpty()) out.add(cur);
            return out;
        }

        private static String readText(File f) {
            if (!f.isFile()) return null;
            try { return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8); }
            catch (Exception e) { return null; }
        }

        private static void write(File f, java.util.List<Entry> es, boolean withIp) {
            StringBuilder sb = new StringBuilder();
            if (es.isEmpty()) {
                sb.append("{\nID:\nReason:\n");
                if (withIp) sb.append("IP:\n");
                sb.append("}\n");
            } else for (Entry e : es) {
                sb.append("{\nID: ").append(e.id)
                  .append("\nReason: ").append(e.reason).append('\n');
                if (withIp) sb.append("IP: ").append(e.ip).append('\n');
                sb.append("}\n");
            }
            try { Files.write(f.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8)); }
            catch (Exception e) { log("[封禁] ✗ 写 " + f.getName() + "：" + e); }
        }

        /** 返回原因（可能为空串 = 无原因封禁），null = 未封禁。 */
        synchronized String reasonForId(String id) {
            if (id == null) return null;
            for (Entry e : byId)
                if (e.id.equalsIgnoreCase(id)) return e.reason;
            return null;
        }
        /** ip 精确匹配 IP 字段；直接用 IP 字面量封禁时 ID 字段就是该 IP。 */
        synchronized String reasonForIp(String ip) {
            if (ip == null || ip.isEmpty()) return null;
            for (Entry e : byIp)
                if (e.ip.equals(ip) || e.id.equals(ip)) return e.reason;
            return null;
        }

        synchronized void banId(String id, String reason) {
            for (Entry e : byId)
                if (e.id.equalsIgnoreCase(id)) { e.reason = reason; write(idFile, byId, false); return; }
            Entry e = new Entry(); e.id = id; e.reason = reason;
            byId.add(e); write(idFile, byId, false);
        }
        synchronized void banIp(String arg, String ip, String reason) {
            for (Entry e : byIp)
                if (e.id.equalsIgnoreCase(arg) || (!ip.isEmpty() && e.ip.equals(ip))) {
                    e.id = arg; e.ip = ip; e.reason = reason;
                    write(ipFile, byIp, true); return;
                }
            Entry e = new Entry(); e.id = arg; e.ip = ip; e.reason = reason;
            byIp.add(e); write(ipFile, byIp, true);
        }
        synchronized boolean unbanId(String id) {
            boolean changed = false;
            for (java.util.Iterator<Entry> it = byId.iterator(); it.hasNext();)
                if (it.next().id.equalsIgnoreCase(id)) { it.remove(); changed = true; }
            if (changed) write(idFile, byId, false);
            return changed;
        }
        /** 返回被删条目里的 IP（没有记录时返回参数本身，参数即 IP 时可直接用于回执）。 */
        synchronized String unbanIp(String arg) {
            String found = "";
            boolean changed = false;
            for (java.util.Iterator<Entry> it = byIp.iterator(); it.hasNext();) {
                Entry e = it.next();
                if (e.id.equalsIgnoreCase(arg) || e.ip.equals(arg)) {
                    if (!e.ip.isEmpty()) found = e.ip;
                    it.remove(); changed = true;
                }
            }
            if (changed) write(ipFile, byIp, true);
            return changed ? (found.isEmpty() ? arg : found) : "";
        }
        /** 按封禁表里记录反查某玩家 ID 对应的 IP。 */
        synchronized String recordedIp(String id) {
            for (Entry e : byIp)
                if (e.id.equalsIgnoreCase(id) && !e.ip.isEmpty()) return e.ip;
            return "";
        }
    }

    // =====================================================================
    // r63：世界种子以 level.dat 为唯一权威
    //   level.dat 存在           → 读 RandomSeed 沿用（配置填值只对新建世界生效）
    //   level.dat 不存在 + 填了值 → 用该值建新世界
    //   level.dat 不存在 + 空     → 随机
    //   随机 / 指定的种子随后由 World.loadOrCreate() 写进 level.dat；
    //   server.properties 那 8 行一个字都不回写。
    //   /reboot 与关服重开都从 level.dat 读回，同样不会换世界。
    // =====================================================================
    static void resolveSeed(Cfg cfg, Layout d) {
        Long saved = null;
        if (d.levelDat.isFile()) {
            try {
                saved = Nbt.findLong(readAll(d.levelDat), "RandomSeed");
            } catch (Exception e) {
                log("[世界] ⚠ level.dat 种子不可读：" + e);
            }
        }
        if (saved != null) {
            cfg.seed = saved;
            if (!cfg.seedRaw.isEmpty() && cfg.seed != cfg.seedFromCfg) {
                status("[世界] level-seed 只对新建世界生效；已有世界沿用 level.dat 的种子 "
                        + saved + "（要换世界请删 worlds/" + cfg.worldName + "/level.dat）");
            }
            status("[世界] 从 level.dat 载入世界种子 = " + saved);
        } else if (!cfg.seedRaw.isEmpty()) {
            status("[世界] 新世界使用 server.properties 指定的种子 = " + cfg.seed);
        } else {
            cfg.seed = new Random().nextLong();
            status("[世界] level-seed 为空，随机生成世界种子 = " + cfg.seed);
        }
    }

    // =====================================================================
    // 语言 / 物品 / 生成器参数（都真从 core/ 读）
    // =====================================================================
    static final class Lang {
        final Properties p = new Properties();
        final String code, display;
        Lang(File dir) {
            String c = LanguageSetup.read(dir);
            File f = new File(dir, c + ".lang");
            if (!f.isFile()) {                       // 服主删了某语言文件 → 安全回退
                c = LanguageSetup.DEFAULT;
                f = new File(dir, "zh_CN.lang");
            }
            this.code = c;
            this.display = LanguageSetup.display(c);
            if (f.isFile()) {
                InputStreamReader r = null;
                try {
                    r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8);
                    p.load(r);
                } catch (Exception e) { log("[语言设定] ⚠ " + e); } finally { close(r); }
            }
            // r22：`<玩家>` 是占位符，不是字面 "player"。真机截图确认用户要的是
            // 真实玩家名（Furry_1145 进服却显示 "player 加入了服务器"）。
            // 入服与退出对称，都把 {0} 换成真实名字；仍只有一条，不追加欢迎语/横幅/服名。
            // 服主若真想要固定字面，把 join.message 写成不含 {0} 的文本即可原样下发。
            if (!p.containsKey("join.message"))
                p.setProperty("join.message", "§e{0} 加入了服务器");
            if (!p.containsKey("leave.message"))
                p.setProperty("leave.message", "§e{0} 退出了服务器");
            // r53：横幅收尾后的语言设定行，纯文案、带前导空格，替代旧「[语言] 已加载 …」。
            worldLine(" [语言设定] " + code + " " + display);
        }
        String join(String name) { return p.getProperty("join.message").replace("{0}", name); }
        String leave(String name) { return p.getProperty("leave.message").replace("{0}", name); }
    }

    // =====================================================================
    // kb100035：声音 / 世界事件全面修复
    //   权威依据（protocol 70 / 0.14.3）：
    //     · Genisys_0.14.3_发布版 Info.php：LEVEL_EVENT_PACKET = 0xa2,
    //       BLOCK_EVENT_PACKET = 0xa3, ENTITY_EVENT_PACKET = 0xa4
    //     · Genisys LevelEventPacket::encode：putShort(evid) + putFloat(x/y/z)
    //       + putInt(data)；Nukkit LevelEventPacket 的 isBefore0160 分支同布局
    //     · 客户端 libminecraftpe.so 反汇编 LevelEventPacket::write 位序列
    //       8(pid) / 0x10(evid) / 0x20×4（3 个 float + 1 个 int），
    //       read 侧 0x10 / 0x20×5，逐项对齐
    //     · APK assets/sounds/sounds.json + dig/、step/ 目录：
    //       stone/wood/grass/gravel/sand/cloth/snow 七类材质音效真实存在
    // =====================================================================
    static final class Sounds {
        // Genisys LevelEventPacket 全量常量（0.14.3 客户端认得的 evid）
        static final int EVENT_SOUND_CLICK = 1000;
        static final int EVENT_SOUND_CLICK_FAIL = 1001;
        static final int EVENT_SOUND_SHOOT = 1002;
        static final int EVENT_SOUND_DOOR = 1003;
        static final int EVENT_SOUND_FIZZ = 1004;
        static final int EVENT_SOUND_TNT = 1005;
        static final int EVENT_SOUND_GHAST = 1007;
        static final int EVENT_SOUND_GHAST_SHOOT = 1008;
        static final int EVENT_SOUND_BLAZE_SHOOT = 1009;
        static final int EVENT_SOUND_DOOR_BUMP = 1010;
        static final int EVENT_SOUND_DOOR_CRASH = 1012;
        static final int EVENT_SOUND_BAT_FLY = 1015;
        static final int EVENT_SOUND_ZOMBIE_INFECT = 1016;
        static final int EVENT_SOUND_ZOMBIE_HEAL = 1017;
        static final int EVENT_SOUND_ENDERMAN_TELEPORT = 1018;
        static final int EVENT_SOUND_ANVIL_BREAK = 1020;
        static final int EVENT_SOUND_ANVIL_USE = 1021;
        static final int EVENT_SOUND_ANVIL_FALL = 1022;
        static final int EVENT_PARTICLE_SHOOT = 2000;
        static final int EVENT_PARTICLE_DESTROY = 2001;
        static final int EVENT_PARTICLE_SPLASH = 2002;
        static final int EVENT_PARTICLE_EYE_DESPAWN = 2003;
        static final int EVENT_PARTICLE_SPAWN = 2004;
        static final int EVENT_START_RAIN = 3001;
        static final int EVENT_START_THUNDER = 3002;
        static final int EVENT_STOP_RAIN = 3003;
        static final int EVENT_STOP_THUNDER = 3004;
        static final int EVENT_SOUND_BUTTON_CLICK = 3500;
        static final int EVENT_SOUND_EXPLODE = 3501;
        static final int EVENT_SOUND_SPELL = 3504;
        static final int EVENT_SOUND_SPLASH = 3506;
        static final int EVENT_SOUND_GRAY_SPLASH = 3507;
        static final int EVENT_SET_DATA = 4000;
        static final int EVENT_PLAYERS_SLEEPING = 9800;
        static final int EVENT_ADD_PARTICLE_MASK = 0x4000;
        // Nukkit 0.14 分支补充（挖掘进度 / 放置，客户端侧事件，仅作白名单用）
        static final int EVENT_BLOCK_START_BREAK = 3600;
        static final int EVENT_BLOCK_STOP_BREAK = 3601;

        /** 上行 0xa2 允许中转发给其他在线玩家的 evid：只放声音与挖掘进度类，
         *  粒子/天气/SET_DATA 由服务端权威发包，转发会造成重复特效。 */
        static boolean isSoundEvent(int e) {
            return (e >= 1000 && e <= 1022)
                    || (e >= 3500 && e <= 3507)
                    || e == 3600 || e == 3601;
        }
        static boolean isKnownEvent(int e) {
            return isSoundEvent(e)
                    || (e >= 2000 && e <= 2004)
                    || (e >= 3001 && e <= 3004)
                    || e == EVENT_SET_DATA || e == EVENT_PLAYERS_SLEEPING
                    || (e & EVENT_ADD_PARTICLE_MASK) != 0;
        }
        /** 物品自身 stepSound → 客户端 dig./step. 音效名（sounds.json 里的分类）。
         *  未登记的材质退回 stone；服务端不渲染声音，只用于诊断与后续行为。 */
        static String materialOf(String step) {
            if (step == null) return "stone";
            String s = step.toLowerCase();
            if (s.equals("wood")) return "wood";
            if (s.equals("grass") || s.equals("earth") || s.equals("plant")) return "grass";
            if (s.equals("gravel")) return "gravel";
            if (s.equals("sand")) return "sand";
            if (s.equals("cloth") || s.equals("wool")) return "cloth";
            if (s.equals("snow")) return "snow";
            return "stone";
        }
        static String digOf(String step) { return "dig." + materialOf(step); }
        static String stepOf(String step) { return "step." + materialOf(step); }
    }

    static final class Blocks {
        // b1.7.3 方块 id：基岩 7 / 泥土 3 / 草方块 2 / 原石 4 / 石头 1
        int bedrock = 7, dirt = 3, grass = 2, cobble = 4, stone = 1, air = 0;
        final Properties p = new Properties();

        // =================================================================
        // kb100034：b1.7.3 风格的「每个物品一个独立对象 + 自己的数值与属性」
        //   Block(na) : blocksList[id] + iconIndex + Material + setHardness /
        //               setStepSound / setBlockName / setBlockUnbreakable /
        //               setRequiresSelfNotify + opaqueCube / lightOpacity 查表
        //   Item(ej)  : itemsList[256+id] + maxStackSize + hasSubtypes
        //   ItemStack : stackSize / itemID / itemDamage
        // 这里 ItemDef = Block + Item 合体，但不再是「所有 id 共用一张通用表」：
        // 每个 id 由 registerDefaults() 单独 new + 链式 setXxx 注册进 defs，
        // 拥有各自独立的字段实例；items.properties 只做逐项覆盖/新增。
        // =================================================================
        static final class ItemDef {
            final int id;
            String key;                    // setBlockName → "tile.xxx" 翻译键
            int icon;                      // Block(id, iconIndex) 第二参数
            String material;               // Material: rock/wood/earth/plant/air
            float hardness;                // setHardness
            String stepSound;             // soundStone/Wood/GrassFootstep
            boolean solid;                 // 服务端 AABB 碰撞
            boolean opaque;                // isOpaqueCube
            int lightOpacity;              // lightOpacity 查表
            int lightValue;                // lightValue 查表
            boolean unbreakable;           // setBlockUnbreakable
            boolean requiresSelfNotify;    // setRequiresSelfNotify
            boolean hasSubtypes;           // ItemSapling / ItemLog 等子类
            int[] damages;                 // 允许的 ItemStack.itemDamage
            int maxStack;                  // Item.maxStackSize
            /** 服主在 items.properties 第 5 段自定义的任意属性，逐物品独立持有。 */
            final java.util.LinkedHashMap<String, String> attrs =
                    new java.util.LinkedHashMap<String, String>();

            ItemDef(int id, String key) {
                this.id = id;
                this.key = key;
                this.icon = 0;
                this.material = "rock";
                this.hardness = 1.0f;
                this.stepSound = "stone";
                this.solid = true;
                this.opaque = true;
                this.lightOpacity = 255;
                this.lightValue = 0;
                this.unbreakable = false;
                this.requiresSelfNotify = false;
                this.hasSubtypes = false;
                this.damages = new int[]{0};
                this.maxStack = 64;
            }
            // b1.7.3 同款链式 builder：每个 setter 只改本对象自己的字段
            ItemDef setBlockName(String k) { this.key = k; return this; }
            ItemDef setIcon(int v) { this.icon = v; return this; }
            ItemDef setMaterial(String v) { this.material = v; return this; }
            ItemDef setHardness(float v) { this.hardness = v; return this; }
            ItemDef setStepSound(String v) { this.stepSound = v; return this; }
            ItemDef setSolid(boolean v) { this.solid = v; return this; }
            ItemDef setOpaque(boolean v) { this.opaque = v; return this; }
            ItemDef setLightOpacity(int v) { this.lightOpacity = v; return this; }
            ItemDef setLightValue(int v) { this.lightValue = v; return this; }
            ItemDef setUnbreakable() { return setUnbreakable(true); }
            ItemDef setUnbreakable(boolean v) { this.unbreakable = v; return this; }
            ItemDef setRequiresSelfNotify() { return setRequiresSelfNotify(true); }
            ItemDef setRequiresSelfNotify(boolean v) { this.requiresSelfNotify = v; return this; }
            ItemDef setHasSubtypes(boolean v) { this.hasSubtypes = v; return this; }
            ItemDef setDamages(int... v) {
                this.damages = (v == null || v.length == 0) ? new int[]{0} : v;
                this.hasSubtypes = this.damages.length > 1;
                return this;
            }
            ItemDef setMaxStackSize(int v) { if (v > 0 && v <= 64) this.maxStack = v; return this; }
            ItemDef setAttr(String k, String v) { this.attrs.put(k, v); return this; }
            String attr(String k) { return attrs.get(k); }

            boolean allows(int d) {
                for (int v : damages) if (v == d) return true;
                return false;
            }
            /** 诊断串：把本物品自己的数值与属性逐项列出来（供调试/探针）。 */
            String describe() {
                StringBuilder sb = new StringBuilder();
                sb.append(id).append('|').append(key)
                  .append("|icon=").append(icon)
                  .append("|material=").append(material)
                  .append("|hardness=").append(hardness)
                  .append("|step=").append(stepSound)
                  .append("|solid=").append(solid)
                  .append("|opaque=").append(opaque)
                  .append("|lightOpacity=").append(lightOpacity)
                  .append("|lightValue=").append(lightValue)
                  .append("|unbreakable=").append(unbreakable)
                  .append("|selfNotify=").append(requiresSelfNotify)
                  .append("|hasSubtypes=").append(hasSubtypes)
                  .append("|maxStack=").append(maxStack)
                  .append("|damages=");
                for (int i = 0; i < damages.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(damages[i]);
                }
                for (java.util.Map.Entry<String, String> e : attrs.entrySet())
                    sb.append('|').append(e.getKey()).append('=').append(e.getValue());
                return sb.toString();
            }
        }

        /** r40：服务端唯一物品表。客户端创造栏 / 使用 / 放置 / 世界写入全以此为准。
         *  0（空气）恒在表内；每个 id 在 defs 里都有且只有一个独立 ItemDef。
         *  items.properties 每行：
         *    id=翻译键|solid|damages|maxStack|属性=值;属性=值;...
         *  第 5 段属性覆盖内置字段（hardness/step/material/icon/opaque/
         *  lightOpacity/lightValue/unbreakable/selfNotify/hasSubtypes），
         *  其余键原样进该物品自己的 attrs。旧 4 段格式继续可用。 */
        final java.util.LinkedHashSet<Integer> known = new java.util.LinkedHashSet<Integer>();
        final java.util.LinkedHashMap<Integer, ItemDef> defs =
                new java.util.LinkedHashMap<Integer, ItemDef>();
        final Properties names = new Properties();     // core/lang/<code>.lang 的翻译表

        /** b1.7.3 <clinit> 式静态注册表：每个方块独立 new + 链式属性，不共用模板。 */
        private void registerDefaults() {
            defs.put(Integer.valueOf(0), new ItemDef(0, "#air")
                    .setIcon(0).setMaterial("air").setHardness(0f).setStepSound("")
                    .setSolid(false).setOpaque(false).setLightOpacity(0)
                    .setDamages(0).setMaxStackSize(64));
            defs.put(Integer.valueOf(1), new ItemDef(1, "tile.stone")
                    .setIcon(1).setMaterial("rock").setHardness(1.5f).setStepSound("stone")
                    .setSolid(true).setOpaque(true).setLightOpacity(255));
            defs.put(Integer.valueOf(2), new ItemDef(2, "tile.grass")
                    .setIcon(2).setMaterial("earth").setHardness(0.6f).setStepSound("grass")
                    .setSolid(true).setOpaque(true).setLightOpacity(255));
            defs.put(Integer.valueOf(3), new ItemDef(3, "tile.dirt")
                    .setIcon(3).setMaterial("earth").setHardness(0.5f).setStepSound("grass")
                    .setSolid(true).setOpaque(true).setLightOpacity(255));
            defs.put(Integer.valueOf(4), new ItemDef(4, "tile.stonebrick")
                    .setIcon(16).setMaterial("rock").setHardness(2.0f).setStepSound("stone")
                    .setSolid(true).setOpaque(true).setLightOpacity(255));
            defs.put(Integer.valueOf(5), new ItemDef(5, "tile.wood")
                    .setIcon(4).setMaterial("wood").setHardness(2.0f).setStepSound("wood")
                    .setSolid(true).setOpaque(true).setLightOpacity(255)
                    .setRequiresSelfNotify());
            defs.put(Integer.valueOf(6), new ItemDef(6, "tile.sapling")
                    .setIcon(15).setMaterial("plant").setHardness(0.0f).setStepSound("grass")
                    .setSolid(false).setOpaque(false).setLightOpacity(0)
                    .setRequiresSelfNotify());
            defs.put(Integer.valueOf(7), new ItemDef(7, "tile.bedrock")
                    .setIcon(17).setMaterial("rock").setHardness(-1f).setStepSound("stone")
                    .setSolid(true).setOpaque(true).setLightOpacity(255)
                    .setUnbreakable());
            // kb100043：b1.7.3 Block.<clinit> 的 12..18 逐项独立注册。
            //  图标/硬度/脚步声/lightOpacity 取自 Block.java:552-558；
            //  damage 只允许 0（橡木/橡树），不开放云杉/白桦/丛林变体。
            defs.put(Integer.valueOf(12), new ItemDef(12, "tile.sand")
                    .setIcon(18).setMaterial("sand").setHardness(0.5f).setStepSound("sand")
                    .setSolid(true).setOpaque(true).setLightOpacity(255));
            defs.put(Integer.valueOf(13), new ItemDef(13, "tile.gravel")
                    .setIcon(19).setMaterial("gravel").setHardness(0.6f).setStepSound("gravel")
                    .setSolid(true).setOpaque(true).setLightOpacity(255));
            defs.put(Integer.valueOf(14), new ItemDef(14, "tile.oreGold")
                    .setIcon(32).setMaterial("rock").setHardness(3.0f).setStepSound("stone")
                    .setSolid(true).setOpaque(true).setLightOpacity(255));
            defs.put(Integer.valueOf(15), new ItemDef(15, "tile.oreIron")
                    .setIcon(33).setMaterial("rock").setHardness(3.0f).setStepSound("stone")
                    .setSolid(true).setOpaque(true).setLightOpacity(255));
            defs.put(Integer.valueOf(16), new ItemDef(16, "tile.oreCoal")
                    .setIcon(34).setMaterial("rock").setHardness(3.0f).setStepSound("stone")
                    .setSolid(true).setOpaque(true).setLightOpacity(255));
            defs.put(Integer.valueOf(17), new ItemDef(17, "tile.log")
                    .setIcon(20).setMaterial("wood").setHardness(2.0f).setStepSound("wood")
                    .setSolid(true).setOpaque(true).setLightOpacity(255)
                    .setRequiresSelfNotify().setAttr("variant", "oak"));
            defs.put(Integer.valueOf(18), new ItemDef(18, "tile.leaves")
                    .setIcon(52).setMaterial("plant").setHardness(0.2f).setStepSound("grass")
                    .setSolid(true).setOpaque(false).setLightOpacity(1)
                    .setRequiresSelfNotify().setAttr("variant", "oak"));
            // kb100065：b1.7.3 Block.<clinit> 的装饰/功能方块逐项独立注册。
            //  图标取 terrain.png 索引、硬度/脚步声取 Block.java:559-581；
            //  35 羊毛 16 个 damage 由 setDamages 自动打开 hasSubtypes（同 ItemCloth）。
            defs.put(Integer.valueOf(19), new ItemDef(19, "tile.sponge")
                    .setIcon(48).setMaterial("sponge").setHardness(0.6f).setStepSound("grass")
                    .setSolid(true).setOpaque(true).setLightOpacity(255).setDamages(0));
            defs.put(Integer.valueOf(20), new ItemDef(20, "tile.glass")
                    .setIcon(49).setMaterial("glass").setHardness(0.3f).setStepSound("glass")
                    .setSolid(true).setOpaque(false).setLightOpacity(0).setDamages(0));
            defs.put(Integer.valueOf(35), new ItemDef(35, "tile.cloth")
                    .setIcon(64).setMaterial("cloth").setHardness(0.8f).setStepSound("cloth")
                    .setSolid(true).setOpaque(true).setLightOpacity(255)
                    .setRequiresSelfNotify()
                    .setDamages(0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15));
            defs.put(Integer.valueOf(37), new ItemDef(37, "tile.flower")
                    .setIcon(13).setMaterial("plant").setHardness(0.0f).setStepSound("grass")
                    .setSolid(false).setOpaque(false).setLightOpacity(0).setDamages(0));
            defs.put(Integer.valueOf(38), new ItemDef(38, "tile.rose")
                    .setIcon(12).setMaterial("plant").setHardness(0.0f).setStepSound("grass")
                    .setSolid(false).setOpaque(false).setLightOpacity(0).setDamages(0));
            //  棕蘑菇 b1.7.3 setLightValue(0.125F) → (int)(0.125*15)=1
            defs.put(Integer.valueOf(39), new ItemDef(39, "tile.mushroom")
                    .setIcon(29).setMaterial("plant").setHardness(0.0f).setStepSound("grass")
                    .setSolid(false).setOpaque(false).setLightOpacity(0)
                    .setLightValue(1).setDamages(0));
            defs.put(Integer.valueOf(40), new ItemDef(40, "tile.mushroom")
                    .setIcon(28).setMaterial("plant").setHardness(0.0f).setStepSound("grass")
                    .setSolid(false).setOpaque(false).setLightOpacity(0).setDamages(0));
            defs.put(Integer.valueOf(41), new ItemDef(41, "tile.blockGold")
                    .setIcon(23).setMaterial("iron").setHardness(3.0f).setStepSound("metal")
                    .setSolid(true).setOpaque(true).setLightOpacity(255).setDamages(0));
        }

        /** 把 items.properties 第 5 段属性应用到这个 id 自己的 ItemDef 上。 */
        private void applyAttrs(ItemDef d, String seg) {
            for (String kv : seg.split(";")) {
                int q = kv.indexOf('=');
                if (q < 0) continue;
                String k = kv.substring(0, q).trim(), v = kv.substring(q + 1).trim();
                if (k.isEmpty()) continue;
                try {
                    if (k.equals("icon")) d.setIcon(Integer.parseInt(v));
                    else if (k.equals("material")) d.setMaterial(v);
                    else if (k.equals("hardness")) d.setHardness(Float.parseFloat(v));
                    else if (k.equals("step")) d.setStepSound(v);
                    else if (k.equals("opaque")) d.setOpaque(!v.equals("0"));
                    else if (k.equals("lightOpacity")) d.setLightOpacity(Integer.parseInt(v));
                    else if (k.equals("lightValue")) d.setLightValue(Integer.parseInt(v));
                    else if (k.equals("unbreakable")) d.setUnbreakable(!v.equals("0"));
                    else if (k.equals("selfNotify")) d.setRequiresSelfNotify(!v.equals("0"));
                    else if (k.equals("hasSubtypes")) d.setHasSubtypes(!v.equals("0"));
                    else d.setAttr(k, v);
                } catch (NumberFormatException ignored) { }
            }
        }

        Blocks(File dir) {
            File f = new File(dir, "blocks.properties");
            if (f.isFile()) {
                InputStreamReader r = null;
                try {
                    r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8);
                    p.load(r);
                    bedrock = Integer.parseInt(p.getProperty("bedrock", "7").trim());
                    dirt = Integer.parseInt(p.getProperty("dirt", "3").trim());
                    grass = Integer.parseInt(p.getProperty("grass", "2").trim());
                    cobble = Integer.parseInt(p.getProperty("cobblestone", "4").trim());
                    stone = Integer.parseInt(p.getProperty("stone", "1").trim());
                } catch (Exception e) { } finally { close(r); }
            }
            registerDefaults();
            known.add(air);
            for (int v : new int[]{stone, grass, dirt, cobble, bedrock})
                if (v >= 0 && v <= 127) known.add(v);
            // kb100026：翻译键→显示名，等价于 b1.7.3 的 lang/en_US.lang。
            File langDir = new File(dir.getParentFile(), "lang");
            String code = LanguageSetup.read(langDir);
            File lf = new File(langDir, code + ".lang");
            if (!lf.isFile()) lf = new File(langDir, LanguageSetup.DEFAULT + ".lang");
            if (lf.isFile()) {
                InputStreamReader lr = null;
                try {
                    lr = new InputStreamReader(new FileInputStream(lf), StandardCharsets.UTF_8);
                    names.load(lr);
                } catch (Exception e) { } finally { close(lr); }
            }
            File items = new File(dir, "items.properties");
            if (items.isFile()) {
                InputStreamReader ir = null;
                try {
                    ir = new InputStreamReader(new FileInputStream(items), StandardCharsets.UTF_8);
                    Properties ip = new Properties();
                    ip.load(ir);
                    for (String k : ip.stringPropertyNames()) {
                        try {
                            int v = Integer.parseInt(k.trim());
                            if (v < 0 || v > 127) continue;
                            known.add(v);
                            String[] fd = ip.getProperty(k).trim().split("\\|", -1);
                            ItemDef d = defs.get(Integer.valueOf(v));
                            if (d == null) d = new ItemDef(v, "#" + v);   // 新 id 独立注册
                            if (fd.length > 0 && !fd[0].isEmpty()) d.setBlockName(fd[0]);
                            if (fd.length > 1 && !fd[1].isEmpty()) d.setSolid(!"0".equals(fd[1].trim()));
                            if (fd.length > 2 && !fd[2].isEmpty()) {
                                java.util.ArrayList<Integer> ds = new java.util.ArrayList<Integer>();
                                for (String s : fd[2].split(",")) {
                                    try {
                                        int q = Integer.parseInt(s.trim());
                                        if (q >= 0 && q <= 15 && !ds.contains(Integer.valueOf(q)))
                                            ds.add(Integer.valueOf(q));
                                    } catch (NumberFormatException ignored) { }
                                }
                                if (!ds.isEmpty()) {
                                    int[] arr = new int[ds.size()];
                                    for (int i = 0; i < arr.length; i++) arr[i] = ds.get(i).intValue();
                                    d.setDamages(arr);
                                }
                            }
                            if (fd.length > 3) try { d.setMaxStackSize(Integer.parseInt(fd[3].trim())); }
                            catch (NumberFormatException ignored) { }
                            if (fd.length > 4 && !fd[4].isEmpty()) applyAttrs(d, fd[4]);
                            defs.put(Integer.valueOf(v), d);
                        } catch (NumberFormatException ignored) { }
                    }
                } catch (Exception e) { } finally { close(ir); }
            }
        }
        boolean isKnown(int id) { return known.contains(id); }
        /** 未登记的 id 给一个临时独立对象（不入注册表），行为与旧版兜底一致。 */
        ItemDef def(int id) {
            ItemDef d = defs.get(Integer.valueOf(id));
            return d != null ? d : new ItemDef(id, "#" + id);
        }
        /** kb100025：只有「实心」物品才参与 AABB 碰撞。 */
        boolean isSolid(int id) { return id != air && isKnown(id) && def(id).solid; }
        int[] damagesOf(int id) { return def(id).damages; }
        int damageOf(int id) { return def(id).damages[0]; }
        boolean allowsDamage(int id, int d) { return isKnown(id) && def(id).allows(d); }
        boolean hasSubtypes(int id) { return def(id).hasSubtypes; }
        int maxStackOf(int id) { return def(id).maxStack; }
        String keyOf(int id) { return def(id).key; }
        // kb100034：每个物品自己的数值/属性读取口
        float hardnessOf(int id) { return def(id).hardness; }
        String stepSoundOf(int id) { return def(id).stepSound; }
        String materialOf(int id) { return def(id).material; }
        int iconOf(int id) { return def(id).icon; }
        int lightOpacityOf(int id) { return def(id).lightOpacity; }
        int lightValueOf(int id) { return def(id).lightValue; }
        boolean isOpaque(int id) { return def(id).opaque; }
        boolean isUnbreakable(int id) { return def(id).unbreakable; }
        boolean requiresSelfNotify(int id) { return def(id).requiresSelfNotify; }
        String attrOf(int id, String k) { return def(id).attr(k); }
        String describeOf(int id) { return def(id).describe(); }
        /** 翻译键 → 显示名；表里没配就退回键本身（b1.7.3 StatCollector 同款兜底）。 */
        String displayName(String key) { return names.getProperty(key + ".name", key); }
        String nameOf(int id) { return displayName(def(id).key); }
        /** 流体 id：8 流动水 / 9 静止水 / 10 流动岩浆 / 11 静止岩浆。
         *  b1.7.3 的 hg(BlockFlowing) 与 hj(BlockStationary) 各占一对。 */
        static boolean isFluid(int v) { return v == 8 || v == 9 || v == 10 || v == 11; }
        /** kb100063：静止流体是内部稳定态，不进创造栏；
         *  流动水(8)/流动岩浆(10) 可放置，放下去由 fluidUpdateTick 扩散。 */
        static boolean isStaticFluid(int v) { return v == 9 || v == 11; }
        /** kb100066：生存测试第一阶段「其余的矿不掉落物品也不能挖掘」。
         *  金矿石 14 走金块特殊掉落、不在此列；这里只锁铁矿 15 / 煤矿 16。 */
        static boolean isUnmineableOre(int v) { return v == 15 || v == 16; }
        /** kb100066：破坏掉落 id 映射 —— 原木(17)→木板(5) / 金矿石(14)→金块(41)
         *  / 石头(1)→原石(4) / 其余表内方块→自身（damage 原样保留）。 */
        static int breakDropId(int v) {
            if (v == 17) return 5;
            if (v == 14) return 41;
            if (v == 1) return 4;
            return v;
        }
        /** 创造栏顺序 = 物品表顺序，去掉空气与静止流体。 */
        int[] creative() {
            java.util.ArrayList<Integer> a = new java.util.ArrayList<Integer>();
            for (int v : known) if (v != air && !isStaticFluid(v)) a.add(Integer.valueOf(v));
            int[] r = new int[a.size()];
            for (int i = 0; i < r.length; i++) r[i] = a.get(i).intValue();
            return r;
        }
        /** kb100026：等价于 ItemBlock 的「一个方块 → 多个 (id,damage) 物品」展开。
         *  kb100034：逐项读每个独立 ItemDef 自己的 damages / maxStack。 */
        int[] creativeEntries() {
            java.util.ArrayList<Integer> a = new java.util.ArrayList<Integer>();
            for (int v : known) {
                if (v == air || isStaticFluid(v)) continue;
                ItemDef d = def(v);
                // 服主仍可用 creative=0 自行排除；kb100063 起 items.properties
                // 不再给任何表内物品标这个键（砂岩/冰一并进创造栏）。
                if ("0".equals(d.attr("creative"))) continue;
                for (int q : d.damages) { a.add(Integer.valueOf(v)); a.add(Integer.valueOf(q)); }
            }
            int[] r = new int[a.size()];
            for (int i = 0; i < r.length; i++) r[i] = a.get(i).intValue();
            return r;
        }
    }

    // =====================================================================
    // v0.0.2：服务端权威碰撞箱 / 重力
    //   玩家 AABB = 0.6 宽 × 1.8 高（PE 0.14 玩家碰撞箱），(x,y,z) 是脚底。
    //   实心 = 权威世界 blockAt 返回的表内方块（air 与表外替成 air 的可穿过）；
    //   y<0 视为实心，兜住「掉出虚空」；y>=128 顶上开放，创造可飞高。
    //   服务端不接管客户端每 tick 的水平预测，只对上行 0x9d 做合法性校验：
    //     · 扫掠检测（步长 0.25 格）——防一步跨过 1 格薄墙 / 穿地板 / 穿顶
    //     · 命中即拒绝并回权威 0x9d，位置不更新，旁观者也不收到非法位移
    //   重力由 20TPS 主循环维护 vy / onGround，只在偏差超阈值时下发纠正
    //   （150ms 节流），不与客户端本地物理打架，也不回到 r27 的洪泛。
    //   v0.0.2d：改「逐轴投影」——客户端上报只作期望位置，服务端沿 X→Z→Y
    //   逐轴推进、撞面即停（可贴墙滑行），不再「直线扫掠 + 整条全拒」。
    //   全拒模型下客户端乐观预测会一步步绕过墙，看起来就是「靠近方块还会穿」。
    // =====================================================================
    static final class Physics {
        static final float HALF = 0.3f;          // 半宽
        static final float HEIGHT = 1.8f;        // 身高
        static final float EPS = 1e-4f;
        static final float STEP = 0.25f;         // 旧扫掠步长（PhysicsProbe 仍验）
        static final float SLIDE = 0.05f;        // v0.0.2d：逐轴投影步长（< 1 格）
        static final float GRAVITY = 0.08f;      // 方块 / tick²
        static final float DRAG = 0.98f;
        static final float TERMINAL = 3.92f;     // 终端下落速度
        static final float JUMP = 0.42f;         // 起跳初速
        /** kb100023：0.14.3 的 0x9d / 0x9c 的 y 是「脚底 + 眼高」，0x96 的 y 是脚底。
         *  Genisys Human.php:61 eyeHeight=1.62；Player.php:2619 收 0x9d 减眼高、
         *  :4384 发 0x9d 加眼高、:1724 与 Entity.php:930 发 0x9c 加眼高、
         *  Human.php:470 AddPlayerPacket 直接取 $this->y（脚底）。
         *  服务端权威 c.py 一律存脚底，发包时按包种加回。 */
        static final float EYE = 1.62f;
        static final float GROUND_EPS = 0.06f;
        /** v0.0.2d：期望位置与投影位置的偏差容差。微陷 / 贴墙 0.0x 格不回纠正包，
         *  避免每帧把客户端拉回 → 抽搐；超过它才把权威位置钉回去。 */
        static final float SNAP = 0.10f;
        static final float CORRECT_GAP = 1.1f;   // 悬空容差（放过 autoJump 上 1 格台阶）
        static final long  CORRECT_MS = 150L;    // 重力 / 悬空纠正节流（沿用 r27 口径）
        static final long  CORRECT_HIT_MS = 50L; // v0.0.2e：碰撞投影纠正上限 20Hz

        /** 0.14 的 0x9d 用大端 float：把客户端上报的三个朝向原序读回。 */
        static float beFloat(byte[] b, int o) {
            return Float.intBitsToFloat(((b[o] & 0xff) << 24) | ((b[o + 1] & 0xff) << 16)
                    | ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff));
        }

        static boolean solid(World w, int x, int y, int z) {
            if (y < 0) return true;                  // 世界底：不许掉出去
            if (y >= MAX_HEIGHT) return false;       // 顶上开放，创造可飞高
            // kb100025：按物品定义的 solid 判定，不再「凡表内 id 皆实心」。
            return w.b.isSolid(w.blockAt(x, y, z));
        }

        static boolean collides(World w, float x, float y, float z) {
            int x0 = (int) Math.floor(x - HALF + EPS), x1 = (int) Math.floor(x + HALF - EPS);
            int z0 = (int) Math.floor(z - HALF + EPS), z1 = (int) Math.floor(z + HALF - EPS);
            // v0.0.2e：客户端本地重力浮点会让脚底 y 微陷 0.0x 格。旧版
            // y0=floor(y+EPS) 把「脚下那一格地面」算进 AABB → 贴地时任何轴
            // 的投影第一步就撞地面，服务端权威位置原地不动 → 其他面回弹。
            int y0 = (int) Math.floor(y + SNAP + EPS);
            int y1 = (int) Math.floor(y + HEIGHT - EPS);
            for (int by = y0; by <= y1; by++)
                for (int bx = x0; bx <= x1; bx++)
                    for (int bz = z0; bz <= z1; bz++)
                        if (solid(w, bx, by, bz)) return true;
            return false;
        }

        /** 脚下最近实心方块的顶面；从脚所在层往下扫，命中即 by+1。
         *  覆盖 AABB 所有列，取到的就是玩家实际会落到的那一层。 */
        static float groundTop(World w, float x, float z, float feetY) {
            int x0 = (int) Math.floor(x - HALF + EPS), x1 = (int) Math.floor(x + HALF - EPS);
            int z0 = (int) Math.floor(z - HALF + EPS), z1 = (int) Math.floor(z + HALF - EPS);
            int from = Math.min((int) Math.floor(feetY), MAX_HEIGHT - 1);
            for (int by = from; by >= 0; by--)
                for (int bx = x0; bx <= x1; bx++)
                    for (int bz = z0; bz <= z1; bz++)
                        if (solid(w, bx, by, bz)) return by + 1f;
            // v0.0.2d：表外方块全替 air 后，沙 / 水 / 矿层那一列可能一个实心
            // 方块都没有。旧版兜底返回 1（基岩顶），physicsTick 会把站在 y=64
            // 的玩家当成「悬空 63 格」一路往下拽 → 真机「会掉下去」。
            // 无地面就返回脚底自身高度：不制造向下拉力，交给客户端本地物理。
            return feetY;
        }

        /** 从旧位置扫到新位置；任一采样点撞实心方块即 true。
         *  单包跨度 > 16 格直接判非法：既是防瞬移 / 防一步穿墙，也避免
         *  客户端上报 1e9 级坐标时算成 4e9 个采样点把主循环拖死。 */
        /** v0.0.2d：把一个坐标轴向目标推进，撞实心方块即停在上一步（贴墙滑行）。
         *  传的是「当前完整位置」，所以 X 贴住墙后 Z 仍可沿墙走。 */
        private static float[] axis(World w, int ax, float[] p, float target) {
            float cur = p[ax], d = target - cur;
            if (Math.abs(d) < 1e-6f) return p;
            int n = Math.min(256, Math.max(1, (int) Math.ceil(Math.abs(d) / SLIDE)));
            float step = d / n;
            for (int i = 1; i <= n; i++) {
                float[] q = p.clone();
                q[ax] = cur + step * i;
                if (collides(w, q[0], q[1], q[2])) return p;
                p = q;
            }
            return p;
        }

        /** v0.0.2d：服务端权威位置投影。单包跨度 > 16 格判非法（防瞬移 / 防把
         *  1e9 级坐标算成上亿采样点拖死主循环），返回原地不动。 */
        /** v0.0.2e：服务端权威位置嵌在方块里（/tp、重生、旧存档、被纠正包
         *  拉到非法点）时，向四周找最近的合法落脚点，避免整轴投影「第一步
         *  就撞 → 返回原点 → 人弹回原处」。 */
        static float[] pushOut(World w, float x, float y, float z) {
            if (!collides(w, x, y, z)) return new float[]{x, y, z};
            // 先保持脚底高度水平推出：贴住墙面站着，而不是被抬到墙顶再掉下来
            for (float r = 0.1f; r <= 2.0f; r += 0.1f) {
                for (int k = 0; k < 16; k++) {
                    double a = k * Math.PI / 8;
                    float qx = x + (float) (Math.cos(a) * r);
                    float qz = z + (float) (Math.sin(a) * r);
                    if (!collides(w, qx, y, qz)) return new float[]{qx, y, qz};
                }
            }
            // 水平推不出（整片实心 / 嵌在地里）才抬到该列顶面
            float gy = groundTop(w, x, z, y);
            if (!collides(w, x, gy, z)) return new float[]{x, gy, z};
            for (float r = 0.1f; r <= 2.0f; r += 0.1f) {
                for (int k = 0; k < 16; k++) {
                    double a = k * Math.PI / 8;
                    float qx = x + (float) (Math.cos(a) * r);
                    float qz = z + (float) (Math.sin(a) * r);
                    if (!collides(w, qx, gy, qz)) return new float[]{qx, gy, qz};
                }
            }
            return new float[]{x, gy, z};
        }

        static float[] resolve(World w, float ox, float oy, float oz,
                               float nx, float ny, float nz) {
            // v0.0.2e：起点非法先自愈。客户端本地物理上报的目标通常是合法贴墙点，
            // 直接采信它；目标也非法才向外推出。旧版从非法起点逐轴投影，第一步
            // 必撞、整轴不动，真机表现就是「除了某一面，其他面全回弹」。
            if (collides(w, ox, oy, oz)) {
                if (!collides(w, nx, ny, nz)) return new float[]{nx, ny, nz};
                float[] s = pushOut(w, ox, oy, oz);
                ox = s[0]; oy = s[1]; oz = s[2];
            }
            double dist = Math.max(Math.max(Math.abs(nx - ox), Math.abs(ny - oy)),
                                   Math.abs(nz - oz));
            if (dist > 16.0 || Double.isNaN(dist)) {
                // v0.0.2d：/tp 后客户端补帧、或服务端与客户端重力短暂脱节时，
                // 两者会差出几十格。旧版一律「原地不动」把人钉在旧坐标，真机
                // 表现就是被一路往下拽。目标本身合法且不碰撞就直接接受（不逐轴
                // 采样，所以 1e9 级坐标也不会把主循环拖死）；否则留在原地。
                if (!Float.isNaN(nx) && !Float.isNaN(ny) && !Float.isNaN(nz)
                        && !collides(w, nx, ny, nz)) return new float[]{nx, ny, nz};
                return new float[]{ox, oy, oz};
            }
            float[] p = {ox, oy, oz};
            p = axis(w, 0, p, nx);   // X
            p = axis(w, 2, p, nz);   // Z
            p = axis(w, 1, p, ny);   // Y（最后做：下落时先贴墙再落地）
            return p;
        }

        static boolean sweep(World w, float ox, float oy, float oz,
                             float nx, float ny, float nz) {
            double dist = Math.max(Math.max(Math.abs(nx - ox), Math.abs(ny - oy)),
                                   Math.abs(nz - oz));
            if (dist > 16.0 || Double.isNaN(dist)) return true;
            int steps = Math.min(64, Math.max(1, (int) Math.ceil(dist / STEP)));
            for (int i = 1; i <= steps; i++) {
                float t = (float) i / steps;
                float x = ox + (nx - ox) * t, y = oy + (ny - oy) * t, z = oz + (nz - oz) * t;
                if (collides(w, x, y, z)) return true;
            }
            return false;
        }
    }

    // =====================================================================
    // Beta 1.7.3 世界生成器 —— 同代服务端源码移植
    //   对应：ChunkProviderGenerate / NoiseGeneratorPerlin / NoiseGeneratorOctaves
    //         / NoiseGenerator2 / NoiseGeneratorOctaves2 / WorldChunkManager
    //         / BiomeGenBase / MapGenBase / MapGenCaves
    //   流程：biomes → func_4058_a(密度场) → generateTerrain →
    //         replaceBlocksForBiome → MapGenCaves → 统一 mapId
    //   最后一步：方块 id 不在 Blocks.known 里的一律替换成 air(0)
    // =====================================================================
    static final class GenParams {
        double coordinateScale = 684.412;   // ChunkProviderGenerate.func_4058_a
        double seaLevel = 64.0;             // generateTerrain / replaceBlocksForBiome
        int heightLimit = 128;              // 本服硬上限（原版 128）
        int caveRadius = 8;                 // MapGenBase.field_947_a
        double selectorScale = 17.1103;     // kb100045：2*684.412 / 80.0（func_4058_a 的 var8*=2）
        double noiseFrequency = 0.03125;   // replaceBlocksForBiome
        double temperatureFreq = 0.02500000037252903;
        double humidityFreq = 0.05000000074505806;
        double weirdnessFreq = 0.25;

        GenParams(File dir, Blocks b) {
            File f = new File(dir, "b173-params.properties");
            Properties p = new Properties();
            if (f.isFile()) {
                InputStreamReader r = null;
                try {
                    r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8);
                    p.load(r);
                    coordinateScale = d(p, "scale.coordinate", coordinateScale);
                    seaLevel = d(p, "sea.level", seaLevel);
                    heightLimit = (int) d(p, "height.limit", heightLimit);
                    caveRadius = (int) d(p, "cave.radius", caveRadius);
                    selectorScale = d(p, "selector.scale", selectorScale);
                    noiseFrequency = d(p, "noise.frequency", noiseFrequency);
                    temperatureFreq = d(p, "temperature.frequency", temperatureFreq);
                    humidityFreq = d(p, "humidity.frequency", humidityFreq);
                    weirdnessFreq = d(p, "weirdness.frequency", weirdnessFreq);
                } catch (Exception e) { log("[生成器] ⚠ " + e); } finally { close(r); }
            }
            status("[生成器] Beta 1.7.3 coord=" + coordinateScale + " sea=" + seaLevel
                    + " height=" + heightLimit + " caveR=" + caveRadius
                    + " freq=" + noiseFrequency);
        }
        private static double d(Properties p, String k, double def) {
            try { return Double.parseDouble(p.getProperty(k, "").trim()); }
            catch (Exception e) { return def; }
        }
    }


    // =================================================================
    // kb100046：真光照传播（取代 SkyLight 全 0xFF / BlockLight 全 0）
    //   b1.7.3 口径：天空光自列顶 15 起按 lightOpacity 衰减，再做 6 邻 BFS
    //   扩散（洞穴/悬崖侧面会渗入微光）；BlockLight 从 lightValue>0 的方块
    //   做同一套 BFS。服主可在 items.properties 第 5 段设 lightValue=15。
    //   内部一律 XZY 列式（x*2048+z*128+y），每字节 0..15，打包时再转 nibble。
    // =================================================================
    static final class LightEngine {
        private LightEngine() {}
        /** kb100054：最低环境光（b1.7.3 Java 版 World 的最低亮度基底）。
         *  PE 0.14.3 客户端把 sky=0 直接渲成纯黑，没有 Java 版那层基底，
         *  于是封闭洞穴/洞口深处石纹完全看不见，实机录屏两次确认「还是一样」。
         *  只在 spread 之后把暗处托到该值：不改亮处、不成为扩散源，
         *  洞口渗入的 8..14 级梯度原样保留；BlockLight 仍严格全 0。 */
        static final int AMBIENT_MIN = 4;
        /** 遮挡值 0..15：空气 0（垂直不衰减），其余按 lightOpacity(0..255) 折算。 */
        static int opacity(Blocks b, int id) {
            if (id == 0) return 0;
            int op = b.lightOpacityOf(id);
            return (op * 15 + 254) / 255;
        }
        /** XZY 列式方块数组 → {sky, light}。 */
        static byte[][] compute(byte[] col, Blocks b) {
            byte[] sky = new byte[32768], light = new byte[32768];
            int[] seeds = new int[32768];
            int n = 0;
            for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
                int v = 15;
                for (int y = 127; y >= 0; y--) {
                    int i = x * 2048 + z * 128 + y;
                    sky[i] = (byte) v;
                    if (v > 0) seeds[n++] = i;
                    v -= opacity(b, col[i] & 255);
                    if (v < 0) v = 0;
                }
            }
            spread(sky, col, b, seeds, n);
            // kb100054：客户端按 skylight 算面亮度，0 即纯黑。给暗处一层
            // 最低环境光，让封闭洞穴能读出石纹；放在 spread 之后，
            // 避免下限值被当成种子继续向邻格扩散（否则会抹平光梯度）。
            for (int i = 0; i < 32768; i++) if ((sky[i] & 15) < AMBIENT_MIN) sky[i] = (byte) AMBIENT_MIN;
            n = 0;
            for (int i = 0; i < 32768; i++) {
                int lv = b.lightValueOf(col[i] & 255);
                if (lv > 0) {
                    if (lv > 15) lv = 15;
                    light[i] = (byte) lv;
                    seeds[n++] = i;
                }
            }
            if (n > 0) spread(light, col, b, seeds, n);
            return new byte[][]{ sky, light };
        }
        /** 6 邻 BFS 松弛：亮度只增，队列内元素最多被提升 15 次。 */
        private static void spread(byte[] v, byte[] col, Blocks b, int[] seeds, int n) {
            int[] q = new int[262144];
            int head = 0, tail = 0;
            for (int k = 0; k < n; k++) q[tail++] = seeds[k];
            while (head < tail) {
                // kb100050：旧版固定 262144 队列，复杂地形（洞穴/树冠密集）入队超过
                // 容量后 bump 静默丢弃 → 光照出现暗斑/条纹。每轮最多 6 次入队，
                // 提前扩容保证 tail < q.length 恒成立，不再丢扩散节点。
                if (tail + 6 >= q.length) q = java.util.Arrays.copyOf(q, q.length * 2);
                int i = q[head++];
                int cur = v[i] & 15;
                if (cur <= 1) continue;
                int rem = i % 2048, y = rem % 128, z = rem / 128, x = i / 2048;
                if (y > 0)     tail = bump(v, col, b, q, tail, i - 1, cur);
                if (y < 127)   tail = bump(v, col, b, q, tail, i + 1, cur);
                if (z > 0)     tail = bump(v, col, b, q, tail, i - 128, cur);
                if (z < 15)    tail = bump(v, col, b, q, tail, i + 128, cur);
                if (x > 0)     tail = bump(v, col, b, q, tail, i - 2048, cur);
                if (x < 15)    tail = bump(v, col, b, q, tail, i + 2048, cur);
            }
        }
        private static int bump(byte[] v, byte[] col, Blocks b, int[] q, int tail, int j, int cur) {
            // kb100050：b1.7.3 World.updateLightByType 是
            //   newLight = cur - max(1, lightOpacity[neighbor])
            // 旧写法 cur-1-opacity 对水/树叶/冰（opacity 1..3）多衰减 1 级，
            // 水下与树荫偏暗一格。空气仍是 cur-1，石头仍是 cur-15。
            int nv = cur - Math.max(1, opacity(b, col[j] & 255));
            if (nv > (v[j] & 15)) {
                v[j] = (byte) nv;
                if (nv > 1 && tail < q.length) q[tail++] = j;
            }
            return tail;
        }
        /** kb100051：0.14 网络区块包 section 内 nibble 的权威布局。
         *  取证 Nukkit-Retro anvil/ChunkSection.java 的
         *    getBlockData / getBlockSkyLight / getBlockLight :
         *      i = (y << 7) | (z << 3) | (x >> 1)     // y*128 + z*8 + x/2
         *      偶 X 低 4 / 奇 X 高 4
         *  以及 Level.buildLegacyChunkPayload:3238-3319 把 8 个
         *  getSkyLightArray()/getLightArray()/getDataArray() 顺序拼进 83204 字节。
         *  旧写法 (y>>1)*256+z*16+x + 偶 Y 低 4 是 Anvil 磁盘 Data 段的布局，
         *  被误用到网络包 → 客户端按 x-pair 解，光照值全落到错误格子，
         *  洞穴黑块乱分布、改 LightEngine 算法真机也看不出变化。
         *  磁盘 Data 段仍由 buildChunkNbt/loadChunk 自洽用旧布局，不动。 */
        static byte[] section(byte[] v, int sy) {
            byte[] out = new byte[2048];
            for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                int val = v[x * 2048 + z * 128 + sy * 16 + y] & 15;
                int i = (y << 7) | (z << 3) | (x >> 1);
                if ((x & 1) == 0) out[i] |= (byte) val; else out[i] |= (byte) (val << 4);
            }
            return out;
        }
        /** 权威 x-pair 布局反解，供门禁逐格对照。 */
        static int sectionAt(byte[] sec, int x, int y, int z) {
            int v = sec[(y << 7) | (z << 3) | (x >> 1)] & 0xff;
            return ((x & 1) == 0) ? (v & 0x0f) : (v >>> 4);
        }
        /** ORDER_LAYERED 的整段：8 个 section 顺序拼接。 */
        static byte[] layered(byte[] v) {
            byte[] out = new byte[16384];
            for (int sy = 0; sy < 8; sy++) System.arraycopy(section(v, sy), 0, out, sy * 2048, 2048);
            return out;
        }
        /** ORDER_COLUMNS 的 nibble 段：x*1024+z*64+(y>>1)。 */
        static byte[] columns(byte[] v) {
            byte[] out = new byte[16384];
            for (int y = 0; y < 128; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                int val = v[x * 2048 + z * 128 + y] & 15;
                int i = x * 1024 + z * 64 + (y >> 1);
                if ((y & 1) == 0) out[i] |= (byte) val; else out[i] |= (byte) (val << 4);
            }
            return out;
        }
        /** Y-major (y*16+z)*16+x → XZY 列式，供 mca 写入侧复用。 */
        static byte[] fromYMajor(byte[] ym) {
            byte[] col = new byte[32768];
            for (int y = 0; y < 128; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++)
                col[x * 2048 + z * 128 + y] = ym[(y * 16 + z) * 16 + x];
            return col;
        }
    }

    /** 等价 net.minecraft.src.NoiseGeneratorPerlin（b1.7.3 改进 Perlin 3D）。 */
    static final class B173Perlin {
        private final int[] perm = new int[512];
        private final double ox, oy, oz;

        B173Perlin(Random r) {
            ox = r.nextDouble() * 256.0;
            oy = r.nextDouble() * 256.0;
            oz = r.nextDouble() * 256.0;
            for (int i = 0; i < 256; i++) perm[i] = i;
            for (int i = 0; i < 256; i++) {
                int j = r.nextInt(256 - i) + i;
                int t = perm[i]; perm[i] = perm[j]; perm[j] = t;
                perm[i + 256] = perm[i];
            }
        }
        private static double fade(double t) { return t * t * t * (t * (t * 6 - 15) + 10); }
        private static double lerp(double t, double a, double b) { return a + t * (b - a); }
        private static double grad(int h, double x, double y, double z) {
            int v = h & 15;
            double u = v < 8 ? x : y;
            double w = v < 4 ? y : (v != 12 && v != 14 ? z : x);
            return ((v & 1) == 0 ? u : -u) + ((v & 2) == 0 ? w : -w);
        }
        private static double grad2(int h, double x, double z) {
            int v = h & 15;
            double u = (1 - ((v & 8) >> 3)) * x;
            double w = v < 4 ? 0.0 : (v != 12 && v != 14 ? z : x);
            return ((v & 1) == 0 ? u : -u) + ((v & 2) == 0 ? w : -w);
        }

        /** func_646_a 的 3D 分支：一层噪声累加进 out[(x*sz+z)*sy+y]。 */
        void addField3(double[] out, double xOff, double yOff, double zOff,
                       int sx, int sy, int sz, double fx, double fy, double fz, double amp) {
            double inv = 1.0 / amp;
            for (int x = 0; x < sx; x++) {
                double X = (xOff + x) * fx + ox;
                int xi = (int) X; if (X < xi) xi--;
                int A = xi & 255; X -= xi;
                double u = fade(X);
                for (int z = 0; z < sz; z++) {
                    double Z = (zOff + z) * fz + oz;
                    int zi = (int) Z; if (Z < zi) zi--;
                    int C = zi & 255; Z -= zi;
                    double w = fade(Z);
                    int lastY = -1;
                    double n00 = 0, n10 = 0, n01 = 0, n11 = 0;
                    for (int y = 0; y < sy; y++) {
                        double Y = (yOff + y) * fy + oy;
                        int yi = (int) Y; if (Y < yi) yi--;
                        int B = yi & 255; Y -= yi;
                        double v = fade(Y);
                        if (y == 0 || B != lastY) {
                            lastY = B;
                            int p1 = perm[A] + B, p2 = perm[A + 1] + B;
                            int q1 = perm[p1] + C, q2 = perm[p1 + 1] + C;
                            int q3 = perm[p2] + C, q4 = perm[p2 + 1] + C;
                            n00 = lerp(u, grad(perm[q1], X, Y, Z),     grad(perm[q3], X - 1, Y, Z));
                            n10 = lerp(u, grad(perm[q2], X, Y - 1, Z), grad(perm[q4], X - 1, Y - 1, Z));
                            n01 = lerp(u, grad(perm[q1 + 1], X, Y, Z - 1),     grad(perm[q3 + 1], X - 1, Y, Z - 1));
                            n11 = lerp(u, grad(perm[q2 + 1], X, Y - 1, Z - 1), grad(perm[q4 + 1], X - 1, Y - 1, Z - 1));
                        }
                        out[(x * sz + z) * sy + y] += lerp(w, lerp(v, n00, n10), lerp(v, n01, n11)) * inv;
                    }
                }
            }
        }

        /** func_646_a 的 ySize==1 分支：一层 2D 噪声累加进 out[x*sz+z]。 */
        void addField2(double[] out, double xOff, double zOff,
                       int sx, int sz, double fx, double fz, double amp) {
            double inv = 1.0 / amp;
            for (int x = 0; x < sx; x++) {
                double X = (xOff + x) * fx + ox;
                int xi = (int) X; if (X < xi) xi--;
                int A = xi & 255; X -= xi;
                double u = fade(X);
                for (int z = 0; z < sz; z++) {
                    double Z = (zOff + z) * fz + oz;
                    int zi = (int) Z; if (Z < zi) zi--;
                    int C = zi & 255; Z -= zi;
                    double w = fade(Z);
                    int q1 = perm[perm[A] + 0] + C;
                    int q3 = perm[perm[A + 1] + 0] + C;
                    double n0 = lerp(u, grad2(perm[q1], X, Z),
                                        grad(perm[q3], X - 1, 0.0, Z));
                    double n1 = lerp(u, grad(perm[q1 + 1], X, 0.0, Z - 1),
                                        grad(perm[q3 + 1], X - 1, 0.0, Z - 1));
                    out[x * sz + z] += lerp(w, n0, n1) * inv;
                }
            }
        }
    }

    /** 等价 net.minecraft.src.NoiseGenerator2（b1.7.3 生物群系用的 2D Simplex）。 */
    static final class B173Simplex {
        private static final int[][] GRAD = {
            {1,1,0},{-1,1,0},{1,-1,0},{-1,-1,0},{1,0,1},{-1,0,1},
            {1,0,-1},{-1,0,-1},{0,1,1},{0,-1,1},{0,1,-1},{0,-1,-1}};
        private static final double F = 0.5 * (Math.sqrt(3.0) - 1.0);
        private static final double G = (3.0 - Math.sqrt(3.0)) / 6.0;
        private final int[] perm = new int[512];
        private final double ox, oz;

        B173Simplex(Random r) {
            // kb100045：原版 bi(Random) 连抽 3 个 nextDouble（a,b,c），第三维 b 虽不用
            // 于 2D 采样但必须消耗游标，否则整张 perm 表错位 → 温度/湿度噪声全错。
            ox = r.nextDouble() * 256.0;         // bi.a：X 偏移
            oz = r.nextDouble() * 256.0;         // bi.b：Z 偏移（2D 采样用）
            r.nextDouble();                      // bi.c：3D 用，此处仅消耗游标
            for (int i = 0; i < 256; i++) perm[i] = i;
            for (int i = 0; i < 256; i++) {
                int j = r.nextInt(256 - i) + i;
                int t = perm[i]; perm[i] = perm[j]; perm[j] = t;
                perm[i + 256] = perm[i];
            }
        }
        private static int wrap(double v) { return v > 0 ? (int) v : (int) v - 1; }
        private static double dot(int[] g, double x, double z) { return g[0] * x + g[1] * z; }

        /** func_4115_a：一层 Simplex 累加进 out[x*sz+z]。 */
        void addField(double[] out, double xOff, double zOff, int sx, int sz,
                      double fx, double fz, double amp) {
            int idx = 0;
            for (int x = 0; x < sx; x++) {
                double X = (xOff + x) * fx + ox;
                for (int z = 0; z < sz; z++) {
                    double Z = (zOff + z) * fz + oz;
                    double s = (X + Z) * F;
                    int i = wrap(X + s), j = wrap(Z + s);
                    double t = (i + j) * G;
                    double x0 = X - (i - t), y0 = Z - (j - t);
                    int i1, j1;
                    if (x0 > y0) { i1 = 1; j1 = 0; } else { i1 = 0; j1 = 1; }
                    double x1 = x0 - i1 + G, y1 = y0 - j1 + G;
                    double x2 = x0 - 1 + 2 * G, y2 = y0 - 1 + 2 * G;
                    int ii = i & 255, jj = j & 255;
                    int g0 = perm[ii + perm[jj]] % 12;
                    int g1 = perm[ii + i1 + perm[jj + j1]] % 12;
                    int g2 = perm[ii + 1 + perm[jj + 1]] % 12;
                    double n0 = 0, n1 = 0, n2 = 0;
                    double a0 = 0.5 - x0 * x0 - y0 * y0;
                    if (a0 >= 0) { a0 *= a0; n0 = a0 * a0 * dot(GRAD[g0], x0, y0); }
                    double a1 = 0.5 - x1 * x1 - y1 * y1;
                    if (a1 >= 0) { a1 *= a1; n1 = a1 * a1 * dot(GRAD[g1], x1, y1); }
                    double a2 = 0.5 - x2 * x2 - y2 * y2;
                    if (a2 >= 0) { a2 *= a2; n2 = a2 * a2 * dot(GRAD[g2], x2, y2); }
                    out[idx++] += 70.0 * (n0 + n1 + n2) * amp;
                }
            }
        }
    }

    /** 等价 ChunkProviderGenerate：构造顺序、密度场、地形、表层、洞穴全部按源码。 */
    static final class B173Generator {
        // kb100050：populate 的越界写入要落到 World 全局（b1.7.3 是 dj.setBlock），
        // 否则树冠/矿脉在 16 格区块边界被整片裁掉。
        World owner;
        /** 越界写：已缓存区块直接改，未缓存的进装饰队列，等该区块生成后应用。 */
        private void decorateGlobal(int wx, int wy, int wz, int id) {
            if (owner != null) owner.queueDecoration(wx, wy, wz, id);
        }
        /** 越界读：只查已缓存区块，绝不触发邻区块生成（防递归）。 */
        private int peekGlobal(int wx, int wy, int wz) {
            return owner == null ? 0 : owner.peekBlock(wx, wy, wz);
        }
        private static final int ID_AIR = 0, ID_STONE = 1, ID_GRASS = 2, ID_DIRT = 3,
                ID_COBBLE = 4, ID_BEDROCK = 7, ID_WATER_MOVING = 8, ID_WATER_STILL = 9,
                ID_LAVA_MOVING = 10, ID_LAVA_STILL = 11, ID_SAND = 12, ID_GRAVEL = 13,
                ID_SANDSTONE = 24, ID_ICE = 79,
                ID_GOLD_ORE = 14, ID_IRON_ORE = 15, ID_COAL_ORE = 16,
                ID_LOG = 17, ID_LEAVES = 18;
        // =================================================================
        // b1.7.3 WorldProvider 工厂 os.a(int) 的维度映射（混淆名 → 维度）
        //   -1 → nz  地狱      0 → kp  主世界      1 → aj  天域
        //   dj(World) 构造固定 iconst_0 → os.a(0)，只有存档 dimension==-1 才走地狱；
        //   dim=1 的 aj 入口留在工厂里但没接进正常流程（Notch 禁用的那一条）。
        //   本生成器只认 0/1 两个正维度，默认绑定 kp，不激活 aj。
        // =================================================================
        private static final int DIM_OVERWORLD = 0, DIM_SKY = 1;
        private static final String PROVIDER_OVERWORLD = "kp";   // 主世界
        private static final String PROVIDER_SKY = "aj";         // 天域
        /** os.a(int)：0 → kp 主世界，1 → aj 天域；其余一律回退 kp。 */
        static String worldProvider(int dim) {
            return dim == DIM_SKY ? PROVIDER_SKY : PROVIDER_OVERWORLD;
        }
        /** 当前生成器绑定的 WorldProvider（混淆名），默认 kp 主世界。 */
        private final String provider;
        String provider() { return provider; }

        // kb100043：BiomeGenBase 静态字段顺序（混淆 gs.a..k），用于树木密度判定
        private static final int BIOME_RAINFOREST = 0, BIOME_SWAMPLAND = 1,
                BIOME_SEASONAL_FOREST = 2, BIOME_FOREST = 3, BIOME_SAVANNA = 4,
                BIOME_SHRUBLAND = 5, BIOME_TAIGA = 6, BIOME_DESERT = 7,
                BIOME_PLAINS = 8, BIOME_ICE_DESERT = 9, BIOME_TUNDRA = 10;

        private final long seed;
        private final GenParams gp;
        private final Blocks b;
        private final Random rand;
        private final B173Perlin[][] oct;       // k,l,m,n,o,a,b,mobSpawner
        private final B173Simplex[][] simp;     // temperature, humidity, weirdness
        private final byte[] biomeTop = new byte[4096], biomeFill = new byte[4096];
        /** kb100043：BiomeGenBase.getBiome 全量查表（64×64 温湿度网格）。 */
        private final byte[] biomeId = new byte[4096];
        /** kb100044：ChunkProviderGenerate.mobSpawnerNoise（gb.c, mp(Random,8)），
         *  即构造器里第 8 组 8 层 Perlin，与地形共用同一个 rand 连续构造。 */
        private final B173Perlin[] treeOct;
        private double[] cQ, cD, cE, cF, cG, cH, cTemp, cHumid, cWeird;
        private double[] cSand, cGravel, cStone;

        private static final float[] SIN_TABLE = new float[65536];
        static {
            for (int i = 0; i < 65536; i++)
                SIN_TABLE[i] = (float) Math.sin((double) i * Math.PI * 2.0 / 65536.0);
        }
        private static float mhSin(float f) { return SIN_TABLE[(int) (f * 10430.378F) & 65535]; }
        private static float mhCos(float f) { return SIN_TABLE[(int) (f * 10430.378F + 16384.0F) & 65535]; }
        private static int fl(double v) { return (int) Math.floor(v); }

        B173Generator(long seed, GenParams gp, Blocks b) {
            this.seed = seed; this.gp = gp; this.b = b;
            this.rand = new Random(seed);
            int[] sizes = {16, 16, 8, 4, 4, 10, 16, 8};
            oct = new B173Perlin[8][];
            for (int i = 0; i < 8; i++) {
                oct[i] = new B173Perlin[sizes[i]];
                for (int j = 0; j < sizes[i]; j++) oct[i][j] = new B173Perlin(rand);
            }
            long[] ss = {seed * 9871L, seed * 39811L, seed * 543321L};
            int[] sc = {4, 4, 2};
            simp = new B173Simplex[3][];
            for (int i = 0; i < 3; i++) {
                Random r = new Random(ss[i]);
                simp[i] = new B173Simplex[sc[i]];
                for (int j = 0; j < sc[i]; j++) simp[i][j] = new B173Simplex(r);
            }
            // BiomeGenBase.generateBiomeLookup：desert / iceDesert 表层是沙，其余草/泥土
            for (int t = 0; t < 64; t++) for (int h = 0; h < 64; h++) {
                int k = t + h * 64;
                int bt = biomeType((float) t / 63.0F, (float) h / 63.0F);
                biomeId[k] = (byte) bt;
                boolean desert = bt == BIOME_DESERT || bt == BIOME_ICE_DESERT;
                biomeTop[k] = (byte) (desert ? ID_SAND : ID_GRASS);
                biomeFill[k] = (byte) (desert ? ID_SAND : ID_DIRT);
            }
            // kb100044：原版 gb 构造器依次 new mp(rand,16/16/8/4/4/10/16/8)，
            // 第 8 组就是 populate 里算树木密度的 mobSpawnerNoise，不再另起随机源。
            this.treeOct = oct[7];
            // 维度映射只登记不切换：运行时恒为 0 → kp 主世界。
            this.provider = worldProvider(DIM_OVERWORLD);
        }
        /** kb100044：populate 专用单一随机源，逐区块按 v7/v9 口径重新 setSeed。 */
        private final java.util.Random popRand = new java.util.Random(0L);
        /** b1.7.3 BiomeGenBase.getBiome(float,float) 逐条移植（反混淆源码 :85-106）。
         *  旧版 isDesert 只是它「desert 分支」的简化，本函数保持判定完全一致。 */
        private static int biomeType(float t, float h) {
            h *= t;
            if (t < 0.1F) return BIOME_TUNDRA;
            if (h < 0.2F) {
                if (t < 0.5F) return BIOME_TUNDRA;
                return t < 0.95F ? BIOME_SAVANNA : BIOME_DESERT;
            }
            if (h > 0.5F && t < 0.7F) return BIOME_SWAMPLAND;
            if (t < 0.5F) return BIOME_TAIGA;
            if (t < 0.97F) return h < 0.35F ? BIOME_SHRUBLAND : BIOME_FOREST;
            if (h < 0.45F) return BIOME_PLAINS;
            return h < 0.9F ? BIOME_SEASONAL_FOREST : BIOME_RAINFOREST;
        }
        /** mp.a(double,double)：8 层叠加，amp 每层减半（混淆 jar 的 mp.a 字节码）。 */
        private double treeNoise(double x, double z) {
            double sum = 0.0, amp = 1.0;
            for (int i = 0; i < 8; i++) {
                double[] one = new double[1];
                treeOct[i].addField2(one, x, z, 1, 1, amp, amp, amp);
                sum += one[0];
                amp /= 2.0;
            }
            return sum;
        }
        private static int biomeIndex(double t, double h) {
            int a = (int) (t * 63.0), c = (int) (h * 63.0);
            if (a < 0) a = 0; if (a > 63) a = 63;
            if (c < 0) c = 0; if (c > 63) c = 63;
            return a + c * 64;
        }

        /** 等价 NoiseGeneratorOctaves.generateNoiseOctaves（3D）。 */
        private double[] field3(double[] a, int grp, double x, double y, double z,
                                int sx, int sy, int sz, double fx, double fy, double fz) {
            int n = sx * sy * sz;
            if (a == null || a.length < n) a = new double[n];
            else java.util.Arrays.fill(a, 0.0);
            double amp = 1.0;
            for (int i = 0; i < oct[grp].length; i++) {
                oct[grp][i].addField3(a, x, y, z, sx, sy, sz,
                        fx * amp, fy * amp, fz * amp, amp);
                amp /= 2.0;
            }
            return a;
        }
        /** 等价 NoiseGeneratorOctaves.generateNoiseOctaves 的 ySize==1 分支。 */
        private double[] field2(double[] a, int grp, double x, double z,
                                int sx, int sz, double fx, double fz) {
            int n = sx * sz;
            if (a == null || a.length < n) a = new double[n];
            else java.util.Arrays.fill(a, 0.0);
            double amp = 1.0;
            for (int i = 0; i < oct[grp].length; i++) {
                oct[grp][i].addField2(a, x, z, sx, sz, fx * amp, fz * amp, amp);
                amp /= 2.0;
            }
            return a;
        }
        /** 等价 NoiseGeneratorOctaves2.func_4101_a。 */
        private double[] simplexField(double[] a, int grp, double x, double z,
                                      int sx, int sz, double fx, double fz, double growth) {
            int n = sx * sz;
            if (a == null || a.length < n) a = new double[n];
            else java.util.Arrays.fill(a, 0.0);
            double sx2 = fx / 1.5, sz2 = fz / 1.5, freq = 1.0, amp = 1.0;
            for (int i = 0; i < simp[grp].length; i++) {
                simp[grp][i].addField(a, x, z, sx, sz, sx2 * freq, sz2 * freq, 0.55 / amp);
                freq *= growth; amp *= 0.5;
            }
            return a;
        }

        /** 等价 WorldChunkManager.loadBlockGeneratorData。 */
        private void biomes(int cx, int cz) {
            int bx = cx * 16, bz = cz * 16;
            cTemp = simplexField(cTemp, 0, bx, bz, 16, 16,
                    gp.temperatureFreq, gp.temperatureFreq, 0.25);
            cHumid = simplexField(cHumid, 1, bx, bz, 16, 16,
                    gp.humidityFreq, gp.humidityFreq, 0.3333333333333333);
            cWeird = simplexField(cWeird, 2, bx, bz, 16, 16,
                    gp.weirdnessFreq, gp.weirdnessFreq, 0.5882352941176471);
            for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
                int k = x * 16 + z;
                double w = cWeird[k] * 1.1 + 0.5;
                double t = (cTemp[k] * 0.15 + 0.7) * 0.99 + w * 0.01;
                double h = (cHumid[k] * 0.15 + 0.5) * 0.998 + w * 0.002;
                t = 1.0 - (1.0 - t) * (1.0 - t);
                if (t < 0) t = 0; if (t > 1) t = 1;
                if (h < 0) h = 0; if (h > 1) h = 1;
                cTemp[k] = t; cHumid[k] = h;
            }
        }

        /** 等价主世界 pk.func_4058_a（b173_src/ChunkProviderGenerate.java :206）：
         *  5x17x5 密度场，取样 (cx*4,0,cz*4)；gb(天域) 是 3x33x3，kb100048 换回 pk。 */
        private double[] density(int cx, int cz) {
            int nx = 5, ny = 17, nz = 5;
            if (cQ == null || cQ.length < nx * ny * nz) cQ = new double[nx * ny * nz];
            double C = 684.412;
            // mp.a([DIIIIDDD) → generateNoiseOctaves(y=10.0, sy=1)，走 ab.a 的
            // ySize==1 优化分支：y 坐标不参与计算，等价 func_646_a 的 2D 噪声。
            cG = field2(cG, 5, cx * 4, cz * 4, nx, nz, 1.121, 1.121);
            cH = field2(cH, 6, cx * 4, cz * 4, nx, nz, 200.0, 200.0);
            cD = field3(cD, 2, cx * 4, 0.0, cz * 4, nx, ny, nz, C / 80.0, C / 160.0, C / 80.0);
            cE = field3(cE, 0, cx * 4, 0.0, cz * 4, nx, ny, nz, C, C, C);
            cF = field3(cF, 1, cx * 4, 0.0, cz * 4, nx, ny, nz, C, C, C);
            int v15 = 0, v14 = 0, step = 16 / nx;   // step=3
            for (int x = 0; x < nx; x++) {
                int tx = x * step + step / 2;
                for (int z = 0; z < nz; z++) {
                    int tz = z * step + step / 2;
                    double t = cTemp[tx * 16 + tz], h = cHumid[tx * 16 + tz] * t;
                    double v25 = 1.0 - h;
                    v25 *= v25; v25 *= v25; v25 = 1.0 - v25;
                    double v27 = (cG[v15] + 256.0) / 512.0 * v25;
                    if (v27 > 1.0) v27 = 1.0;
                    double v29 = cH[v15] / 8000.0;
                    if (v29 < 0.0) v29 = -v29 * 0.3;
                    v29 = v29 * 3.0 - 2.0;
                    if (v29 < 0.0) {
                        v29 /= 2.0;
                        if (v29 < -1.0) v29 = -1.0;
                        v29 /= 1.4; v29 /= 2.0; v27 = 0.0;
                    } else {
                        if (v29 > 1.0) v29 = 1.0;
                        v29 /= 8.0;
                    }
                    if (v27 < 0.0) v27 = 0.0;
                    v27 += 0.5;
                    v29 = v29 * (double) ny / 16.0;
                    double v31 = (double) ny / 2.0 + v29 * 4.0;
                    v15++;
                    for (int y = 0; y < ny; y++) {
                        double e = cE[v14] / 512.0, f = cF[v14] / 512.0;
                        double sel = (cD[v14] / 10.0 + 1.0) / 2.0;
                        double d = sel < 0.0 ? e : (sel > 1.0 ? f : e + (f - e) * sel);
                        double v36 = ((double) y - v31) * 12.0 / v27;
                        if (v36 < 0.0) v36 *= 4.0;
                        d -= v36;
                        if (y > ny - 4) {
                            double m = (double) ((float) (y - (ny - 4)) / 3.0F);
                            d = d * (1.0 - m) + (-10.0) * m;
                        }
                        cQ[v14++] = d;
                    }
                }
            }
            return cQ;
        }

        /** 等价主世界 pk.generateTerrain：5x17x5 密度插值成 16x128x16，
         *  y<64 的空隙是静止水（冷区顶层为冰），密度>0 覆盖为石头。 */
        private void generateTerrain(int cx, int cz, byte[] raw, double[] q) {
            for (int x = 0; x < 4; x++) for (int z = 0; z < 4; z++)
                for (int y8 = 0; y8 < 16; y8++) {
                    double v00 = q[((x) * 5 + z) * 17 + y8];
                    double v01 = q[((x) * 5 + z + 1) * 17 + y8];
                    double v10 = q[((x + 1) * 5 + z) * 17 + y8];
                    double v11 = q[((x + 1) * 5 + z + 1) * 17 + y8];
                    double s00 = (q[((x) * 5 + z) * 17 + y8 + 1] - v00) * 0.125;
                    double s01 = (q[((x) * 5 + z + 1) * 17 + y8 + 1] - v01) * 0.125;
                    double s10 = (q[((x + 1) * 5 + z) * 17 + y8 + 1] - v10) * 0.125;
                    double s11 = (q[((x + 1) * 5 + z + 1) * 17 + y8 + 1] - v11) * 0.125;
                    for (int yi = 0; yi < 8; yi++) {
                        double a0 = v00, a1 = v01;
                        double da0 = (v10 - v00) * 0.25, da1 = (v11 - v01) * 0.25;
                        for (int xi = 0; xi < 4; xi++) {
                            int base = ((xi + x * 4) << 11) | ((z * 4) << 7) | (y8 * 8 + yi);
                            double cur = a0, inc = (a1 - a0) * 0.25;
                            for (int zi = 0; zi < 4; zi++) {
                                int wy = y8 * 8 + yi;
                                double temp = cTemp[(x * 4 + xi) * 16 + z * 4 + zi];
                                int id = 0;
                                if (wy < SEA_LEVEL) {
                                    if (temp < 0.5 && wy >= SEA_LEVEL - 1) id = ID_ICE;
                                    else id = ID_WATER_STILL;
                                }
                                if (cur > 0.0) id = ID_STONE;
                                raw[base] = (byte) id;
                                base += 128;
                                cur += inc;
                            }
                            a0 += da0; a1 += da1;
                        }
                        v00 += s00; v01 += s01; v10 += s10; v11 += s11;
                    }
                }
        }

        /** 等价主世界 pk.replaceBlocksForBiome：sand/gravel/stone 三组噪声、
         *  海平面 64 的沙滩/砾石滩覆盖、逐格 rand.nextInt(5) 的基岩地板。 */
        private void replaceBlocksForBiome(int cx, int cz, byte[] raw) {
            double f = 0.03125;
            cSand = field3(cSand, 3, cx * 16, cz * 16, 0.0, 16, 16, 1, f, f, 1.0);
            cGravel = field3(cGravel, 3, cx * 16, 109.0134, cz * 16, 16, 1, 16, f, 1.0, f);
            cStone = field3(cStone, 4, cx * 16, cz * 16, 0.0, 16, 16, 1, f * 2.0, f * 2.0, f * 2.0);
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                int col = x * 16 + z;
                boolean sand = cSand[col] + rand.nextDouble() * 0.2 > 0.0;
                boolean gravel = cGravel[col] + rand.nextDouble() * 0.2 > 3.0;
                int layer = (int) (cStone[col] / 3.0 + 3.0 + rand.nextDouble() * 0.25);
                int remaining = -1;
                int bi = biomeIndex(cTemp[col], cHumid[col]);
                int top = biomeTop[bi] & 255, fill = biomeFill[bi] & 255;
                for (int y = 127; y >= 0; y--) {
                    int idx = col * 128 + y;
                    if (y <= rand.nextInt(5)) { raw[idx] = (byte) ID_BEDROCK; continue; }
                    int cur = raw[idx] & 255;
                    if (cur == 0) { remaining = -1; continue; }
                    if (cur != ID_STONE) continue;
                    if (remaining == -1) {
                        if (layer <= 0) { top = 0; fill = ID_STONE; }
                        else if (y >= SEA_LEVEL - 4 && y <= SEA_LEVEL + 1) {
                            top = biomeTop[bi] & 255; fill = biomeFill[bi] & 255;
                            if (gravel) { top = 0; fill = ID_GRAVEL; }
                            if (sand)   { top = ID_SAND; fill = ID_SAND; }
                        }
                        if (y < SEA_LEVEL && top == 0) top = ID_WATER_STILL;
                        remaining = layer;
                        raw[idx] = (byte) (y >= SEA_LEVEL - 1 ? top : fill);
                    } else if (remaining > 0) {
                        remaining--;
                        raw[idx] = (byte) fill;
                        if (remaining == 0 && fill == ID_SAND) {
                            remaining = rand.nextInt(4);
                            fill = ID_SANDSTONE;
                        }
                    }
                }
            }
        }

        /** 等价 MapGenBase.func_667_a + MapGenCaves。 */
        private void carveCaves(int cx, int cz, byte[] raw) {
            Random r = new Random();
            r.setSeed(seed);
            long v7 = r.nextLong() / 2L * 2L + 1L;
            long v9 = r.nextLong() / 2L * 2L + 1L;
            int R = gp.caveRadius;
            for (int sx = cx - R; sx <= cx + R; sx++)
                for (int sz = cz - R; sz <= cz + R; sz++) {
                    r.setSeed((long) sx * v7 + (long) sz * v9 ^ seed);
                    int count = r.nextInt(r.nextInt(r.nextInt(40) + 1) + 1);
                    if (r.nextInt(15) != 0) count = 0;
                    for (int i = 0; i < count; i++) {
                        double x = sx * 16 + r.nextInt(16);
                        double y = r.nextInt(r.nextInt(120) + 8);
                        double z = sz * 16 + r.nextInt(16);
                        int branches = 1;
                        if (r.nextInt(4) == 0) {
                            tunnel(r, cx, cz, raw, x, y, z,
                                    1.0F + r.nextFloat() * 6.0F, 0.0F, 0.0F, -1, -1, 0.5D, r);
                            branches += r.nextInt(4);
                        }
                        for (int j = 0; j < branches; j++) {
                            float yaw = r.nextFloat() * 3.1415927F * 2.0F;
                            float pitch = (r.nextFloat() - 0.5F) * 2.0F / 8.0F;
                            float size = r.nextFloat() * 2.0F + r.nextFloat();
                            tunnel(r, cx, cz, raw, x, y, z, size, yaw, pitch, 0, 0, 1.0D, r);
                        }
                    }
                }
        }

        /** 等价 MapGenCaves.releaseEntitySkin。 */
        private void tunnel(Random r, int cx, int cz, byte[] raw,
                            double x, double y, double z, float size,
                            float yaw, float pitch, int start, int end, double yzRatio,
                            Random shared) {
            double centerX = cx * 16 + 8, centerZ = cz * 16 + 8;
            float dYaw = 0.0F, dPitch = 0.0F;
            // kb100049：原版 releaseEntitySkin 递归时新隧道的 var23 来自
            // MapGenBase 共享 rand(this.rand)，不是父隧道的 var23。旧写法把父 t
            // 传进去当种子源，rand 游标从分叉处漂开 → 洞穴/岩浆位置整体错位。
            Random t = new Random(shared.nextLong());
            if (end <= 0) {
                int span = 8 * 16 - 16;
                end = span - t.nextInt(span / 4);
            }
            boolean first = false;
            if (start == -1) { start = end / 2; first = true; }
            int splitAt = t.nextInt(end / 2) + end / 4;
            boolean circular = t.nextInt(6) == 0;
            for (; start < end; start++) {
                double radius = 1.5D + (double) (mhSin((float) start * 3.1415927F / (float) end) * size);
                double yRadius = radius * yzRatio;
                float cp = mhCos(pitch), sp = mhSin(pitch);
                x += (double) (mhCos(yaw) * cp);
                y += (double) sp;
                z += (double) (mhSin(yaw) * cp);
                if (circular) pitch *= 0.92F; else pitch *= 0.7F;
                pitch += dPitch * 0.1F;
                yaw += dYaw * 0.1F;
                dPitch *= 0.9F;
                dYaw *= 0.75F;
                dPitch += (t.nextFloat() - t.nextFloat()) * t.nextFloat() * 2.0F;
                dYaw += (t.nextFloat() - t.nextFloat()) * t.nextFloat() * 4.0F;
                if (!first && start == splitAt && size > 1.0F) {
                    tunnel(t, cx, cz, raw, x, y, z, t.nextFloat() * 0.5F + 0.5F,
                            yaw - 1.5707964F, pitch / 3.0F, start, end, 1.0D, shared);
                    tunnel(t, cx, cz, raw, x, y, z, t.nextFloat() * 0.5F + 0.5F,
                            yaw + 1.5707964F, pitch / 3.0F, start, end, 1.0D, shared);
                    return;
                }
                if (first || t.nextInt(4) != 0) {
                    double dx = x - centerX, dz = z - centerZ;
                    double left = (end - start);
                    double guard = (size + 2.0F + 16.0F);
                    if (dx * dx + dz * dz - left * left > guard * guard) return;
                    if (x >= centerX - 16 - radius * 2 && z >= centerZ - 16 - radius * 2
                            && x <= centerX + 16 + radius * 2 && z <= centerZ + 16 + radius * 2) {
                        int x0 = fl(x - radius) - cx * 16 - 1;
                        int x1 = fl(x + radius) - cx * 16 + 1;
                        int y0 = fl(y - yRadius) - 1;
                        int y1 = fl(y + yRadius) + 1;
                        int z0 = fl(z - radius) - cz * 16 - 1;
                        int z1 = fl(z + radius) - cz * 16 + 1;
                        if (x0 < 0) x0 = 0; if (x1 > 16) x1 = 16;
                        if (y0 < 1) y0 = 1; if (y1 > 120) y1 = 120;
                        if (z0 < 0) z0 = 0; if (z1 > 16) z1 = 16;
                        boolean hitWater = false;
                        for (int a = x0; !hitWater && a < x1; a++)
                            for (int c = z0; !hitWater && c < z1; c++)
                                for (int yy = y1 + 1; !hitWater && yy >= y0 - 1; yy--) {
                                    int k = (a * 16 + c) * 128 + yy;
                                    if (yy >= 0 && yy < 128) {
                                        int cur = raw[k] & 255;
                                        if (cur == ID_WATER_MOVING || cur == ID_WATER_STILL) hitWater = true;
                                        if (yy != y0 - 1 && a != x0 && a != x1 - 1
                                                && c != z0 && c != z1 - 1) yy = y0;
                                    }
                                }
                        if (!hitWater) {
                            for (int a = x0; a < x1; a++) {
                                double nx = ((a + cx * 16) + 0.5 - x) / radius;
                                for (int c = z0; c < z1; c++) {
                                    double nz = ((c + cz * 16) + 0.5 - z) / radius;
                                    int k = (a * 16 + c) * 128 + y1;
                                    boolean grassSeen = false;
                                    if (nx * nx + nz * nz < 1.0) {
                                        for (int yy = y1 - 1; yy >= y0; yy--) {
                                            double ny = (yy + 0.5 - y) / yRadius;
                                            if (ny > -0.7D && nx * nx + ny * ny + nz * nz < 1.0) {
                                                int cur = raw[k] & 255;
                                                if (cur == ID_GRASS) grassSeen = true;
                                                if (cur == ID_STONE || cur == ID_DIRT || cur == ID_GRASS) {
                                                    if (yy < 10) raw[k] = (byte) ID_LAVA_MOVING;
                                                    else {
                                                        raw[k] = (byte) ID_AIR;
                                                        if (grassSeen && (raw[k - 1] & 255) == ID_DIRT)
                                                            raw[k - 1] = (byte) ID_GRASS;
                                                    }
                                                }
                                            }
                                            k--;
                                        }
                                    }
                                }
                            }
                            if (first) break;
                        }
                    }
                }
            }
        }

        // =================================================================
        // kb100043：b1.7.3 树木生成（populate 阶段）
        //   ChunkProviderGenerate.populate 的树木数量公式（混淆 gb.a(bl,int,int)
        //   字节码 1210-1478）+ BiomeGenBase.getBiome 的 biome 查表 +
        //   WorldGenTrees.generate（混淆 h.class 全文，268 行）逐条移植。
        //   与原版唯一的刻意差异：log/leaves 的 meta 用 0（橡树），原版写 2
        //   （PE 0.14.3 客户端会显示成白桦）。树形状、密度、取样范围完全一致。
        // =================================================================
        private boolean opaqueId(int id) {
            return b.isKnown(id) && b.def(id).opaque;
        }
        /** WorldChunkManager.getBiomeGenAt 的单点等价：按 biome 查表判定类型。 */
        private int biomeAt(int wx, int wz) {
            double[] t0 = simplexField(null, 0, wx, wz, 1, 1,
                    gp.temperatureFreq, gp.temperatureFreq, 0.25);
            double[] h0 = simplexField(null, 1, wx, wz, 1, 1,
                    gp.humidityFreq, gp.humidityFreq, 0.3333333333333333);
            double[] w0 = simplexField(null, 2, wx, wz, 1, 1,
                    gp.weirdnessFreq, gp.weirdnessFreq, 0.5882352941176471);
            double w = w0[0] * 1.1 + 0.5;
            double t = (t0[0] * 0.15 + 0.7) * 0.99 + w * 0.01;
            double h = (h0[0] * 0.15 + 0.5) * 0.998 + w * 0.002;
            t = 1.0 - (1.0 - t) * (1.0 - t);
            if (t < 0) t = 0; if (t > 1) t = 1;
            if (h < 0) h = 0; if (h > 1) h = 1;
            return biomeId[biomeIndex(t, h)] & 255;
        }
        /** 本区块内的 getBlockId（世界绝对坐标 → raw 的 (x*16+z)*128+y）。 */
        private int rawId(byte[] raw, int cx, int cz, int wx, int wy, int wz) {
            int lx = wx - cx * 16, lz = wz - cz * 16;
            if (lx < 0 || lx >= 16 || lz < 0 || lz >= 16 || wy < 0 || wy >= 128)
                return peekGlobal(wx, wy, wz);   // kb100050：边界外看邻区块已缓存的真实方块
            return raw[(lx * 16 + lz) * 128 + wy] & 255;
        }
        private void rawSet(byte[] raw, int cx, int cz, int wx, int wy, int wz, int id) {
            int lx = wx - cx * 16, lz = wz - cz * 16;
            if (lx < 0 || lx >= 16 || lz < 0 || lz >= 16 || wy < 0 || wy >= 128) {
                decorateGlobal(wx, wy, wz, id);  // kb100050：不再静默裁掉
                return;
            }
            raw[(lx * 16 + lz) * 128 + wy] = (byte) id;
        }
        /** World.getHeightValue(ii) 等价：该列最高不透明方块之上。 */
        private int heightValue(byte[] raw, int cx, int cz, int wx, int wz) {
            for (int y = 127; y >= 0; y--)
                if (opaqueId(rawId(raw, cx, cz, wx, y, wz))) return y + 1;
            return 0;
        }
        /** kb100050：原版主世界 WorldGenTrees 是混淆 jar 的 pn（不是 gb/天域用的 h）。
         *  以 pn.a(dj,Random,int,int,int) 字节码逐条为权威底本：
         *    0: nextInt(3) + 4            → 树高 4..6（旧写法 +5 高了一格）
         *   33: for y = wy .. wy+1+h     → rad = y==wy?0 : (y>=wy+1+h-2?2:1)
         *  196: 脚下 grass/dirt + wy < 128-h-1
         *  264: for ly = wy-3+h .. wy+h → rad = 1 - (ly-(wy+h))/2
         *  346: 角落 abs==rad 且 (nextInt(2)==0 或 k2==0) 跳过
         *  382: na.o[blockId] 为 false 才写 leaves（本服用 ItemDef.opaque）
         *  434: for j=0..h-1 写 log；499: 返回 true。
         *  树形/密度/取样范围与 pk.populate 的 gs.a(Random) 返回值一致；
         *  kb100064：fn(BigTree 大橡树) 已作为第二种橡树树形接入 populate；
         *  h(白桦)/jt/on(云杉) 属其它木头，仍不移植。 */
        private boolean genTree(byte[] raw, int cx, int cz, java.util.Random r,
                                int wx, int wy, int wz) {
            int h = r.nextInt(3) + 4;   // pn 字节码 0-7：+4，不是 +5
            boolean ok = true;
            if (wy < 1 || wy + h + 1 > 128) return false;
            for (int y = wy; y <= wy + 1 + h; y++) {
                int rad = (y == wy) ? 0 : (y >= wy + 1 + h - 2 ? 2 : 1);
                for (int dx = -rad; dx <= rad; dx++) for (int dz = -rad; dz <= rad; dz++) {
                    int id = rawId(raw, cx, cz, wx + dx, y, wz + dz);
                    if (id != 0 && id != ID_LEAVES) ok = false;
                }
            }
            if (!ok) return false;
            int below = rawId(raw, cx, cz, wx, wy - 1, wz);
            if ((below == ID_GRASS || below == ID_DIRT) && wy < 128 - h - 1) {
                rawSet(raw, cx, cz, wx, wy - 1, wz, ID_DIRT);
                // 树冠：y-3+h .. y+h，半径 1 - (ly-(y+h))/2
                for (int ly = wy - 3 + h; ly <= wy + h; ly++) {
                    int k2 = ly - (wy + h);
                    int rad = 1 - k2 / 2;
                    for (int dx = -rad; dx <= rad; dx++) for (int dz = -rad; dz <= rad; dz++) {
                        int ax = Math.abs(dx), az = Math.abs(dz);
                        if (ax == rad && az == rad && (r.nextInt(2) == 0 || k2 == 0)) continue;
                        if (!opaqueId(rawId(raw, cx, cz, wx + dx, ly, wz + dz)))
                            rawSet(raw, cx, cz, wx + dx, ly, wz + dz, ID_LEAVES);
                    }
                }
                // 树干
                for (int j = 0; j < h; j++) {
                    int id = rawId(raw, cx, cz, wx, wy + j, wz);
                    if (id == 0 || id == ID_LEAVES)
                        rawSet(raw, cx, cz, wx, wy + j, wz, ID_LOG);
                }
                return true;
            }
            return false;
        }
        /** kb100064：fn(WorldGenBigTree) 的 raw 版，与 genTree(pn) 平级。
         *  两者都只写 ID_LOG(17)/ID_LEAVES(18)，没有 meta 变体。 */
        private boolean genBigOak(byte[] raw, int cx, int cz, java.util.Random r,
                                  int wx, int wy, int wz) {
            final byte[] buf = raw;
            final int ccx = cx, ccz = cz;
            return new BigOak().generate(new TreeGrid() {
                public int get(int x, int y, int z) {
                    return rawId(buf, ccx, ccz, x, y, z);
                }
                public void set(int x, int y, int z, int id) {
                    rawSet(buf, ccx, ccz, x, y, z, id);
                }
            }, r, wx, wy, wz);
        }

        /** kb100044：ChunkProviderGenerate.populate 逐条移植（反混淆源码 310-452）。
         *  单一 popRand、v7/v9 种子口径、biome 取 (bx+16,bz+16)、取样坐标 +8；
         *  表外装饰按原版循环顺序消耗 rand 但不写方块，保证矿脉/树的游标不漂。 */
        private void populate(int cx, int cz, byte[] raw) {
            int bx = cx * 16, bz = cz * 16;
            java.util.Random r = popRand;
            r.setSeed(seed);
            long v7 = r.nextLong() / 2L * 2L + 1L;
            long v9 = r.nextLong() / 2L * 2L + 1L;
            r.setSeed((long) cx * v7 + (long) cz * v9 ^ seed);
            int bio = biomeAt(bx + 16, bz + 16);

            // ① 水湖（WorldGenLakes，表外：只消耗游标）
            if (r.nextInt(4) == 0) {
                r.nextInt(16); r.nextInt(128); r.nextInt(16);
                cursorLakes(r);
            }
            // ② 熔岩湖
            if (r.nextInt(8) == 0) {
                r.nextInt(16);
                int y = r.nextInt(r.nextInt(120) + 8);
                r.nextInt(16);
                if (y < 64 || r.nextInt(10) == 0) cursorLakes(r);
            }
            // ③ 地牢 ×8（WorldGenDungeons）
            for (int i = 0; i < 8; i++) {
                r.nextInt(16); r.nextInt(128); r.nextInt(16);
                cursorDungeons(r);
            }
            // ④ 黏土 ×10（WorldGenClay(32)）
            for (int i = 0; i < 10; i++) {
                int x = bx + r.nextInt(16), y = r.nextInt(128), z = bz + r.nextInt(16);
                int id = rawId(raw, cx, cz, x, y, z);
                if (id == ID_WATER_STILL || id == ID_WATER_MOVING) cursorClay(r, 32);
            }
            // ⑤ 矿脉 11 组，原版顺序 / 上限 / 尺寸逐条对齐
            minableGroup(r, raw, cx, cz, 20, 128, ID_DIRT, 32);
            minableGroup(r, raw, cx, cz, 10, 128, ID_GRAVEL, 32);
            minableGroup(r, raw, cx, cz, 20, 128, ID_COAL_ORE, 16);
            minableGroup(r, raw, cx, cz, 20, 64, ID_IRON_ORE, 8);
            minableGroup(r, raw, cx, cz, 2, 32, ID_GOLD_ORE, 8);
            minableGroup(r, raw, cx, cz, 8, 16, 73, 7);       // redstone，表外
            minableGroup(r, raw, cx, cz, 1, 16, 56, 7);       // diamond，表外
            // 青金石：y = nextInt(16) + nextInt(16)，比常规组多一次
            for (int i = 0; i < 1; i++) {
                int x = bx + r.nextInt(16);
                int y = r.nextInt(16) + r.nextInt(16);
                int z = bz + r.nextInt(16);
                genMinable(raw, cx, cz, r, x, y, z, 21, 6);
            }

            // ⑥ 树木密度：mobSpawnerNoise.a(bx*0.5,bz*0.5)/8 …
            int density = (int) ((treeNoise(bx * 0.5, bz * 0.5) / 8.0
                    + r.nextDouble() * 4.0 + 4.0) / 3.0);
            int count = 0;
            if (r.nextInt(10) == 0) count++;
            if (bio == BIOME_FOREST) count += density + 5;
            if (bio == BIOME_RAINFOREST) count += density + 5;
            if (bio == BIOME_SEASONAL_FOREST) count += density + 2;
            if (bio == BIOME_TAIGA) count += density + 5;
            if (bio == BIOME_DESERT) count -= 20;
            if (bio == BIOME_TUNDRA) count -= 20;
            if (bio == BIOME_PLAINS) count -= 20;
            for (int i = 0; i < count; i++) {
                int wx = bx + r.nextInt(16) + 8;
                int wz = bz + r.nextInt(16) + 8;
                int shape = cursorTreeGen(r, bio);   // getRandomWorldGenForTrees(this.rand)
                int treeY = heightValue(raw, cx, cz, wx, wz);
                if (shape == 1) genBigOak(raw, cx, cz, r, wx, treeY, wz);
                else genTree(raw, cx, cz, r, wx, treeY, wz);
            }
            // kb100063：populate 后段 WorldGenLiquids（反混淆源码 575-590）。
            // 水泉 ×50 / 岩浆泉 ×20，给洞穴与底层岩浆提供流动源格。
            // 花草/芦苇/仙人掌等表外装饰段的 rand 游标仍未移植，故泉坐标
            // 相对真版略有偏差；矿脉/树/洞穴的游标与逐格对照不受影响。
            for (int i = 0; i < 50; i++) {
                int wx = bx + r.nextInt(16) + 8;
                int wy = r.nextInt(r.nextInt(120) + 8);
                int wz = bz + r.nextInt(16) + 8;
                genLiquidSpring(raw, cx, cz, wx, wy, wz, ID_WATER_MOVING);
            }
            for (int i = 0; i < 20; i++) {
                int wx = bx + r.nextInt(16) + 8;
                int wy = r.nextInt(r.nextInt(r.nextInt(112) + 8) + 8);
                int wz = bz + r.nextInt(16) + 8;
                genLiquidSpring(raw, cx, cz, wx, wy, wz, ID_LAVA_MOVING);
            }
        }

        /** kb100063：WorldGenLiquids.generate 等价 —— 三面石头、一面空气的
         *  洞壁挂一个流体源（setBlockWithNotify 语义：本服写 raw，落盘后由
         *  onBlockAdded / 邻域通知走 scheduleBlockUpdate 开始流动）。 */
        private void genLiquidSpring(byte[] raw, int cx, int cz,
                                     int wx, int wy, int wz, int fluidId) {
            if (rawId(raw, cx, cz, wx, wy + 1, wz) != ID_STONE) return;
            if (rawId(raw, cx, cz, wx, wy - 1, wz) != ID_STONE) return;
            int cur = rawId(raw, cx, cz, wx, wy, wz);
            if (cur != ID_AIR && cur != ID_STONE) return;
            int[][] dirs = {{-1,0},{1,0},{0,-1},{0,1}};
            int solid = 0, open = 0;
            for (int[] d : dirs) {
                int n = rawId(raw, cx, cz, wx + d[0], wy, wz + d[1]);
                if (n == ID_STONE) solid++;
                else if (n == ID_AIR) open++;
            }
            if (solid == 3 && open == 1) rawSet(raw, cx, cz, wx, wy, wz, fluidId);
        }

        /** 表外装饰的 rand 游标消费者：只消耗随机数，不写方块。 */
        private void cursorLakes(java.util.Random r) {
            int n = r.nextInt(4) + 4;
            for (int i = 0; i < n; i++) for (int j = 0; j < 6; j++) r.nextDouble();
        }
        private void cursorDungeons(java.util.Random r) {
            r.nextInt(2); r.nextInt(2);   // 尺寸；原版后续 rand 只在找到有效地下室时消耗
        }
        private void cursorClay(java.util.Random r, int n) {
            r.nextFloat(); r.nextInt(3); r.nextInt(3);
            for (int i = 0; i <= n; i++) r.nextDouble();
        }
        /** kb100050：getRandomWorldGenForTrees 的 rand 游标，逐条取自混淆 jar 反编译：
         *  gs.a(Random): nextInt(10)==0 ? fn : pn                      （1 次）
         *  kk(forest)  : nextInt(5)==0 ? h : (nextInt(3)==0 ? fn : pn)（1 或 2 次）
         *  pp / f      : nextInt(3)==0 ? fn/jt : pn/on                 （1 次）
         *  kb100064：本服实现 pn / fn 两种橡树树形，消耗次数与 jar 完全一致，
         *  后续树坐标不漂；其它木头的分支回退到橡树形。 */
        private int cursorTreeGen(java.util.Random r, int bio) {
            // kb100064：返回橡树树形 0=pn 普通橡树 / 1=fn 大橡树。
            // rand 消耗次数与混淆 jar 的 gs.a / kk.a / pp.a 完全一致；
            // h(白桦)/on(云杉)/jt 这些其它木头的分支一律回退到橡树形。
            if (bio == BIOME_FOREST) {
                if (r.nextInt(5) == 0) return 0;       // 原版 h → 仍用 pn
                return r.nextInt(3) == 0 ? 1 : 0;     // fn : pn
            } else if (bio == BIOME_RAINFOREST || bio == BIOME_TAIGA) {
                return r.nextInt(3) == 0 ? 1 : 0;     // fn : pn
            } else {
                return r.nextInt(10) == 0 ? 1 : 0;    // gs.a
            }
        }
        /** 原版一组 WorldGenMinable 循环：x=nextInt(16), y=nextInt(bound), z=nextInt(16)。 */
        private void minableGroup(java.util.Random r, byte[] raw, int cx, int cz,
                                  int count, int yBound, int oreId, int n) {
            int bx = cx * 16, bz = cz * 16;
            for (int i = 0; i < count; i++) {
                int x = bx + r.nextInt(16);
                int y = r.nextInt(yBound);
                int z = bz + r.nextInt(16);
                genMinable(raw, cx, cz, r, x, y, z, oreId, n);
            }
        }

        /** kb100043：b1.7.3 WorldGenMinable.generate（反混淆源码逐条移植）。
         *  只在 stone(1) 上成矿；传入坐标再加 8 得到矿脉中心（原版口径）。
         *  kb100044：表外 id 只消耗 rand 不写方块，避免最终被裁成空气凿出洞。 */
        private void genMinable(byte[] raw, int cx, int cz, java.util.Random r,
                                int wx, int wy, int wz, int oreId, int n) {
            float ang = r.nextFloat() * 3.1415927F;
            double x0 = (float) (wx + 8) + mhSin(ang) * (float) n / 8.0F;
            double x1 = (float) (wx + 8) - mhSin(ang) * (float) n / 8.0F;
            double z0 = (float) (wz + 8) + mhCos(ang) * (float) n / 8.0F;
            double z1 = (float) (wz + 8) - mhCos(ang) * (float) n / 8.0F;
            double y0 = wy + r.nextInt(3) + 2;
            double y1 = wy + r.nextInt(3) + 2;
            boolean write = b.isKnown(oreId);
            for (int i = 0; i <= n; i++) {
                double cx0 = x0 + (x1 - x0) * (double) i / (double) n;
                double cy0 = y0 + (y1 - y0) * (double) i / (double) n;
                double cz0 = z0 + (z1 - z0) * (double) i / (double) n;
                double size = r.nextDouble() * (double) n / 16.0D;
                double rad = (double) (mhSin((float) i * 3.1415927F / (float) n) + 1.0F) * size + 1.0D;
                int ax = fl(cx0 - rad / 2.0D), ay = fl(cy0 - rad / 2.0D), az = fl(cz0 - rad / 2.0D);
                int bx2 = fl(cx0 + rad / 2.0D), by2 = fl(cy0 + rad / 2.0D), bz2 = fl(cz0 + rad / 2.0D);
                for (int X = ax; X <= bx2; X++) {
                    double dx = ((double) X + 0.5D - cx0) / (rad / 2.0D);
                    if (dx * dx >= 1.0D) continue;
                    for (int Y = ay; Y <= by2; Y++) {
                        double dy = ((double) Y + 0.5D - cy0) / (rad / 2.0D);
                        if (dx * dx + dy * dy >= 1.0D) continue;
                        for (int Z = az; Z <= bz2; Z++) {
                            double dz = ((double) Z + 0.5D - cz0) / (rad / 2.0D);
                            if (dx * dx + dy * dy + dz * dz < 1.0D
                                    && rawId(raw, cx, cz, X, Y, Z) == ID_STONE)
                                if (write) rawSet(raw, cx, cz, X, Y, Z, oreId);
                        }
                    }
                }
            }
        }
        /** kb100051：基底地形（不含 populate），b1.7.3 布局 (x*16+z)*128+y。
         *  完全按 (cx,cz) 确定性：rand.setSeed 开头重置，只用 rand 不用 popRand；
         *  可被邻区块探测重复调用而不影响主流程（populate 是 generate 最后一步）。
         *  对应原版 ChunkProviderGenerate 在 3x3 邻域就绪后才跑 populate 的前提。 */
        byte[] baseRaw(int cx, int cz) {
            rand.setSeed((long) cx * 341873128712L + (long) cz * 132897987541L);
            byte[] raw = new byte[16 * 128 * 16];
            biomes(cx, cz);
            double[] q = density(cx, cz);
            generateTerrain(cx, cz, raw, q);
            // kb100048：水与基岩由 pk.generateTerrain / pk.replaceBlocksForBiome 自己生成，
            // 撤销 kb100047 在 gb(天域) 地形下硬灌的 fillSeaAndBedrock。
            replaceBlocksForBiome(cx, cz, raw);
            carveCaves(cx, cz, raw);
            fillBedrockLava(cx, cz, raw);       // kb100063：基岩之上的岩浆层
            return raw;
        }
        /** kb100063：底层岩浆层。
         *  b1.7.3 MapGenCaves.releaseEntitySkin 只在 y<10 挖到 stone/dirt/grass
         *  时把该格替成 Block.lavaMoving(10)，隧道空腔仍是空气；populate 的
         *  WorldGenLiquids 再补岩浆泉，本服两处都已实现但都是流动态，
         *  没有稳定源就会按 hg 的 meta 衰减逐步收缩掉。
         *  这里按纯坐标确定性规则把 y=1..10 的空腔与已有 lavaMoving 统一灌成
         *  静止岩浆(11)：静止源不自行衰减，挖到基底就是连续岩浆海。
         *  不消耗 rand（populate 全序不变）、不改 carveCaves 三阶段方法
         *  （oracle 逐格对照不变）、y=0 基岩保持原样。 */
        private void fillBedrockLava(int cx, int cz, byte[] raw) {
            for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++)
                for (int y = 1; y <= 10; y++) {
                    int k = (x * 16 + z) * 128 + y;
                    int cur = raw[k] & 255;
                    if (cur == ID_AIR || cur == ID_LAVA_MOVING)
                        raw[k] = (byte) ID_LAVA_STILL;
                }
        }

        /** 生成 16x128x16 的 Y-major 方块数组；表外 id 一律 air。 */
        byte[] generate(int cx, int cz) {
            byte[] raw = baseRaw(cx, cz);
            populate(cx, cz, raw);                  // kb100044：b1.7.3 populate 全序
            byte[] out = new byte[16 * 128 * 16];   // 本服 Y-major (y*16+z)*16+x
            for (int y = 0; y < 128; y++)
                for (int z = 0; z < 16; z++)
                    for (int x = 0; x < 16; x++) {
                        int id = raw[(x * 16 + z) * 128 + y] & 255;
                        out[(y * 16 + z) * 16 + x] = (byte) (b.isKnown(id) ? id : 0);
                    }
            return out;
        }

        int[] heightMap(byte[] blocks) {
            int[] hm = new int[256];
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                int top = 0;
                for (int y = 128 - 1; y >= 0; y--) {
                    if (blocks[(y * 16 + z) * 16 + x] != 0) { top = y + 1; break; }
                }
                hm[z * 16 + x] = top;
            }
            return hm;
        }
    }

    // =====================================================================
    // 最小 NBT（Java 版 level.dat / 玩家 .dat 用 gzip；区块用 zlib）
    // =====================================================================
    static final class Nbt {
        static final int END = 0, BYTE = 1, SHORT = 2, INT = 3, LONG = 4,
                FLOAT = 5, DOUBLE = 6, BYTE_ARRAY = 7, STRING = 8,
                LIST = 9, COMPOUND = 10, INT_ARRAY = 11;

        static byte[] gzip(Map<String, Object> root) throws IOException {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            writeCompound("", root, new DataOutputStream(bo));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            GZIPOutputStream gz = new GZIPOutputStream(out);
            gz.write(bo.toByteArray()); gz.finish(); gz.close();
            return out.toByteArray();
        }
        static byte[] zlib(Map<String, Object> root) throws IOException {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            writeCompound("", root, new DataOutputStream(bo));
            Deflater d = new Deflater(Deflater.DEFAULT_COMPRESSION);
            d.setInput(bo.toByteArray()); d.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!d.finished()) {
                int n = d.deflate(buf);
                out.write(buf, 0, n);
            }
            d.end();
            return out.toByteArray();
        }

        private static void writeCompound(String name, Map<String, Object> m, DataOutputStream o) throws IOException {
            o.writeByte(COMPOUND); o.writeUTF(name);
            writeCompoundPayload(m, o);
        }
        /** LIST<COMPOUND> 的元素只写 payload，绝不能再写 TAG 类型 + 名字（标准 NBT 约定）。 */
        private static void writeCompoundPayload(Map<String, Object> m, DataOutputStream o) throws IOException {
            for (Map.Entry<String, Object> e : m.entrySet()) writeTag(e.getKey(), e.getValue(), o);
            o.writeByte(END);
        }
        @SuppressWarnings("unchecked")
        private static void writeTag(String name, Object v, DataOutputStream o) throws IOException {
            if (v instanceof Byte) { o.writeByte(BYTE); o.writeUTF(name); o.writeByte((Byte) v); }
            else if (v instanceof Short) { o.writeByte(SHORT); o.writeUTF(name); o.writeShort((Short) v); }
            else if (v instanceof Integer) { o.writeByte(INT); o.writeUTF(name); o.writeInt((Integer) v); }
            else if (v instanceof Long) { o.writeByte(LONG); o.writeUTF(name); o.writeLong((Long) v); }
            else if (v instanceof Float) { o.writeByte(FLOAT); o.writeUTF(name); o.writeFloat((Float) v); }
            else if (v instanceof Double) { o.writeByte(DOUBLE); o.writeUTF(name); o.writeDouble((Double) v); }
            else if (v instanceof String) { o.writeByte(STRING); o.writeUTF(name); o.writeUTF((String) v); }
            else if (v instanceof byte[]) { o.writeByte(BYTE_ARRAY); o.writeUTF(name); o.writeInt(((byte[]) v).length); o.write((byte[]) v); }
            else if (v instanceof int[]) { o.writeByte(INT_ARRAY); o.writeUTF(name); int[] a = (int[]) v; o.writeInt(a.length); for (int i : a) o.writeInt(i); }
            else if (v instanceof Map) { writeCompound(name, (Map<String, Object>) v, o); }
            else if (v instanceof List) {
                List<?> l = (List<?>) v;
                o.writeByte(LIST); o.writeUTF(name);
                int t = l.isEmpty() ? END : typeOf(l.get(0));
                o.writeByte(t); o.writeInt(l.size());
                for (Object e : l) {
                    if (t == COMPOUND) writeCompoundPayload((Map<String, Object>) e, o);
                    else writePayload(t, e, o);
                }
            } else throw new IOException("不支持的 NBT 类型：" + v.getClass());
        }
        private static int typeOf(Object v) {
            if (v instanceof Byte) return BYTE;
            if (v instanceof Short) return SHORT;
            if (v instanceof Integer) return INT;
            if (v instanceof Long) return LONG;
            if (v instanceof Float) return FLOAT;
            if (v instanceof Double) return DOUBLE;
            if (v instanceof Map) return COMPOUND;
            if (v instanceof byte[]) return BYTE_ARRAY;
            if (v instanceof String) return STRING;
            return END;
        }
        private static void writePayload(int t, Object v, DataOutputStream o) throws IOException {
            switch (t) {
                case BYTE: o.writeByte((Byte) v); break;
                case SHORT: o.writeShort((Short) v); break;
                case INT: o.writeInt((Integer) v); break;
                case LONG: o.writeLong((Long) v); break;
                case FLOAT: o.writeFloat((Float) v); break;
                case DOUBLE: o.writeDouble((Double) v); break;
                case STRING: o.writeUTF((String) v); break;
                case BYTE_ARRAY: byte[] a = (byte[]) v; o.writeInt(a.length); o.write(a); break;
                default: throw new IOException("列表 payload 类型 " + t);
            }
        }
        /** r12：从 gzip NBT 里找 TAG_Long("Time")。扫描 04 <len> <key> + 8 字节 BE。 */
        static Long findLong(byte[] gz, String key) {
            try {
                java.util.zip.GZIPInputStream gin =
                        new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz));
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = gin.read(buf)) > 0) bo.write(buf, 0, n);
                gin.close();
                byte[] raw = bo.toByteArray();
                byte[] kb = key.getBytes(StandardCharsets.UTF_8);
                byte[] pat = new byte[3 + kb.length];
                pat[0] = 4; pat[1] = (byte) (kb.length >>> 8); pat[2] = (byte) kb.length;
                System.arraycopy(kb, 0, pat, 3, kb.length);
                for (int i = 0; i + pat.length + 8 <= raw.length; i++) {
                    boolean ok = true;
                    for (int j = 0; j < pat.length; j++)
                        if (raw[i + j] != pat[j]) { ok = false; break; }
                    if (ok) {
                        long v = 0;
                        for (int j = 0; j < 8; j++)
                            v = (v << 8) | (raw[i + pat.length + j] & 0xffL);
                        return v;
                    }
                }
            } catch (Exception ignored) {}
            return null;
        }

        /** b1.7.3 level.dat 的 SpawnX/SpawnY/SpawnZ 是 TAG_Int(3)；
         *  与 findLong 同一套「按 tag+键名模式扫描 gzip 解压后字节」的读法。 */
        static Integer findInt(byte[] gz, String key) {
            try {
                java.util.zip.GZIPInputStream gin =
                        new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz));
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = gin.read(buf)) > 0) bo.write(buf, 0, n);
                gin.close();
                byte[] raw = bo.toByteArray();
                byte[] kb = key.getBytes(StandardCharsets.UTF_8);
                byte[] pat = new byte[3 + kb.length];
                pat[0] = 3; pat[1] = (byte) (kb.length >>> 8); pat[2] = (byte) kb.length;
                System.arraycopy(kb, 0, pat, 3, kb.length);
                for (int i = 0; i + pat.length + 4 <= raw.length; i++) {
                    boolean ok = true;
                    for (int j = 0; j < pat.length; j++)
                        if (raw[i + j] != pat[j]) { ok = false; break; }
                    if (ok) {
                        int v = 0;
                        for (int j = 0; j < 4; j++)
                            v = (v << 8) | (raw[i + pat.length + j] & 0xff);
                        return v;
                    }
                }
            } catch (Exception ignored) {}
            return null;
        }

        static Map<String, Object> map(Object... kv) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
            return m;
        }
        /** 读回校验用：只解 root Compound 的顶层键名，够验证文件没坏。 */
        /** kb100037：与 findInt 同款扫描，但取 TAG_String(8) 的 UTF 值；
         *  用于离线玩家的 Players/<id>.dat 反查 ip 字段。 */
        static String findString(byte[] gz, String key) {
            try {
                java.util.zip.GZIPInputStream gin =
                        new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz));
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = gin.read(buf)) > 0) bo.write(buf, 0, n);
                gin.close();
                byte[] raw = bo.toByteArray();
                byte[] kb = key.getBytes(StandardCharsets.UTF_8);
                byte[] pat = new byte[3 + kb.length];
                pat[0] = 8; pat[1] = (byte) (kb.length >>> 8); pat[2] = (byte) kb.length;
                System.arraycopy(kb, 0, pat, 3, kb.length);
                for (int i = 0; i + pat.length + 2 <= raw.length; i++) {
                    boolean ok = true;
                    for (int j = 0; j < pat.length; j++)
                        if (raw[i + j] != pat[j]) { ok = false; break; }
                    if (ok) {
                        int at = i + pat.length;
                        int len = ((raw[at] & 0xff) << 8) | (raw[at + 1] & 0xff);
                        if (at + 2 + len > raw.length) return null;
                        return new String(raw, at + 2, len, StandardCharsets.UTF_8);
                    }
                }
            } catch (Exception ignored) {}
            return null;
        }

        /** kb100041：只读解析 NBT Compound（读回 mca 的 Anvil Sections 用）。
         *  LIST<COMPOUND> 内每项没有 type/name，直接是 compound body。 */
        static Map<String, Object> readCompound(DataInputStream d) throws IOException {
            int t = d.readUnsignedByte();
            if (t != COMPOUND) throw new IOException("根不是 Compound");
            d.readUTF();
            return compoundBody(d);
        }
        private static Map<String, Object> compoundBody(DataInputStream d) throws IOException {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            while (true) {
                int t = d.readUnsignedByte();
                if (t == END) break;
                String k = d.readUTF();
                m.put(k, readPayload(t, d));
            }
            return m;
        }
        private static Object readPayload(int t, DataInputStream d) throws IOException {
            switch (t) {
                case BYTE: return d.readByte();
                case SHORT: return d.readShort();
                case INT: return d.readInt();
                case LONG: return d.readLong();
                case FLOAT: return d.readFloat();
                case DOUBLE: return d.readDouble();
                case STRING: return d.readUTF();
                case BYTE_ARRAY: { byte[] a = new byte[d.readInt()]; d.readFully(a); return a; }
                case INT_ARRAY: {
                    int n = d.readInt(); int[] a = new int[n];
                    for (int i = 0; i < n; i++) a[i] = d.readInt();
                    return a;
                }
                case LIST: {
                    int lt = d.readUnsignedByte(), n = d.readInt();
                    List<Object> out = new ArrayList<Object>();
                    for (int i = 0; i < n; i++)
                        out.add(lt == COMPOUND ? compoundBody(d) : readPayload(lt, d));
                    return out;
                }
                case COMPOUND: return compoundBody(d);
                default: throw new IOException("未知 TAG " + t);
            }
        }

        static List<String> topKeys(byte[] nbtBytes, boolean isGzip) throws IOException {
            InputStream in = new ByteArrayInputStream(nbtBytes);
            if (isGzip) in = new GZIPInputStream(in);
            else in = new InflaterInputStream(in);
            DataInputStream d = new DataInputStream(in);
            int t = d.readUnsignedByte();
            if (t != COMPOUND) throw new IOException("根不是 Compound");
            d.readUTF();
            List<String> keys = new ArrayList<String>();
            while (true) {
                int tt = d.readUnsignedByte();
                if (tt == END) break;
                keys.add(d.readUTF());
                skip(tt, d);
            }
            return keys;
        }
        private static void skip(int t, DataInputStream d) throws IOException {
            switch (t) {
                case BYTE: d.readByte(); break;
                case SHORT: d.readShort(); break;
                case INT: d.readInt(); break;
                case LONG: d.readLong(); break;
                case FLOAT: d.readFloat(); break;
                case DOUBLE: d.readDouble(); break;
                case STRING: d.readUTF(); break;
                case BYTE_ARRAY: d.skipBytes(d.readInt()); break;
                case INT_ARRAY: d.skipBytes(d.readInt() * 4); break;
                case LIST: {
                    int lt = d.readUnsignedByte(), n = d.readInt();
                    for (int i = 0; i < n; i++) {
                        if (lt == COMPOUND) skipCompound(d); else skip(lt, d);
                    }
                    break;
                }
                case COMPOUND: skipCompound(d); break;
                default: throw new IOException("未知 TAG " + t);
            }
        }
        private static void skipCompound(DataInputStream d) throws IOException {
            while (true) {
                int tt = d.readUnsignedByte();
                if (tt == END) break;
                d.readUTF(); skip(tt, d);
            }
        }
    }

    // =====================================================================
    // MCA（Anvil）区块文件：4096 位置头 + 4096 时间戳 + 4KiB 扇区
    // =====================================================================
    static final class Mca {
        private final File file;
        private final byte[] header = new byte[4096];
        private final byte[] stamps = new byte[4096];
        private final Map<Integer, int[]> table = new HashMap<Integer, int[]>(); // idx -> {offset, sectors}
        private final List<byte[]> chunks = new ArrayList<byte[]>();
        private int nextSector = 2;

        Mca(File f) { this.file = f; }

        void put(int cx, int cz, byte[] nbt) throws IOException {
            int idx = ((cz & 31) << 5) + (cx & 31);
            ByteArrayOutputStream rec = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(rec);
            d.writeInt(nbt.length + 1);       // 长度含压缩类型字节
            d.writeByte(2);                    // 2 = zlib
            d.write(nbt);
            d.flush();
            byte[] payload = rec.toByteArray();
            int sectors = (payload.length + 4095) / 4096;
            int[] rec0 = new int[]{nextSector, sectors, idx};
            chunks.add(payload);
            table.put(idx, new int[]{nextSector, sectors});
            nextSector += sectors;
            int off = idx * 4;
            header[off] = (byte) (rec0[0] >> 16);
            header[off + 1] = (byte) (rec0[0] >> 8);
            header[off + 2] = (byte) rec0[0];
            header[off + 3] = (byte) rec0[1];
            int ts = (int) (System.currentTimeMillis() / 1000L);
            int so = idx * 4;
            stamps[so] = (byte) (ts >> 24); stamps[so + 1] = (byte) (ts >> 16);
            stamps[so + 2] = (byte) (ts >> 8); stamps[so + 3] = (byte) ts;
        }

        void save() throws IOException {
            RandomAccessFile raf = new RandomAccessFile(file, "rw");
            try {
                raf.setLength(0);
                raf.write(header);
                raf.write(stamps);
                for (byte[] c : chunks) {
                    raf.write(c);
                    int pad = (4096 - (c.length % 4096)) % 4096;
                    if (pad > 0) raf.write(new byte[pad]);
                }
                long min = (long) nextSector * 4096L;   // 头 8192 + 数据扇区
                if (raf.length() < min) raf.setLength(min);
            } finally { raf.close(); }
        }
    }

    // =====================================================================
    // 世界：level.dat / Players/<id>.dat / region/*.mca
    // =====================================================================
    // =================================================================
    // kb100064：fn = WorldGenBigTree（大橡树），按 _b173_jar/fn.class
    //   字节码逐方法移植。字段/常量对照：
    //   a:[B={2,0,0,1,2,1}  b:Random  c:World  d:int[3] basePos
    //   e:heightLimit  f:height  g=0.618 heightAttenuation
    //   i=0.381 branchDensity  j=1.0 scaleWidth  k=1.0 leafDensity
    //   l=1 trunkSize  m=12 heightLimitLimit  n=4 leafDistanceLimit
    //   o:int[][] leafNodes
    //   写方块只有 log(17) 与 leaves(18)（dj.b(IIII) 不带 meta → meta 0），
    //   即纯橡木/橡叶；不产生任何其它木头的 damage 变体。
    // =================================================================
    interface TreeGrid {
        int get(int x, int y, int z);
        void set(int x, int y, int z, int id);
    }
    static final class BigOak {
        static final byte[] DIRS = {2, 0, 0, 1, 2, 1};
        final java.util.Random rand = new java.util.Random();
        TreeGrid g;
        int[] basePos = {0, 0, 0};
        int heightLimit = 0, height;
        double heightAttenuation = 0.618D, branchDensity = 0.381D;
        double scaleWidth = 1.0D, leafDensity = 1.0D;
        int trunkSize = 1, heightLimitLimit = 12, leafDistanceLimit = 4;
        int[][] leafNodes;

        static int fl(double v) { return (int) Math.floor(v); }
        /** fn.a(dj,Random,III)：消耗一次 nextLong 作为内部 rand 种子。 */
        boolean generate(TreeGrid grid, java.util.Random r, int x, int y, int z) {
            g = grid;
            rand.setSeed(r.nextLong());
            basePos[0] = x; basePos[1] = y; basePos[2] = z;
            if (heightLimit == 0) heightLimit = 5 + rand.nextInt(heightLimitLimit);
            if (!validTree()) return false;
            prepare();          // fn.a()   叶节点基表
            generateLeaves();   // fn.b()
            generateTrunk();    // fn.c()
            generateBranches();// fn.d()
            return true;
        }
        /** fn.a()：构造 leafNodes（叶簇中心 + 起点 y）。 */
        void prepare() {
            height = (int) ((double) heightLimit * heightAttenuation);
            if (height >= heightLimit) height = heightLimit - 1;
            int n = (int) (1.382D + Math.pow(leafDensity * (double) heightLimit / 13.0D, 2.0D));
            if (n < 1) n = 1;
            int[][] a = new int[n * heightLimit][4];
            int y = basePos[1] + heightLimit - leafDistanceLimit;
            int count = 1;
            int top = basePos[1] + height;
            int layer = y - basePos[1];
            a[0][0] = basePos[0]; a[0][1] = y; a[0][2] = basePos[2]; a[0][3] = top;
            y--;
            while (layer >= 0) {
                int k = 0;
                float size = layerSize(layer);
                if (size < 0.0F) { y--; layer--; continue; }
                double off = 0.5D;
                while (k < n) {
                    double len = scaleWidth * (double) size
                            * ((double) rand.nextFloat() + 0.328D);
                    double ang = (double) rand.nextFloat() * 2.0D * 3.14159D;
                    int bx = fl(len * Math.sin(ang) + (double) basePos[0] + off);
                    int bz = fl(len * Math.cos(ang) + (double) basePos[2] + off);
                    int[] p = {bx, y, bz};
                    int[] q = {bx, y + leafDistanceLimit, bz};
                    if (checkBlockLine(p, q) == -1) {
                        int[] root = {basePos[0], basePos[1], basePos[2]};
                        double d = Math.sqrt(Math.pow(Math.abs(basePos[0] - p[0]), 2.0D)
                                + Math.pow(Math.abs(basePos[2] - p[2]), 2.0D));
                        double dy = d * branchDensity;
                        if ((double) p[1] - dy > (double) top) root[1] = top;
                        else root[1] = (int) ((double) p[1] - dy);
                        if (checkBlockLine(root, p) == -1) {
                            a[count][0] = bx; a[count][1] = y;
                            a[count][2] = bz; a[count][3] = root[1];
                            count++;
                        }
                    }
                    k++;
                }
                y--; layer--;
            }
            leafNodes = new int[count][4];
            System.arraycopy(a, 0, leafNodes, 0, count);
        }
        /** fn.a(I)F = layerSize。 */
        float layerSize(int p) {
            if ((double) p < (double) ((float) heightLimit) * 0.3D) return -1.618F;
            float f = (float) heightLimit / 2.0F;
            float f1 = f - (float) p;
            float v;
            if (f1 == 0.0F) v = f;
            else if (Math.abs(f1) >= f) v = 0.0F;
            else v = (float) Math.sqrt(Math.pow(Math.abs(f), 2.0D)
                    - Math.pow(Math.abs(f1), 2.0D));
            return v * 0.5F;
        }
        /** fn.b(I)F = leafSize。 */
        float leafSize(int p) {
            if (p < 0 || p >= leafDistanceLimit) return -1.0F;
            if (p == 0 || p == leafDistanceLimit - 1) return 2.0F;
            return 3.0F;
        }
        /** fn.a(IIIIFBI) = 写一层叶簇。 */
        void genLeafNode(int x, int y, int z, float size, byte dir, int id) {
            int rad = (int) ((double) size + 0.618D);
            int a0 = DIRS[dir], a1 = DIRS[dir + 3];
            int[] base = {x, y, z}, cur = {0, 0, 0};
            cur[dir] = base[dir];
            for (int i = -rad; i <= rad; i++) {
                cur[a0] = base[a0] + i;
                for (int j = -rad; j <= rad; j++) {
                    double d = Math.sqrt(Math.pow(Math.abs(i) + 0.5D, 2.0D)
                            + Math.pow(Math.abs(j) + 0.5D, 2.0D));
                    if (d > (double) size) continue;
                    cur[a1] = base[a1] + j;
                    int curId = g.get(cur[0], cur[1], cur[2]);
                    if (curId != 0 && curId != 18) continue;
                    g.set(cur[0], cur[1], cur[2], id);
                }
            }
        }
        /** fn.a(III) = 某个叶节点叠 leafDistanceLimit 层。 */
        void genTreeLayer(int x, int y, int z) {
            for (int i = y; i < y + leafDistanceLimit; i++) {
                float size = leafSize(i - y);
                genLeafNode(x, i, z, size, (byte) 1, 18);
            }
        }
        /** fn.b()：全部叶节点铺叶簇。 */
        void generateLeaves() {
            for (int[] node : leafNodes)
                genTreeLayer(node[0], node[1], node[2]);
        }
        /** fn.a([I[II)：沿主方向铺一条 log 线（坐标带 +0.5 取整）。 */
        void placeBlockLine(int[] a, int[] b, int id) {
            int[] d = {b[0] - a[0], b[1] - a[1], b[2] - a[2]};
            int major = 0;
            for (int i = 0; i < 3; i++)
                if (Math.abs(d[i]) > Math.abs(d[major])) major = i;
            if (d[major] == 0) return;
            int j = DIRS[major], k = DIRS[major + 3];
            int sign = d[major] > 0 ? 1 : -1;
            double dj = (double) d[j] / (double) d[major];
            double dk = (double) d[k] / (double) d[major];
            int[] cur = {0, 0, 0};
            int end = d[major] + sign;
            for (int i = 0; i != end; i += sign) {
                cur[major] = fl((double) a[major] + (double) i + 0.5D);
                cur[j] = fl((double) a[j] + (double) i * dj + 0.5D);
                cur[k] = fl((double) a[k] + (double) i * dk + 0.5D);
                g.set(cur[0], cur[1], cur[2], id);
            }
        }
        /** fn.a([I[I)I：检查一条线能否穿过；-1=全通，否则返回已通过的格数。 */
        int checkBlockLine(int[] a, int[] b) {
            int[] d = {b[0] - a[0], b[1] - a[1], b[2] - a[2]};
            int major = 0;
            for (int i = 0; i < 3; i++)
                if (Math.abs(d[i]) > Math.abs(d[major])) major = i;
            if (d[major] == 0) return -1;
            int j = DIRS[major], k = DIRS[major + 3];
            int sign = d[major] > 0 ? 1 : -1;
            double dj = (double) d[j] / (double) d[major];
            double dk = (double) d[k] / (double) d[major];
            int[] cur = {0, 0, 0};
            int end = d[major] + sign, i = 0;
            for (; i != end; i += sign) {
                cur[major] = a[major] + i;
                cur[j] = fl((double) a[j] + (double) i * dj);
                cur[k] = fl((double) a[k] + (double) i * dk);
                int id = g.get(cur[0], cur[1], cur[2]);
                if (id != 0 && id != 18) break;
            }
            if (i == end) return -1;
            return Math.abs(i);
        }
        /** fn.c()：主干 log(17)。 */
        void generateTrunk() {
            int[] a = {basePos[0], basePos[1], basePos[2]};
            int[] b = {basePos[0], basePos[1] + height, basePos[2]};
            placeBlockLine(a, b, 17);
            if (trunkSize == 2) {
                a[0]++; b[0]++; placeBlockLine(a, b, 17);
                a[2]++; b[2]++; placeBlockLine(a, b, 17);
                a[0]--; b[0]--; placeBlockLine(a, b, 17);
            }
        }
        /** fn.c(I)Z：叶节点离地太近时不加斜枝。 */
        boolean farEnough(int p) { return (double) p >= (double) heightLimit * 0.2D; }
        /** fn.d()：从主干向各叶节点铺斜枝 log(17)。 */
        void generateBranches() {
            int[] root = {basePos[0], basePos[1], basePos[2]};
            for (int[] node : leafNodes) {
                int[] p = {node[0], node[1], node[2]};
                root[1] = node[3];
                if (farEnough(root[1] - basePos[1])) placeBlockLine(root, p, 17);
            }
        }
        /** fn.e()：脚下草/泥土、主干净空、按障碍裁 heightLimit。 */
        boolean validTree() {
            int[] a = {basePos[0], basePos[1], basePos[2]};
            int[] b = {basePos[0], basePos[1] + heightLimit - 1, basePos[2]};
            int below = g.get(basePos[0], basePos[1] - 1, basePos[2]);
            if (below != 2 && below != 3) return false;
            int n = checkBlockLine(a, b);
            if (n == -1) return true;
            if (n < 6) return false;
            heightLimit = n;
            return true;
        }
    }

    static final class World {
        final Layout d; final Cfg cfg; final Blocks b; final GenParams gp;
        final B173Generator gen;
        final Map<String, Map<String, Object>> players = new ConcurrentHashMap<String, Map<String, Object>>();
        int generatedChunks = 0;
        /** r12：权威方块表。key=区块坐标，value=16x128x16 列式 XZY（x*2048+z*128+y）。 */
        final Map<Long, byte[]> columns = new ConcurrentHashMap<Long, byte[]>();
        /** kb100025：与 columns 平行的权威方块数据(damage/meta 0..15)，同 XZY 索引。
         *  旧存档无此表 → 全 0，天然兼容；生成器只产 id，meta 默认 0。 */
        final Map<Long, byte[]> metas = new ConcurrentHashMap<Long, byte[]>();
        /** 被玩家改过的区块，自动保存时回写 mca。 */
        final Set<Long> dirty = Collections.newSetFromMap(
                new ConcurrentHashMap<Long, Boolean>());
        // =================================================================
        // kb100050：跨区块装饰队列
        //   b1.7.3 的 populate 走 dj.setBlock(世界绝对坐标)，树冠与矿脉会写进
        //   邻区块；本服旧版在单区块 generate() 里把越界坐标直接裁掉，真机表现
        //   就是「树在区块边界被切断」。这里按区块坐标暂存越界 (at,id)，
        //   该区块生成/读回后由 column() 应用，不触发递归生成。
        // =================================================================
        final Map<Long, java.util.List<int[]>> decor = new ConcurrentHashMap<Long, java.util.List<int[]>>();
        void queueDecoration(int wx, int wy, int wz, int id) {
            if (wy < 0 || wy >= MAX_HEIGHT || !b.isKnown(id)) return;
            int cx = floorDiv(wx, 16), cz = floorDiv(wz, 16);
            long k = key(cx, cz);
            int at = (wx & 15) * 2048 + (wz & 15) * 128 + wy;
            byte[] col = columns.get(k);
            if (col != null) {                 // 邻区块已就绪：直接改权威缓存
                // kb100051：对齐 pn 的 na.o[blockId] 判定，只在空气/树叶格写，
                // 不再把越界树冠/树干无脑盖到实心石头或水里。
                int cur = col[at] & 255;
                if (cur != 0 && cur != 18) return;
                col[at] = (byte) id;
                byte[] m = metas.get(k);
                if (m != null) m[at] = 0;
                dirty.add(k);
                return;
            }
            synchronized (decor) {
                java.util.List<int[]> l = decor.get(k);
                if (l == null) { l = new ArrayList<int[]>(); decor.put(k, l); }
                l.add(new int[]{ at, id });
            }
        }
        /** kb100051：邻区块基底缓存（b1.7.3 布局 raw），只算一次/区块。
         *  原版 populate 前 3x3 邻域的基底地形已就绪，dj.getHeightValue(x,z)
         *  越界也能读到真实地表；旧版 peekBlock 只看已缓存的最终列，
         *  邻区块没生成时返回空气 → heightValue=0 → 大半树被丢弃或落在错误高度。 */
        final Map<Long, byte[]> baseRaws = new ConcurrentHashMap<Long, byte[]>();
        /** 只查缓存/基底的方块，不跑 populate，供生成器做跨边界判定。 */
        int peekBlock(int wx, int wy, int wz) {
            if (wy < 0 || wy >= MAX_HEIGHT) return 0;
            int cx = floorDiv(wx, 16), cz = floorDiv(wz, 16);
            long k = key(cx, cz);
            byte[] col = columns.get(k);
            if (col != null) return col[(wx & 15) * 2048 + (wz & 15) * 128 + wy] & 255;
            byte[] raw = baseRaws.get(k);
            if (raw == null) {
                raw = gen.baseRaw(cx, cz);
                byte[] prev = baseRaws.putIfAbsent(k, raw);
                if (prev != null) raw = prev;
            }
            int id = raw[((wx & 15) * 16 + (wz & 15)) * 128 + wy] & 255;
            return b.isKnown(id) ? id : 0;       // 与 generate() 末尾的表外过滤同口径
        }
        /** 区块就绪后一次性应用越界装饰；标 dirty 让重启后读回仍一致。 */
        void applyDecoration(long k, byte[] col) {
            java.util.List<int[]> l;
            synchronized (decor) { l = decor.remove(k); }
            if (l == null) return;
            // kb100051：同上，越界装饰只在空气/树叶格生效。
            for (int[] op : l) {
                int cur = col[op[0]] & 255;
                if (cur == 0 || cur == 18) col[op[0]] = (byte) op[1];
            }
            dirty.add(k);
        }
        // =================================================================
        // v0.0.2f：b1.7.3 出生点机制（官方 dj.c() / os.a(II) / ct.a(III) 字节码移植）
        //   取证见随包资料 b173_spawn_extract.zip 的 javap/dj.txt、os.txt、ct.txt。
        //   官方口径：新世界才求解；已有世界由 ct(iq) 从 level.dat 读 SpawnX/Y/Z。
        // =================================================================
        int spawnX = 0, spawnY = SEA_LEVEL, spawnZ = 0;
        /** 对应 dj.r:Ljava/util/Random;（构造里 new Random()，无种子，不用世界 seed）。 */
        final java.util.Random spawnRand = new java.util.Random();

        static long key(int cx, int cz) {
            return ((long) cx << 32) ^ (cz & 0xffffffffL);
        }
        static int cxOf(long k) { return (int) (k >> 32); }
        static int czOf(long k) { return (int) k; }

        /** kb100041：磁盘检查过的区块，避免每次 column() 都去翻 mca。 */
        final Set<Long> diskChecked = Collections.newSetFromMap(
                new ConcurrentHashMap<Long, Boolean>());
        void ensureLoaded(int cx, int cz) {
            long k = key(cx, cz);
            if (diskChecked.contains(k)) return;
            synchronized (diskChecked) {
                if (diskChecked.contains(k)) return;
                // kb100042：读回与标记必须在同一把锁内完成。旧写法先 add 再
                // 在锁外 loadChunk，并发的 column() 会看到「已检查」但 columns
                // 还是 null，直接走生成器生成新地形，反过来覆盖磁盘存档。
                // kb100047：mca 里的空壳条目（旧版本落盘的全 0 列）不缓存、
                // 不标记，让 column() 回退生成器补出基岩与水，否则该坐标永远空白。
                if (loadChunk(cx, cz)) diskChecked.add(k);
            }
        }
        /** kb100041：从 mca 读回 Anvil Sections 的 Blocks/Data，填进权威 columns/metas。
         *  旧版只写不读 → 玩家改的方块重启即丢；这是 dirty chunk 落盘的闭环另一半。
         *  坏文件 / 缺 sector 一律静默回退生成器，不打断起服。 */
        private boolean loadChunk(int cx, int cz) {
            File f = new File(d.regionDir,
                    "r." + floorDiv(cx, 32) + "." + floorDiv(cz, 32) + ".mca");
            if (!f.isFile()) return true;   // 无存档文件：不必再标记，生成器接手
            try {
                RandomAccessFile raf = new RandomAccessFile(f, "r");
                try {
                    if (raf.length() < 4096) return true;
                    byte[] hdr = new byte[4096];
                    raf.seek(0); raf.readFully(hdr);
                    int idx = ((cz & 31) << 5) + (cx & 31), p = idx * 4;
                    int sec = ((hdr[p] & 0xff) << 16) | ((hdr[p + 1] & 0xff) << 8) | (hdr[p + 2] & 0xff);
                    int sectors = hdr[p + 3] & 0xff;
                    if (sec < 2 || sectors <= 0) return true;
                    raf.seek((long) sec * 4096L);
                    int len = raf.readInt();
                    if (len < 2 || len > 2000000) return true;
                    int ctype = raf.readUnsignedByte();
                    byte[] comp = new byte[len - 1];
                    raf.readFully(comp);
                    InputStream raw = new ByteArrayInputStream(comp);
                    DataInputStream din = new DataInputStream(
                            ctype == 2 ? new InflaterInputStream(raw)
                                       : new GZIPInputStream(raw));
                    Map<String, Object> root = Nbt.readCompound(din);
                    Object lv = root.get("Level");
                    if (!(lv instanceof Map)) return true;
                    Object secs = ((Map<?, ?>) lv).get("Sections");
                    if (!(secs instanceof List)) return true;
                    byte[] col = new byte[16 * MAX_HEIGHT * 16];
                    byte[] meta = new byte[16 * MAX_HEIGHT * 16];
                    for (Object o : (List<?>) secs) {
                        if (!(o instanceof Map)) continue;
                        Map<?, ?> sm = (Map<?, ?>) o;
                        Object yv = sm.get("Y");
                        if (!(yv instanceof Number)) continue;
                        int sy = ((Number) yv).intValue();
                        if (sy < 0 || sy >= MAX_HEIGHT / 16) continue;
                        Object bv = sm.get("Blocks");
                        if (!(bv instanceof byte[]) || ((byte[]) bv).length < 4096) continue;
                        byte[] blocks = (byte[]) bv;
                        byte[] data = sm.get("Data") instanceof byte[]
                                ? (byte[]) sm.get("Data") : new byte[2048];
                        for (int y = 0; y < 16; y++)
                            for (int z = 0; z < 16; z++)
                                for (int x = 0; x < 16; x++) {
                                    int at = x * 2048 + z * 128 + sy * 16 + y;
                                    col[at] = blocks[y * 256 + z * 16 + x];
                                    int ni = (y >> 1) * 256 + z * 16 + x;
                                    int nv = ni < data.length ? data[ni] & 0xff : 0;
                                    meta[at] = (byte) (((y & 1) == 0 ? nv & 0x0f : nv >>> 4) & 0x0f);
                                }
                    }
                    // kb100047：mca 里可能有「条目存在、Sections 无有效 Blocks」的
                    // 空壳区块。旧写法把全 0 列 putIfAbsent 进权威缓存并标记已检查，
                    // 生成器被短路，真机表现为整片虚空（截图里的"天域"）。
                    boolean empty47 = true;
                    for (int i47 = 0; i47 < col.length; i47++)
                        if (col[i47] != 0) { empty47 = false; break; }
                    if (empty47) return false;  // 不缓存、不标记，回退生成器重算
                    long k = key(cx, cz);
                    columns.putIfAbsent(k, col);
                    metas.putIfAbsent(k, meta);
                } finally { raf.close(); }
            } catch (Exception e) { status("[世界] ⚠ 读回区块失败，回退生成器: " + e); }
            return true;
        }
        /** kb100041：重建 region 前把磁盘上已有的区块全部载入缓存，
         *  否则 saveDirty() 从零写 mca 会把同 region 其它区块丢掉。 */
        void loadRegion(String rg) {
            File f = new File(d.regionDir, "r." + rg + ".mca");
            if (!f.isFile()) return;
            try {
                RandomAccessFile raf = new RandomAccessFile(f, "r");
                try {
                    if (raf.length() < 4096) return;
                    byte[] hdr = new byte[4096];
                    raf.seek(0); raf.readFully(hdr);
                    String[] parts = rg.split("\\.");
                    int rx = Integer.parseInt(parts[0]), rz = Integer.parseInt(parts[1]);
                    for (int idx = 0; idx < 1024; idx++) {
                        int p = idx * 4;
                        int sec = ((hdr[p] & 0xff) << 16) | ((hdr[p + 1] & 0xff) << 8) | (hdr[p + 2] & 0xff);
                        if (sec < 2 || (hdr[p + 3] & 0xff) <= 0) continue;
                        ensureLoaded(rx * 32 + (idx & 31), rz * 32 + (idx >>> 5));
                    }
                } finally { raf.close(); }
            } catch (Exception ignored) {}
        }

        /** 生成（或取缓存）列式方块数组。b1.7.3 生成器输出 Y-major，这里转置成客户端 XZY。 */
        byte[] column(int cx, int cz) {
            long k = key(cx, cz);
            byte[] col = columns.get(k);
            if (col != null) return col;
            ensureLoaded(cx, cz);
            col = columns.get(k);
            if (col != null) { applyDecoration(k, col); return col; }
            byte[] ym = gen.generate(cx, cz);
            col = new byte[16 * MAX_HEIGHT * 16];
            for (int y = 0; y < MAX_HEIGHT; y++)
                for (int z = 0; z < 16; z++)
                    for (int x = 0; x < 16; x++)
                        col[x * 2048 + z * 128 + y] = ym[(y * 16 + z) * 16 + x];
            byte[] prev = columns.putIfAbsent(k, col);
            byte[] res = prev == null ? col : prev;
            applyDecoration(k, res);
            return res;
        }

        /** 列式 XZY → 生成器 Y-major（写 mca 的 Anvil Sections 用）。 */
        static byte[] toYMajor(byte[] col) {
            byte[] ym = new byte[16 * MAX_HEIGHT * 16];
            for (int y = 0; y < MAX_HEIGHT; y++)
                for (int z = 0; z < 16; z++)
                    for (int x = 0; x < 16; x++)
                        ym[(y * 16 + z) * 16 + x] = col[x * 2048 + z * 128 + y];
            return ym;
        }

        /** kb100025：取（或建）与 column 同索引的方块数据表；无存档时全 0。 */
        byte[] metaColumn(int cx, int cz) {
            long k = key(cx, cz);
            byte[] m = metas.get(k);
            if (m != null) return m;
            ensureLoaded(cx, cz);
            m = metas.get(k);
            if (m != null) return m;
            byte[] fresh = new byte[16 * MAX_HEIGHT * 16];
            byte[] prev = metas.putIfAbsent(k, fresh);
            return prev == null ? fresh : prev;
        }

        /** 列式方块数据 → Y-major（写 mca 的 Anvil Sections 用）。 */
        static byte[] toYMajorMeta(byte[] meta) {
            byte[] ym = new byte[16 * MAX_HEIGHT * 16];
            for (int y = 0; y < MAX_HEIGHT; y++)
                for (int z = 0; z < 16; z++)
                    for (int x = 0; x < 16; x++)
                        ym[(y * 16 + z) * 16 + x] = meta[x * 2048 + z * 128 + y];
            return ym;
        }

        /** r12：服务端权威改方块。r40：越界 / 不在物品表的 id 一律拒绝。
         *  kb100025：同时落 damage，供 0x9f / 区块 Data / mca 使用。 */
        boolean setBlock(int wx, int wy, int wz, int id) {
            return setBlock(wx, wy, wz, id, 0);
        }
        boolean setBlock(int wx, int wy, int wz, int id, int data) {
            if (wy < 0 || wy >= MAX_HEIGHT || !b.isKnown(id)) return false;
            // b1.7.3 eu(BlockSapling).canPlaceBlockAt：树苗只能种在草/泥土上。
            // 放在 World.setBlock 这个唯一权威写入口，对 0xaa 放置、/grow、
            // 生长阶段位与失败恢复统一生效；老存档读档直接填 col，不在此路径。
            if (id == 6) {
                if (wy <= 0) return false;
                int below = blockAt(wx, wy - 1, wz);
                if (below != b.grass && below != b.dirt) return false;
            }
            int cx = floorDiv(wx, 16), cz = floorDiv(wz, 16);
            int lx = wx & 15, lz = wz & 15;
            int at = lx * 2048 + lz * 128 + wy;
            column(cx, cz)[at] = (byte) id;
            metaColumn(cx, cz)[at] = (byte) (data & 0x0f);
            dirty.add(key(cx, cz));
            // kb100060：dj.c(IIII) → na.t[id] 分支 → dj.h(IIII) 邻域通知，
            // dj.k(IIII) 对 6 邻调用 na.b(dj,IIII)=onNeighborBlockChange；
            // 自身写入则触发 na.c(dj,III)=onBlockAdded。两者都只给 ei/ig
            // 调度 scheduleBlockUpdate(x,y,z,id,tickRate()=3)。
            // 只查已缓存列，不触发 column() 生成（对齐 dj 的 checkChunksExist）。
            notifyGravityNeighbors(wx, wy, wz, id);
            return true;
        }

        /** r40：读权威方块，拒绝非法物品后用来纠正客户端的乐观预测。 */
        int blockAt(int wx, int wy, int wz) {
            if (wy < 0 || wy >= MAX_HEIGHT) return b.air;
            int cx = floorDiv(wx, 16), cz = floorDiv(wz, 16);
            int lx = wx & 15, lz = wz & 15;
            return column(cx, cz)[lx * 2048 + lz * 128 + wy] & 0xff;
        }
        /** kb100025：权威方块数据（0..15）；空气 / 表外 / 无存档一律 0。 */
        int blockData(int wx, int wy, int wz) {
            if (wy < 0 || wy >= MAX_HEIGHT) return 0;
            int cx = floorDiv(wx, 16), cz = floorDiv(wz, 16);
            int lx = wx & 15, lz = wz & 15;
            return metaColumn(cx, cz)[lx * 2048 + lz * 128 + wy] & 0x0f;
        }

        /** 把脏区块所在 region 全量重建（只写缓存里的块，不丢同 region 其它区块）。 */
        void saveDirty() {
            if (dirty.isEmpty()) return;
            Set<String> regions = new HashSet<String>();
            for (long k : dirty) regions.add(floorDiv(cxOf(k), 32) + "." + floorDiv(czOf(k), 32));
            for (String rg : regions) {
                loadRegion(rg);          // kb100041：先载回同 region 已有区块，避免全量重建丢块
                Mca m = new Mca(new File(d.regionDir, "r." + rg + ".mca"));
                int cnt = 0;
                for (Map.Entry<Long, byte[]> e : columns.entrySet()) {
                    int cx = cxOf(e.getKey()), cz = czOf(e.getKey());
                    if (!(floorDiv(cx, 32) + "." + floorDiv(cz, 32)).equals(rg)) continue;
                    byte[] ym = toYMajor(e.getValue());
                    try {
                        m.put(cx, cz, Nbt.zlib(buildChunkNbt(cx, cz, ym,
                                toYMajorMeta(metaColumn(cx, cz)), gen.heightMap(ym))));
                        cnt++;
                    } catch (Exception ex) { log("[世界] ✗ 回写区块 " + cx + "," + cz + "：" + ex); }
                }
                try { m.save(); status("[世界] 玩家修改落盘 region/r." + rg + ".mca（" + cnt + " 区块）"); }
                catch (Exception ex) { log("[世界] ✗ 写 mca：" + ex); }
            }
            dirty.clear();
        }

        // ---- b1.7.3 出生点求解链路 ----

        /** dj.a(II)I / World.getFirstUncoveredBlock：从 y=63 起往上找第一个
         *  「上方为空气」的方块，返回其 id。表外方块在权威表里已替成 air。 */
        int getFirstUncoveredBlock(int x, int z) {
            int y = 63;
            while (y + 1 < MAX_HEIGHT && blockAt(x, y + 1, z) != b.air) y++;
            return blockAt(x, y, z);
        }

        /** kb100056：与 getFirstUncoveredBlock 同一套 y=63 起扫描，
         *  但返回「顶层方块上方」的可站立 y，而不是方块 id。
         *  b1.7.3 的 dj.c() 把 SpawnY 写死 64；本服按真地形给落点高度。 */
        int groundAbove(int x, int z) {
            int y = 63;
            while (y + 1 < MAX_HEIGHT && blockAt(x, y + 1, z) != b.air) y++;
            return y + 1;
        }

        // =================================================================
        // kb100057：b1.7.3 树木生长机制（混淆类 eu = BlockSapling）
        //  权威字节码：_b173_jar/eu.class 与 dj.class 的 protected void i()
        //   dj.i() 每 tick 对每个 active chunk 做 80 次抽样：
        //     g = g * 3 + 1013904223;  v = g >> 2;
        //     x = v & 15;  z = (v >> 8) & 15;  y = (v >> 16) & 127;
        //     id = chunk.b[(x<<11)|(z<<7)|y];
        //     if (na.n[id]) na.a(dj, x+cx*16, y, z+cz*16, dj.r)
        //   eu.a(dj,III,Random) = updateTick：
        //     dj.l(x,y+1,z) >= 9 && rand.nextInt(30)==0 才算一次生长脉动；
        //     meta = dj.c(x,y,z); (meta & 8)==0 → dj.c(x,y,z,meta|8)（两段式）；
        //     否则调用 eu.b(...)=growTree。
        //   eu.b(dj,III,Random) = growTree：
        //     meta = dj.c(x,y,z) & 3; dj.b(x,y,z,0) 先移除树苗；
        //     meta==1 → on(云杉)，meta==2 → h(白桦)，否则 pn(橡树)，
        //     且橡树分支 nextInt(10)==0 时改用 fn(BigTree)；
        //     jm.a(dj,Random,x,y,z) 失败 → dj.a(x,y,z,bn,meta) 恢复树苗。
        //  kb100064：damage 只允许 0，fn(BigTree 大橡树) 已接入橡树分支；
        //  on(云杉)/h(白桦) 需 damage 1/2，属其它木头，仍不移植。LCG 游标、
        //  80 次抽样、光照门限 9、nextInt(30)、两段式、失败恢复逐条按字节码，
        //  不加速、不打折。
        // kb100060：b1.7.3 沙子/沙砾重力（混淆类 ei = BlockSand(12)、
        //  ig = BlockGravel(13) extends ei，权威底本 _b173_jar/ei.class、
        //  _b173_dj.txt 的 dj.c(IIIII) 与 dj.a(ki)）：
        //   na.n[12]=na.n[13]=**false**：na 静态初始化里 new ei / new ig 的
        //   链式调用只有 c(硬度)、a(脚步声)、a(方块名)，没有 a(true)
        //   (=setTickRandomly)。沙子/沙砾不进 dj.i() 的 80 次 LCG 随机刻。
        //   ei.c() = tickRate() 返回 3；na.c() 默认 10。
        //   ei.c(dj,III) = onBlockAdded、ei.b(dj,IIII) = onNeighborBlockChange
        //   都只做一件事：dj.c(x,y,z,this.blockID,tickRate())
        //   = scheduleBlockUpdate，把 (x,y,z,id,now+3) 放进 dj.E:TreeSet<ki>
        //   与 dj.F:Set<ki>（去重），到期由 dj.a(ki) 校验 id==ki.d 后调用
        //   na.a(dj,IIILRandom) = ei.a = updateTick → ei.g = tryToFall。
        //   ei.c_(dj,III) = canFallBelow：id==0 / na.as(火) / 材质 hj.g(水)
        //     或 hj.h(岩浆) 可穿过，即本服 0/51 与 Blocks.isFluid 的 8/9/10/11。
        //   ei.g 原版有两条路：checkChunksExist(32) 且 !fallInstantly 时创建
        //     gl(EntityFallingSand) 逐格下落；否则走瞬移分支一次到底。
        //   本服无通用实体层，取实体分支的「逐格」观感：每次到期只下一格，
        //     写完自然再触发 onBlockAdded → 3 tick 后继续，每步广播两条 0x9f。
        // =================================================================
        /** dj.g：updateLCG，b1.7.3 World 字段初始化 (new Random()).nextInt()。 */
        private int updateLCG = new java.util.Random().nextInt();
        /** dj.r：方块随机刻共用 Random（eu.a 的 nextInt(30)、pn 的树高/树冠）。 */
        final java.util.Random blockRand = new java.util.Random();
        /** 生长改动的方块，GameTick 每 tick 取走广播 0x9f。 */
        final java.util.Queue<int[]> growthQueue =
                new java.util.concurrent.ConcurrentLinkedQueue<int[]>();

        /** dj.E:TreeSet<ki> —— scheduled block updates。ki 字段 a=x b=y c=z
         *  d=blockID e=time，compareTo 按 time 优先、再 x/z/y/id（同 ki）。 */
        static final class ScheduledTick implements Comparable<ScheduledTick> {
            final int x, y, z, id; long time;
            ScheduledTick(int x, int y, int z, int id, long time) {
                this.x = x; this.y = y; this.z = z; this.id = id; this.time = time;
            }
            public int compareTo(ScheduledTick o) {
                if (time != o.time) return time < o.time ? -1 : 1;
                if (x != o.x) return x < o.x ? -1 : 1;
                if (z != o.z) return z < o.z ? -1 : 1;
                if (y != o.y) return y < o.y ? -1 : 1;
                return id < o.id ? -1 : (id == o.id ? 0 : 1);
            }
            String dedup() { return x + "," + y + "," + z + "," + id; }
        }
        /** dj.E:TreeSet<ki> / dj.F:Set<ki>：按坐标+id 去重，TreeSet 按 time 出队。 */
        final java.util.TreeSet<ScheduledTick> scheduled =
                new java.util.TreeSet<ScheduledTick>();
        final java.util.Set<String> scheduledSet =
                java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
        /** ct.f() 世界 tick 时间，由 dj.i()(tickSaplings) 每 tick 推进。 */
        long worldTick;

        /** dj.c(IIIII) = scheduleBlockUpdate(x,y,z,blockID,tickDelay)。
         *  delay<=0 不入队；dj.F 已含同 (x,y,z,id) 时直接丢弃（去重）。 */
        void scheduleBlockUpdate(int x, int y, int z, int id, int delay) {
            if (delay <= 0) return;
            String k = x + "," + y + "," + z + "," + id;
            if (!scheduledSet.add(k)) return;
            scheduled.add(new ScheduledTick(x, y, z, id, worldTick + delay));
        }

        /** ei.c()/na.c() = tickRate()：沙子/沙砾 3；BlockFlowing 水 5、
         *  主世界岩浆 30（地狱 10，本服无地狱）；其它方块默认 10。 */
        int tickRate(int id) {
            if (id == 12 || id == 13) return 3;
            if (isWaterFamily(id)) return 5;
            if (isLavaFamily(id)) return 30;
            return 10;
        }

        /** dj.c(IIII) 的邻域通知 + 自身 onBlockAdded，只对 ei/ig 生效。
         *  不调用 column()，避免通知链反向触发区块生成。 */
        void notifyGravityNeighbors(int wx, int wy, int wz, int writtenId) {
            if (needsScheduledTick(writtenId))
                scheduleBlockUpdate(wx, wy, wz, writtenId, tickRate(writtenId));
            int[][] dirs = {{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
            for (int[] d : dirs) {
                int nx = wx + d[0], ny = wy + d[1], nz = wz + d[2];
                if (ny < 0 || ny >= MAX_HEIGHT) continue;
                byte[] col = columns.get(key(floorDiv(nx, 16), floorDiv(nz, 16)));
                if (col == null) continue;               // checkChunksExist 口径
                int nid = col[(nx & 15) * 2048 + (nz & 15) * 128 + ny] & 255;
                // kb100063：静止流体受邻域扰动，按 BlockStationary.b 语义调度，
                // 到期由 fluidUpdateTick 先转流动 id 再跑流动（不在通知里递归写）。
                if (needsScheduledTick(nid))
                    scheduleBlockUpdate(nx, ny, nz, nid, tickRate(nid));
            }
        }

        /** dj.a(boolean) 的到期处理：最多 1000 条/ tick，到期且 id 仍匹配才
         *  调 na.a(dj,IIILRandom)=updateTick；本服调度表收 ei/ig 与流体。 */
        void processScheduledTicks() {
            int n = Math.min(1000, scheduled.size());
            for (int i = 0; i < n; i++) {
                if (scheduled.isEmpty()) break;
                ScheduledTick e = scheduled.first();
                if (e.time > worldTick) break;            // ct.f() 世界时间未到
                scheduled.remove(e);
                scheduledSet.remove(e.dedup());
                int cur = blockAt(e.x, e.y, e.z);
                if (cur <= 0 || cur != e.id) continue;   // ki.d 校验
                if (e.id == 12 || e.id == 13)
                    tryFallStep(e.x, e.y, e.z, growthQueue);
                else if (Blocks.isFluid(e.id))
                    fluidUpdateTick(e.x, e.y, e.z, growthQueue);
            }
        }

        /** na.n[blockId] = tickRandomly：本服表内只有树苗(6) 实现了 eu.a。
         *  kb100060 取证修正：ei(12)/ig(13) 的构造链没有 a(true)，
         *  na.n[12]=na.n[13]=false，它们走 dj.c(IIIII) 的 scheduled tick，
         *  不参与 dj.i() 的 80 次 LCG 抽样。原版草/树叶/火/麦/冰等也为
         *  true，本服未移植它们的 updateTick。 */
        boolean requiresRandomTick(int id) { return id == 6; }

        /** dj.l(III)I = getBlockLightValue → hi.c(IIII)I：
         *  max(sky - skylightSubtracted, blockLight)。本服 skylightSubtracted
         *  恒 0（服务端不跑昼夜）、BlockLight 全 0，取 LightEngine 权威
         *  {sky,light} 在该列 XZY 索引上的值（含 6 邻 BFS 与最低环境光）。 */
        int blockLightValue(int wx, int wy, int wz) {
            if (wy < 0 || wy >= MAX_HEIGHT) return 0;
            byte[] col = columns.get(key(floorDiv(wx, 16), floorDiv(wz, 16)));
            if (col == null) return 0;
            byte[][] lf = LightEngine.compute(col, b);
            int at = (wx & 15) * 2048 + (wz & 15) * 128 + wy;
            return Math.max(lf[0][at] & 15, lf[1][at] & 15);
        }

        /** 改方块 + 登记广播（原版 dj.b/a(IIII) 在本服要显式下发 0x9f）。 */
        private void setBlockAndBroadcast(int wx, int wy, int wz, int id, int meta,
                                          java.util.Queue<int[]> out) {
            if (setBlock(wx, wy, wz, id, meta))
                out.add(new int[]{ wx, wy, wz, id, meta & 0x0f });
        }

        // kb100063：流体族 / 调度口径，与 Blocks.isFluid(8/9/10/11) 同表。
        static boolean isWaterFamily(int id) { return id == 8 || id == 9; }
        static boolean isLavaFamily(int id)  { return id == 10 || id == 11; }
        static int fluidMovingId(int id) { return isWaterFamily(id) ? 8 : (isLavaFamily(id) ? 10 : 0); }
        static int fluidStillId(int id)  { return isWaterFamily(id) ? 9 : (isLavaFamily(id) ? 11 : 0); }
        static boolean sameFluidFamily(int a, int b) {
            return Blocks.isFluid(a) && Blocks.isFluid(b)
                    && (isWaterFamily(a) == isWaterFamily(b));
        }
        /** hj.g(水)/hj.h(岩浆) 材质可被流体置换：本服即空气、火(51, 表外)与流体。 */
        static boolean canFluidEnter(int id) {
            return id == 0 || id == 51 || Blocks.isFluid(id);
        }
        /** 是否走 dj.c(IIIII) scheduled tick（ei/ig + 流体）。 */
        static boolean needsScheduledTick(int id) {
            return id == 12 || id == 13 || Blocks.isFluid(id);
        }

        /** ei.c_(dj,III) = canFallBelow：空气、火、水/岩浆材质可穿过。
         *  本服物品表无火(51)，水/岩浆即 Blocks.isFluid 的 8/9/10/11。 */
        boolean canFallBelow(int wx, int wy, int wz) {
            if (wy < 0 || wy >= MAX_HEIGHT) return false;
            int id = blockAt(wx, wy, wz);
            if (id == 0 || id == 51) return true;           // 51 = na.as(火)，表外保留口径
            return b.isKnown(id) && (b.materialOf(id).equals("water")
                    || b.materialOf(id).equals("lava"));
        }

        /** ei.g(dj,III) = tryToFall。原版在 checkChunksExist(32) 且
         *  !fallInstantly 时创建 gl(EntityFallingSand) 逐格下落；本服无通用
         *  实体层，取实体分支的逐格观感：一次到期只下一格，写完由
         *  onBlockAdded 再调度 3 tick，于是客户端看到方块一格格落下去，
         *  而不是瞬移到坑底。y=0 不写回（对齐 ei.g 瞬移分支的 y>0 判据）。
         *  返回 true 表示这一 tick 真的下落了一格。 */
        boolean tryFallStep(int wx, int wy, int wz, java.util.Queue<int[]> out) {
            int id = blockAt(wx, wy, wz);
            if (id != 12 && id != 13) return false;
            if (wy <= 0 || !canFallBelow(wx, wy - 1, wz)) return false;
            int data = blockData(wx, wy, wz);
            setBlockAndBroadcast(wx, wy, wz, 0, 0, out);     // dj.e(IIII) 移除源格
            int ny = wy - 1;
            if (ny > 0) setBlockAndBroadcast(wx, ny, wz, id, data, out);
            return true;
        }

        /** kb100063：BlockFlowing.a / BlockStationary.b 的等价流动实现。
         *  meta: bit0-2 = 液位 0..7（0=源），bit3 = falling（向下流）。
         *  水每格 +1（最远 7 格），主世界岩浆每格 +2（最远 3 格），
         *  对齐原版 BlockFlowing 的 b0=1 / b0=2 衰减步长。
         *  逐格写入都走 setBlockAndBroadcast → 0x9f + 邻域通知 → 链式调度，
         *  每格由 dj.F 去重只调度一次，扩散自然收敛，不会每 tick 永动。 */
        boolean fluidUpdateTick(int wx, int wy, int wz, java.util.Queue<int[]> out) {
            int id = blockAt(wx, wy, wz);
            if (!Blocks.isFluid(id)) return false;
            boolean lava = isLavaFamily(id);
            int moving = fluidMovingId(id), still = fluidStillId(id);
            int meta = blockData(wx, wy, wz);
            int level = meta & 7;
            int step = lava ? 2 : 1;
            // 静止流体受邻域扰动：转流动并重新调度（setBlock 的 notify 会调度）
            if (id == still) {
                setBlockAndBroadcast(wx, wy, wz, moving, meta, out);
                return true;
            }
            int[][] horiz = {{-1,0},{1,0},{0,-1},{0,1}};
            // 上方同族流体且液位更低 / 为 falling → 本格由上方供流
            boolean fedFromAbove = false;
            if (wy + 1 < MAX_HEIGHT) {
                int up = blockAt(wx, wy + 1, wz);
                if (sameFluidFamily(up, id)) {
                    int um = blockData(wx, wy + 1, wz);
                    fedFromAbove = (um & 7) < level || (um & 8) != 0;
                }
            }
            // 无上游的非源格：按四邻同族最小液位 +step 重算，超出 7 回缩成空气
            int target = level;
            if (!fedFromAbove && level > 0) {
                int best = 8;
                for (int[] d : horiz) {
                    int n = blockAt(wx + d[0], wy, wz + d[1]);
                    if (sameFluidFamily(n, id))
                        best = Math.min(best, blockData(wx + d[0], wy, wz + d[1]) & 7);
                }
                target = best + step;
                if (target > 7) {
                    setBlockAndBroadcast(wx, wy, wz, 0, 0, out);   // dj.e 移除
                    return true;
                }
                if (target != level) {
                    setBlockAndBroadcast(wx, wy, wz, moving, target, out);
                    return true;                       // 下一轮调度再继续扩散
                }
            }
            // 无限水：非源格、四邻同族源 ≥2、下方实心 → 变源格
            if (!lava && level > 0 && wy > 0 && b.isSolid(blockAt(wx, wy - 1, wz))) {
                int sources = 0;
                for (int[] d : horiz) {
                    int n = blockAt(wx + d[0], wy, wz + d[1]);
                    if (sameFluidFamily(n, id) && (blockData(wx + d[0], wy, wz + d[1]) & 7) == 0)
                        sources++;
                }
                if (sources >= 2) {
                    setBlockAndBroadcast(wx, wy, wz, moving, 0, out);
                    return true;
                }
            }
            // 向下优先：下方可进入 → 写同族流动态（源格传 falling 标记）
            if (wy > 0) {
                int below = blockAt(wx, wy - 1, wz);
                if (canFluidEnter(below)) {
                    if (Blocks.isFluid(below) && !sameFluidFamily(below, id)) {
                        // 岩浆碰到水 / 水碰到岩浆：黑曜石(49) 表外，统一圆石(4)
                        setBlockAndBroadcast(wx, wy - 1, wz, b.cobble, 0, out);
                    } else {
                        int nm = (level == 0 ? 0 : target) | 8;
                        int bm = Blocks.isFluid(below) ? (blockData(wx, wy - 1, wz) & 7) : -1;
                        if (bm != (nm & 7) || below != moving)
                            setBlockAndBroadcast(wx, wy - 1, wz, moving, nm, out);
                    }
                    return true;
                }
            }
            // 水平扩散：液位 +step 未超 7 才流；异族流体相遇成圆石
            if (target + step <= 7) {
                for (int[] d : horiz) {
                    int nx = wx + d[0], nz = wz + d[1];
                    int n = blockAt(nx, wy, nz);
                    if (n == 0 || n == 51) {
                        setBlockAndBroadcast(nx, wy, nz, moving, target + step, out);
                    } else if (Blocks.isFluid(n) && !sameFluidFamily(n, id)) {
                        setBlockAndBroadcast(nx, wy, nz, b.cobble, 0, out);
                    }
                }
            }
            return false;
        }

        /** na.a(dj,IIILjava/util/Random;)V 的 updateTick 分派。
         *  kb100060：ei/ig 已改走 dj.c(IIIII) 的 scheduled tick，不在此分派。 */
        void randomTick(int id, int wx, int wy, int wz, java.util.Random r,
                        java.util.Queue<int[]> out) {
            if (id == 6) saplingUpdateTick(wx, wy, wz, r, out);
        }

        /** eu.a：两段式生长脉动。返回 true 表示这一 tick 真的调用了 growTree。 */
        boolean saplingUpdateTick(int wx, int wy, int wz, java.util.Random r,
                                  java.util.Queue<int[]> out) {
            if (blockAt(wx, wy, wz) != 6) return false;
            if (blockLightValue(wx, wy + 1, wz) < 9 || r.nextInt(30) != 0) return false;
            int meta = blockData(wx, wy, wz);
            if ((meta & 8) == 0) {
                setBlockAndBroadcast(wx, wy, wz, 6, meta | 8, out);   // 阶段位
                return false;
            }
            growTree(wx, wy, wz, r, out);
            return true;
        }

        /** eu.b = growTree：把 pn.a 的 raw 读写换成 World 全局读写（跨区块生长）。 */
        boolean growTree(int wx, int wy, int wz, java.util.Random r,
                         java.util.Queue<int[]> out) {
            int meta = blockData(wx, wy, wz) & 3;       // eu.b 0-11：dj.c & 3
            setBlockAndBroadcast(wx, wy, wz, 0, 0, out);  // dj.b(IIII) 移除树苗
            // eu.b 61-89：橡树分支 nextInt(10)==0 改用 fn(BigTree)。
            // kb100064：fn 已移植，仍只生成橡木(17)/橡叶(18)；on(云杉)/h(白桦)
            // 需要 sapling damage 1/2，本服 damage 只允许 0，故不引入。
            boolean big = meta == 0 && r.nextInt(10) == 0;
            boolean ok = big ? genBigOakTree(wx, wy, wz, r, out)
                             : genSaplingTree(wx, wy, wz, r, out);
            if (!ok) setBlockAndBroadcast(wx, wy, wz, 6, meta, out);  // dj.a(IIIII) 恢复
            return ok;
        }

        /** kb100064：fn.a(dj,Random,III) 的全局版 —— 大橡树。
         *  与 populate 的 genBigOak 共用同一份 BigOak 算法，读写换成
         *  World 全局 blockAt / setBlockAndBroadcast（跨区块树冠不被裁，
         *  每格广播 0x9f）。同样只有 log(17)/leaves(18)。 */
        boolean genBigOakTree(int wx, int wy, int wz, java.util.Random r,
                              java.util.Queue<int[]> out) {
            final java.util.Queue<int[]> q = out;
            return new BigOak().generate(new TreeGrid() {
                public int get(int x, int y, int z) {
                    if (y < 0 || y >= MAX_HEIGHT) return 0;
                    return blockAt(x, y, z);
                }
                public void set(int x, int y, int z, int id) {
                    setBlockAndBroadcast(x, y, z, id, 0, q);
                }
            }, r, wx, wy, wz);
        }

        /** pn.a(dj,Random,int,int,int) 的全局版：树高 nextInt(3)+4、空间检查、
         *  树冠半径 1-(ly-(wy+h))/2、na.o[] 树叶判定、脚下草/泥改泥土、
         *  树干逐格写，全部与 kb100050 的 genTree 同一口径。 */
        boolean genSaplingTree(int wx, int wy, int wz, java.util.Random r,
                               java.util.Queue<int[]> out) {
            int h = r.nextInt(3) + 4;              // pn 字节码 0-7
            if (wy < 1 || wy + h + 1 > 128) return false;
            boolean ok = true;
            for (int y = wy; y <= wy + 1 + h; y++) {
                int rad = (y == wy) ? 0 : (y >= wy + 1 + h - 2 ? 2 : 1);
                for (int dx = -rad; dx <= rad; dx++) for (int dz = -rad; dz <= rad; dz++) {
                    int id = blockAt(wx + dx, y, wz + dz);
                    if (id != 0 && id != 18) ok = false;
                }
            }
            if (!ok) return false;
            int below = blockAt(wx, wy - 1, wz);
            if ((below == 2 || below == 3) && wy < 128 - h - 1) {
                setBlockAndBroadcast(wx, wy - 1, wz, 3, 0, out);   // 脚下草改泥土
                for (int ly = wy - 3 + h; ly <= wy + h; ly++) {
                    int k2 = ly - (wy + h);
                    int rad = 1 - k2 / 2;
                    for (int dx = -rad; dx <= rad; dx++) for (int dz = -rad; dz <= rad; dz++) {
                        int ax = Math.abs(dx), az = Math.abs(dz);
                        if (ax == rad && az == rad && (r.nextInt(2) == 0 || k2 == 0)) continue;
                        int at = blockAt(wx + dx, ly, wz + dz);
                        if (!(b.isKnown(at) && b.isOpaque(at)))   // na.o[] → ItemDef.opaque
                            setBlockAndBroadcast(wx + dx, ly, wz + dz, 18, 0, out);
                    }
                }
                for (int j = 0; j < h; j++) {
                    int id = blockAt(wx, wy + j, wz);
                    if (id == 0 || id == 18)
                        setBlockAndBroadcast(wx, wy + j, wz, 17, 0, out);
                }
                return true;
            }
            return false;
        }

        /** dj.i() 的随机刻主体：每 tick 对每个已加载区块做 80 次 LCG 抽样，
         *  命中 na.n[id] 后按 na.a(dj,IIILRandom) 分派到各方块 updateTick。 */
        void tickSaplings() {
            worldTick++;
            processScheduledTicks();      // dj.a(boolean)：到期 scheduled tick
            java.util.Queue<int[]> out = growthQueue;
            for (Long k : columns.keySet()) {
                byte[] col = columns.get(k);
                if (col == null) continue;
                int bx = cxOf(k) * 16, bz = czOf(k) * 16;
                for (int i = 0; i < 80; i++) {
                    updateLCG = updateLCG * 3 + 1013904223;
                    int v = updateLCG >> 2;
                    int x = v & 15, z = (v >> 8) & 15, y = (v >> 16) & 127;
                    int id = col[x * 2048 + z * 128 + y] & 255;
                    if (requiresRandomTick(id))
                        randomTick(id, bx + x, y, bz + z, blockRand, out);
                }
            }
        }

        /** os.a(II)Z / WorldProvider.canCoordinateBeSpawn：顶层必须等于
         *  na.F.bn（草方块 id，本服从 blocks.properties 读，默认 2）。 */
        boolean canCoordinateBeSpawn(int x, int z) {
            return getFirstUncoveredBlock(x, z) == b.grass;
        }

        /** dj.c() / World.createSpawnPosition 的随机游走口径，按 kb100056 修正：
         *  官方从 x=z=0 起、SpawnY 恒 64，(0,0) 恰是草顶就直接停在 (0,64,0)；
         *  实机不要这个原点默认值 —— 先用同一组 ±64 抖动离开原点，再判草顶，
         *  SpawnY 取真实草顶上方。随机源仍是 dj.r（无种子 new Random()），
         *  命中后写 level.dat 即固定；100000 次安全阀沿用。 */
        void createSpawnPosition() {
            int x = 0, z = 0, tries = 0;
            do {
                x += spawnRand.nextInt(64) - spawnRand.nextInt(64);
                z += spawnRand.nextInt(64) - spawnRand.nextInt(64);
            } while (x == 0 && z == 0);          // 必须离开世界原点
            while (!canCoordinateBeSpawn(x, z) && tries++ < 100000) {
                x += spawnRand.nextInt(64) - spawnRand.nextInt(64);
                z += spawnRand.nextInt(64) - spawnRand.nextInt(64);
            }
            int y = groundAbove(x, z);           // 真实地面，不再写死 64
            spawnX = x; spawnY = y; spawnZ = z;
            status("[世界] b1.7.3 出生点求解(非原点/真实地面) → (" + x + "," + y + ","
                    + z + ")，尝试 " + tries + " 次");
        }

        /** ct(iq)：从 level.dat 读 SpawnX/SpawnY/SpawnZ；缺任一键按新世界求解。 */
        boolean readSpawnFromLevelDat() {
            try {
                Integer sx = Nbt.findInt(readAll(d.levelDat), "SpawnX");
                Integer sy = Nbt.findInt(readAll(d.levelDat), "SpawnY");
                Integer sz = Nbt.findInt(readAll(d.levelDat), "SpawnZ");
                if (sx == null || sy == null || sz == null) return false;
                // kb100056：(0,64,0) 是旧版未求解的默认出生点，不能直接沿用，
                // 否则实机装了新补丁仍落在世界原点；按缺键处理触发重新求解。
                if (sx == 0 && sy == 64 && sz == 0) {
                    status("[世界] level.dat 仍为默认出生点 (0,64,0)，按真地形重新求解");
                    return false;
                }
                spawnX = sx; spawnY = sy; spawnZ = sz;
                status("[世界] 从 level.dat 恢复出生点 (" + spawnX + "," + spawnY
                        + "," + spawnZ + ")");
                return true;
            } catch (java.io.IOException e) { return false; }
        }

        World(Layout d, Cfg cfg, Blocks b, GenParams gp) {
            this.d = d; this.cfg = cfg; this.b = b; this.gp = gp;
            this.gen = new B173Generator(cfg.seed, gp, b);
            this.gen.owner = this;      // kb100050：populate 越界装饰回写到本 World
        }

        void loadOrCreate() {
            // r20：用户钦定的开服世界加载文案（纯文案、无时间戳、一次性）。
            long tLoad = System.currentTimeMillis();
            worldLine("正在加载世界 \"" + cfg.worldName + "\"");
            boolean spawnLoaded = false;
            if (d.levelDat.isFile()) {
                try {
                    spawnLoaded = readSpawnFromLevelDat();
                    List<String> keys = Nbt.topKeys(readAll(d.levelDat), true);
                    status("[世界] 载入 " + d.levelDat.getName() + "（顶层键 " + keys + "）");
                    Long t = Nbt.findLong(readAll(d.levelDat), "Time");
                    if (t != null && cfg.timeFromLevel) {
                        cfg.worldTime = (int) (((t % 24000) + 24000) % 24000);
                        status("[世界] 从 level.dat 恢复世界时间 = " + cfg.worldTime);
                    }
                } catch (Exception e) {
                    log("[世界] ⚠ level.dat 损坏，重建：" + e);
                    writeLevelDat();
                }
            } else {
                spawnLoaded = false;
            }
            if (!spawnLoaded) {
                createSpawnPosition();     // b1.7.3 dj.c()：仅新世界 / 缺键时求解
                writeLevelDat();           // 立即把 SpawnX/Y/Z 落盘，之后固定
            }
            // 出生点周围按「区块渲染模拟范围」预生成并写 mca（中心 = spawn 所在区块）
            int r = cfg.renderRange;
            int scx = floorDiv(spawnX, 16), scz = floorDiv(spawnZ, 16);
            int total = (2 * r + 1) * (2 * r + 1);
            int done = 0, lastPct = 0;
            Map<String, Mca> regions = new TreeMap<String, Mca>();
            long t0 = System.currentTimeMillis();
            for (int cz = scz - r; cz <= scz + r; cz++) {
                for (int cx = scx - r; cx <= scx + r; cx++) {
                    int rx = floorDiv(cx, 32), rz = floorDiv(cz, 32);
                    String key = rx + "." + rz;
                    Mca m = regions.get(key);
                    if (m == null) {
                        m = new Mca(new File(d.regionDir, "r." + key + ".mca"));
                        regions.put(key, m);
                    }
                    try {
                        byte[] col = column(cx, cz);           // r12：统一走权威表
                        byte[] blk = toYMajor(col);
                        Map<String, Object> chunk = buildChunkNbt(cx, cz, blk,
                                toYMajorMeta(metaColumn(cx, cz)), gen.heightMap(blk));
                        m.put(cx, cz, Nbt.zlib(chunk));
                        generatedChunks++;
                        // r20：进度按 25% 分档输出。不每 1% 打一行（会重新变成刷屏），
                        // 也不依赖 \r 同行刷新（MT / 管道 / 重定向日志会显示成控制字符）。
                        done++;
                        int step = ((done * 100 / total) / 25) * 25;
                        if (step > lastPct) {
                            lastPct = step;
                            worldLine("正在加载出生点地形 \"" + step + "%\"");
                        }
                    } catch (Exception e) {
                        log("[世界] ✗ 区块 " + cx + "," + cz + "：" + e);
                    }
                }
            }
            for (Map.Entry<String, Mca> e : regions.entrySet()) {
                try {
                    e.getValue().save();
                    status("[世界] 写出 region/r." + e.getKey() + ".mca");
                } catch (Exception ex) { log("[世界] ✗ 写 mca：" + ex); }
            }
            status("[世界] 预生成 " + generatedChunks + " 个区块（范围 ±" + r
                    + "），耗时 " + (System.currentTimeMillis() - t0) + "ms");
            // r20：mca 全部落盘之后才算「准备完成」，耗时含 level.dat 载入 + 生成 + 写盘。
            if (lastPct < 100) worldLine("正在加载出生点地形 \"100%\"");
            worldLine(String.format(Locale.ROOT, "出生点地形准备完成(耗时%.2f秒)",
                    (System.currentTimeMillis() - tLoad) / 1000.0));
        }

        private Map<String, Object> buildChunkNbt(int cx, int cz, byte[] blk, byte[] mt, int[] hm) {
            List<Object> sections = new ArrayList<Object>();
            byte[][] LF = LightEngine.compute(LightEngine.fromYMajor(blk), b);
            for (int sy = 0; sy < MAX_HEIGHT / 16; sy++) {
                byte[] blocks = new byte[4096];
                for (int y = 0; y < 16; y++) {
                    System.arraycopy(blk, (sy * 16 + y) * 256, blocks, y * 256, 256);
                }
                // kb100025：Anvil Data 是 nibble 打包，低 4 位给偶 Y、高 4 位给奇 Y，
                // section 内索引 (y>>1)*256 + z*16 + x。
                byte[] anvilData = new byte[2048];
                for (int y = 0; y < 16; y++)
                    for (int z = 0; z < 16; z++)
                        for (int x = 0; x < 16; x++) {
                            int v = mt[(sy * 16 + y) * 256 + z * 16 + x] & 0x0f;
                            int i = (y >> 1) * 256 + z * 16 + x;
                            if ((y & 1) == 0) anvilData[i] |= (byte) v;
                            else anvilData[i] |= (byte) (v << 4);
                        }
                Map<String, Object> s = Nbt.map(
                        "Y", (byte) sy,
                        "Blocks", blocks,
                        "Data", anvilData,
                        "SkyLight", LightEngine.section(LF[0], sy),   // kb100046
                        "BlockLight", LightEngine.section(LF[1], sy));
                sections.add(s);
            }
            Map<String, Object> level = Nbt.map(
                    "xPos", cx, "zPos", cz,
                    "LastUpdate", System.currentTimeMillis(),
                    "TerrainPopulated", (byte) 1,
                    "Sections", sections,
                    "HeightMap", hm,
                    "Biomes", new byte[256]);
            return Nbt.map("Level", level);
        }

        private void writeLevelDat() {
            Map<String, Object> data = Nbt.map(
                    "LevelName", cfg.serverName,
                    "version", 19133,
                    "SpawnX", spawnX, "SpawnY", spawnY, "SpawnZ", spawnZ,
                    "RandomSeed", cfg.seed,
                    "Time", (long) cfg.worldTime,
                    "SizeOnDisk", 0L,
                    "ServerBrand", NAME,
                    "Version", Nbt.map("Name", VERSION, "Id", 1));
            try {
                writeAll(d.levelDat, Nbt.gzip(Nbt.map("Data", data)));
                quiet("[世界] 写入 level.dat（gzip NBT，seed=" + cfg.seed
                        + "，spawn=" + spawnX + "," + spawnY + "," + spawnZ
                        + "，时间=" + cfg.worldTime + "）");
            } catch (Exception e) { log("[世界] ✗ 写 level.dat：" + e); }
        }

        /** kb100055：从 Players/<id>.dat 读回完整 gzip NBT（b1.7.3 玩家档口径）。
         *  之前 players 只在内存里，关服重开后一律当新玩家落回出生点，坐标/物品
         *  全丢。Nbt.readCompound 支持 DOUBLE/FLOAT 列表与 LIST<COMPOUND>。 */
        Map<String, Object> readPlayerFile(String id) {
            try {
                File f = new File(d.playersDir, id + ".dat");
                if (!f.isFile()) return null;
                DataInputStream din = new DataInputStream(
                        new GZIPInputStream(new ByteArrayInputStream(readAll(f))));
                return Nbt.readCompound(din);
            } catch (Exception e) { return null; }
        }

        Map<String, Object> playerJoin(String id, String addr) {
            Map<String, Object> p = players.get(id);
            if (p == null) {
                Map<String, Object> disk = readPlayerFile(id);
                if (disk != null) { p = disk; players.put(id, p); }
            }
            if (p == null) p = Nbt.map();
            synchronized (p) {
                p.put("name", id);
                // kb100055：b1.7.3 新玩家落点 = 世界出生点方块中心 (x+0.5, 64, z+0.5)，
                // 由重力落地；世界出生点仍唯一来自 level.dat 的 SpawnX/Y/Z。
                if (!p.containsKey("x")) p.put("x", (double) spawnX + 0.5);
                if (!p.containsKey("y")) p.put("y", (double) spawnY);
                if (!p.containsKey("z")) p.put("z", (double) spawnZ + 0.5);
                if (!p.containsKey("health")) p.put("health", 20.0);
                if (!p.containsKey("gamemode")) p.put("gamemode", cfg.gamemode);
                if (!p.containsKey("level")) p.put("level", 0);
                if (!p.containsKey("firstJoin"))
                    p.put("firstJoin", System.currentTimeMillis());
                p.put("lastJoin", System.currentTimeMillis());
                p.put("lastAddress", addr);
                // kb100037：玩家数据新增 IP（纯 IP，不带端口）；每次进服刷新，
                // /ban-ip <玩家ID> 可在玩家离线时从 .dat 反查 IP。
                p.put("ip", addr);
                p.put("joins", inc(p.get("joins")));
            }
            players.put(id, p);
            savePlayer(id, p);
            return p;
        }
        /** r12：退服 / 传送 / 自动保存时把权威位置写回 Players/<id>.dat。 */
        void savePosition(String id, double x, double y, double z, int health) {
            Map<String, Object> p = players.get(id);
            if (p == null) return;
            synchronized (p) {
                p.put("x", x); p.put("y", y); p.put("z", z);
                p.put("health", (double) health);
                p.put("lastSeen", System.currentTimeMillis());
            }
            savePlayer(id, p);
        }
        /** kb100055：把权威会话状态写成 b1.7.3 玩家 .dat 键集。
         *  Pos=LIST<DOUBLE>、Motion=LIST<DOUBLE>、Rotation=LIST<FLOAT>、
         *  Health=SHORT、Inventory=LIST<COMPOUND>（id/Count/Damage/Slot）、
         *  SpawnX/Y/Z=INT（个人重生点，本版无床，等同世界出生点）；
         *  Hotbar / SelectedSlot 是 PE 0.14 快捷栏的附加键。x/y/z/health
         *  等旧键照写，兼容既有门禁与服主工具。 */
        void writePlayerState(String id, double x, double y, double z, int health,
                              int[] invIds, int[] invDamage, int[] invCount,
                              int[] hotbarIds, int[] hotbarDamage, int[] hotbarCount,
                              int selectedSlot) {
            Map<String, Object> p = players.get(id);
            if (p == null) { p = readPlayerFile(id); if (p == null) p = Nbt.map(); }
            synchronized (p) {
                p.put("x", x); p.put("y", y); p.put("z", z);
                p.put("health", (double) health);
                p.put("lastSeen", System.currentTimeMillis());
                List<Object> pos = new ArrayList<Object>();
                pos.add(x); pos.add(y); pos.add(z);
                p.put("Pos", pos);
                List<Object> motion = new ArrayList<Object>();
                motion.add(0.0); motion.add(0.0); motion.add(0.0);
                p.put("Motion", motion);
                List<Object> rot = new ArrayList<Object>();
                rot.add(0.0f); rot.add(0.0f);
                p.put("Rotation", rot);
                p.put("Health", (short) health);
                p.put("SpawnX", spawnX); p.put("SpawnY", spawnY); p.put("SpawnZ", spawnZ);
                List<Object> inv = new ArrayList<Object>();
                for (int i = 0; i < invIds.length; i++) {
                    if (invIds[i] <= 0) continue;
                    // kb100066：Count 写真实堆叠数（b1.7.3 Inventory NBT 口径），
                    // 老档读回缺省 64，与历史「每槽 64」逐字节兼容。
                    int cnt66 = invCount != null && invCount[i] > 0
                            ? Math.min(64, invCount[i]) : 64;
                    Map<String, Object> e = Nbt.map(
                            "id", (short) invIds[i], "Count", (byte) cnt66,
                            "Damage", (short) invDamage[i], "Slot", (byte) i);
                    inv.add(e);
                }
                p.put("Inventory", inv);
                int[] hot = new int[9];
                System.arraycopy(hotbarIds, 0, hot, 0, 9);
                p.put("Hotbar", hot);
                p.put("SelectedSlot", selectedSlot);
            }
            players.put(id, p);
            savePlayer(id, p);
        }
        /** kb100055：从玩家档恢复物品栏 / 快捷栏 / 选中槽到权威快照。 */
        void restoreInventory(Map<String, Object> p, int[] invIds, int[] invDamage,
                              int[] invCount, int[] hotbarIds, int[] hotbarDamage,
                              int[] hotbarCount, int[] selected) {
            Object inv = p.get("Inventory");
            if (inv instanceof List) {
                for (Object o : (List<?>) inv) {
                    if (!(o instanceof Map)) continue;
                    Map<?, ?> e = (Map<?, ?>) o;
                    Object si = e.get("Slot"), ii = e.get("id"), di = e.get("Damage");
                    if (!(si instanceof Number) || !(ii instanceof Number)) continue;
                    int slot = ((Number) si).intValue();
                    int id = ((Number) ii).intValue();
                    int dmg = di instanceof Number ? ((Number) di).intValue() : 0;
                    Object ci = e.get("Count");
                    int cnt = ci instanceof Number ? ((Number) ci).intValue() : 64;
                    if (cnt <= 0 || cnt > 64) cnt = 64;
                    if (slot < 0 || slot >= invIds.length || id <= 0) continue;
                    invIds[slot] = id; invDamage[slot] = dmg;
                    if (invCount != null) invCount[slot] = cnt;
                    if (slot < 9) {
                        hotbarIds[slot] = id; hotbarDamage[slot] = dmg;
                        if (hotbarCount != null) hotbarCount[slot] = cnt;
                    } else if (slot >= 9 && slot < 18) {
                        hotbarIds[slot - 9] = id; hotbarDamage[slot - 9] = dmg;
                        if (hotbarCount != null) hotbarCount[slot - 9] = cnt;
                    }
                }
            }
            Object hot = p.get("Hotbar");
            if (hot instanceof int[]) {
                int[] h = (int[]) hot;
                for (int i = 0; i < 9 && i < h.length; i++) hotbarIds[i] = h[i];
            } else if (hot instanceof List) {
                int i = 0;
                for (Object v : (List<?>) hot) {
                    if (i >= 9) break;
                    if (v instanceof Number) hotbarIds[i] = ((Number) v).intValue();
                    i++;
                }
            }
            Object sel = p.get("SelectedSlot");
            if (sel instanceof Number) selected[0] = ((Number) sel).intValue();
        }
        void playerLeave(String id) {
            Map<String, Object> p = players.get(id);
            if (p != null) {
                synchronized (p) { p.put("lastSeen", System.currentTimeMillis()); }
                savePlayer(id, p);
            }
        }
        private static int inc(Object o) { return o instanceof Integer ? ((Integer) o) + 1 : 1; }
        private void savePlayer(String id, Map<String, Object> p) {
            File f = new File(d.playersDir, id + ".dat");
            try {
                writeAll(f, Nbt.gzip(new LinkedHashMap<String, Object>(p)));
                quiet("[玩家数据] 写入 Players/" + f.getName());
            } catch (Exception e) { log("[玩家数据] ✗ " + e); }
        }
        void saveAll() {
            for (Map.Entry<String, Map<String, Object>> e : players.entrySet()) savePlayer(e.getKey(), e.getValue());
        }
        /** kb100037：离线玩家从 Players/<id>.dat 反查 ip（NBT 的 TAG_String）。 */
        String playerIpFromDisk(String id) {
            try {
                File f = new File(d.playersDir, id + ".dat");
                if (!f.isFile()) return "";
                String v = Nbt.findString(Files.readAllBytes(f.toPath()), "ip");
                return v == null ? "" : v;
            } catch (Exception e) { return ""; }
        }
    }

    // =====================================================================
    // 会话 / 指令
    // =====================================================================
    // =====================================================================
    // UDP / RakNet 发现层：让 PE 0.14.3 客户端在服务器列表里「正常显示」
    //
    // 端口与 TCP 同号（19132），TCP/UDP 可共存。实现：
    //   0x01 / 0x02 UNCONNECTED_PING      → 0x1C UNCONNECTED_PONG（名称/版本/人数）
    //   0x05 OPEN_CONNECTION_REQUEST_1   → 0x06 OPEN_CONNECTION_REPLY_1
    //   0x07 OPEN_CONNECTION_REQUEST_2   → 0x08 OPEN_CONNECTION_REPLY_2
    // 之后的 Frame Set / ConnectionRequest / MCPE 登录包不在本版范围，见 README 边界。
    // =====================================================================
    static final class Discovery {
        final Cfg cfg;
        final SessionHub hub;
        final long serverGuid;
        DatagramSocket sock;
        volatile boolean alive = true;
        Thread thread;

        /** 一个 UDP 客户端 = 一条 RakNet 会话；key = ip:port。 */
        final Map<String, Conn> conns = new ConcurrentHashMap<String, Conn>();
        /** r26：在线真值源只有 conns 本身（loggedIn && !dropped）。
         *  之前用登录次数 Map 计数，重连 / 重复 0x8f / 漏 drop 都会让在线数虚高。 */
        static final long HANDSHAKE_TIMEOUT_MS = 15000L;
        final AtomicInteger compoundSeq = new AtomicInteger(1);
        /** 自动分配的玩家实体 ID（从 1 开始，Nukkit 也是正 ID）。 */
        final AtomicInteger nextEntityId = new AtomicInteger(1);
        /** kb100066：破坏掉落独立随机源。不复用 World.blockRand / spawnRand /
         *  popRand，避免消耗地形 populate 与随机刻 LCG 的 rand 游标。 */
        private final java.util.Random dropRand = new java.util.Random();

        static final class Conn {
            final InetAddress addr;
            final int port;
            final String key;
            int mtu = 1400;
            long clientGuid;
            long requestTime;
            long lastPingTime;
            String name;
            boolean established;   // 收到 0x13
            boolean loggedIn;      // 收到 0x8f
            boolean spawned;       // 已发 PlayStatus 3
            boolean equipmentSent = false;   // 0xa7 手持包只在 SPAWN 之后发一次
            /** kb100053：服务端权威快捷栏快照（默认全空，与 kb100050 空物品栏一致）。
             *  客户端从创造菜单取物 / 切槽时上行 0xb7 CONTAINER_SET_SLOT 记录；
             *  0xaa USE_ITEM 只发 slot 时以这里为准，不再按 slot 猜创造菜单条目。 */
            final int[] hotbarIds = new int[9];
            final int[] hotbarDamage = new int[9];
            /** kb100055：45 格权威物品栏（PE 0.14 的 SPECIAL_INVENTORY）与选中槽。
             *  与 hotbarIds 同源：写槽同时更新两者，进服从 Players/<id>.dat 恢复，
             *  退服 / 自动保存写回，走 b1.7.3 的 Inventory NBT 列表口径。 */
            final int[] invIds = new int[45];
            final int[] invDamage = new int[45];
            /** kb100066：槽位真实堆叠数（b1.7.3 Inventory NBT 的 Count）。
             *  默认 64 与历史「每槽固定 64」逐字节兼容；破坏掉落写入 3~5 / 1，
             *  合并同类槽时累加、上限 64。 */
            final int[] invCount = new int[45];
            final int[] hotbarCount = new int[9];
            int selectedSlot = 0;
            /** v0.0.3b：SPAWN 前的窗口包每会话只发一份，登录帧 / 0xc8 /
             *  区块补完三条路径都调同一入口，避免重复灌 8 个 0xb9。 */
            boolean preSpawnContainersSent = false;
            /** 正式实体 ID：player-entity-id<0 时自动分配正 ID（Nukkit 行为）。 */
            long entityId;
            /** UUID：优先用 0.14 LoginPacket 上传的 16 字节真实值，失败才按名字 hash。 */
            long uuidHi, uuidLo;
            /** r14：客户端登录上传的真实皮肤（8192 RGBA）/ 模型名 / 来源诊断。 */
            String skinModel = "Standard_Steve";
            byte[] skinData = null;
            String skinSource = "fallback";
            int chunkRadius;       // 当前渲染半径
            int chunkCX, chunkCZ;  // 玩家所在区块
            final Set<Long> sentChunks = Collections.newSetFromMap(
                    new ConcurrentHashMap<Long, Boolean>());
            final Queue<long[]> pendingChunks = new ConcurrentLinkedQueue<long[]>();
            /** kb100036：区块「已下发」时间戳与失败重试计数。
             *  sentChunks 是在排队时预标记的，公网丢分片 / 生成异常之后
             *  没有回退路径 → 那一格永远不再重排（跑图遇到的死区块）。
             *  chunkSentAt 用于近窗定期补发，chunkRetries 给坏块有限重试。 */
            final Map<Long, Long> chunkSentAt = new ConcurrentHashMap<Long, Long>();
            final Map<Long, Integer> chunkRetries = new ConcurrentHashMap<Long, Integer>();
            /** r27：上次按当前位置重建区块队列的时间，避免 20Hz 移动包反复重排。 */
            long lastChunkRequeue;
            /** r27：密集上行包时限速补区块的时间戳。 */
            long lastChunkDrain;
            /** r41：权威物品纠正（重发该格区块）的最小间隔，防连点洪泛。 */
            long lastItemCorrectMs;
            int sendSeq;
            int reliableIndex;
            int orderIndex;
            /** r18：已发 Frame Set（datagram seq → 原始字节），用于 ACK 清除 / NACK 重传。
             *  Nukkit 底层由 RakNet 库负责重传；之前手写 UDP 层把 0xa0/0xc0 直接丢掉，
             *  公网一丢包客户端就永远等那个序号 → 恒卡「生成地形中」。 */
            final Map<Integer, byte[]> sentFrames = new ConcurrentHashMap<Integer, byte[]>();
            final Map<Integer, Long> sentAt = new ConcurrentHashMap<Integer, Long>();
            final Map<Integer, Integer> resendCount = new ConcurrentHashMap<Integer, Integer>();
            int spawnResend;            // PlayStatus(3) 额外重发次数（Nukkit 自己也发多次）
            long lastSpawnAt;           // 上次重发 PLAYER_SPAWN 的时间
            /** r18：对端至少回过一次 ACK/NACK 才启用「超时重传」。
             *  真实 RakNet 客户端对每个 RELIABLE 帧都会回 ACK；若一个对端
             *  从不确认，盲目超时重传只会无意义洪泛、加剧拥塞（客户端卡死 /
             *  后台 / 半开连接时尤其明显）。NACK 主动请求不受此限制。 */
            volatile boolean ackedOnce;
            long lastSeen = System.currentTimeMillis();
            final long createdAt = lastSeen;
            /** r26：dropConn 幂等标志，避免 0x15 + 超时 / 重连顶替重复减计数。 */
            volatile boolean dropped;
            /** kb100081：Java Alpha 影子玩家。没有 UDP 对端，只作为
             *  addPlayer / playerListAdd / moveEntityBatch 的字段来源，
             *  sendTo() 会跳过它，绝不往空地址发 RakNet 包。 */
            boolean javaShadow;
            /** r12：服务端权威玩家状态（进服从 .dat 恢复，移动时更新，退服写回）。 */
            float px = 0f, py = (float) SEA_LEVEL, pz = 0f;
            /** v0.0.2：服务端重力 / 碰撞状态。 */
            float vy = 0f;                 // 垂直速度（方块 / tick，向下为负）
            boolean onGround = false;
            boolean flying = false;       // 创造飞行豁免（不强制下拽）
            boolean physReady = false;    // 首次 0x9d 时按权威位置初始化
            int hover = 0;                // 连续悬空计数
            long lastPhysCorrectMs = 0L;
            /** v0.0.2b：客户端这一帧上报的 yaw / bodyYaw / pitch 原序回显，
             *  纠正包不再写死 0（否则每 150ms 把玩家视角扳正一次）。 */
            float rotA = 0f, rotB = 0f, rotC = 0f;
            int health = 20;
            long lastChat = 0L;
            /** compoundId → 分片数组（收到全部分片后拼回）。 */
            final Map<Integer, byte[][]> splits = new HashMap<Integer, byte[][]>();

            Conn(InetAddress a, int p) {
                this.addr = a; this.port = p;
                this.key = (a == null ? "?" : a.getHostAddress()) + ":" + p;
                java.util.Arrays.fill(invCount, 64);
                java.util.Arrays.fill(hotbarCount, 64);
            }
        }

        Discovery(Cfg cfg, SessionHub hub) {
            this.cfg = cfg;
            this.hub = hub;
            // 固定 GUID（"STARFALL"）：同一台服重启后列表里还是同一个服务器
            this.serverGuid = 0x5354415246414C4CL ^ (long) cfg.serverName.hashCode() << 16
                    ^ cfg.port;
        }

        void bind() {
            try {
                InetAddress addr = "0.0.0.0".equals(cfg.ip)
                        ? null : InetAddress.getByName(cfg.ip);
                sock = new DatagramSocket(null);
                sock.setReuseAddress(true);
                sock.bind(new InetSocketAddress(addr, cfg.port));
                thread = new Thread(new Runnable() {
                    public void run() { loop(); }
                }, "StarfallCORE-Discovery-UDP");
                thread.setDaemon(true);
                thread.start();
                log("[发现层] UDP " + cfg.ip + ":" + cfg.port
                        + " 已就绪 → 服务器列表可见（" + MC_VERSION + " / 协议 " + PROTOCOL + "）");
            } catch (Exception e) {
                // UDP 被占用不影响 TCP 文本会话，只告警，不假装列表也正常
                log("[发现层] ⚠ UDP 绑定失败，服务器列表将不可见：" + e);
                if (sock != null) { try { sock.close(); } catch (Exception ignored) {} }
                sock = null;
            }
        }

        private void loop() {
            byte[] buf = new byte[65535];
            try { sock.setSoTimeout(120); } catch (Exception ignored) {}
            while (alive && sock != null && !sock.isClosed()) {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(dp);
                    byte[] in = java.util.Arrays.copyOf(dp.getData(), dp.getLength());
                    java.util.List<byte[]> outs = handle(in, dp.getAddress(), dp.getPort());
                    if (outs != null) {
                        // r17：登录 / 0xc8 会一次产出上百个压缩区块，连发会把
                        // 客户端 UDP 接收缓冲区打爆，末尾的 PLAYER_SPAWN 被丢掉
                        // → 又卡「生成地形中」。每 24 帧让出 1ms，接收端来得及排空。
                        // r18：统一走 emit，登记可重传帧（ACK 清除 / NACK 重传）。
                        // r26：UNCONNECTED_PING / OPEN_CONNECTION_REQUEST 只是列表探测，
                        // 不该注册进 conns（之前每次刷列表都留一条永久半开会话）。
                        int id0 = in[0] & 0xff;
                        boolean frameSet = id0 >= 0x80 && id0 <= 0x8d;
                        Conn c = frameSet
                                ? conn(dp.getAddress(), dp.getPort())
                                : conns.get(keyOf(dp.getAddress(), dp.getPort()));
                        if (c == null) c = new Conn(dp.getAddress(), dp.getPort());
                        int n = 0;
                        for (byte[] out : outs) {
                            emit(c, out);
                            if ((++n % 24) == 0) {
                                try { Thread.sleep(1); } catch (Exception ignored) {}
                            }
                        }
                    }
                } catch (java.net.SocketTimeoutException e) {
                    // r17：没有上行包也要补区块。客户端卡在「生成地形中」时不会发
                    // MovePlayer，旧版把补发全挂在 onFrameSet 里 → 永远等不到。
                    drainPendingTick();
                } catch (java.net.SocketException e) {
                    break;
                } catch (Exception e) {
                    // 单个畸形包不影响后续
                }
            }
        }

        /** r21：判断一个 Frame Set 里装的是不是「一次性聊天文本」(0x93)。
         *  入服/退出提示、玩家聊天、/say 都走 text()。这类包一旦被 r18 的
         *  NACK / 超时重传原样补发，客户端会**把同一句话显示两遍**（真机可见，
         *  r20 模拟端也复现了两条 `§e<玩家名> 加入了服务器`）。
         *  聊天是展示型内容，丢一条不影响会话建立；而 StartGame / 区块 /
         *  PlayStatus / PlayerList 这些仍照常登记重传，r18 的核心修复不动。 */
        private static boolean isChatFrame(byte[] d) {
            if (d == null || d.length < 12) return false;
            int id = d[0] & 0xff;
            if (id < 0x80 || id > 0x8d) return false;
            int off = 4;                       // 跳过 0x80 + uint24le seq
            if (off + 3 > d.length) return false;
            int flags = d[off++] & 0xff;
            int rel = (flags >> 5) & 7;
            boolean split = (flags & 0x10) != 0;
            off += 2;                          // lengthInBits (BE)
            if (rel == 2 || rel == 3 || rel == 4 || rel == 6 || rel == 7) off += 3;
            if (rel == 1 || rel == 4) off += 3;
            if (rel == 1 || rel == 3 || rel == 4 || rel == 7) off += 4;
            if (split) off += 10;
            if (off + 2 > d.length) return false;
            int b0 = d[off] & 0xff, b1 = d[off + 1] & 0xff;
            return (b0 == 0x8e && b1 == 0x93) || b0 == 0x93;
        }

        /** r18：所有出站 datagram 统一走这里。只把 Frame Set 登记进重传缓存，
         *  ACK(0xc0) / NACK(0xa0) 等 RakNet 控制包不登记。
         *  r21：聊天文本帧也不登记 —— 不进 sentFrames/sentAt，NACK 与超时兜底
         *  自然都找不到它，客户端只会看到一次。 */
        private void emit(Conn c, byte[] d) {
            if (d == null || c == null || sock == null || sock.isClosed()) return;
            int id = d[0] & 0xff;
            if (d.length >= 4 && id >= 0x80 && id <= 0x8d && !isChatFrame(d)) {
                int seq = (d[1] & 0xff) | ((d[2] & 0xff) << 8) | ((d[3] & 0xff) << 16);
                c.sentFrames.put(seq, d);
                c.sentAt.put(seq, System.currentTimeMillis());
            }
            try {
                sock.send(new DatagramPacket(d, d.length, c.addr, c.port));
            } catch (Exception ignored) {}
        }

        /** r18：解析 RakNet ACK / NACK 记录（short BE count，逐条 single/range，
         *  序号为 uint24le）。ACK 删缓存，NACK 把原 datagram 原样重发。 */
        private java.util.List<byte[]> onAckNack(byte[] in, InetAddress from,
                                                 int port, boolean nack) {
            java.util.List<byte[]> outs = new ArrayList<byte[]>();
            if (in.length < 3) return outs;
            Conn c = conns.get(keyOf(from, port));
            if (c == null || c.dropped) return outs;   // 已断开会话的迟到 ACK 不复活
            c.lastSeen = System.currentTimeMillis();
            c.ackedOnce = true;          // 对端在正常工作，允许超时重传兜底
            int count = ((in[1] & 0xff) << 8) | (in[2] & 0xff);
            int off = 3;
            for (int i = 0; i < count && off + 1 <= in.length; i++) {
                boolean single = (in[off++] & 0xff) == 1;
                if (off + 3 > in.length) break;
                int a = (in[off] & 0xff) | ((in[off + 1] & 0xff) << 8)
                        | ((in[off + 2] & 0xff) << 16);
                off += 3;
                int b = a;
                if (!single) {
                    if (off + 3 > in.length) break;
                    b = (in[off] & 0xff) | ((in[off + 1] & 0xff) << 8)
                            | ((in[off + 2] & 0xff) << 16);
                    off += 3;
                }
                for (int s = a; s <= b && s - a < 4096; s++) {
                    byte[] d = c.sentFrames.get(s);
                    if (nack) {
                        if (d != null) {
                            outs.add(d);          // 原 seq 原字节重发，emit 会刷新时间
                            if (cfg.debugUdp)
                                log("[重传] NACK seq=" + s + " → 原帧重发");
                        }
                    } else {
                        c.sentFrames.remove(s);
                        c.sentAt.remove(s);
                        c.resendCount.remove(s);
                    }
                }
            }
            return outs;
        }

        /** r18：不依赖客户端上行包的主动补发 + 超时重传 + PLAYER_SPAWN 重发。
         *  Nukkit 由 RakNet 库做 resend / 限速，这里手写最小等价实现。 */
        private void drainPendingTick() {
            if (sock == null || sock.isClosed()) return;
            long now = System.currentTimeMillis();
            // r27：全服每 tick 统一预算，多人同时 /tp 时出口不洪泛。
            int chunkBudget = Math.max(cfg.chunksPerTick, cfg.chunksPerTick * 4);
            for (Conn c : new ArrayList<Conn>(conns.values())) {
                if (c.dropped) continue;
                // ---- 超时重传（公网丢包而 ACK/NACK 也丢时的兜底） ----
                // 只对「回过 ACK/NACK」的对端启用，避免对半开连接盲目洪泛。
                if (c.ackedOnce) for (Integer seq : new ArrayList<Integer>(c.sentAt.keySet())) {
                    Long t = c.sentAt.get(seq);
                    if (t == null || now - t < 700) continue;
                    int n = c.resendCount.containsKey(seq) ? c.resendCount.get(seq) : 0;
                    byte[] d = c.sentFrames.get(seq);
                    // kb100036：区块分片多，公网偶发丢片时 8 次额度容易耗尽；
                    // 放宽到 12 次，配合近窗补发兜底（仍不无限重传）。
                    if (d != null && n < 12) {
                        emit(c, d);
                        c.resendCount.put(seq, n + 1);
                        c.sentAt.put(seq, now);
                        if (cfg.debugUdp)
                            log("[重传] 超时 seq=" + seq + " 第 " + (n + 1) + " 次");
                    } else {
                        c.sentFrames.remove(seq);
                        c.sentAt.remove(seq);
                        c.resendCount.remove(seq);
                    }
                }
                // ---- r27：唯一的持续补发点（上行包不再驱动），限速 + 全服预算 ----
                if (c.loggedIn && !c.pendingChunks.isEmpty() && chunkBudget > 0) {
                    // push-chunks-on-login=0 的语义仍是「只等 0xc8 才推」，
                    // 别让主动补发把它提前破坏（排查回退路径）。
                    if (!(!cfg.pushOnLogin && !c.spawned)) {
                        java.util.List<byte[]> outs = new ArrayList<byte[]>();
                        int n = drainChunks(c, outs,
                                Math.min(cfg.chunksPerTick, chunkBudget));
                        chunkBudget -= n;
                        for (byte[] frag : outs) emit(c, frag);
                        if (cfg.debugUdp && c.pendingChunks.isEmpty())
                            log("[区块] " + c.key + " 区块下发完毕");
                    }
                }
                if (c.pendingChunks.isEmpty() && !c.spawned && c.loggedIn) {
                    java.util.List<byte[]> r = new ArrayList<byte[]>();
                    sendContainersPreSpawn(r, c);          // SPAWN 前一份（Nukkit 时序）
                    r.add(encap(c, playStatus(3)));
                    c.spawned = true;
                    // r55/v0.0.3b：这条「区块补完才 SPAWN」的分支以前一个背包包
                    // 都不发，push-on-login=0 / 分批下发的会话快捷栏永远是空框。
                    sendInventories(r, c);
                    for (byte[] d : r) emit(c, d);
                    c.spawnResend = 3;
                    c.lastSpawnAt = now;
                    if (cfg.debugUdp)
                        log("[区块] " + c.key + " 主动补发完毕 → PLAYER_SPAWN");
                }
                // ---- PLAYER_SPAWN 多发几次（Nukkit doFirstSpawn + teleport 也发多次） ----
                if (c.loggedIn && c.spawned && c.spawnResend > 0
                        && now - c.lastSpawnAt > 500) {
                    java.util.List<byte[]> r = new ArrayList<byte[]>();
                    r.add(encap(c, playStatus(3)));
                    r.add(encap(c, setTime(cfg.worldTime)));
                    // r55/v0.0.3b：客户端背包 UI 常常比 PLAYER_SPAWN 晚就绪，
                    // 首轮 0xb9 会被整包吞掉；每 500ms 随 SPAWN 重压一次四个窗口。
                    sendContainers(r, c);
                    for (byte[] d : r) emit(c, d);
                    c.spawnResend--;
                    c.lastSpawnAt = now;
                }
            }
        }

        private java.util.List<byte[]> handle(byte[] in, InetAddress from, int port) {
            if (in.length < 1) return null;
            int id = in[0] & 0xff;
            switch (id) {
                case 0x01: case 0x02: return one(pong(in));
                case 0x05: return one(reply1(in));
                case 0x07: return one(reply2(in, from, port));
                case 0x80: case 0x81: case 0x82: case 0x83: case 0x84:
                case 0x85: case 0x86: case 0x87: case 0x88: case 0x89:
                case 0x8a: case 0x8b: case 0x8c: case 0x8d:
                    return onFrameSet(in, from, port);
                // r18：之前把 NACK/ACK 直接丢掉 → 公网丢一个区块客户端就永远
                // 等那个序号（RELIABLE 队头阻塞），这是「生成地形中」恒卡的主因。
                case 0xa0: return onAckNack(in, from, port, true);   // NACK → 重传
                case 0xc0: return onAckNack(in, from, port, false);  // ACK  → 清缓存
                default: return null;
            }
        }

        private static java.util.List<byte[]> one(byte[] b) {
            java.util.List<byte[]> l = new ArrayList<byte[]>();
            if (b != null) l.add(b);
            return l;
        }

        private static String keyOf(InetAddress a, int port) {
            return (a == null ? "?" : a.getHostAddress()) + ":" + port;
        }

        private Conn conn(InetAddress from, int port) {
            String key = keyOf(from, port);
            Conn old = conns.get(key);
            if (old != null && !old.dropped) {
                old.lastSeen = System.currentTimeMillis();
                return old;
            }
            Conn c = new Conn(from, port);
            Conn prev = conns.putIfAbsent(key, c);
            c = prev == null ? c : prev;
            c.lastSeen = System.currentTimeMillis();
            return c;
        }

        /** 0x80..0x8d Frame Set：回 ACK，逐帧解出 Encapsulated body 再分发。 */
        private java.util.List<byte[]> onFrameSet(byte[] in, InetAddress from, int port) {
            java.util.List<byte[]> outs = new ArrayList<byte[]>();
            if (in.length < 4) return outs;
            if (cfg.debugUdp && in.length >= 10) {
                log("[UDP↓帧] datagram len=" + in.length + " frame=0x"
                        + String.format("%02x", in[0] & 0xff) + " head="
                        + String.format("%02x %02x %02x %02x %02x",
                            in[4] & 0xff, in[5] & 0xff, in[6] & 0xff,
                            in[7] & 0xff, in[8] & 0xff));
            }
            int seq = (in[1] & 0xff) | ((in[2] & 0xff) << 8) | ((in[3] & 0xff) << 16);
            outs.add(ack(seq));                       // 每收到一个帧集回一个 ACK
            Conn c = conn(from, port);
            c.lastSeen = System.currentTimeMillis();
            int off = 4;
            while (off + 3 <= in.length) {
                int flags = in[off++] & 0xff;
                int reliability = (flags >>> 5) & 7;
                boolean split = (flags & 0x10) != 0;
                if (off + 2 > in.length) break;
                int lenBits = ((in[off] & 0xff) << 8) | (in[off + 1] & 0xff);
                off += 2;
                int lenBytes = (lenBits + 7) >>> 3;
                boolean reliable = reliability == 2 || reliability == 3
                        || reliability == 4 || reliability == 6 || reliability == 7;
                boolean sequenced = reliability == 1 || reliability == 4;
                boolean ordered = reliability == 1 || reliability == 3
                        || reliability == 4 || reliability == 7;
                if (reliable) off += 3;               // reliable message number (uint24le)
                if (sequenced) off += 3;
                if (ordered) off += 4;                // ordering index(3) + channel(1)
                int compoundSize = 0, compoundId = 0, compoundIdx = 0;
                if (split) {
                    if (off + 10 > in.length) break;
                    compoundSize = readIntBE(in, off); off += 4;
                    compoundId = ((in[off] & 0xff) << 8) | (in[off + 1] & 0xff); off += 2;
                    compoundIdx = readIntBE(in, off); off += 4;
                }
                if (off + lenBytes > in.length) break;
                byte[] body = java.util.Arrays.copyOfRange(in, off, off + lenBytes);
                off += lenBytes;
                if (split) body = reassemble(c, compoundId, compoundSize, compoundIdx, body);
                if (body != null && body.length > 0) {
                    java.util.List<byte[]> r = onEncapsulated(c, body);
                    if (r != null) outs.addAll(r);
                }
            }
            // r27：不再按每个上行 Frame Set 补一批。0.14 客户端 20Hz 上报
            // MovePlayer，旧实现每个包在这里和 onClientMove 各补一批，叠加
            // timeout 驱动共约 960 个压缩区块/秒 → 卡成 PPT 发热。
            // 但上行包密集时 socket 不会 timeout，只靠 timeout 驱动会让补发
            // 停摆 → 远处永远不渲染。这里按固定间隔限速补一批（每 100ms
            // 至多 chunksPerTick 个），与 timeout 驱动互斥，全场景上限约
            // 60 个区块/秒。
            if (c.loggedIn && !c.pendingChunks.isEmpty()) {
                long now = System.currentTimeMillis();
                if (now - c.lastChunkDrain >= 100) {
                    c.lastChunkDrain = now;
                    drainChunks(c, outs, cfg.chunksPerTick);
                }
            }
            return outs;
        }

        /** 分片重组：按 compoundId 缓存，收齐后按 index 拼回。 */
        private byte[] reassemble(Conn c, int id, int size, int idx, byte[] part) {
            if (size <= 0 || size > 4096 || idx < 0 || idx >= size) return null;
            Map<Integer, byte[][]> all = c.splits;
            byte[][] parts;
            synchronized (all) {
                parts = all.get(id);
                if (parts == null) { parts = new byte[size][]; all.put(id, parts); }
                if (idx < parts.length) parts[idx] = part;
                int total = 0;
                for (byte[] p : parts) { if (p == null) return null; total += p.length; }
                java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(total);
                for (byte[] p : parts) o.write(p, 0, p.length);
                all.remove(id);
                return o.toByteArray();
            }
        }

        /** Encapsulated body 首字节 = RakNet 控制包 / MCPE 包 ID。 */
        private java.util.List<byte[]> onEncapsulated(Conn c, byte[] body) {
            int id = body[0] & 0xff;
            c.lastSeen = System.currentTimeMillis();
            udpTrace("↓", body);              // debug-udp=1 时逐包记录，真机卡住可直接回传日志
            switch (id) {
                case 0x00: {                                  // Connected Ping
                    long t = readLongBE(body, 1);
                    c.lastPingTime = t;
                    return one(encap(c, connectedPong(t)));
                }
                case 0x09: {                                  // Connection Request
                    // r26：同一 ip:port 重新握手 = 客户端重连，旧会话先作废；
                    // 否则 c.loggedIn 会让新登录被幂等分支挡掉、永远进不来。
                    if (c.loggedIn && !c.dropped) {
                        dropConn(c, true);
                        Conn fresh = new Conn(c.addr, c.port);
                        conns.put(fresh.key, fresh);
                        c = fresh;
                    }
                    c.clientGuid = readLongBE(body, 1);
                    c.requestTime = readLongBE(body, 9);
                    return one(encap(c, connectionRequestAccepted(c)));
                }
                case 0x13:                                    // New Incoming Connection
                    c.established = true;
                    status("[会话] " + c.key + " RakNet 已建立");
                    return null;
                case 0x15:                                    // Disconnect
                    dropConn(c);
                    return null;
                case 0x8e: {                                  // 0.14+ 包封装前缀：0x8e + 真实包 ID
                    // Nukkit-Retro RakNetInterface.java:508-517 实证：客户端发的每个
                    // EncapsulatedPacket buffer 以 0x8e 开头，真实 ID 在第二字节。
                    // r4~r7 一直把 body[0] 当 ID，看到 0x8e 就丢包 —— 登录包从未被处理。
                    if (body.length >= 2) {
                        // r19：这行之前没有 debug-udp 门禁 —— 每个游戏包都无条件打两行，
                        // 是「不要显示」反馈里刷屏最凶的一处。
                        if (cfg.debugUdp)
                            log("[封装] 收到 0x8e 前缀包，真实 ID=0x"
                                    + String.format("%02x", body[1] & 0xff) + " len=" + (body.length - 1));
                        return onEncapsulated(c, java.util.Arrays.copyOfRange(body, 1, body.length));
                    }
                    return null;
                }
                case 0x8f:                                    // GAME_LOGIN
                    return onLogin(c, body);
                case 0x92:                                    // Batch：逐个子包再分发
                    return onBatch(c, body);
                case 0xc8:                                    // REQUEST_CHUNK_RADIUS
                    return onChunkRequest(c, body);
                case 0x9d:                                    // MovePlayer：按需推区块 + 转发
                    return onClientMove(c, body);
                // ---- r12：0.14 官方 ID（translatePacketIdFrom014）----
                case 0x93:                                    // TEXT（入站聊天 / 游戏内指令）
                    return onChat(c, body);
                case 0x9e:                                    // REMOVE_BLOCK（破坏）
                    return onRemoveBlock(c, body);
                case 0xaa:                                    // USE_ITEM（放置）
                    return onUseItem(c, body);
                case 0xb7:                                    // CONTAINER_SET_SLOT（上行写槽）
                    return onContainerSetSlot(c, body);
                case 0xa7:                                    // MOB_EQUIPMENT（上行切槽）
                    return onMobEquipment(c, body);
                case 0xab:                                    // PLAYER_ACTION
                    return onPlayerAction(c, body);
                case 0xa2:                                    // LEVEL_EVENT（上行音效中继）
                    return onLevelEvent(c, body);
                default:
                    return null;
            }
        }

        /**
         * 0x92 Batch（客户端 → 服务端）：int 压缩长度 + 压缩 payload。
         * 协议 70 的 payload 是 zlib 压缩过的（Genisys 1.1dev #416 实证
         * `zlib_encode(..., ZLIB_ENCODING_DEFLATE)`）；解压后才是
         * 重复的 `int 长度 + 完整子包字节`。也兼容少数未压缩的裸 batch。
         */

        // =================================================================
        // r12：游戏内交互（Nukkit-Retro 0.14.3 官方字节布局）
        // =================================================================

        /** 0x93 TEXT 入站：byte type + BE-short 字符串×2（TYPE_CHAT 才有 source）。 */
        private java.util.List<byte[]> onChat(Conn c, byte[] body) {
            if (!cfg.chatEnabled || !c.loggedIn || body.length < 3) return null;
            try {
                int type = body[1] & 0xff;
                int off = 2;
                String src = "", msg = "";
                if (type == 1 || type == 6) {           // CHAT / WHISPER：source + message
                    int n = ((body[off] & 0xff) << 8) | (body[off + 1] & 0xff); off += 2;
                    src = new String(body, off, Math.min(n, body.length - off), StandardCharsets.UTF_8);
                    off += n;
                }
                int n = ((body[off] & 0xff) << 8) | (body[off + 1] & 0xff); off += 2;
                msg = new String(body, off, Math.min(n, body.length - off), StandardCharsets.UTF_8).trim();
                if (msg.isEmpty()) return null;
                // 简单反刷屏：0.3 秒内只收一条
                long now = System.currentTimeMillis();
                if (now - c.lastChat < 300) return null;
                c.lastChat = now;
                if (msg.startsWith("/")) {
                    gameCommand(c, msg);
                    return null;
                }
                String line = "§e<" + c.name + "> §f" + msg;
                hub.broadcastReply(line);
                broadcastGame(chat(c.name, msg));
                // kb100067：中文/白名单外字符在 Alpha 端整条替换为英文提示，
                // 避免 hm.a(ax) 的 Illegal characters in chat 断连与客户端乱码。
                if (hub.javaAlpha != null) hub.javaAlpha.broadcastChat(line);
                consoleOnly("[聊天] " + c.name + ": " + msg);
            } catch (Exception e) {
                if (cfg.debugUdp) log("[聊天] ⚠ 解析失败：" + e);
            }
            return null;
        }

        /** 游戏内 "/" 指令：复用控制台 onCommand，把回执转成聊天广播。 */
        private void gameCommand(Conn c, String raw) {
            java.util.List<String> sink = new ArrayList<String>();
            hub.gameReplySink = sink;
            hub.gameCommandSource = c.name;          // r57：/say 用真实玩家名
            try { hub.onCommand(null, raw); }
            finally { hub.gameReplySink = null; hub.gameCommandSource = null; }
            consoleOnly("[游戏指令] " + c.name + " → " + raw);
            for (String line : sink) {
                hub.broadcastReply(line);
                broadcastGame(text(line));
            }
        }

        /** 0x9e REMOVE_BLOCK：long eid + intBE x + intBE z + byte y。
         *  kb100022：同代 Genisys RemoveBlockPacket::decode() 与客户端
         *  RemoveBlockPacket::read() 反汇编（ReadBits 0x40/0x20/0x20/0x08）逐项一致；
         *  旧版按 intBE x,y,z 从 body[1] 起读，把 eid 当坐标、z 当 y → 16 格
         *  防作弊一律拒绝，破坏从来没有生效过。 */
        private java.util.List<byte[]> onRemoveBlock(Conn c, byte[] body) {
            if (!cfg.buildEnabled || !c.loggedIn || body.length < 18) return null;
            int x = readIntBE(body, 9), z = readIntBE(body, 13);
            int y = body[17] & 0xff;
            // kb100042：撤销 kb100041 的「破坏需 op」误判。OpList 只管命令权限，
            //  建造权限由 server.properties 的 build-enabled 控制，普通玩家照常可破坏。
            // kb100066：生存测试第一阶段 —— 所有物品空手可破坏并拿到；破坏前
            //  留下权威旧方块，成功后按口径给物品（无掉落物实体层，直接进背包）。
            boolean survival = cfg.gamemode == 0;
            boolean validY = y >= 0 && y < MAX_HEIGHT;
            int oldId = validY ? hub.world.blockAt(x, y, z) : 0;
            int oldData = oldId > 0 ? hub.world.blockData(x, y, z) : 0;
            // 其余的矿：不能挖掘、不掉落，回权威纠正否定客户端的乐观破坏
            if (Blocks.isUnmineableOre(oldId))
                return authoritativeCorrect(c, x, y, z);
            boolean inRange = validY
                    && !(Math.abs(x - c.px) > 16 || Math.abs(z - c.pz) > 16
                         || Math.abs(y - c.py) > 16);
            java.util.List<byte[]> outs = applyBlock(c, x, y, z, 0, 0, "破坏");
            // applyBlock 返回 null = 权威改方块成功；只有真正生效才发掉落
            if (outs == null && survival && inRange && oldId > 0
                    && hub.world.b.isKnown(oldId))
                return grantBreakDrop(c, oldId, oldData);
            return outs;
        }

        /** kb100066：破坏掉落口径（生存测试第一阶段）。
         *  17 原木 → 5 木板 3~5 个；14 金矿石 → 41 金块 1 个；
         *  1 石头 → 4 圆石 1 个；其余表内方块 → 自身 1 个（damage 原样保留，
         *  羊毛 16 色不丢）；15/16 在 onRemoveBlock 入口已直接阻断。
         *  返回 int[]{id, damage, count}，null = 不给物品。 */
        private int[] breakDrop(int oldId, int oldData) {
            if (oldId <= 0 || oldId > 127) return null;
            switch (oldId) {
                case 17: return new int[]{Blocks.breakDropId(oldId), 0, 3 + dropRand.nextInt(3)};
                case 14: return new int[]{Blocks.breakDropId(oldId), 0, 1};
                case 1:  return new int[]{Blocks.breakDropId(oldId), 0, 1};
                default: return new int[]{Blocks.breakDropId(oldId), oldData & 0x0f, 1};
            }
        }

        /** kb100066：掉落物直接写进权威背包并回窗口包（本服无掉落物实体层）。 */
        private java.util.List<byte[]> grantBreakDrop(Conn c, int oldId, int oldData) {
            java.util.List<byte[]> outs = new ArrayList<byte[]>();
            int[] d = breakDrop(oldId, oldData);
            if (d == null) return outs;
            addToInventory(c, d[0], d[1], d[2]);
            outs.addAll(sendBody(c, inventoryContent(c)));
            for (int i = 0; i < 9; i++)
                outs.addAll(sendBody(c, containerSetSlot(c,
                        i, c.hotbarIds[i], c.hotbarDamage[i])));
            outs.addAll(sendBody(c, mobEquipment(c)));
            status("[生存] " + c.name + " 挖掉 " + oldId + " 获得 "
                    + d[0] + ":" + d[1] + " ×" + d[2]);
            return outs;
        }

        /** kb100066：先合并同类槽，再填空槽；真实堆叠数上限 64。 */
        private void addToInventory(Conn c, int id, int damage, int count) {
            int left = Math.min(64, Math.max(1, count));
            for (int i = 0; i < 45 && left > 0; i++) {
                if (c.invIds[i] == id && c.invDamage[i] == damage && c.invCount[i] < 64) {
                    int add = Math.min(64 - c.invCount[i], left);
                    c.invCount[i] += add; left -= add;
                    syncHotbarCount(c, i);
                }
            }
            for (int i = 0; i < 45 && left > 0; i++) {
                if (c.invIds[i] <= 0) {
                    int add = Math.min(64, left);
                    c.invIds[i] = id; c.invDamage[i] = damage; c.invCount[i] = add;
                    left -= add;
                    syncHotbarCount(c, i);
                }
            }
        }

        /** 45 格窗口槽 0..8 / 9..17 与 HUD 九格的双向映射（kb100055 同款口径）。 */
        private void syncHotbarCount(Conn c, int invSlot) {
            int k = invSlot < 9 ? invSlot : (invSlot >= 9 && invSlot < 18 ? invSlot - 9 : -1);
            if (k < 0) return;
            c.hotbarIds[k] = c.invIds[invSlot];
            c.hotbarDamage[k] = c.invDamage[invSlot];
            c.hotbarCount[k] = c.invCount[invSlot];
        }

        /** 0xaa USE_ITEM：intBE x,y,z + byte face + 6×floatBE + intBE slot + item。
         *  r41：真实 0.14 客户端是「本地乐观放置后只发 slot」，包里往往没有 item id。
         *  旧版遇到越界槽位 / 无声明就静默 return null —— 服务端不否定 = 客户端
         *  默认同意，表外方块就留在屏幕上了。现在任何放置请求都回权威纠正三件套。 */
        private java.util.List<byte[]> onUseItem(Conn c, byte[] body) {
            if (!c.loggedIn || body.length < 42) return null;
            int x = readIntBE(body, 1), y = readIntBE(body, 5), z = readIntBE(body, 9);
            int face = body[13] & 0xff;
            int slot = readIntBE(body, 38);
            Blocks b = hub.world.b;
            // kb100053：getSlot() 的空气槽只写 short(0)，后面没有 count/damage。
            // 旧版不校验 count，尾部任意两字节命中表内 id 就被当成「客户端
            // 声明了物品」；现在只有 id>0 且 count>0 才是真实 ItemStack。
            boolean slotStruct = body.length >= 47;
            int stackCount = slotStruct ? (body[44] & 0xff) : 0;
            int declared = 0;
            if (slotStruct && stackCount > 0) {
                int be = ((body[42] & 0xff) << 8) | (body[43] & 0xff);
                int le = ((body[43] & 0xff) << 8) | (body[42] & 0xff);
                // r43：只在两种字节序都指向「确认在表内的 id」时才采信该声明；
                // 读不出可信值一律视为「客户端未声明物品」。
                if (be > 0 && b.isKnown(be)) declared = be;
                else if (le > 0 && b.isKnown(le)) declared = le;
            }
            // kb100025：0xaa 尾部是 getSlot()（Genisys UseItemPacket::decodeAdditional）：
            // short id / byte count / short damage / LShort nbtLen。damage 是方块数据，
            // 旧版整条丢弃 → 放下去的树苗永远变不成「物品定义里的那个变体」。
            int wantDamage = -1;
            if (body.length >= 47) {
                int d = ((body[45] & 0xff) << 8) | (body[46] & 0xff);
                if (d >= 0 && d <= 15) wantDamage = d;
            }
            int tx = x, ty = y, tz = z;
            switch (face) {
                case 0: ty--; break;  case 1: ty++; break;
                case 2: tz--; break;  case 3: tz++; break;
                case 4: tx--; break;  case 5: tx++; break;
                default: break;
            }
            // kb100053：物品栏默认空（kb100050），raw slot 索引不再具备
            // 「创造菜单第 k 项」的语义。kb100051 只堵了 count==0 那一条，
            // 但真机空手时 0xaa 尾部常只有 short(0) 或干脆没有 getSlot() 段，
            // 于是仍回退到按槽位猜创造菜单条目 → HUD 九格全空、手上也空，点一下
            // 照样按槽位放出物品表第 k 项。现在只认两个权威来源：
            //   ① 0xaa 尾部真实 ItemStack（id>0 且 count>0，已 isKnown 校验）
            //   ② 服务端 hotbar 快照（上行 0xb7 写槽时记录，默认全空）
            int heldId = declared;
            int heldDamage = wantDamage;
            if (heldId == 0) {
                int k = hotbarIndex(slot);
                if (k >= 0) {
                    heldId = c.hotbarIds[k];
                    if (heldDamage < 0) heldDamage = c.hotbarDamage[k];
                }
            }
            boolean emptyHand = heldId == 0;
            int id = heldId;
            // kb100042：同上，建造不再要求 op
            boolean ok = !emptyHand && cfg.buildEnabled && face <= 5 && id > 0 && b.isKnown(id);
            // 物品定义是权威：只接受表内为该物品定义的 damage，其余一律纠正回去。
            // kb100026：等价于 b1.7.3 的 ItemBlock.getMetadata(stack.getItemDamage())——
            // damage 属于栈，物品定义只给出允许集合（hasSubtypes）；越界变体纠正回首个。
            int stackDamage = wantDamage >= 0 ? wantDamage
                    : (heldDamage >= 0 ? heldDamage : b.damageOf(id));
            if (!b.allowsDamage(id, stackDamage)) stackDamage = b.damageOf(id);
            int data = ok ? stackDamage : 0;
            java.util.List<byte[]> outs = new ArrayList<byte[]>();
            if (ok) {
                java.util.List<byte[]> placed = applyBlock(c, tx, ty, tz, id, data, "放置");
                if (placed != null) outs.addAll(placed);
            } else {
            }
            outs.addAll(authoritativeCorrect(c, tx, ty, tz));
            return outs;
        }

        /** r41：客户端乐观预测的兜底——重发权威创造栏 + 该格真实方块 + 该格所在区块。
         *  区块是客户端已验证能渲染的通道，不依赖创造栏/单方块包是否被正确解析。
         *  区块重发按 150ms 节流，避免连点造成洪泛发热。 */
        private java.util.List<byte[]> authoritativeCorrect(Conn c, int x, int y, int z) {
            java.util.List<byte[]> outs = new ArrayList<byte[]>();
            sendInventories(outs, c);
            if (y >= 0 && y < MAX_HEIGHT)
                outs.add(encap(c, updateBlock(x, y, z, hub.world.blockAt(x, y, z),
                        hub.world.blockData(x, y, z))));
            long now = System.currentTimeMillis();
            if (now - c.lastItemCorrectMs >= 150) {
                c.lastItemCorrectMs = now;
                int cx = floorDiv(x, 16), cz = floorDiv(z, 16);
                outs.addAll(sendBody(c, batch(fullChunk(cx, cz))));
            }
            return outs;
        }

        /** 0xab PLAYER_ACTION：0.14 = long eid + intBE action + intBE x,y,z,face。 */
        private java.util.List<byte[]> onPlayerAction(Conn c, byte[] body) {
            if (!c.loggedIn || body.length < 29) return null;
            int action = readIntBE(body, 9);
            if (action == 7) {                       // RESPAWN
                // kb100055：重生回 b1.7.3 世界出生点（level.dat SpawnX/Y/Z 方块中心）
                c.px = (float) hub.world.spawnX + 0.5f; c.py = (float) hub.world.spawnY;
                c.pz = (float) hub.world.spawnZ + 0.5f; c.health = 20;
                resetPhysics(c);                 // v0.0.2：重生后重新落地
                java.util.List<byte[]> outs = new ArrayList<byte[]>();
                outs.add(encap(c, respawn()));
                outs.add(encap(c, movePlayer(c, c.px, c.py, c.pz)));
                outs.add(encap(c, setHealth(c.health)));
                status("[玩家] " + c.name + " 重生");
                return outs;
            }
            return null;
        }

        /** 服务端权威改方块 → 广播 0x9f UPDATE_BLOCK 给所有在线玩家。 */
        private java.util.List<byte[]> applyBlock(Conn c, int x, int y, int z,
                                                  int id, int data, String verb) {
            if (y < 0 || y >= 128) return null;
            // 防作弊：只能改自己附近 16 格内
            if (Math.abs(x - c.px) > 16 || Math.abs(z - c.pz) > 16
                    || Math.abs(y - c.py) > 16) return null;
            // kb100042：权威表拒绝（表外 id / 越界）时，客户端的乐观预测
            // 不能无人否定，否则屏幕上会留下一块只有自己看得见的方块。
            if (!setBlockBroadcast(x, y, z, id, data))
                return authoritativeCorrect(c, x, y, z);
            return null;
        }

        /** kb100041：服务端权威改方块 + 0x9f 广播 + 破坏粒子的唯一入口。
         *  0x9f 末字节低 4 位是 meta（Genisys UpdateBlockPacket::encode 的
         *  (flags<<4)|meta），把物品定义的变体一起下发给客户端。
         *  0xa2 / EVENT_PARTICLE_DESTROY 的 data = oldId | (oldDamage<<12)，
         *  客户端 Level::handleLevelEvent 据此播 dig.<材质> 并生成粒子。
         *  0x9e 破坏与 0xaa 放置两条路径共用，避免两处口径漂移。 */
        boolean setBlockBroadcast(int x, int y, int z, int id, int data) {
            if (y < 0 || y >= MAX_HEIGHT) return false;
            int oldId = hub.world.blockAt(x, y, z);
            int oldData = hub.world.blockData(x, y, z);
            // kb100066：b1.7.3 setBlockUnbreakable() 把 hardness 置 -1.0F，负值即
            // 「破坏时间无限」哨兵；基岩(7) 另带 setResistance(6000000.0F)。
            // 只在「把已有方块清成空气」的破坏路径生效，放置(id>0)不受影响；
            // applyBlock 收到 false 走 authoritativeCorrect，客户端乐观挖掉的会被否定。
            // 内部机制（重力/流体/树）走 World.setBlock，不经此处，不会被误伤。
            if (id == 0 && oldId != 0
                    && (hub.world.b.isUnbreakable(oldId) || hub.world.b.hardnessOf(oldId) < 0f))
                return false;
            if (!hub.world.setBlock(x, y, z, id, data)) return false;
            broadcastGame(updateBlock(x, y, z, id, data));
            // kb100081：同一份 World 的改动同步给所有 Alpha 客户端（0x35）
            if (hub.javaAlpha != null) hub.javaAlpha.broadcastBlock(x, y, z, id, data);
            if (id == 0 && oldId != 0)
                broadcastGame(levelEvent(Sounds.EVENT_PARTICLE_DESTROY,
                        x + 0.5f, y + 0.5f, z + 0.5f,
                        oldId | ((oldData & 0x0f) << 12)));
            return true;
        }


        /** 0xb9 CONTAINER_SET_CONTENT / SPECIAL_CREATIVE=0x79，协议 70 (0.14.3) 老布局。
         *  r44：按 Nukkit-Retro 权威源码逐字节归位 ——
         *  ContainerSetContentPacket.encode() 的 isBefore0160 分支：
         *      putByte(windowid) + putShort(slots.length) + putSlot×N + putShort(hotbarLen)
         *  DataPacket.putSlot() 的 isBefore0160 分支（0.14.3 走这条，不是 0.16+ 的 VarInt 版）：
         *      putShort(id) / putByte(count) / putShort(hasMeta ? damage : -1)
         *      / putLShort(nbtLen) / nbt；id==0 时只写 putShort(0)
         *  r41 把 count/hotbar 改成 UVarInt、r43 把 id 改成 VarInt，都是套了 0.16+ 的新分支；
         *  客户端用 getShort 读，count 被读成 1280、slot 首字节被并进 id 读成 320 →
         *  真机上先显示内置全套物品、再变成全空框。现在两处一起归位。 */
        private static void putShortBE(java.io.ByteArrayOutputStream o, int v) {
            o.write((v >>> 8) & 0xff); o.write(v & 0xff);   // Binary.writeShort：大端
        }

        /** 0.14.3 DataPacket.putSlot() 的 isBefore0160 分支；空气槽只写 2 字节。 */
        private static void putSlotOld(java.io.ByteArrayOutputStream o, int id, int count) {
            if (id <= 0) { putShortBE(o, 0); return; }
            putShortBE(o, id);
            o.write(count);                      // putByte(count)
            putShortBE(o, -1);                  // putShort(无 meta → -1)
            o.write(0); o.write(0);             // putLShort(nbtLen = 0)
        }

        /** kb100019：创造表条目带 Damage（羊毛 / 染色等按 meta 区分图标）。
         *  字段与 BinaryStream.putSlot() 完全一致：short id / byte count /
         *  short damage / LShort nbtLen=0。 */
        private static void putSlotOld(java.io.ByteArrayOutputStream o, int id,
                                       int count, int damage) {
            if (id <= 0) { putShortBE(o, 0); return; }
            putShortBE(o, id);
            o.write(count);
            putShortBE(o, damage);
            o.write(0); o.write(0);
        }

        /** kb100021：创造菜单只列服务端真实存在的物品（kb100019 的 474 项
         *  绝大多数在 items.properties 表外，点下去必被拦截，属于"看得见摸不着"）。
         *  仍走 0x79：客户端 handler 会清空 mCreativeList 与 4 个 UI 分类
         *  collection，再逐项 Item::addCreativeItem()；不发这个包就是大灰块。 */
        private byte[] creativeContent() {
            // kb100026：条目 = (id,damage) 展开，等价于 b1.7.3 的
            // ItemSapling/ItemLog 等 hasSubtypes 子类各占一格 mCreativeList。
            int[] e = hub.world.b.creativeEntries();
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xb9);
            o.write(0x79);                       // SPECIAL_CREATIVE
            putShortBE(o, e.length / 2);         // 条目数
            for (int i = 0; i < e.length; i += 2) {
                // kb100034：直接取该物品独立 ItemDef 自己的 maxStack 数值
                Blocks.ItemDef d = hub.world.b.def(e[i]);
                putSlotOld(o, e[i], d.maxStack, e[i + 1]);
            }
            putShortBE(o, 0);                    // putShort(hotbarLen = 0)
            return o.toByteArray();
        }

        /** r45：0xb9 / SPECIAL_INVENTORY=0x00 —— 覆盖客户端内置快捷栏。
         *  照 Nukkit-Retro PlayerInventory.sendContents() 的 0.14 布局：
         *    slots = 36 真实格 + 9 dummy 空气格（PE 会「少显示 9 格」）
         *    hotbar[i] = i + 9（putShort(9) + 9×putInt BE）
         *  r46：真机「快捷栏全空」——hotbar 段若被客户端按 VarInt 读，
         *  putShort(9) 的首字节 00 会被当成 count=0，映射整个作废，客户端回退
         *  到 slots[0..8]，而 r45 只把物品放到了 slots[9..13] → 空。
         *  现在两处都放：slots[0..4]（直读前 9 格的路径）
         *                     slots[9..13]（hotbar=[9..17] 的路径）
         *  任一路径命中都有物品，不再赌客户端按哪种编码读 hotbar。
         *  表外 id 一律降级成空气，服主删物品表也不会下发不存在的东西。 */
        private byte[] inventoryContent(Conn c) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xb9);
            o.write(0x00);                       // SPECIAL_INVENTORY
            putShortBE(o, 45);                  // 36 + 9 dummy
            // kb100050：新玩家默认全空；kb100055：有存档则逐槽下发恢复的
            // 权威物品，slots[9..17]（hotbar 段 9..17 的映射路径）同步覆盖。
            for (int i = 0; i < 45; i++) {
                int id = c.invIds[i];
                if (i >= 9 && i < 18 && id <= 0) { id = c.hotbarIds[i - 9]; }
                putSlotOld(o, id, c.invCount[i], c.invDamage[i]);
            }
            putShortBE(o, 9);                   // hotbar 长度
            for (int i = 0; i < 9; i++) writeIntBE(o, 9 + i);
            return o.toByteArray();
        }

        /** v0.0.3b：Nukkit ContainerSetContentPacket 明定义了
         *  SPECIAL_INVENTORY=0x00 / SPECIAL_ARMOR=0x78 / SPECIAL_CREATIVE=0x79
         *  / SPECIAL_HOTBAR=0x7a / SPECIAL_FIXED_INVENTORY=0x7b。
         *  上一版只查了 Genisys 的 PHP（只到 0x79）就把 0x7a 判成「臆造」删掉，
         *  这个判断不准确：Nukkit Java 侧确有该窗口。Nukkit 业务代码虽从不主动
         *  发 0x7a，但客户端若认这个窗口，多发一份无害；按 Nukkit encode() 口径，
         *  非 INVENTORY 窗口尾部一律 putShort(0)（不写 hotbar 段）。 */
        private byte[] hotbarContent(Conn c) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xb9);
            o.write(0x7a);                       // SPECIAL_HOTBAR（Nukkit 常量）
            putShortBE(o, 9);                   // 9 格
            // kb100055：恢复的 9 格快捷栏，含 damage 变体
            for (int i = 0; i < 9; i++) putSlotOld(o, c.hotbarIds[i], c.hotbarCount[i], c.hotbarDamage[i]);
            putShortBE(o, 0);                   // 非 INVENTORY 窗口：hotbarLen=0
            return o.toByteArray();
        }

        /** v0.0.3b：Nukkit Player.doFirstSpawn() 发完 sendContents 还会
         *  sendArmorContents(this) —— 0xb9/0x78，4 个护甲槽 + putShort(0)。
         *  之前一个都不发，客户端护甲窗口未初始化。 */
        private byte[] armorContent() {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xb9);
            o.write(0x78);                       // SPECIAL_ARMOR
            putShortBE(o, 4);                   // 4 个护甲槽
            for (int i = 0; i < 4; i++) putSlotOld(o, 0, 0);
            putShortBE(o, 0);                   // 非 INVENTORY 窗口：hotbarLen=0
            return o.toByteArray();
        }

        /** 0xa7 MOB_EQUIPMENT：0.14 同代 Info.php 的字段顺序 ——
         *  longBE eid + putSlot(item) + byte slot + byte selectedSlot。
         *  v0.0.3：Genisys/Nukkit 的 PlayerInventory.sendHeldItem() 明文写
         *  给自己发时 eid=0；v0.0.2 写服务端 entityId，客户端按「别人的装备包」丢弃。
         *  v0.0.3b：Nukkit PlayerInventory 构造里 hotbar[i]=i，
         *  getHeldItemSlot() = hotbar[itemInHandIndex] = 0，于是
         *  MobEquipmentPacket.slot = 0、selectedSlot = 0。上一版写成 9
         *  （把「hotbar 段里的背包偏移」当成了 slot），超出 0..8 被客户端忽略
         *  → 0xb9 只更新背包 UI，HUD 快捷栏选中格始终不重画（真机截图全空框）。 */
        private byte[] mobEquipment(Conn c) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xa7);
            writeLong(o, 0L);                            // 自己：eid = 0（同代权威）
            // kb100055：新玩家空手；老玩家从 .dat 恢复的选中槽物品
            int sel = c.selectedSlot >= 0 && c.selectedSlot < 9 ? c.selectedSlot : 0;
            putSlotOld(o, c.hotbarIds[sel], c.hotbarCount[sel], c.hotbarDamage[sel]);
            o.write(0);                                  // slot = getHeldItemSlot() = 0（Nukkit）
            o.write(sel);                                // selectedSlot（恢复的选中格）
            return o.toByteArray();
        }

        /** 0xb7 CONTAINER_SET_SLOT：putByte(windowid) + putShort(slot)
         *  + putShort(hotbarSlot) + putSlot(item)。
         *  v0.0.3c：口径直接取「Genisys_0.14.3_补丁包 / PocketMending」里改过的
         *  PlayerInventory.sendSlot()（这两个 0.14.x 同代分支都改了同一处）：
         *      $pk->slot       = (int) $index;      // 单槽索引，不是 hotbar 数组
         *      $pk->hotbarSlot = 0;                 // 显式 0，原版靠 putShort(null) 隐式写 0
         *      $pk->item       = clone getItem($index);
         *  补丁注释写明旧版把 $pk->hotbar 数组写进单槽包是死代码，且复用 $index
         *  循环变量导致「物品栏乱跳」。PocketMending 又补了一句：创造模式下
         *  「隐藏物品写进槽后客户端界面仍是旧的」——**补发这一格即可**。
         *  这正是我们三轮真机「0xa7 手持已生效、HUD 九格仍空」的对症下药：
         *  不再指望 0xb9 的 hotbar 段去驱动 HUD，而是逐格用 0xb7 直接写槽。 */
        private byte[] containerSetSlot(Conn c, int slot, int id, int damage) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xb7);
            o.write(0x00);                               // windowid = SPECIAL_INVENTORY
            putShortBE(o, slot);                        // 单槽索引 0..8
            putShortBE(o, 0);                           // hotbarSlot：同代补丁显式 0
            putSlotOld(o, id,
                    slot >= 0 && slot < 9 ? c.hotbarCount[slot] : 64,
                    damage);                                // kb100055 变体 / kb100066 真实数量
            return o.toByteArray();
        }

        /** v0.0.3b：SPAWN 前窗口包，每会话只发一次（三条 SPAWN 路径共用）。 */
        private void sendContainersPreSpawn(java.util.List<byte[]> outs, Conn c) {
            if (c.preSpawnContainersSent) return;
            c.preSpawnContainersSent = true;
            sendContainers(outs, c);
        }

        /** v0.0.3b：窗口包集合，按 Nukkit 的 ContainerSetContentPacket 常量齐发：
         *  0x79 创造菜单 / 0x00 全量背包（hotbar 段 9..17）/ 0x78 护甲 / 0x7a 快捷栏。
         *  关键时序对齐 Nukkit：setGamemode() 在 PLAYER_SPAWN 之前发 0x79，
         *  doFirstSpawn() 在 PLAYER_SPAWN 之后再发一次 sendContents + 护甲。
         *  所以本方法在 SPAWN 前、SPAWN 后各调一次，HUD 初始化时就有物品，
         *  之后还能刷新；不带 0xa7/0xb7，避免把玩家自己切到的槽位拉回 0。 */
        private void sendContainers(java.util.List<byte[]> outs, Conn c) {
            // kb100020/21：一律走 sendBody（大包自动 encapSplit），
            // 否则超过 MTU 的 0x79 会被客户端整包丢弃。
            // kb100017：客户端 0xb9/0x00 handler 第一句就是 clearInventory(-1)，
            // 每 500ms 重发会把整容器（含 HUD 九格）推倒重建。SPAWN 后发一次即可。
            if (c.equipmentSent) return;
            // kb100066：Allow-survival-mode-to-have-all-items=true → 生存也下发全套
            // 0x79（41 项）；false 时生存不下发，只能靠破坏取物。创造模式恒发。
            if (cfg.gamemode != 0 || cfg.allowSurvivalAllItems)
                outs.addAll(sendBody(c, creativeContent())); // 0x79（服务端物品表，走 sendBody 自动分片）
            outs.addAll(sendBody(c, inventoryContent(c))); // 0x00（kb100055 恢复的 45 格）
            outs.addAll(sendBody(c, armorContent())); // 0x78
            // kb100055：快捷栏恢复走下面 9 个 0xb7 单槽包 + SPAWN 后 0xa7，
            // 不额外插 0x7a，保持既有四窗口下发序列不变。
            // v0.0.3c：窗口包之后紧跟 9 个单槽包。0xb7 是幂等的「写槽内容」，
            // 随每次窗口刷新重发无害；0xa7 会重置选中槽，绝不进这里。
            for (int i = 0; i < 9; i++)
                outs.addAll(sendBody(c, containerSetSlot(c, i, c.hotbarIds[i], c.hotbarDamage[i])));
        }

        /** SPAWN 之后只补一次 0xa7，定手持物品与选中格。 */
        private void sendInventories(java.util.List<byte[]> outs, Conn c) {
            sendContainers(outs, c);
            if (c.spawned && !c.equipmentSent) {
                outs.addAll(sendBody(c, mobEquipment(c)));    // 0xa7 手上物品 / 选中格
                c.equipmentSent = true;
            }
        }

        /** kb100021：创造菜单取服务端真实物品表顺序，不再与任何钦定快捷栏绑定。 */
        /** kb100021：创造菜单 = 服务端真实物品表。Blocks.known 是
         *  LinkedHashSet（air + blocks.properties 5 项 + items.properties 的 key），
         *  去掉 air 后按表顺序返回；服主改表即刻生效，不再编译期写死。 */
        private int[] creativeIds() {
            java.util.List<Integer> v = new ArrayList<Integer>();
            for (int id : hub.world.b.known)
                if (id > 0 && !Blocks.isStaticFluid(id)) v.add(id);
            int[] r = new int[v.size()];
            for (int i = 0; i < r.length; i++) r[i] = v.get(i);
            return r;
        }
        /** kb100053：raw slot 索引归一到 0..8 的 HUD 快捷栏。
         *  两种口径都见过：0..8 直读前 9 格，或 9..17 的 hotbar 偏移。 */
        private int hotbarIndex(int slot) {
            if (slot >= 0 && slot < 9) return slot;
            if (slot >= 9 && slot < 18) return slot - 9;
            return -1;
        }

        /** kb100053：上行 0xb7 CONTAINER_SET_SLOT —— 客户端从创造菜单取物 /
         *  写槽时上报自己的槽内容。0.14 布局与服务端下发一致：
         *    byte windowid / short slot / short hotbarSlot / putSlot(item)
         *  putSlot(item)：short id；id>0 再 byte count / short damage /
         *  LShort nbtLen=0。只记录 SPECIAL_INVENTORY 的快捷栏 9 格，不回包、
         *  不改客户端，作为 0xaa 只发 slot 时的服务端权威依据。 */
        private java.util.List<byte[]> onContainerSetSlot(Conn c, byte[] body) {
            if (!c.loggedIn || body.length < 8) return null;
            int window = body[1] & 0xff;
            int raw = ((body[2] & 0xff) << 8) | (body[3] & 0xff);
            int k = hotbarIndex(raw);
            if (window != 0x00 || k < 0) return null;
            int sid = ((body[6] & 0xff) << 8) | (body[7] & 0xff);
            int id = 0, damage = 0, count = 64;
            if (sid > 0 && hub.world.b.isKnown(sid)
                    && body.length >= 9 && (body[8] & 0xff) > 0) {
                id = sid;
                count = body[8] & 0xff;         // kb100066：客户端上报的真实堆叠数
                if (body.length >= 11) {
                    int d = ((body[9] & 0xff) << 8) | (body[10] & 0xff);
                    if (d >= 0 && d <= 15) damage = d;
                }
            }
            c.hotbarIds[k] = id;
            c.hotbarDamage[k] = damage;
            c.hotbarCount[k] = count;
            // kb100055：同一份写槽要进 45 格权威物品栏，退服才能保存下来。
            // raw 0..8 直接对应窗口槽 0..8；9..17 的 hotbar 偏移按同代口径映射到 9..17。
            int invSlot = raw < 45 ? raw : k;
            c.invIds[invSlot] = id;
            c.invDamage[invSlot] = damage;
            c.invCount[invSlot] = count;
            return null;
        }

        /** kb100055：上行 0xa7 MOB_EQUIPMENT 记录选中槽（尾部 byte slot + byte selectedSlot）。
         *  只记状态、不回包，进服下发手持时以这里为准。 */
        private java.util.List<byte[]> onMobEquipment(Conn c, byte[] body) {
            if (c.loggedIn && body.length >= 11) {
                int sel = body[body.length - 1] & 0xff;
                if (sel >= 0 && sel < 9) c.selectedSlot = sel;
            }
            return null;
        }

        /** kb100035：0xa2 LEVEL_EVENT_PACKET（0.14.3 唯一通用音效/事件通道）。
         *  short evid + 3×floatBE 坐标 + intBE data，共 19 字节。
         *  与客户端 LevelEventPacket::read 的 0x10/0x20×5 位序列、Genisys
         *  LevelEventPacket::encode 的 putShort+putFloat×3+putInt 逐项一致。 */
        private byte[] levelEvent(int evid, float x, float y, float z, int data) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xa2);
            putShortBE(o, evid);
            writeFloatBE(o, x); writeFloatBE(o, y); writeFloatBE(o, z);
            writeIntBE(o, data);
            return o.toByteArray();
        }
        /** kb100035：0xa3 BLOCK_EVENT_PACKET（音符盒 / 箱子开关）。
         *  客户端 BlockEventPacket::read 位序列 0x20×5，Genisys encode 为 5×putInt。 */
        private byte[] blockEvent(int x, int y, int z, int case1, int case2) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xa3);
            writeIntBE(o, x); writeIntBE(o, y); writeIntBE(o, z);
            writeIntBE(o, case1); writeIntBE(o, case2);
            return o.toByteArray();
        }
        /** kb100035：0xa4 ENTITY_EVENT_PACKET（实体动作 / 受伤等事件）。 */
        private byte[] entityEvent(long eid, int event) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xa4);
            writeIntBE(o, (int) (eid >>> 32)); writeIntBE(o, (int) eid);
            o.write(event & 0xff);
            return o.toByteArray();
        }
        /** kb100035：客户端上行 0xa2 —— 严格按 read() 布局解析、白名单校验，
         *  再重组转发给「除源会话外」的所有在线玩家，让其他人也听见该音效。
         *  源玩家自己本地已播放，不回显；畸形 / 未知 evid 直接丢弃。 */
        private java.util.List<byte[]> onLevelEvent(Conn c, byte[] body) {
            if (!c.loggedIn || body.length < 19) return null;
            int evid = ((body[1] & 0xff) << 8) | (body[2] & 0xff);
            float x = Float.intBitsToFloat(readIntBE(body, 3));
            float y = Float.intBitsToFloat(readIntBE(body, 7));
            float z = Float.intBitsToFloat(readIntBE(body, 11));
            int data = readIntBE(body, 15);
            if (!Sounds.isSoundEvent(evid)) return null;
            if (Float.isNaN(x) || Float.isInfinite(x)
                    || Float.isNaN(y) || Float.isInfinite(y)
                    || Float.isNaN(z) || Float.isInfinite(z)
                    || Math.abs(x) > 3e7f || Math.abs(z) > 3e7f
                    || y < -1024f || y > 1024f) return null;
            broadcastGameExcept(c, levelEvent(evid, x, y, z, data));
            return null;
        }
        /** kb100035：只发给除操作者外的在线玩家（操作者客户端本地已有音效）。 */
        private void broadcastGameExcept(Conn except, byte[] body) {
            for (Conn c : new ArrayList<Conn>(conns.values()))
                if (c != except && c.loggedIn && !c.dropped) sendTo(c, body);
        }

        /** 0x9f UPDATE_BLOCK（isBefore0150）：intBE 1 + intBE x + intBE z + byte y/id/meta。 */
        /** kb100052：网络包 heightMap 段 = 真实列顶高度。
         *  与 buildChunkNbt → gen.heightMap(toYMajor(col)) 同一口径，
         *  也对齐权威 Level.buildLegacyChunkPayload 的
         *  legacyChunk.getHeightMapArray()（256 字节，z*16+x）。
         *  旧版三处全写死 64，洞口/陡崖/树冠列顶不是 64 时客户端 sky light 全错。 */
        private byte[] networkHeightMap(byte[] col) {
            int[] hm = hub.world.gen.heightMap(World.toYMajor(col));
            byte[] out = new byte[256];
            for (int i = 0; i < 256; i++) out[i] = (byte) hm[i];
            return out;
        }

        private byte[] updateBlock(int x, int y, int z, int id, int data) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x9f);
            writeIntBE(o, 1);
            writeIntBE(o, x);
            writeIntBE(o, z);
            o.write(y & 0xff);
            o.write(id & 0xff);
            // kb100052：Nukkit UpdateBlockPacket.encode 的 (flags<<4)|blockData；
            // Level.setBlock(direct=true) → sendBlocks(..., FLAG_ALL_PRIORITY)。
            // 旧版写死 flags=0（FLAG_NONE），客户端不重算邻域光照，正是真机
            // 「敲一格之后洞口才渲染正确」所依赖的那次 relight 没在初次生效。
            // FLAG_ALL_PRIORITY = NEIGHBORS|NETWORK|PRIORITY = 0b1011。
            o.write(((0xB << 4) | (data & 0x0f)) & 0xff);
            return o.toByteArray();
        }

        /** kb100022：0x9c MOVE_ENTITY（同代 Genisys MoveEntityPacket::encode /
         *  Level.php:847 moveToSend 广播；客户端 LegacyClientNetworkHandler::
         *  handle(MoveEntityPacket) 按 eid 调 Level::getEntity 更新他人实体）。
         *  intBE count + 每条 [long eid, 6×floatBE x,y,z,yaw,headYaw,pitch]。
         *  kb100023：y 与 0x9d 同口径 = 脚底 + 眼高（Genisys Player.php:1724 /
         *  Entity.php:930 的 addEntityMovement 都传 $this->y + getEyeHeight()）；
         *  只有 0x96 AddPlayer 的 y 是脚底。朝向原序回显客户端上报值。 */
        private byte[] moveEntityBatch(java.util.List<Conn> list) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x9c);
            writeIntBE(o, list.size());
            for (Conn p : list) {
                writeLong(o, p.entityId);
                // kb100023：0x9c 的 y 也是眼高（Genisys Player.php:1724 /
                // Entity.php:930），与 0x9d 同口径；0x96 的 y 才是脚底。
                writeFloatBE(o, p.px); writeFloatBE(o, p.py + Physics.EYE); writeFloatBE(o, p.pz);
                writeFloatBE(o, p.rotA); writeFloatBE(o, p.rotB); writeFloatBE(o, p.rotC);
            }
            return o.toByteArray();
        }

        // ================= kb100081：Java Alpha ↔ PE 双向实体同步 =================
        /** 影子玩家：key 用 "?:<eid低位>"，与真实 UDP key（IP:端口）不冲突。
         *  UUID 与 PE 侧 fallback 口径一致（按名字 hash），避免 PlayerList 重复实体。 */
        Conn newJavaShadow(String name, long eid) {
            Conn c = new Conn(null, (int) (eid & 0xffffL));
            c.name = name;
            c.entityId = eid;
            long h = (long) name.hashCode() * 0x9E3779B97F4A7C15L ^ 0x5354415246414C4CL;
            c.uuidHi = h; c.uuidLo = h ^ 0xA5A5A5A5A5A5A5A5L;
            c.px = (float) hub.world.spawnX + 0.5f;
            c.py = (float) hub.world.spawnY;
            c.pz = (float) hub.world.spawnZ + 0.5f;
            c.loggedIn = true; c.javaShadow = true;
            conns.put(c.key, c);
            return c;
        }
        /** Alpha 进服：给所有在线 PE 客户端发 PlayerList + AddPlayer。 */
        void announceJavaPlayer(Conn shadow) {
            if (!cfg.playerSync || shadow == null) return;
            for (Conn o : new ArrayList<Conn>(conns.values()))
                if (!o.javaShadow && o.loggedIn && !o.dropped) {
                    sendTo(o, playerListAdd(shadow));
                    sendTo(o, addPlayer(shadow));
                }
        }
        /** Alpha 退服：撤掉 PE 侧实体并从会话表移除。 */
        void removeJavaPlayer(Conn shadow) {
            if (shadow == null) return;
            if (cfg.playerSync)
                for (Conn o : new ArrayList<Conn>(conns.values()))
                    if (!o.javaShadow && o.loggedIn && !o.dropped) {
                        sendTo(o, removePlayer(shadow));
                        sendTo(o, playerListRemove(shadow));
                    }
            conns.remove(shadow.key);
        }
        /** 把在线 PE 玩家 spawn 到一个新登录的 Alpha 客户端（0x14）。 */
        void announcePePlayersTo(JavaAlphaEndpoint.Client a) {
            if (!cfg.playerSync || a == null) return;
            for (Conn o : new ArrayList<Conn>(conns.values()))
                if (!o.javaShadow && o.loggedIn && !o.dropped)
                    a.sendSpawnPlayer(JavaAlphaEndpoint.peEid(o.entityId),
                            o.name, o.px, o.py, o.pz);
        }
        // =====================================================================

        /** kb100022：把权威位置立即同步给所有旁观者，不等下一次 /tp 或客户端轮询。
         *  kb100081：同时把 PE 玩家位置推给所有 Alpha 客户端（0x22）。 */
        private void syncEntityToOthers(Conn subject) {
            if (!cfg.playerSync || !subject.loggedIn) return;
            byte[] pk = moveEntityBatch(java.util.Collections.singletonList(subject));
            for (Conn o : new ArrayList<Conn>(conns.values()))
                if (o != subject && o.loggedIn && !o.dropped) sendTo(o, pk);
            if (hub.javaAlpha != null && !subject.javaShadow)
                hub.javaAlpha.broadcastTeleport(JavaAlphaEndpoint.peEid(subject.entityId),
                        subject.px, subject.py, subject.pz, null);
        }

        /** 0x93 TYPE_CHAT=1：byte type + BE-short source + BE-short message。 */
        private byte[] chat(String src, String msg) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x93); o.write(1);
            putString(o, src);
            putString(o, msg);
            return o.toByteArray();
        }

        /** r26：每秒清理两类僵尸会话。已登录按 session-timeout（0=不自动登出），
         *  半开会话固定 15s。客户端杀 APP / 切网络不发 0x15 也能清掉。 */
        void checkTimeouts(long loginIdleMs) {
            long now = System.currentTimeMillis();
            for (Conn c : new ArrayList<Conn>(conns.values())) {
                if (c.dropped) continue;
                long idle = now - c.lastSeen;
                if (c.loggedIn) {
                    if (loginIdleMs > 0 && idle > loginIdleMs) {
                        status("[会话] " + c.key + " 超过 " + (loginIdleMs / 1000)
                                + "s 无上行，自动登出");
                        dropConn(c);
                    }
                } else if (idle > HANDSHAKE_TIMEOUT_MS) {
                    dropConn(c, true);
                }
            }
        }

        /** r12 / r27：指定玩家传送（/tp <玩家> x y z），同时重置区块窗口。 */
        boolean udpTeleport(String name, float x, float y, float z) {
            for (Conn c : new ArrayList<Conn>(conns.values())) {
                if (!c.loggedIn || c.dropped || !name.equalsIgnoreCase(c.name)) continue;
                syncToOthers(c, teleportConn(c, x, y, z));
                return true;
            }
            return false;
        }

        /** r47：/tp <玩家A> <玩家B> —— 取 B 的当前坐标给 A 用，走同一套 teleportConn。 */
        float[] udpPosition(String name) {
            for (Conn c : new ArrayList<Conn>(conns.values())) {
                if (!c.loggedIn || c.dropped || !name.equalsIgnoreCase(c.name)) continue;
                return new float[]{c.px, c.py, c.pz};
            }
            return null;
        }

        /** r27：传送后服务端必须同步「所在区块」并重建下发队列。
         *  旧实现只发 MovePlayer，服务端仍认为玩家在旧区块；客户端被拉到
         *  远处后只能等旧队列（以出发点为中心的几百个区块）慢慢发完，
         *  于是脚下空白、远处不渲染，还被持续洪泛到卡成 PPT。 */
        private byte[] teleportConn(Conn c, float x, float y, float z) {
            c.px = x; c.py = y; c.pz = z;
            resetPhysics(c);                 // v0.0.2：传送后不继承旧 vy / 飞行豁免
            int ncx = (int) Math.floor(x / 16.0), ncz = (int) Math.floor(z / 16.0);
            c.chunkCX = ncx; c.chunkCZ = ncz;
            c.lastChunkRequeue = System.currentTimeMillis();
            queueChunks(c, ncx, ncz, c.chunkRadius, true);
            byte[] mv = movePlayer(c, x, y, z);
            sendTo(c, mv);
            hub.world.savePosition(c.name, x, y, z, c.health);
            return mv;
        }

        /** r47：UDP 侧旁观者同步。onClientMove 早就把玩家移动转发给其他人，
         *  但 /tp 以前只给被传送者本人发 MovePlayer —— 别人屏幕上他还站在原地，
         *  要等他自己下一次上报才纠正。单人传送时把同一份包转给其他在线 PE 玩家。 */
        private void syncToOthers(Conn subject, byte[] mv) {
            if (!cfg.playerSync || mv == null) return;
            // kb100022：/tp、重生、重力纠正同样走 0x9c，旁观者立即看到新位置
            syncEntityToOthers(subject);
        }

        private java.util.List<byte[]> onBatch(Conn c, byte[] body) {
            java.util.List<byte[]> outs = new ArrayList<byte[]>();
            if (body.length < 5) return outs;
            int total = readIntBE(body, 1);
            int end = Math.min(body.length, 5 + Math.max(0, total));
            byte[] comp = java.util.Arrays.copyOfRange(body, 5, end);
            byte[] pay = tryInflate(comp);
            if (pay == null) pay = comp;                   // 兼容未压缩
            int off = 0;
            while (off + 4 <= pay.length) {
                int n = readIntBE(pay, off); off += 4;
                if (n <= 0 || off + n > pay.length) break;
                byte[] sub = java.util.Arrays.copyOfRange(pay, off, off + n);
                off += n;
                java.util.List<byte[]> r = onEncapsulated(c, sub);
                if (r != null) outs.addAll(r);
            }
            return outs;
        }

        /** 先按 zlib（带 0x78 头）解，再按 raw deflate 解；都失败返回 null。 */
        private static byte[] tryInflate(byte[] b) {
            for (boolean nowrap : new boolean[]{false, true}) {
                try {
                    java.util.zip.Inflater inf = new java.util.zip.Inflater(nowrap);
                    inf.setInput(b);
                    byte[] tmp = new byte[8192];
                    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
                    int guard = 0;
                    while (!inf.finished() && guard++ < 4096) {
                        int n = inf.inflate(tmp);
                        if (n == 0) break;
                        o.write(tmp, 0, n);
                    }
                    inf.end();
                    if (o.size() > 0) return o.toByteArray();
                } catch (Exception ignored) {}
            }
            return null;
        }

        /** 0x8f 登录：取用户名 / 协议 / 真实 UUID / 真实皮肤，按 0.14.3 推荐序列回包。 */
        private java.util.List<byte[]> onLogin(Conn c, byte[] body) {
            LoginIdentity id = parseLoginIdentity(body, cfg.skinForceOpaque);
            String name = (id.name != null) ? id.name : extractDisplayName(body);
            int protocol = readProtocol(body);
            if (protocol != PROTOCOL && protocol != 0) {
                status("[会话] " + c.key + " 登录协议=" + protocol + "（期望 " + PROTOCOL + "）");
            }
            // r26：同一会话重发 0x8f（RakNet 重传 / 客户端重试）幂等，
            // 不重复计数、不重复广播入服提示、不重复恢复位置。
            if (c.loggedIn && !c.dropped) return null;
            // kb100037：登录即查根目录封禁表。ID 封禁优先，其次 IP 封禁；
            // 有原因发「原因: ...」，无原因发用户钦定的短句。0x91 会显示断开屏。
            String br = hub.bans.reasonForId(name);
            if (br != null) return one(encap(c, disconnect(
                    br.isEmpty() ? "你已被封禁" : "你已被封禁，原因: " + br)));
            String ipr = hub.bans.reasonForIp(ipOf(c));
            if (ipr != null) return one(encap(c, disconnect(
                    ipr.isEmpty() ? "你IP已被封禁" : "你IP已被封禁，原因: " + ipr)));
            // r26：同名重连（换了源端口）先静默顶掉旧会话，再判满员；
            // 否则旧会话占着名额，重连会被误判「服务器已满」且入服提示不广播。
            for (Conn o : new ArrayList<Conn>(conns.values())) {
                if (o != c && !o.dropped && o.loggedIn
                        && name.equalsIgnoreCase(o.name)) dropConn(o, true);
            }
            if (onlineCount() >= cfg.maxPlayers) {
                return one(encap(c, disconnect("服务器已满 (" + cfg.maxPlayers + ")")));
            }
            c.name = name;
            c.loggedIn = true;
            // kb100041：新玩家权威位置先落在出生点（有存档再由 onUdpJoin 覆盖）。
            // 旧版默认 0,0,0 → 客户端第一帧 0x9d 之前的破坏/放置必被 16 格
            // 防作弊拒绝，旁观者 0x9c 也会把人同步到世界原点。
            // kb100055：b1.7.3 实体落点 = 世界出生点方块中心 (x+0.5, 64, z+0.5)，
            // 世界出生点仍唯一来自 level.dat 的 SpawnX/Y/Z，由重力落地。
            c.px = (float) hub.world.spawnX + 0.5f;
            c.py = (float) hub.world.spawnY;
            c.pz = (float) hub.world.spawnZ + 0.5f;
            c.entityId = cfg.entityId >= 0 ? cfg.entityId
                    : nextEntityId.getAndIncrement();
            // r14：UUID 必须与客户端 LoginPacket 一致，否则客户端会把 PlayerList
            // 条目当成另一个玩家实体渲染 → 多出一个漆黑实体 / 双方都不显示。
            if (id.hasUuid) {
                c.uuidHi = id.uuidHi; c.uuidLo = id.uuidLo;
            } else {
                long h = (long) name.hashCode() * 0x9E3779B97F4A7C15L ^ 0x5354415246414C4CL;
                c.uuidHi = h; c.uuidLo = h ^ 0xA5A5A5A5A5A5A5A5L;
            }
            c.skinModel = id.model;
            c.skinData = id.skin;
            c.skinSource = id.source;
            if (cfg.useClientSkin && c.skinData == null) {
                c.skinData = fallbackSkin(); c.skinSource = "fallback";
            } else if (!cfg.useClientSkin) {
                c.skinData = null; c.skinSource = "disabled(use-client-skin=0)";
            }
            status("[皮肤] " + name + " 来源=" + c.skinSource
                    + " model=" + c.skinModel
                    + " 字节=" + (c.skinData == null ? 0 : c.skinData.length)
                    + " alpha=" + (cfg.skinForceOpaque ? "强制不透明" : "原样透传")
                    + " uuid真实=" + id.hasUuid);
            c.chunkRadius = Math.max(5, Math.min(16, cfg.chunkRadius));
            String joinMsg = onUdpJoin(name, c);

            java.util.List<byte[]> outs = new ArrayList<byte[]>();
            // WikiVG「Pocket Edition Login」0.14.3 推荐序列
            outs.add(encap(c, playStatus(0)));                       // 0x90 LOGIN_SUCCESS
            // r11：两条 MovePlayer 的 eid 必须与 StartGame / PlayerList /
            // AddPlayer 完全一致；r9 之前这里写死 cfg.entityId=-1，客户端会多出
            // 一个 ID=-1 的无主黑影实体。
            outs.add(encap(c, movePlayer(c, c.px, c.py, c.pz)));
            outs.add(encap(c, startGame(c)));                        // 0x95（含创造模式）
            outs.add(encap(c, setSpawn(hub.world.spawnX, hub.world.spawnY,
                    hub.world.spawnZ)));                          // 0xb1：b1.7.3 spawn
            outs.add(encap(c, movePlayer(c, c.px, c.py, c.pz)));
            outs.add(encap(c, setTime(cfg.worldTime)));              // 0x94
            outs.add(encap(c, adventureSettings(c)));                // 0xbc（飞行 / 建造权限）
            outs.add(encap(c, respawn()));                           // 0xb3
            // v0.0.3b：Nukkit setGamemode() 在 PLAYER_SPAWN 之前就发创造菜单，
            // HUD 快捷栏在收到 PlayStatus(3) 时按已有 inventory 快照初始化。
            // 只在 SPAWN 之后发 0xb9 的话，HUD 先用空快照建好，后续 0xb9 只刷新
            // 背包容器（背包 UI 能看到物品），HUD 九格永远空 —— 正是真机截图。
            sendContainersPreSpawn(outs, c);                       // SPAWN 前一份
            if (cfg.extraPackets) {
                outs.add(encap(c, setHealth(20)));                   // 0xb0 满血
                outs.add(encap(c, setDifficulty(cfg.difficulty)));   // 0xc0
                // r16：不再自作主张发进服欢迎语，客户端可见的入服文字只有 join.message 一条
                // r50 的旧结论「SPAWN 前 0xb9 会被整包吞掉」只针对背包容器；
                // HUD 快照恰恰要在 SPAWN 前就填好，故上面先发一份，SPAWN 后再补一份。
            }
            // r18：Nukkit processLogin:4666-4670 无条件发 sendAttributes() / sendData(this)。
            // 之前只给「其他玩家」发 SetEntityData，客户端**自己**的实体数据/属性从未下发 →
            // 本地玩家实体没创建，生成界面一直等。两个包 ID 见 Network.java:1318/1332
            // （0.14 翻译表 UPDATE_ATTRIBUTES=0xa6 / SET_ENTITY_DATA=0xad）。
            outs.add(encap(c, updateAttributes(c)));                 // 0xa6
            outs.add(encap(c, setEntityData(c)));                    // 0xad 给本地玩家自己

            // ---- r9：玩家实体同步（Nukkit EntityHuman.spawnTo / doFirstSpawn）----
            if (cfg.playerSync) {
                for (Conn o : new ArrayList<Conn>(conns.values())) {
                    if (!o.loggedIn) continue;
                    outs.addAll(sendGame(c, playerListAdd(o)));
                    if (o != c) outs.addAll(sendGame(c, addPlayer(o)));
                }
                outs.addAll(sendGame(c, setEntityData(c)));
                for (Conn o : new ArrayList<Conn>(conns.values())) {
                    if (o != c && o.loggedIn) {
                        sendTo(o, playerListAdd(c));
                        sendTo(o, addPlayer(c));
                    }
                }
                // kb100081：新 PE 玩家 spawn 给所有 Alpha 客户端（0x14）
                if (hub.javaAlpha != null)
                    hub.javaAlpha.broadcastSpawn(JavaAlphaEndpoint.peEid(c.entityId),
                            c.name, c.px, c.py, c.pz, null);
                // kb100022：AddPlayer 之后立刻补一份全量 0x9c，新玩家进服第一帧
                // 就按各在线玩家的权威坐标摆位，不用等对方下一次上行 0x9d。
                java.util.List<Conn> others = new ArrayList<Conn>();
                for (Conn o : new ArrayList<Conn>(conns.values()))
                    if (o != c && o.loggedIn && !o.dropped) others.add(o);
                if (!others.isEmpty()) outs.addAll(sendGame(c, moveEntityBatch(others)));
                if (cfg.debugUdp)
                    log("[玩家] " + name + " 实体同步：eid=" + c.entityId
                            + " 在线=" + onlineCount() + " 位置包=" + others.size());
            }

            // ---- r17：登录帧一次性把半径内所有区块发完，再发 PLAYER_SPAWN ----
            // 之前只发 25/121，剩 96 个要等「客户端后续 Frame Set」才补；但客户端
            // 卡在「生成地形中」时根本不会发 MovePlayer / 任何上行包 → 互等死锁。
            // 而 0xc8 到达时又因 c.spawned=true + radius 相同被门禁挡掉，一个都不补。
            // v0.0.2g：出生点按 b1.7.3 求解后可能不在 (0,0)。旧版这里写死
            // queueChunks(c,0,0,...)，玩家被放到出生点坐标后脚下区块根本
            // 不在队列里 → 客户端卡「生成地形中」且不发 0x9d → 互等死锁（死区块）。
            int pcx = (int) Math.floor(c.px / 16.0), pcz = (int) Math.floor(c.pz / 16.0);
            c.chunkCX = pcx; c.chunkCZ = pcz;
            c.lastChunkRequeue = System.currentTimeMillis();
            queueChunks(c, pcx, pcz, c.chunkRadius, true);   // 强制整窗重排
            int sent = 0;
            if (cfg.pushOnLogin) {
                outs.add(encap(c, chunkRadiusUpdate(c.chunkRadius)));  // 0xc9
                sent = drainChunks(c, outs, Integer.MAX_VALUE);        // 全发，不留尾巴
                outs.add(encap(c, setTime(cfg.worldTime)));
                outs.add(encap(c, playStatus(3)));                   // 区块之后才 SPAWN
                c.spawned = true;
                // r50：背包 UI 此刻才初始化，创造菜单 + 快捷栏 + 手持包在这里下发。
                sendInventories(outs, c);
                // r18：公网丢包时 PlayStatus(3) 丢了客户端就永远停「生成地形中」。
                // Nukkit doFirstSpawn / teleport 本来也发多次，这里再补 2 次。
                c.spawnResend = 3;
                c.lastSpawnAt = System.currentTimeMillis();
            }
            status("[会话] " + c.key + " → " + name + " 登录完成（协议 " + protocol
                    + "），已发 StartGame" + (cfg.pushOnLogin
                    ? " + " + sent + " 个压缩区块 + PLAYER_SPAWN（排队 "
                      + c.pendingChunks.size() + " 个待补）" : "，等待 0xc8 后推区块"));
            status("[协议] 当前参数：layout=" + cfg.packetLayout
                    + " | gamemode=" + cfg.gamemode + "(" + gamemodeName(cfg.gamemode) + ")"
                    + " | chunk-format=" + cfg.chunkFormat
                    + " | len-prefix=" + cfg.chunkLengthPrefix
                    + " | order-byte=" + (cfg.chunkOrderByte ? 1 : 0)
                    + " | entity-id=" + cfg.entityId
                    + " | difficulty=" + cfg.difficulty
                    + " | flight=" + (cfg.allowFlight ? 1 : 0)
                    + " | push-on-login=" + (cfg.pushOnLogin ? 1 : 0)
                    + " | wrapper-8e=" + (cfg.wrapper8e ? 1 : 0)
                    + " | chunk-radius=" + cfg.chunkRadius
                    + " | player-sync=" + (cfg.playerSync ? 1 : 0)
                    + " | use-client-skin=" + (cfg.useClientSkin ? 1 : 0)
                    + " | skin-force-opaque=" + (cfg.skinForceOpaque ? 1 : 0));
            // r16：入服提示只有 join.message 这一条，且必须真正送到 PE 客户端。
            // 之前只走 hub.broadcast（TCP 文本会话 + 控制台），PE 玩家一条都收不到。
            // 给新玩家自己随登录序列一起发（此时 StartGame 已在 outs 里），
            // 给已在线的 PE 玩家单独发，避免先于登录包到达被客户端丢弃。
            if (joinMsg != null) {
                byte[] jp = text(joinMsg);
                outs.add(encap(c, jp));
                for (Conn o : new ArrayList<Conn>(conns.values()))
                    if (o != c && o.loggedIn) sendTo(o, jp);
                hub.broadcast(joinMsg);        // TCP 会话 + 控制台（同一条文案）
            }
            return outs;
        }

        /** r27：按玩家「当前所在区块」重建下发队列。
         *  旧实现只把新半径内未发过的区块 append 到队尾：/tp 到远处或长距离
         *  移动后，队头仍压着出发点的几百个旧区块，脚下区块排在最后 →
         *  客户端「更远的区块不渲染」；且 sentChunks 只增不减，长期跑无限膨胀。
         *  现在丢弃视距外的陈旧排队项（释放占位以便回头重发），整队按
         *  离当前中心的距离重排，保证先收到脚下能立刻渲染的区块。 */
        private void queueChunks(Conn c, int cx, int cz, int r) {
            queueChunks(c, cx, cz, r, false);
        }

        /** v0.0.2g：force=true 用于登录 / 传送 / 重生 / 0xc8 这类「客户端换了
         *  世界窗口」的时刻。旧版只靠 sentChunks 去重：第二次排同一个窗口时
         *  所有 key 都已命中，cand 为空、pendingChunks 被 clear → 一个区块都不发，
         *  真机表现就是传送回出生点、/tp 回原地、重复 0xc8 之后脚下整片空白（死区块）。 */
        private void queueChunks(Conn c, int cx, int cz, int r, boolean force) {
            r = Math.max(1, Math.min(16, r));
            java.util.List<long[]> cand = new ArrayList<long[]>();
            synchronized (c.pendingChunks) {
                if (force) {
                    // 释放当前窗口的「已发」标记，整窗重新排队；旧残留一起清掉，
                    // 避免同一区块在 cand 里出现两次。
                    c.pendingChunks.clear();
                    java.util.Iterator<Long> fit = c.sentChunks.iterator();
                    while (fit.hasNext()) {
                        long k = fit.next();
                        int x = (int) (k >> 32), z = (int) k;
                        if (Math.abs((long) x - cx) <= r + 1
                                && Math.abs((long) z - cz) <= r + 1) fit.remove();
                    }
                }
                for (long[] e : c.pendingChunks) {
                    long dx = (long) e[0] - cx, dz = (long) e[1] - cz;
                    if (Math.abs(dx) <= r + 1 && Math.abs(dz) <= r + 1) {
                        cand.add(new long[]{e[0], e[1], dx * dx + dz * dz});
                    } else {
                        c.sentChunks.remove(((long) e[0] << 32) ^ (e[1] & 0xffffffffL));
                    }
                }
                // 窗口化 sentChunks：离开视距的区块不再占位，回头可重发。
                java.util.Iterator<Long> it = c.sentChunks.iterator();
                while (it.hasNext()) {
                    long k = it.next();
                    int x = (int) (k >> 32), z = (int) k;
                    if (Math.abs((long) x - cx) > r + 2
                            || Math.abs((long) z - cz) > r + 2) it.remove();
                }
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        int x = cx + dx, z = cz + dz;
                        long key = ((long) x << 32) ^ (z & 0xffffffffL);
                        if (c.sentChunks.add(key))
                            cand.add(new long[]{x, z,
                                    (long) dx * dx + (long) dz * dz});
                    }
                }
                // kb100036：近窗补发。0xbf 是独立的 0x92 压缩 Batch，83204 字节
                // 的 layered payload 要拆成十几个 RELIABLE 分片；公网只要丢一片、
                // 重传额度耗尽，客户端这一格就永远空白，而 sentChunks 仍标着
                // 「已发」不会重排。这里对脚下 5×5、超过 10s 没再确认过的区块
                // 重新入队（重刷时间戳，防止每 250ms 重排造成洪泛）。
                long now36 = System.currentTimeMillis();
                java.util.Set<Long> candKeys = new java.util.HashSet<Long>();
                for (long[] e : cand)
                    candKeys.add(((long) e[0] << 32) ^ (e[1] & 0xffffffffL));
                for (int dx = -2; dx <= 2; dx++)
                    for (int dz = -2; dz <= 2; dz++) {
                        int x = cx + dx, z = cz + dz;
                        long k = ((long) x << 32) ^ (z & 0xffffffffL);
                        if (!c.sentChunks.contains(k) || !candKeys.add(k)) continue;
                        Long t = c.chunkSentAt.get(k);
                        if (t == null || now36 - t < 10000L) continue;
                        c.chunkSentAt.put(k, now36);
                        cand.add(new long[]{x, z, 0L});   // 脚下优先
                    }
                java.util.Collections.sort(cand, new java.util.Comparator<long[]>() {
                    public int compare(long[] a, long[] b) {
                        return Long.compare(a[2], b[2]);
                    }
                });
                c.pendingChunks.clear();
                for (long[] e : cand)
                    c.pendingChunks.add(new long[]{e[0], e[1]});
            }
        }

        /** 从队列里最多取 max 个，每个独立 0x92 压缩 Batch。返回实际发出数。 */
        private int drainChunks(Conn c, java.util.List<byte[]> outs, int max) {
            java.util.List<long[]> take = new ArrayList<long[]>();
            synchronized (c.pendingChunks) {
                while (take.size() < max) {
                    long[] e = c.pendingChunks.poll();
                    if (e == null) break;
                    take.add(e);
                }
            }
            int sent = 0;
            for (long[] e : take) {
                try {
                    // v0.0.2g：超远 /tp（1e9 级）或异常列生成失败时，旧版异常
                    // 直接冒泡到 20TPS 主循环 → 后续待补区块全部停摆（死区块）。
                    // 这里跳过坏块并记日志，队列继续往下走；不把坏块重新入队
                    // 以免每 tick 重试同一个坐标把服拖死。
                    outs.addAll(sendBody(c, batch(fullChunk((int) e[0], (int) e[1]))));
                    sent++;
                    long k36 = World.key((int) e[0], (int) e[1]);
                    c.chunkSentAt.put(k36, System.currentTimeMillis());
                    c.chunkRetries.remove(k36);
                } catch (Throwable t) {
                    long k36 = World.key((int) e[0], (int) e[1]);
                    int n36 = c.chunkRetries.containsKey(k36)
                            ? c.chunkRetries.get(k36) : 0;
                    log("[区块] ✗ 坏区块 (" + e[0] + "," + e[1] + ") 第 "
                            + (n36 + 1) + " 次：" + t);
                    // kb100036：回退「已发」占位，否则这个坐标永远不会再排队。
                    c.sentChunks.remove(k36);
                    if (n36 < 3) {
                        c.chunkRetries.put(k36, n36 + 1);
                        synchronized (c.pendingChunks) {
                            c.pendingChunks.add(new long[]{e[0], e[1]});
                        }
                    } else {
                        c.chunkRetries.remove(k36);
                        log("[区块] ✗ 区块 (" + e[0] + "," + e[1] + ") 连续失败，停止重试");
                    }
                }
            }
            return sent;
        }

        /** 0x9d 客户端上报位置：碰撞箱 / 重力校验 → 更新所在区块、排新区块、转发。 */
        private java.util.List<byte[]> onClientMove(Conn c, byte[] body) {
            java.util.List<byte[]> outs = new ArrayList<byte[]>();
            try {
                if (!modern() && body.length >= 21) {   // 0.14 大端布局
                    int bx = ((body[9] & 0xff) << 24) | ((body[10] & 0xff) << 16)
                           | ((body[11] & 0xff) << 8) | (body[12] & 0xff);
                    int bz = ((body[17] & 0xff) << 24) | ((body[18] & 0xff) << 16)
                           | ((body[19] & 0xff) << 8) | (body[20] & 0xff);
                    int by = ((body[13] & 0xff) << 24) | ((body[14] & 0xff) << 16)
                           | ((body[15] & 0xff) << 8) | (body[16] & 0xff);
                    // kb100023：客户端 0x9d 上报的 y 是眼高（脚底+1.62）。
                    // 旧版直接当脚底存进 c.py → 碰撞检查的方块层整体抬高 1.62 格，
                    // 头顶平台/陡坡处凭空撞墙（权威停滞 → 纠正包拉回 = 特定区域回弹），
                    // 而 1 格台阶反而放行。先减眼高，服务端权威统一为脚底口径。
                    float x = Float.intBitsToFloat(bx), y = Float.intBitsToFloat(by) - Physics.EYE,
                          z = Float.intBitsToFloat(bz);
                    if (!Float.isNaN(x) && !Float.isNaN(y) && !Float.isNaN(z)
                            && Math.abs(x) < 3e7f && Math.abs(y) < 3e7f && Math.abs(z) < 3e7f) {
                        // v0.0.2b：先记下这一帧的视角，任何权威纠正都原序回显
                        if (body.length >= 33) {
                            c.rotA = Physics.beFloat(body, 21);
                            c.rotB = Physics.beFloat(body, 25);
                            c.rotC = Physics.beFloat(body, 29);
                        }
                        if (!c.physReady) initPhysics(c, outs);
                        World w = hub.world;
                        float ox = c.px, oy = c.py, oz = c.pz;
                        // 起点嵌在方块里（tp / 重生 / 旧存档）先抬到该列顶面，
                        // 否则逐轴投影每一步都撞，玩家会被原地钉死。
                        // v0.0.2d：客户端上报只是「期望位置」，服务端逐轴投影到合法位置
                        // v0.0.2e：起点嵌墙由 resolve 自愈（采信合法目标 / pushOut），
                        // 这里不再只抬 Y 就把人留在非法水平位置上。
                        float[] r = Physics.resolve(w, ox, oy, oz, x, y, z);
                        // 落地精确吸附：向下推进停在方块上方 0.0x 格时钉到顶面
                        float g = Physics.groundTop(w, r[0], r[2], r[1]);
                        if (r[1] < g && g - r[1] <= 0.5f) r[1] = g;
                        boolean diverged = Math.abs(r[0] - x) > Physics.SNAP
                                || Math.abs(r[1] - y) > Physics.SNAP
                                || Math.abs(r[2] - z) > Physics.SNAP;
                        c.px = r[0]; c.py = r[1]; c.pz = r[2];
                        if (diverged) {
                            long now = System.currentTimeMillis();
                            if (now - c.lastPhysCorrectMs >= Physics.CORRECT_HIT_MS) {
                                c.lastPhysCorrectMs = now;
                                outs.add(encap(c, movePlayer(c, r[0], r[1], r[2])));
                                if (cfg.debugUdp)
                                    status("[物理] " + c.name + " 投影纠正 → ("
                                            + r[0] + "," + r[1] + "," + r[2] + ")");
                            }
                        }
                        updateGravity(c, r[1] - oy,
                                body.length >= 35 ? (body[34] & 0xff) != 0 : true);
                        int ncx = (int) Math.floor(r[0] / 16.0), ncz = (int) Math.floor(r[2] / 16.0);
                        if (ncx != c.chunkCX || ncz != c.chunkCZ) {
                            c.chunkCX = ncx; c.chunkCZ = ncz;
                            long now = System.currentTimeMillis();
                            // r27：20Hz 移动包不要每跨一格都重建几百项队列；
                            // 队列空了（脚下已渲染完）或距上次 >250ms 才重排。
                            if (c.pendingChunks.isEmpty()
                                    || now - c.lastChunkRequeue >= 250) {
                                queueChunks(c, ncx, ncz, c.chunkRadius);
                                c.lastChunkRequeue = now;
                                if (cfg.debugUdp)
                                    log("[区块] " + c.key + " → chunk(" + ncx + "," + ncz
                                            + ")，排队 " + c.pendingChunks.size() + " 个");
                            }
                        }
                        // kb100022：旁观者用 0x9c MOVE_ENTITY 收权威位置，每帧立即同步。
                        // 旧版把上行 0x9d 改 eid 后原样转发：客户端 MovePlayer 通道只按
                        // mode/眼高处理自己，别人屏幕上的实体停在 AddPlayer 的初始位置。
                        syncEntityToOthers(c);
                    }
                }
            } catch (Exception ignored) {}
            // r27：不再由上行移动包补区块，统一交给 20TPS 主循环限速下发。
            return outs;
        }

        // ---- v0.0.2：服务端权威物理 ----

        /** 首次 0x9d / 旧存档恢复：按权威位置落地，嵌在方块里就抬到该列顶面。 */
        private void initPhysics(Conn c, java.util.List<byte[]> outs) {
            c.physReady = true;
            c.vy = 0f; c.hover = 0; c.lastPhysCorrectMs = 0L;
            World w = hub.world;
            float g0 = Physics.groundTop(w, c.px, c.pz, c.py);
            boolean deep = c.py < g0 - Physics.SNAP;      // 真嵌进方块里（微陷静默）
            if (deep || Physics.collides(w, c.px, c.py, c.pz)) {
                c.py = g0;
                if (deep) outs.add(encap(c, movePlayer(c, c.px, c.py, c.pz)));
                // 微陷：只把权威位置规范到地表，不下发包，避免落地抽一下
            }
            float g = Physics.groundTop(w, c.px, c.pz, c.py);
            c.onGround = c.py <= g + Physics.GROUND_EPS;
            c.flying = !c.onGround && cfg.gamemode == 1 && cfg.allowFlight;
        }

        /** 传送 / 重生后重置：创造模式给飞行宽限，/tp 到 1e9 高空不会被拽下来。 */
        private void resetPhysics(Conn c) {
            c.physReady = true; c.vy = 0f; c.hover = 0; c.onGround = false;
            c.flying = (cfg.gamemode == 1 && cfg.allowFlight);
            c.lastPhysCorrectMs = System.currentTimeMillis();
        }

        /** 由上行包更新 vy / onGround / 创造飞行豁免。 */
        private void updateGravity(Conn c, float dy, boolean clientGround) {
            float g = Physics.groundTop(hub.world, c.px, c.pz, c.py);
            if (c.py <= g + Physics.GROUND_EPS) {       // 落地
                c.onGround = true; c.vy = 0f; c.flying = false; c.hover = 0;
                return;
            }
            c.onGround = false;
            boolean canFly = cfg.gamemode == 1 && cfg.allowFlight;
            if (dy > 0.015f) {                          // 起跳 / 上升
                c.vy = Math.max(c.vy, Physics.JUMP);
                if (canFly && !clientGround) c.flying = true;
                c.hover = 0;
            } else if (dy < -0.015f) {                  // 下落
                c.vy = Math.min(c.vy, dy);
                if (dy < -0.05f) c.flying = false;
                c.hover = 0;
            } else {                                    // 悬空
                c.hover++;
                if (canFly && !clientGround && c.hover > 3) c.flying = true;
            }
        }

        /** 20TPS：推进服务端重力预测，只在「悬空 / 爬升过头」时下发权威纠正。 */
        void physicsTick() {
            if (hub == null || hub.world == null) return;
            // v0.0.2d：创造模式（允许飞行）服务端完全不接管重力，交给客户端
            // 本地物理。旧版靠 c.flying 状态机，一旦 onGround 字段读法与真机
            // 不符就恒为 false，会把创造玩家从地形顶面一路往下拽 →「会掉下去」。
            if (cfg.gamemode == 1 && cfg.allowFlight) return;
            long now = System.currentTimeMillis();
            for (Conn c : new ArrayList<Conn>(conns.values())) {
                if (!c.loggedIn || c.dropped || !c.physReady || c.flying) continue;
                float g = Physics.groundTop(hub.world, c.px, c.pz, c.py);
                if (c.py <= g + Physics.GROUND_EPS) {
                    c.onGround = true; c.vy = 0f; c.hover = 0;
                    // v0.0.2d：无实心列时 groundTop 返回脚底自身，不会把人拽向 y=1
                    if (c.py < g && g - c.py > Physics.SNAP
                            && now - c.lastPhysCorrectMs >= Physics.CORRECT_MS) {
                        c.lastPhysCorrectMs = now;
                        c.py = g;
                        byte[] mv = movePlayer(c, c.px, g, c.pz);
                        sendTo(c, mv); syncToOthers(c, mv);
                    } else if (c.py < g) {
                        c.py = g;   // 微陷静默规范，不抽搐
                    }
                    continue;
                }
                c.onGround = false;
                c.vy = Math.max(-Physics.TERMINAL,
                        (c.vy - Physics.GRAVITY) * Physics.DRAG);
                float pred = c.py + c.vy;
                if (pred <= g) { pred = g; c.vy = 0f; c.onGround = true; }
                if (c.py - pred > Physics.CORRECT_GAP
                        && now - c.lastPhysCorrectMs >= Physics.CORRECT_MS) {
                    c.lastPhysCorrectMs = now;
                    c.py = pred;
                    byte[] mv = movePlayer(c, c.px, pred, c.pz);
                    sendTo(c, mv);
                    syncToOthers(c, mv);
                    if (cfg.debugUdp)
                        status("[物理] " + c.name + " 重力纠正 y=" + pred + " 地面=" + g);
                }
            }
        }

        /** 推 (2r+1)² 个区块，每个独立 0x92 压缩 Batch；小包不分片（保留作回退）。 */
        private int pushSpawnChunks(Conn c, java.util.List<byte[]> outs, int r) {
            int sent = 0;
            int ccx = c.chunkCX, ccz = c.chunkCZ;
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    outs.addAll(sendBody(c, batch(fullChunk(ccx + dx, ccz + dz))));
                    sent++;
                }
            }
            return sent;
        }

        /**
         * r11：Nukkit-Retro RakNetInterface.java:334 明文 —— ≥512 字节的
         * DataPacket 自动进 0x92 Batch 压缩。PlayerList 带 8192 字节皮肤，
         * 裸发要 7 个 RakNet 分片，公网丢一片整包作废（漆黑实体 / 看不到双方）。
         * 统一收口：大游戏包一律压缩成单帧，不再依赖客户端分片重组。
         */
        private java.util.List<byte[]> sendGame(Conn c, byte[] body) {
            if (body == null) return new ArrayList<byte[]>();
            int id = body[0] & 0xff;
            boolean game = id >= 0x80 && id != 0x8e;   // 游戏包（Batch 内子包不加 0x8e）
            if (game && wrap8e(body).length >= 512) {
                return sendBody(c, batch(body));        // zlib 后通常几十字节 → 一帧
            }
            return sendBody(c, body);
        }

        /** 小包直接一帧发；只有超过 MTU 才分片（压缩后区块通常远小于 MTU）。 */
        private java.util.List<byte[]> sendBody(Conn c, byte[] body) {
            int chunk = Math.max(256, Math.min(1200, c.mtu - 64));
            if (wrap8e(body).length <= chunk) return one(encap(c, body));
            return encapSplit(c, body);
        }

        /** 客户端请求区块半径：已主动推过就只回半径，避免重复刷 25 个区块。 */
        private java.util.List<byte[]> onChunkRequest(Conn c, byte[] body) {
            int radius = c.chunkRadius;
            try { radius = readIntBE(body, 1); } catch (Exception ignored) {}
            // Nukkit-Retro Player.java:3660：0.14 的视距至少 5，别只给 2。
            radius = Math.max(cfg.chunkRadius, Math.min(16, radius));
            java.util.List<byte[]> outs = new ArrayList<byte[]>();
            outs.add(encap(c, chunkRadiusUpdate(radius)));           // 0xc9
            // r17：旧版这里有一道「半径变了或还没 spawn 才补」的门禁，
            // 在「登录已推过 + 客户端请求半径相同」时一个区块都不补 → 真机卡住。
            // 现在无条件排新半径 + 补齐全部剩余，再发生成完成。
            c.chunkRadius = radius;
            queueChunks(c, c.chunkCX, c.chunkCZ, radius, true);
            // r18：半径 11 会排 529 个，一次灌满会打爆公网接收缓冲区；
            // 首批只发 chunksPerTick，剩余由 drainPendingTick 限速补（Nukkit sendNextChunk）。
            int sent = drainChunks(c, outs, cfg.chunksPerTick);
            sendContainersPreSpawn(outs, c);                   // SPAWN 前一份（Nukkit 时序）
            outs.add(encap(c, setTime(cfg.worldTime)));
            outs.add(encap(c, playStatus(3)));
            c.spawned = true;
            // v0.0.3b：SPAWN 之后再压四个窗口；0xa7/0xb7 只发过就不再带。
            sendInventories(outs, c);
            c.spawnResend = Math.max(c.spawnResend, 3);
            c.lastSpawnAt = System.currentTimeMillis();
            status("[会话] " + c.key + " 请求半径=" + radius + " → "
                    + (sent > 0 ? "补发 " + sent + " 个区块 + " : "") + "生成完成"
                    + "（排队 " + c.pendingChunks.size() + " 个待补）");
            return outs;
        }

        /** 0.14 的 LoginPacket 是 JWT chain，用户名在 displayName 里；兼容老式明文格式。 */
        // =================================================================
        // r14：0.14 LoginPacket 真实身份 / 皮肤
        // 依据 Legacy014PacketTest.java:280-372（0.14 / 0.14.3 官方字节断言）：
        //   legacyString(username), int(protocol), int(protocol), long(clientId),
        //   16B UUID, legacyString(serverAddress), legacyString(clientSecret),
        //   legacyString(skinModel), short|int(skinLen), skinData[8192|16384]
        // 之前完全没解析，给所有人发纯色假皮肤 + 按名字 hash 造假 UUID，
        // 客户端按 UUID 关联不上 → 漆黑实体 / 双方都不显示。
        // =================================================================
        private static final class LoginIdentity {
            String name = null;
            String model = "Standard_Steve";
            String source = "fallback";
            byte[] skin = null;
            boolean hasUuid = false;
            long uuidHi, uuidLo;
        }

        /**
         * r15：0.14 皮肤原样透传 —— 8192(64×32×4) 与 16384(双层) 都是合法长度，
         * 不截断、不改 alpha。
         *
         * 之前 r14 把 16384 截前 8192、并把所有 alpha 强制 0xff，是「有黑块」的根因：
         * 0.14 皮肤第二层（帽子 / 外套 / 袖子）靠 alpha=0 表示「不画这层」，客户端
         * 上传时这些像素的 RGB 通常就是 0,0,0。强制成 0xff 后 0,0,0,0 → 0,0,0,255，
         * 于是本该透明的地方变成实心黑块。
         * 源码依据：PlayerListPacket.encode 对 0.14.3 走 putSkin()（DataPacket.putByteArray
         * 在 isBefore0160 下是 short BE 长度 + 原始字节），Skin.setData 允许
         * SINGLE_SKIN_SIZE / DOUBLE_SKIN_SIZE 两种长度，全程不碰 alpha。
         */
        private static byte[] normalizeSkin(byte[] s, boolean forceOpaque) {
            if (s == null || (s.length != 8192 && s.length != 16384)) return null;
            byte[] d = s.clone();
            if (forceOpaque) {
                for (int i = 3; i < d.length; i += 4) d[i] = (byte) 0xff;
            }
            return d;
        }

        private static LoginIdentity parseLoginIdentity(byte[] body, boolean forceOpaque) {
            LoginIdentity id = new LoginIdentity();
            // ---- A. legacy 0.14 严格布局 ----
            try {
                int off = 1;                                  // body[0] = 0x8f
                int n = ((body[off] & 0xff) << 8) | (body[off + 1] & 0xff); off += 2;
                if (n > 0 && n <= 64 && off + n + 8 <= body.length) {
                    String un = new String(body, off, n, StandardCharsets.UTF_8); off += n;
                    int p1 = readIntBE(body, off); off += 4;
                    int p2 = readIntBE(body, off); off += 4;
                    if (p1 > 0 && p1 < 1000 && (p2 == p1 || (p2 > 0 && p2 < 1000))) {
                        id.name = cleanName(un);
                        off += 8;                             // clientId
                        if (off + 16 <= body.length) {
                            id.uuidHi = readLongBE(body, off);
                            id.uuidLo = readLongBE(body, off + 8);
                            id.hasUuid = (id.uuidHi != 0 || id.uuidLo != 0);
                            off += 16;
                        }
                        String[] ss = new String[3];
                        for (int k = 0; k < 3; k++) {
                            if (off + 2 > body.length) break;
                            int sn = ((body[off] & 0xff) << 8) | (body[off + 1] & 0xff); off += 2;
                            if (sn < 0 || off + sn > body.length) break;
                            ss[k] = new String(body, off, sn, StandardCharsets.UTF_8); off += sn;
                        }
                        if (ss[2] != null && !ss[2].isEmpty()) id.model = normModel(ss[2]);
                        int len = 0, lenBytes = 0;
                        if (off + 2 <= body.length) {
                            int sh = ((body[off] & 0xff) << 8) | (body[off + 1] & 0xff);
                            if (sh == 8192 || sh == 16384) { len = sh; lenBytes = 2; }
                            else if (off + 4 <= body.length) {
                                int iv = readIntBE(body, off);
                                if (iv == 8192 || iv == 16384) { len = iv; lenBytes = 4; }
                            }
                        }
                        if (len > 0 && off + lenBytes + len <= body.length) {
                            id.skin = normalizeSkin(java.util.Arrays.copyOfRange(
                                    body, off + lenBytes, off + lenBytes + len), forceOpaque);
                            if (id.skin != null) id.source = "legacy014";
                        }
                    }
                }
            } catch (Exception ignored) {}

            // ---- B. 0.14.3 部分客户端走 JWT chain：扫 base64url 段里的 JSON ----
            java.util.regex.Pattern dnP = java.util.regex.Pattern
                    .compile("\"displayName\"\\s*:\\s*\"([^\"]{1,32})\"");
            java.util.regex.Pattern skP = java.util.regex.Pattern
                    .compile("\"SkinData\"\\s*:\\s*\"([A-Za-z0-9+/=_\\-]{16,})\"");
            java.util.regex.Pattern mdP = java.util.regex.Pattern
                    .compile("\"(?:SkinGeometryName|SkinId|ModelId)\"\\s*:\\s*\"([^\"]{1,64})\"");
            String raw = new String(body, StandardCharsets.ISO_8859_1);
            java.util.List<String> jsons = new ArrayList<String>();
            jsons.add(raw);
            java.util.regex.Matcher seg = java.util.regex.Pattern
                    .compile("[A-Za-z0-9_-]{20,}").matcher(raw);
            while (seg.find()) {
                try {
                    String q = seg.group();
                    while (q.length() % 4 != 0) q += "=";
                    jsons.add(new String(java.util.Base64.getUrlDecoder()
                            .decode(q), StandardCharsets.UTF_8));
                } catch (Exception ignored) {}
            }
            for (String js : jsons) {
                if (id.name == null) {
                    java.util.regex.Matcher m = dnP.matcher(js);
                    if (m.find()) id.name = cleanName(m.group(1));
                }
                java.util.regex.Matcher mm = mdP.matcher(js);
                if (mm.find()) id.model = normModel(mm.group(1));
                if (id.skin == null) {
                    java.util.regex.Matcher m = skP.matcher(js);
                    if (m.find()) {
                        try {
                            byte[] d = java.util.Base64.getMimeDecoder().decode(m.group(1));
                            id.skin = normalizeSkin(d, forceOpaque);
                            if (id.skin != null) id.source = "jwt-chain";
                        } catch (Exception ignored) {}
                    }
                }
            }
            return id;
        }

        /** 0.14 的 model 只认 Standard_*；geometry.* 统一归到 Standard_Custom。 */
        private static String normModel(String s) {
            if (s == null || s.isEmpty()) return "Standard_Steve";
            if (s.startsWith("Standard_")) return s;
            String l = s.toLowerCase(java.util.Locale.ROOT);
            if (l.contains("alex")) return "Standard_Alex";
            if (l.contains("steve")) return "Standard_Steve";
            return "Standard_Custom";
        }

        private static String extractDisplayName(byte[] body) {
            String s = new String(body, StandardCharsets.ISO_8859_1);
            java.util.regex.Pattern dn = java.util.regex.Pattern
                    .compile("\"displayName\"\\s*:\\s*\"([^\"]{1,32})\"");
            java.util.regex.Matcher m = dn.matcher(s);
            if (m.find()) return cleanName(m.group(1));
            // JWT chain 里的各段都是 base64url：扫描所有长段逐个解码找 displayName，
            // 不假设 JWT 必须是完整三段（签名段长度各异 / 有些实现只发载荷）。
            java.util.regex.Matcher j = java.util.regex.Pattern
                    .compile("[A-Za-z0-9_-]{20,}")
                    .matcher(s);
            while (j.find()) {
                try {
                    String seg = j.group();
                    // base64url 可能缺 padding，补齐到 4 的倍数
                    while (seg.length() % 4 != 0) seg += "=";
                    String dec = new String(java.util.Base64.getUrlDecoder()
                            .decode(seg), StandardCharsets.UTF_8);
                    java.util.regex.Matcher mm = dn.matcher(dec);
                    if (mm.find()) return cleanName(mm.group(1));
                } catch (Exception ignored) {}
            }
            // 兼容旧式：short 长度 + ASCII 名 + int 协议
            try {
                int n = ((body[1] & 0xff) << 8) | (body[2] & 0xff);
                if (n > 0 && n <= 16 && 3 + n + 4 <= body.length) {
                    String cand = new String(body, 3, n, StandardCharsets.UTF_8);
                    if (cand.matches("[A-Za-z0-9_ ]{1,16}")) return cand.trim();
                }
            } catch (Exception ignored) {}
            return "Player" + (int) (Math.random() * 10000);
        }

        private static String cleanName(String n) {
            n = n.replaceAll("[^A-Za-z0-9_ ]", "").trim();
            return n.isEmpty() ? "Player" + (int) (Math.random() * 10000) : n;
        }

        private static int readProtocol(byte[] body) {
            // 0.14 LoginPacket（Nukkit-Retro LoginPacket.decode isBefore0150）：
            //   short 长度 + 明文用户名 + int 协议号，不是 JWT chain。
            if (body.length >= 7) {
                int n = ((body[1] & 0xff) << 8) | (body[2] & 0xff);
                if (n > 0 && n <= 32 && 3 + n + 4 <= body.length) {
                    int v = readIntBE(body, 3 + n);
                    if (v > 0 && v < 1000) return v;
                }
            }
            return body.length >= 5 ? readIntBE(body, 1) : 0;
        }

        // ---------------- 发包构造 ----------------

        /** 把一个或多个 Encapsulated body 放进一个 Frame Set（RELIABLE_ORDERED）。 */
        /**
         * 0.14 起（Nukkit-Retro ProtocolInfo.isBefore0140 取反）所有 MCPE 游戏包的
         * Encapsulated buffer = 0x8e + packetId + payload。RakNet 控制包（0x00/0x03/
         * 0x10/0x13/0x15，首字节 < 0x80）不加。Batch 内部子包也**不加**（官方测试
         * Legacy014PacketTest:657-661 显示子包是 packetId+payload + int 长度前缀）。
         */
        private byte[] wrap8e(byte[] body) {
            if (!cfg.wrapper8e || body == null || body.length == 0) return body;
            int id = body[0] & 0xff;
            if (id == 0x8e || id < 0x80) return body;         // 幂等 / RakNet 控制包
            byte[] w = new byte[body.length + 1];
            w[0] = (byte) 0x8e;
            System.arraycopy(body, 0, w, 1, body.length);
            return w;
        }

        /** r18：Nukkit-Retro RakNetInterface.java:288/351/365 —— 0.14 普通游戏包用
         *  reliability = 2 (RELIABLE)，**不是 3 (RELIABLE_ORDERED)**。
         *  RELIABLE_ORDERED 会让客户端按 ordering index 严格排队，公网丢一个包就
         *  把后面全部区块卡住（队头阻塞）；RELIABLE 只保证送达、立即递交，
         *  丢的那个由 NACK 重传单独补上。 */
        private byte[] encap(Conn c, byte[] body) {
            return frameSet(c, new byte[][]{wrap8e(body)}, 2, false, 0, 0, 0);
        }

        /** 大包分片：每片一个 Frame Set，带 split 头。 */
        private java.util.List<byte[]> encapSplit(Conn c, byte[] body) {
            byte[] wrapped = wrap8e(body);                     // 先整体封装再分片
            java.util.List<byte[]> outs = new ArrayList<byte[]>();
            int chunk = Math.max(256, Math.min(1200, c.mtu - 64));
            int total = (wrapped.length + chunk - 1) / chunk;
            int cid = compoundSeq.getAndIncrement() & 0x7fff;
            for (int i = 0; i < total; i++) {
                int from = i * chunk;
                int to = Math.min(wrapped.length, from + chunk);
                byte[] part = java.util.Arrays.copyOfRange(wrapped, from, to);
                outs.add(frameSet(c, new byte[][]{part}, 2, true, total, cid, i));
            }
            return outs;
        }

        private byte[] frameSet(Conn c, byte[][] bodies, int reliability,
                                boolean split, int compoundSize, int compoundId, int compoundIdx) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x80);
            int seq = c.sendSeq++ & 0xffffff;
            o.write(seq & 0xff); o.write((seq >>> 8) & 0xff); o.write((seq >>> 16) & 0xff);
            for (byte[] body : bodies) {
                int flags = (reliability << 5) | (split ? 0x10 : 0);
                o.write(flags);
                int bits = body.length * 8;
                o.write((bits >>> 8) & 0xff); o.write(bits & 0xff);
                if (reliability == 2 || reliability == 3 || reliability == 4
                        || reliability == 6 || reliability == 7) {
                    int ri = c.reliableIndex++ & 0xffffff;
                    o.write(ri & 0xff); o.write((ri >>> 8) & 0xff); o.write((ri >>> 16) & 0xff);
                }
                if (reliability == 1 || reliability == 4) {
                    int si = c.orderIndex++ & 0xffffff;
                    o.write(si & 0xff); o.write(si >>> 8 & 0xff); o.write(si >>> 16 & 0xff);
                }
                if (reliability == 1 || reliability == 3 || reliability == 4
                        || reliability == 7) {
                    int oi = c.orderIndex++ & 0xffffff;
                    o.write(oi & 0xff); o.write((oi >>> 8) & 0xff); o.write((oi >>> 16) & 0xff);
                    o.write(0);                                      // ordering channel
                }
                if (split) {
                    writeIntBE(o, compoundSize);
                    o.write((compoundId >>> 8) & 0xff); o.write(compoundId & 0xff);
                    writeIntBE(o, compoundIdx);
                }
                o.write(body, 0, body.length);
            }
            return o.toByteArray();
        }

        /** 0xC0 ACK：1 条记录、单序号（isRange=1）。 */
        private byte[] ack(int seq) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xc0);
            o.write(0); o.write(1);          // record count = 1 (short BE)
            o.write(1);                      // single (non-range)
            o.write(seq & 0xff); o.write((seq >>> 8) & 0xff); o.write((seq >>> 16) & 0xff);
            return o.toByteArray();
        }

        /** 0x03 CONNECTED_PONG：回显 pingTime + 服务器时间。 */
        private byte[] connectedPong(long pingTime) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x03);
            writeLong(o, pingTime);
            writeLong(o, System.currentTimeMillis());
            return o.toByteArray();
        }

        /** 0x10 CONNECTION_REQUEST_ACCEPTED。 */
        private byte[] connectionRequestAccepted(Conn c) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x10);
            writeAddress(o, c.addr, c.port);                  // client address
            o.write(0); o.write(0);                           // system index = 0
            for (int i = 0; i < 10; i++) {                    // 10 个内部地址占位
                o.write(0x04);
                for (int j = 0; j < 4; j++) o.write(0xff);
                o.write(0); o.write(0);
            }
            writeLong(o, c.requestTime);
            writeLong(o, System.currentTimeMillis());
            return o.toByteArray();
        }

        // ---------------- MCPE 0.14 游戏包（字段按 0.14 协议文档构造） ----------------

        private byte[] playStatus(int status) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x90);
            if (modern()) writeVarInt(o, status); else writeIntBE(o, status);
            return o.toByteArray();
        }
        private byte[] setTime(int t) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x94);
            if (modern()) writeVarInt(o, t); else { writeIntBE(o, t); o.write(1); }
            return o.toByteArray();
        }
        private byte[] disconnect(String msg) {
            // kb100038：0.14.3 的 DisconnectPacket 只有 putString(message)，
            // 没有 bool 字段（hideDisconnectionScreen 是后来版本 / synapse SPP 才有的）。
            // 旧版在 0x91 后多写一个 0x01，客户端把它当长度高字节 → 读成长度
            // 256+len_hi 的乱码串，断开屏只剩「确定」按钮，封禁原因显示不出来。
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x91);
            byte[] s = msg.getBytes(StandardCharsets.UTF_8);
            o.write((s.length >>> 8) & 0xff); o.write(s.length & 0xff);
            o.write(s, 0, s.length);
            return o.toByteArray();
        }
        /** 0x9d MOVE_PLAYER（entity id 用 -1，与 0.14.3 登录序列一致）。
         *  v0.0.2b：三个朝向字段原序回显客户端上报值，纠正包不再锁视角。 */
        private byte[] movePlayer(Conn c, float x, float y, float z) {
            return movePlayer(c.entityId, x, y, z, c.rotA, c.rotB, c.rotC);
        }
        private byte[] movePlayer(long eid, float x, float y, float z,
                                  float r0, float r1, float r2) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x9d);
            float ey = y + Physics.EYE;    // kb100023：0x9d 的 y 是眼高
            if (modern()) {
                writeVarLong(o, eid);
                writeLFloat(o, x); writeLFloat(o, ey); writeLFloat(o, z);
                writeLFloat(o, r0); writeLFloat(o, r1); writeLFloat(o, r2);
                o.write(0);                                    // mode
                o.write(1);                                    // onGround
                writeVarLong(o, 0);                            // riding eid (0 = none)
            } else {
                writeLong(o, eid);
                writeFloatBE(o, x); writeFloatBE(o, ey); writeFloatBE(o, z);
                writeFloatBE(o, r0); writeFloatBE(o, r1); writeFloatBE(o, r2);
                o.write(0); o.write(1);
            }
            return o.toByteArray();
        }
        /**
         * 0x95 START_GAME。两套编码可切：
         *  modern = 按 GenisysPro（协议 70 同代）源码顺序：
         *    EntityUnique/VarLong, EntityRuntime/VarLong, VarInt gamemode,
         *    Vector3f(3×LFloat LE), LFloat pitch/yaw, VarInt seed/dimension/generator/
         *    worldGamemode/difficulty, BlockCoords(3×VarInt), bool achievements,
         *    VarInt dayCycleStopTime, bool edu, LFloat rain/lightning,
         *    bool commands/texturepacks, UVarInt gamerules=0, 3×String
         *  legacy = wiki.vg 旧文档的 BE int 布局（r5 行为，作回退）
         * 两处 gamemode 都取 cfg.gamemode —— 默认 1 = 创造模式。
         */
        private byte[] startGame(Conn c) {
            long eid = (c == null) ? -1L : c.entityId;
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x95);
            if (modern()) {
                writeVarLong(o, eid);                          // EntityUniqueID
                writeVarLong(o, eid);                          // EntityRuntimeID
                writeVarInt(o, cfg.gamemode);                  // PlayerGamemode（创造=1）
                writeLFloat(o, (float) hub.world.spawnX);
                writeLFloat(o, (float) hub.world.spawnY + 6f);
                writeLFloat(o, (float) hub.world.spawnZ);       // pos（沿用 64+6=70）
                writeLFloat(o, 0f); writeLFloat(o, 0f);       // pitch / yaw
                writeVarInt(o, (int) cfg.seed);
                writeVarInt(o, 0);                             // dimension = overworld
                writeVarInt(o, 1);                             // generator = infinite
                writeVarInt(o, cfg.gamemode);                  // WorldGamemode
                writeVarInt(o, cfg.difficulty);
                writeVarInt(o, hub.world.spawnX); writeVarInt(o, hub.world.spawnY);
                writeVarInt(o, hub.world.spawnZ);              // spawn（b1.7.3）
                o.write(1);                                    // hasAchievementsDisabled
                writeVarInt(o, -1);                            // dayCycleStopTime
                o.write(0);                                    // eduMode
                writeLFloat(o, 0f); writeLFloat(o, 0f);       // rain / lightning
                o.write(cfg.commandsEnabled ? 1 : 0);
                o.write(0);                                    // isTexturePacksRequired
                writeUVarInt(o, 0);                            // gamerules count
                putString(o, "");                              // levelId
                putString(o, cfg.worldName);
                putString(o, "");                              // premiumWorldTemplateId
            } else {
                writeIntBE(o, (int) cfg.seed);
                o.write(0);                                    // dimension
                writeIntBE(o, 1);                              // generator
                writeIntBE(o, cfg.gamemode);                   // gamemode
                writeLong(o, eid);
                writeIntBE(o, hub.world.spawnX); writeIntBE(o, hub.world.spawnY);
                writeIntBE(o, hub.world.spawnZ);              // spawn（b1.7.3）
                writeFloatBE(o, (float) hub.world.spawnX);
                writeFloatBE(o, (float) hub.world.spawnY + 6f);
                writeFloatBE(o, (float) hub.world.spawnZ);
                // Nukkit-Retro v0_14_3(70) StartGamePacket::encode() 尾部：
                // putBoolean(b1=true), putBoolean(b2=true), putBoolean(b3=false),
                // putString(unknownstr="") —— 不是 difficulty/time/rain/isMultiplayer。
                o.write(1); o.write(1); o.write(0);
                o.write(0); o.write(0);                        // short BE 长度 = 0
            }
            return o.toByteArray();
        }
        private byte[] setSpawn(int x, int y, int z) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xb1);
            if (modern()) { writeVarInt(o, x); writeVarInt(o, y); writeVarInt(o, z); }
            else { writeIntBE(o, x); writeIntBE(o, y); writeIntBE(o, z); }
            return o.toByteArray();
        }

        /**
         * 0xbc ADVENTURE_SETTINGS。创造模式给 AUTO_JUMP|ALLOW_FLIGHT，
         * 生存模式只留 AUTO_JUMP；v0.0.2b 去掉 NO_CLIP(0x100)，客户端恢复碰撞箱。
         */
        private long eidOf(Conn c) { return c == null ? cfg.entityId : c.entityId; }

        private byte[] adventureSettings(Conn c) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xbc);
            if (modern()) {
                int f = 0x10 | 0x80 | (cfg.allowFlight && cfg.gamemode == 1 ? 0x20 : 0);
                writeUVarInt(o, f); writeVarLong(o, eidOf(c));
            } else {
                // Nukkit-Retro 0.14 (isBefore0150)：int flags / int userPermission / int globalPermission
                // 位定义 autoJump=0x40, allowFlight=0x80, noClip=0x100（已关）；后两字段固定 2。
                // v0.0.2b：旧版无条件带 0x100，客户端直接被设成穿墙模式，
                // 服务端再怎么 sweep 也拦不住「碰撞箱都没有」的体感。
                int f = 0x40;
                if (cfg.allowFlight && cfg.gamemode == 1) f |= 0x80;
                writeIntBE(o, f); writeIntBE(o, 2); writeIntBE(o, 2);
            }
            return o.toByteArray();
        }
        private byte[] respawn() {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xb3);
            if (modern()) { writeLFloat(o, 0f); writeLFloat(o, 70f); writeLFloat(o, 0f); }
            else { writeFloatBE(o, 0f); writeFloatBE(o, 70f); writeFloatBE(o, 0f); }
            return o.toByteArray();
        }
        private byte[] chunkRadiusUpdate(int r) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xc9);
            if (modern()) writeVarInt(o, r); else writeIntBE(o, r);
            return o.toByteArray();
        }

        // ---- extra-packets：低风险补充包，真机不需要可设 extra-packets=0 关掉 ----

        /** 0x93 TEXT_PACKET（type=0 RAW）：入服 / 退服提示、/say 广播。 */
        private byte[] text(String msg) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x93); o.write(0);
            putString(o, msg);
            return o.toByteArray();
        }
        // ---- r9：玩家实体同步（Nukkit-Retro EntityHuman.spawnTo / Player.doFirstSpawn）----

        /** 0.14 legacy metadata：固定 8 条 + 0x7f 终止（Binary.writeLegacyMetadata）。
         *  r11：key2 nametag 写玩家名（长度是 LE short，见 Binary.putLegacyMetadataString）。 */
        private static byte[] legacyMetadata(String name) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            byte[] nb = (name == null ? "" : name).getBytes(StandardCharsets.UTF_8);
            o.write(0x00); o.write(0x00);                 // key0 flags(byte)=0
            o.write(0x21); o.write(0x2c); o.write(0x01); // key1 air(short LE)=300
            o.write(0x82);
            o.write(nb.length & 0xff); o.write((nb.length >>> 8) & 0xff);  // LShort LE
            o.write(nb, 0, nb.length);
            // key3 = CAN_SHOW_NAMETAG（Binary.writeLegacyMetadata:144 实证，必须是 1；
            // r13 之前写 0 → 客户端把玩家实体判成无名字牌，配合假 UUID 直接不渲染）
            o.write(0x03); o.write(0x01);
            o.write(0x04); o.write(0x00);
            o.write(0x0f); o.write(0x00);
            o.write(0xf7);                               // key23 long = -1
            for (int i = 0; i < 8; i++) o.write(0xff);
            o.write(0x18); o.write(0x00);                // key24 byte=0
            o.write(0x7f);                               // 终止
            return o.toByteArray();
        }

        /** 64×32×4 RGBA 不透明兜底皮肤；长度必须够 8192，否则客户端不渲染人。
         *  r14：只在客户端没上传皮肤时用（解析见 parseLoginIdentity）。
         *  r16：静态只读缓存，之前每个 PlayerList 都重新分配并填 8192 字节。 */
        private static final byte[] FALLBACK_SKIN = buildFallbackSkin();
        private static byte[] fallbackSkin() { return FALLBACK_SKIN; }
        private static byte[] buildFallbackSkin() {
            byte[] d = new byte[64 * 32 * 4];
            for (int y = 0; y < 32; y++) {
                for (int x = 0; x < 64; x++) {
                    int i = (y * 64 + x) * 4;
                    int r, g, b;
                    if (y < 16 && x < 16) { r = 0xc6; g = 0x8c; b = 0x6a; }      // 头：肤色
                    else if (y < 16) { r = 0x4a; g = 0x33; b = 0x22; }            // 头发
                    else if (x < 16 || (x >= 40 && x < 56)) { r = 0x2e; g = 0x5c; b = 0x9c; } // 衣
                    else { r = 0x3b; g = 0x3b; b = 0x6b; }                        // 裤
                    d[i] = (byte) r; d[i + 1] = (byte) g; d[i + 2] = (byte) b;
                    d[i + 3] = (byte) 0xff;
                }
            }
            return d;
        }

        private static void writeUuid(java.io.ByteArrayOutputStream o, Conn c) {
            writeLong(o, c.uuidHi); writeLong(o, c.uuidLo);
        }

        /** 0xc3 PLAYER_LIST TYPE_ADD：int count + [uuid,long eid,string name,
         *  string model, short skinLen, skinData]（Legacy014PacketTest:673-697 实证）。
         *  r15：skinData 可为 8192 或 16384（双层），alpha 原样透传，不截断。 */
        private byte[] playerListAdd(Conn c) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xc3); o.write(0);                    // TYPE_ADD
            writeIntBE(o, 1);
            writeUuid(o, c);
            writeLong(o, c.entityId);
            putString(o, c.name == null ? "Player" : c.name);
            putString(o, c.skinModel == null ? "Standard_Steve" : c.skinModel);
            byte[] skin = (cfg.useClientSkin && c.skinData != null)
                    ? c.skinData : fallbackSkin();
            o.write((skin.length >>> 8) & 0xff); o.write(skin.length & 0xff);
            o.write(skin, 0, skin.length);
            return o.toByteArray();
        }

        /** 0xc3 PLAYER_LIST TYPE_REMOVE：int count + uuid。 */
        private byte[] playerListRemove(Conn c) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xc3); o.write(1);                    // TYPE_REMOVE
            writeIntBE(o, 1);
            writeUuid(o, c);
            return o.toByteArray();
        }

        /** 0x96 ADD_PLAYER：uuid, name, long eid, 9×floatBE, 空 slot, metadata。 */
        private byte[] addPlayer(Conn c) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x96);
            writeUuid(o, c);
            putString(o, c.name == null ? "Player" : c.name);
            writeLong(o, c.entityId);
            // kb100022：初始位置用服务端权威坐标，不再写死 (0,70,0)。
            // 旧版 B 进服时收到的 A 永远在出生点；A 站定不发上行包就再无纠正，
            // 正是「A 跑很远并站立，B 看 A 还在出生点」的直接来源。
            writeFloatBE(o, c.px); writeFloatBE(o, c.py); writeFloatBE(o, c.pz);
            for (int i = 0; i < 3; i++) writeFloatBE(o, 0f);   // speed×3
            writeFloatBE(o, c.rotA); writeFloatBE(o, c.rotB); writeFloatBE(o, c.rotC);
            o.write(0); o.write(0);                            // 空物品 slot（short BE 0）
            byte[] m = legacyMetadata(c.name);
            o.write(m, 0, m.length);
            return o.toByteArray();
        }

        /** 0xad SET_ENTITY_DATA：long eid + metadata。 */
        /** r18：0xa6 UPDATE_ATTRIBUTES，逐字节对齐 Nukkit UpdateAttributesPacket.encode
         *  的 0.14 (isBefore0160) 分支：long eid + short count + 每条
         *  [floatBE min, floatBE max, floatBE value, string name(short BE 长度)]。
         *  属性名/数值取自 Nukkit Attribute.init()：health 0/20/20、movement 0/…/0.1。
         *  kb100066「只有生命值没有饥饿值和经验条」：移除 minecraft:player.hunger，
         *  服务端不再维护/下发任何饥饿值；经验条同理从不发 SET_EXPERIENCE 类包。
         *  movement 是移动速度属性、不是 HUD 条，保留以免客户端行走异常。 */
        private byte[] updateAttributes(Conn c) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xa6);
            writeLong(o, c.entityId);
            o.write(0); o.write(2);                       // kb100066：count 3 → 2
            float[][] v = {{0f, 20f, (float) c.health},
                           {0f, 3.4028235e38f, 0.1f}};
            String[] n = {"minecraft:health", "minecraft:movement"};
            for (int i = 0; i < 2; i++) {
                writeFloatBE(o, v[i][0]);
                writeFloatBE(o, v[i][1]);
                writeFloatBE(o, v[i][2]);
                putString(o, n[i]);
            }
            return o.toByteArray();
        }

        private byte[] setEntityData(Conn c) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xad);
            writeLong(o, c.entityId);
            byte[] m = legacyMetadata(c.name);
            o.write(m, 0, m.length);
            return o.toByteArray();
        }

        /** 0x97 REMOVE_PLAYER：long eid + uuid。 */
        private byte[] removePlayer(Conn c) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x97);
            writeLong(o, c.entityId);
            writeUuid(o, c);
            return o.toByteArray();
        }

        /** 0xb0 SET_HEALTH：Nukkit-Retro 0.14 用 putInt(health) 大端 int。 */
        private byte[] setHealth(int hp) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xb0);
            if (modern()) writeVarInt(o, hp); else writeIntBE(o, hp);
            return o.toByteArray();
        }
        /** 0xc0 SET_DIFFICULTY：Nukkit-Retro 0.14 用 putInt(difficulty) 大端 int。 */
        private byte[] setDifficulty(int d) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xc0);
            if (modern()) writeVarInt(o, d); else writeIntBE(o, d);
            return o.toByteArray();
        }
        /**
         * 0x92 Batch（服务端 → 客户端）。协议 70 实证（Genisys 1.1dev #416）：
         *   raw    = int 长度 + 完整子包字节（可重复）
         *   payload= zlib_encode(raw, ZLIB_ENCODING_DEFLATE)   ← 必须压缩
         *   包体   = 0x92 + int(payload 长度) + payload
         * Java Deflater(nowrap=false) 正好输出 zlib 格式（0x78 头 + adler32）。
         */
        private byte[] batch(byte[]... packets) {
            java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
            for (byte[] pk : packets) {
                writeIntBE(raw, pk.length);
                raw.write(pk, 0, pk.length);
            }
            byte[] z = zlibDeflate(raw.toByteArray());
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x92);
            writeIntBE(o, z.length);
            o.write(z, 0, z.length);
            return o.toByteArray();
        }

        private static byte[] zlibDeflate(byte[] src) {
            java.util.zip.Deflater def = new java.util.zip.Deflater(
                    java.util.zip.Deflater.DEFAULT_COMPRESSION, false);  // false = zlib 包装
            def.setInput(src);
            def.finish();
            byte[] tmp = new byte[4096];
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            while (!def.finished()) {
                int n = def.deflate(tmp);
                if (n == 0) break;
                o.write(tmp, 0, n);
            }
            def.end();
            return o.toByteArray();
        }
        /**
         * 0xbf FULL_CHUNK_DATA。
         * 协议 70 同代源码（Steadfast2 / MCPE 1.0 chunk spec）实证：区块体不是
         * wiki.vg 那份 83200 列式，而是「1 字节子区块数(8) + 每子区块
         * (1 版本位 + 4096 ids + 2048 data + 2048 skylight + 2048 blocklight, XZY)
         * + heightMap + biomeColor + 4 字节 extraData 长度 + tiles」。
         * 两种格式都留着，用 chunk-format 切换；data 前长度前缀用
         * chunk-length-prefix 切（auto: modern→varint / legacy→int）。
         */
        private byte[] fullChunk(int cx, int cz) {
            boolean layered = !"columns".equals(cfg.chunkFormat)
                    && !"subchunk".equals(cfg.chunkFormat);
            byte[] payload = layered ? layeredPayload(cx, cz)
                    : "columns".equals(cfg.chunkFormat)
                        ? columnsPayload(cx, cz) : subchunkPayload(cx, cz);
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0xbf);
            if (modern()) { writeVarInt(o, cx); writeVarInt(o, cz); }
            else { writeIntBE(o, cx); writeIntBE(o, cz); }
            // r17：0.14 官方只认 ORDER_LAYERED=1（Nukkit Player.sendChunk:744-757，
            // isBefore0130 才用 ORDER_COLUMNS=0）。之前写死 0 是 0.12 的格式，
            // 客户端按 83204/layered 解析 83200 列式 → 区块解不出 → 一直「生成地形中」。
            if (cfg.chunkOrderByte) o.write(layered ? 1 : 0);   // ORDER_LAYERED / ORDER_COLUMNS
            String lp = cfg.chunkLengthPrefix;
            if ("auto".equals(lp)) lp = modern() ? "varint" : "int";
            if ("int".equals(lp)) writeIntBE(o, payload.length);
            else if ("short".equals(lp)) {
                o.write((payload.length >>> 8) & 0xff); o.write(payload.length & 0xff);
            } else if ("varint".equals(lp)) writeUVarInt(o, payload.length);
            // "none" = 不加前缀
            o.write(payload, 0, payload.length);
            return o.toByteArray();
        }

        /**
         * r17：0.13~0.15 官方 ORDER_LAYERED 区块体，固定 83204 字节。
         * 逐字节对齐 Nukkit Level.buildLegacyChunkPayload (Level.java:3238-3319)：
         *   8 sections × 4096 ids（section 内 YZX: y*256 + z*16 + x）
         * + 8 × 2048 data + 8 × 2048 skyLight + 8 × 2048 blockLight
         * + 256 heightMap + 256×4 biomeColor(BE int) + 4 字节 extraData 长度(LInt 0)
         * = 32768 + 16384×3 + 256 + 1024 + 4 = 83204
         * 官方测试 Legacy014PacketTest:578/618/667 断言 data.length == 83204，
         * :614/664 断言 blockIndex = (y<<8)|(z<<4)|x。
         * 之前 columnsPayload 的 83200 是 0.12 的 ORDER_COLUMNS，缺 4 字节且排布不同。
         */
        /** kb100025：把列式 meta 打包成 0.14 区块的 nibble 方块数据段。
         *  layered / subchunk 每 section 2048 字节，索引 (y>>1)*256 + z*16 + x，
         *  低 4 位给偶 Y、高 4 位给奇 Y；与 Anvil / Nukkit 口径一致。 */
        /** kb100051：与 LightEngine.section 同为权威 x-pair 布局。 */
        private byte[] nibbleData(byte[] meta, int sy) {
            byte[] out = new byte[2048];
            for (int y = 0; y < 16; y++)
                for (int z = 0; z < 16; z++)
                    for (int x = 0; x < 16; x++) {
                        int v = meta[x * 2048 + z * 128 + sy * 16 + y] & 0x0f;
                        int i = (y << 7) | (z << 3) | (x >> 1);
                        if ((x & 1) == 0) out[i] |= (byte) v;
                        else out[i] |= (byte) (v << 4);
                    }
            return out;
        }
        /** 0.12 ORDER_COLUMNS 的 nibble 段：x*1024 + z*64 + (y>>1)。 */
        private byte[] nibbleColumns(byte[] meta) {
            byte[] out = new byte[16384];
            for (int y = 0; y < 128; y++)
                for (int z = 0; z < 16; z++)
                    for (int x = 0; x < 16; x++) {
                        int v = meta[x * 2048 + z * 128 + y] & 0x0f;
                        int i = x * 1024 + z * 64 + (y >> 1);
                        if ((y & 1) == 0) out[i] |= (byte) v;
                        else out[i] |= (byte) (v << 4);
                    }
            return out;
        }
        private byte[] chunkMeta(int cx, int cz) {
            return cfg.realTerrain ? hub.world.metaColumn(cx, cz)
                                   : new byte[16 * MAX_HEIGHT * 16];
        }

        private byte[] layeredPayload(int cx, int cz) {
            byte[] col = cfg.realTerrain ? hub.world.column(cx, cz) : flatBlocks();
            byte[] meta = chunkMeta(cx, cz);
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            byte[] ids = new byte[32768];
            // hub.world.column 是 XZY 列式：x*2048 + z*128 + y
            // → 转成 layered：section(y>>4)*4096 + (y&15)*256 + z*16 + x
            for (int y = 0; y < 128; y++) {
                int sec = (y >>> 4) * 4096 + ((y & 15) << 8);
                for (int z = 0; z < 16; z++) {
                    int src = z * 128 + y;
                    int dst = sec + (z << 4);
                    for (int x = 0; x < 16; x++)
                        ids[dst + x] = col[x * 2048 + src];
                }
            }
            o.write(ids, 0, ids.length);
            for (int sy = 0; sy < 8; sy++) {
                byte[] nd = nibbleData(meta, sy);        // block data（物品定义的 damage）
                o.write(nd, 0, nd.length);
            }
            byte[][] lf = LightEngine.compute(col, hub.world.b);   // kb100046：真传播光照
            byte[] nib = LightEngine.layered(lf[0]);
            o.write(nib, 0, nib.length);                 // sky light
            nib = LightEngine.layered(lf[1]);
            o.write(nib, 0, nib.length);                 // block light
            byte[] height = networkHeightMap(col);   // kb100052：不再写死 64
            o.write(height, 0, height.length);
            for (int i = 0; i < 256; i++) writeIntBE(o, 0x007bff35);   // biomeColor
            o.write(0); o.write(0); o.write(0); o.write(0);            // extraData LInt 0
            return o.toByteArray();
        }

        /** 16×128×16 列式，固定 83200 字节（0.12 ORDER_COLUMNS，排查回退用）。 */
        private byte[] columnsPayload(int cx, int cz) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            byte[] blocks = cfg.realTerrain ? hub.world.column(cx, cz).clone() : flatBlocks();
            byte[] data = nibbleColumns(chunkMeta(cx, cz));   // kb100025
            byte[][] lf = LightEngine.compute(blocks, hub.world.b);   // kb100046
            byte[] sky = LightEngine.columns(lf[0]);
            byte[] light = LightEngine.columns(lf[1]);
            o.write(blocks, 0, blocks.length);
            o.write(data, 0, data.length);
            o.write(sky, 0, sky.length);
            o.write(light, 0, light.length);
            byte[] height = networkHeightMap(blocks);   // kb100052：不再写死 64
            o.write(height, 0, height.length);
            for (int i = 0; i < 256; i++) writeIntBE(o, 0x007bff35);
            return o.toByteArray();
        }

        /** real-terrain=0 时的旧平坦模板（保留作回退）。 */
        private static byte[] flatBlocks() {
            byte[] blocks = new byte[32768];
            for (int x = 0; x < 16; x++)
                for (int z = 0; z < 16; z++) {
                    int base = x * 2048 + z * 128;
                    for (int y = 0; y < 64; y++)
                        blocks[base + y] = (byte) (y == 63 ? 2 : 1);
                }
            return blocks;
        }

        /** 0.14 实证格式：8 个子区块（XZY）；r12 起同样接权威方块表。 */
        private byte[] subchunkPayload(int cx, int cz) {
            byte[] col = cfg.realTerrain ? hub.world.column(cx, cz) : flatBlocks();
            byte[] meta = chunkMeta(cx, cz);
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(8);                                          // 子区块数量
            byte[] ids = new byte[4096];
            byte[][] lf = LightEngine.compute(col, hub.world.b);           // kb100046
            for (int sy = 0; sy < 8; sy++) {
                java.util.Arrays.fill(ids, (byte) 0);
                for (int y = 0; y < 16; y++) {
                    int Y = sy * 16 + y;
                    if (Y >= 64) continue;
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            ids[(y * 16 + z) * 16 + x] = col[x * 2048 + z * 128 + Y];
                        }
                    }
                }
                o.write(0);                                       // 子区块格式版本
                o.write(ids, 0, ids.length);
                byte[] nd = nibbleData(meta, sy);                 // kb100025：物品定义的 damage
                o.write(nd, 0, nd.length);
                byte[] sk = LightEngine.section(lf[0], sy);
                byte[] bl = LightEngine.section(lf[1], sy);
                o.write(sk, 0, sk.length);
                o.write(bl, 0, bl.length);
            }
            byte[] height = networkHeightMap(col);   // kb100052：不再写死 64
            o.write(height, 0, height.length);
            for (int i = 0; i < 256; i++) writeIntBE(o, 0x007bff35);  // biomeColor
            // extraData 长度（LInt = 小端 int）= 0，后面无 tile entities
            o.write(0); o.write(0); o.write(0); o.write(0);
            return o.toByteArray();
        }

        // ---------------- 小工具 ----------------

        private static int readIntBE(byte[] b, int off) {
            if (off + 4 > b.length) return 0;
            return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                    | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
        }
        private static long readLongBE(byte[] b, int off) {
            if (off + 8 > b.length) return 0;
            long v = 0;
            for (int i = 0; i < 8; i++) v = (v << 8) | (b[off + i] & 0xffL);
            return v;
        }
        private static void writeIntBE(java.io.ByteArrayOutputStream o, int v) {
            o.write((v >>> 24) & 0xff); o.write((v >>> 16) & 0xff);
            o.write((v >>> 8) & 0xff); o.write(v & 0xff);
        }
        private static void writeFloatBE(java.io.ByteArrayOutputStream o, float v) {
            writeIntBE(o, Float.floatToRawIntBits(v));
        }

        // ---- 协议 70 modern 布局所需编码 ----

        /** 是否用 VarInt / 小端浮点布局（默认 modern，legacy 是旧 BE int 文档布局）。 */
        private boolean modern() { return "modern".equals(cfg.packetLayout); }

        /** 无符号 LEB128 VarInt。 */
        private static void writeUVarInt(java.io.ByteArrayOutputStream o, long v) {
            while ((v & ~0x7FL) != 0) {
                o.write((int) ((v & 0x7FL) | 0x80L));
                v >>>= 7;
            }
            o.write((int) (v & 0x7FL));
        }
        /** 有符号 VarLong（zigzag + LEB128），EntityId / VarInt 共用。 */
        private static void writeVarLong(java.io.ByteArrayOutputStream o, long v) {
            writeUVarInt(o, (v << 1) ^ (v >> 63));
        }
        private static void writeVarInt(java.io.ByteArrayOutputStream o, int v) {
            writeVarLong(o, (long) v);
        }
        /** 小端 float（putLFloat / putVector3f）。 */
        private static void writeLFloat(java.io.ByteArrayOutputStream o, float v) {
            int b = Float.floatToRawIntBits(v);
            o.write(b & 0xff); o.write((b >>> 8) & 0xff);
            o.write((b >>> 16) & 0xff); o.write((b >>> 24) & 0xff);
        }
        /** 旧协议字符串：short BE 长度 + UTF-8。 */
        private static void putString(java.io.ByteArrayOutputStream o, String s) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            o.write((b.length >>> 8) & 0xff); o.write(b.length & 0xff);
            o.write(b, 0, b.length);
        }

        /** 诊断日志：把每个收到的 UDP 子包 ID / 长度 / 头 16 字节打出来，便于真机回传定位。 */
        private void udpTrace(String arrow, byte[] body) {
            if (!cfg.debugUdp || body == null || body.length == 0) return;
            StringBuilder h = new StringBuilder();
            for (int i = 0; i < Math.min(16, body.length); i++) {
                h.append(String.format("%02x ", body[i] & 0xff));
            }
            log("[UDP" + arrow + "] 0x" + String.format("%02x", body[0] & 0xff)
                    + " len=" + body.length + " | " + h.toString().trim());
        }

        private static String gamemodeName(int gm) {
            return gm == 0 ? "生存" : gm == 1 ? "创造" : "冒险";
        }

        /** r26：UDP 在线数只从 conns 现取，单一真值源。 */
        int onlineCountUdp() {
            int n = 0;
            for (Conn c : conns.values())
                if (c != null && c.loggedIn && !c.dropped) n++;
            return n;
        }
        private int onlineCount() {
            return hub.online.size() + onlineCountUdp();
        }

        /** r26：恢复位置并返回入服提示；同名旧会话已在 onLogin 里静默顶掉。 */
        private String onUdpJoin(String name, Conn c) {
            Map<String, Object> p = hub.world.playerJoin(name, ipOf(c));
            Object ox = p.get("x"), oy = p.get("y"), oz = p.get("z"), oh = p.get("health");
            if (ox instanceof Number) c.px = ((Number) ox).floatValue();
            if (oy instanceof Number) c.py = ((Number) oy).floatValue();
            if (oz instanceof Number) c.pz = ((Number) oz).floatValue();
            if (oh instanceof Number) c.health = ((Number) oh).intValue();
            // kb100055：物品栏 / 快捷栏 / 选中槽同坐标一起从 .dat 恢复。
            int[] sel = new int[]{ c.selectedSlot };
            hub.world.restoreInventory(p, c.invIds, c.invDamage, c.invCount,
                    c.hotbarIds, c.hotbarDamage, c.hotbarCount, sel);
            c.selectedSlot = sel[0] >= 0 && sel[0] < 9 ? sel[0] : 0;
            quiet("[玩家数据] " + name + " 恢复位置 (" + c.px + "," + c.py + "," + c.pz
                    + ") 血量=" + c.health + " 选中槽=" + c.selectedSlot);
            return hub.lang.join(name);
        }
        /** kb100055：把会话权威状态（坐标 + 物品 + 快捷栏）写回玩家档，
         *  退服与自动保存共用同一入口，避免两条路径口径漂移。 */
        private void syncPlayerState(Conn c) {
            if (c == null || c.name == null || !c.loggedIn) return;
            hub.world.writePlayerState(c.name, c.px, c.py, c.pz, c.health,
                    c.invIds, c.invDamage, c.invCount,
                    c.hotbarIds, c.hotbarDamage, c.hotbarCount, c.selectedSlot);
        }
        void syncAllPlayerStates() {
            for (Conn c : conns.values())
                if (c != null && c.loggedIn && !c.dropped) syncPlayerState(c);
        }
        /** r26：还有同名会话在线时只清会话，不写档 / 不广播退出；
         *  silent=true 用于重连顶替（不显示退出、不写过期的旧坐标）。 */
        private void onUdpQuit(Conn c, boolean silent) {
            if (c.name == null) return;
            for (Conn o : conns.values()) {
                if (o != c && !o.dropped && o.loggedIn
                        && c.name.equalsIgnoreCase(o.name)) return;
            }
            hub.world.playerLeave(c.name);
            if (silent) return;
            // kb100055：坐标 + 物品 + 快捷栏一起落盘（silent 重连顶替不写旧状态）
            syncPlayerState(c);
            String msg = hub.lang.leave(c.name);
            hub.broadcast(msg);             // TCP 会话 + 控制台
            broadcastGame(text(msg));       // PE 客户端
        }
        private void dropConn(Conn c) { dropConn(c, false); }
        private void dropConn(Conn c, boolean silent) {
            if (c == null) return;
            synchronized (c) {
                if (c.dropped) return;
                c.dropped = true;
            }
            // kb100081：PE 玩家退服，Alpha 侧同步销毁实体（0x1d）
            if (hub.javaAlpha != null && c.loggedIn && !c.javaShadow)
                hub.javaAlpha.broadcastDestroy(JavaAlphaEndpoint.peEid(c.entityId), null);
            if (cfg.playerSync && c.loggedIn) {
                for (Conn o : new ArrayList<Conn>(conns.values())) {
                    if (o != c && !o.dropped && o.loggedIn) {
                        sendTo(o, removePlayer(c));
                        sendTo(o, playerListRemove(c));
                    }
                }
            }
            conns.remove(c.key);
            onUdpQuit(c, silent);
            c.loggedIn = false;
            c.sentFrames.clear();
            c.sentAt.clear();
            c.resendCount.clear();
            c.pendingChunks.clear();
            c.sentChunks.clear();          // v0.0.2g：会话结束释放窗口标记
        }

        /** 0x1C UNCONNECTED_PONG：time(8) + guid(8) + magic(16) + strlen(2) + 广告串 */
        private byte[] pong(byte[] in) {
            long time = 0;
            if (in.length >= 9) {
                for (int i = 1; i <= 8; i++) time = (time << 8) | (in[i] & 0xffL);
            }
            // 服务器名称只取 cfg.serverName（配置文件里唯一的那一处），
            // 第二行是副标题，不再夹带名称 → 列表里不会显示两个名字。
            String advert = "MCPE;" + cfg.serverName + ";" + PROTOCOL + ";" + MC_VERSION
                    + ";" + onlineCount() + ";" + cfg.maxPlayers
                    + ";" + Long.toUnsignedString(serverGuid) + ";" + cfg.motd;
            byte[] str = advert.getBytes(StandardCharsets.UTF_8);
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x1c);
            writeLong(o, time);
            writeLong(o, serverGuid);
            o.write(RAKNET_MAGIC, 0, RAKNET_MAGIC.length);
            o.write((str.length >>> 8) & 0xff);
            o.write(str.length & 0xff);
            o.write(str, 0, str.length);
            return o.toByteArray();
        }

        /** 0x06 OPEN_CONNECTION_REPLY_1：magic(16) + guid(8) + security(0) + mtu(2) */
        private byte[] reply1(byte[] in) {
            if (!hasMagic(in, 1)) return null;
            // MTU 由 padding 长度推算：datagram 长度 + 28（IP/UDP 头）后夹到常见范围
            int mtu = Math.max(576, Math.min(1400, in.length + 28));
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x06);
            o.write(RAKNET_MAGIC, 0, RAKNET_MAGIC.length);
            writeLong(o, serverGuid);
            o.write(0);                       // use security = false（登录序列必须）
            o.write((mtu >>> 8) & 0xff);
            o.write(mtu & 0xff);
            return o.toByteArray();
        }

        /** 0x08 OPEN_CONNECTION_REPLY_2：magic(16) + guid(8) + addr(7) + mtu(2) + security(0) */
        private byte[] reply2(byte[] in, InetAddress from, int port) {
            if (!hasMagic(in, 1)) return null;
            // 0x07: magic(16) + addr(7) + mtu(2) + guid(8)
            int mtu = 1400;
            if (in.length >= 26) {
                mtu = ((in[24] & 0xff) << 8) | (in[25] & 0xff);
                if (mtu < 576 || mtu > 1400) mtu = 1400;
            }
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            o.write(0x08);
            o.write(RAKNET_MAGIC, 0, RAKNET_MAGIC.length);
            writeLong(o, serverGuid);
            writeAddress(o, from, port);
            o.write((mtu >>> 8) & 0xff);
            o.write(mtu & 0xff);
            o.write(0);                       // encryption / security = false
            return o.toByteArray();
        }

        private static boolean hasMagic(byte[] in, int off) {
            if (in.length < off + RAKNET_MAGIC.length) return false;
            for (int i = 0; i < RAKNET_MAGIC.length; i++) {
                if (in[off + i] != RAKNET_MAGIC[i]) return false;
            }
            return true;
        }

        private static void writeLong(java.io.ByteArrayOutputStream o, long v) {
            for (int i = 7; i >= 0; i--) o.write((int) ((v >>> (i * 8)) & 0xff));
        }

        /** RakNet address：1 字节版本(4) + 4 字节 IPv4 + 2 字节端口(BE) */
        private static void writeAddress(java.io.ByteArrayOutputStream o, InetAddress a, int port) {
            byte[] ip = a == null ? new byte[]{127, 0, 0, 1} : a.getAddress();
            o.write(0x04);
            for (int i = 0; i < 4; i++) o.write(i < ip.length ? (ip[i] & 0xff) : 0);
            o.write((port >>> 8) & 0xff);
            o.write(port & 0xff);
        }

        // ---- 控制台 / 指令对在线 UDP 玩家的主动推送 ----

        /** 把一个游戏包封成 Frame Set 直接发给指定 UDP 会话（不走 handle 的回包路径）。 */
        private void sendTo(Conn c, byte[] body) {
            if (c == null || c.javaShadow) return;   // kb100081：影子玩家不出 UDP
            if (sock == null || sock.isClosed() || body == null) return;
            for (byte[] frag : sendGame(c, body)) emit(c, frag);   // r18：登记可重传
        }
        private void broadcastGame(byte[] body) {
            for (Conn c : new ArrayList<Conn>(conns.values()))
                if (c.loggedIn && !c.dropped) sendTo(c, body);
        }
        /** kb100057：把 eu.b/growTree 改动的方块逐条下发 0x9f UPDATE_BLOCK。
         *  b1.7.3 由 dj.a/b 的区块通知完成，本服 PE 客户端要显式广播。 */
        void broadcastGrowth(java.util.Queue<int[]> q) {
            int[] c;
            while ((c = q.poll()) != null) {
                broadcastGame(updateBlock(c[0], c[1], c[2], c[3], c[4]));
                if (hub.javaAlpha != null)
                    hub.javaAlpha.broadcastBlock(c[0], c[1], c[2], c[3], c[4]);
            }
        }
        void udpBroadcast(String msg) { broadcastGame(text(msg)); }
        void udpTime(int t) { broadcastGame(setTime(t)); }
        /** r47：全体传送仍按 r27 口径 —— 每人只收自己的 MovePlayer，
         *  不叠加 N² 旁观者广播，免得回到「全体传送卡成 PPT 发热」。 */
        void udpTeleport(float x, float y, float z) {
            for (Conn c : new ArrayList<Conn>(conns.values()))
                if (c.loggedIn && !c.dropped) teleportConn(c, x, y, z);
        }
        /** UDP 在线玩家名（控制台 /list 用）：只列真正活跃的会话。 */
        java.util.List<String> udpNames() {
            java.util.List<String> r = new ArrayList<String>();
            for (Conn c : conns.values())
                if (c.name != null && c.loggedIn && !c.dropped) r.add(c.name);
            return r;
        }

        /** kb100037：会话源 IP（不带端口），封禁判定与 /ban-ip 解析都用它。 */
        private static String ipOf(Conn c) {
            return (c == null || c.addr == null) ? "" : c.addr.getHostAddress();
        }
        /** 在线玩家名 → 当前 IP；不在线返回空串。 */
        String udpIpOf(String name) {
            if (name == null) return "";
            for (Conn c : conns.values())
                if (c.name != null && c.loggedIn && !c.dropped
                        && c.name.equalsIgnoreCase(name)) return ipOf(c);
            return "";
        }
        /** 给在线玩家发 0x91 断开提示后清会话；封禁立即生效不靠重新登录。 */
        int udpDisconnect(String name, String msg) {
            int n = 0;
            for (Conn c : new ArrayList<Conn>(conns.values())) {
                if (c.name != null && c.loggedIn && !c.dropped
                        && c.name.equalsIgnoreCase(name)) {
                    sendTo(c, disconnect(msg)); dropConn(c); n++;
                }
            }
            return n;
        }
        int udpDisconnectIp(String ip, String msg) {
            if (ip == null || ip.isEmpty()) return 0;
            int n = 0;
            for (Conn c : new ArrayList<Conn>(conns.values())) {
                if (c.loggedIn && !c.dropped && ip.equals(ipOf(c))) {
                    sendTo(c, disconnect(msg)); dropConn(c); n++;
                }
            }
            return n;
        }

        void close() {
            alive = false;
            for (Conn c : new ArrayList<Conn>(conns.values())) dropConn(c);
            conns.clear();
            if (sock != null) { try { sock.close(); } catch (Exception ignored) {} }
        }
    }

    // =====================================================================
    // kb100067：Java Alpha 1.0.15 TCP 端点（kb100081 起为第二阶段：双向实体/
    //  方块同步 + 指令 + 位置跟随的增量区块流送）
    //  传输层：JDK 原生 java.net.ServerSocket/Socket，与 UDP/RakNet 19132 并行，
    //  共用同一份 World（方块字节同源，不复制地形/树/重力/存档）。
    //  应用层：经典协议按包 ID 分派，字符串走 DataInput/OutputStream 的
    //  modified UTF-8（readUTF/writeUTF）——与 a0.1.0.jar 里 ax/hx 包一致。
    //  聊天口径：Alpha 端默认英文；PE 颜色码 §X 先剥离，白名单外的字符（中文等）整条替换为
    //  "The current client doesn't support Chinese"，避免 hm.a(ax) 的
    //  "Illegal characters in chat" 断连与客户端乱码。
    // =====================================================================
    static final class JavaAlpha {
        static final String VERSION = "1.0.15";
        /** ek.a(x)：x.a 必须等于 13，否则 Outdated client! */
        static final int PROTOCOL = 13;
        /** kb100081：Alpha 端区块流送半径（(2R+1)² 组，R=4 → 81 组）。 */
        static final int STREAM_R = 4;
        static final String UNSUPPORTED = "The current client doesn't support Chinese";
        /** hm.a(ax) 逐字符白名单，反编译自 a0.1.0.jar（ASCII 32..126 + CP437 扩展）。
         *  中文、CJK、emoji、§ 之外的多字节字符一律不在表内。 */
        static final String CHAT_ALLOWED =
                " !\"#$%&'()*+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\]^_`abcdefghijklmnopqrstuvwxyz{|}~⌂ÇüéâäàåçêëèïîìÄÅÉæÆôöòûùÿÖÜø£Ø×ƒáíóúñÑªº¿®¬½¼¡«»";
        /** 默认英文口径：逐字符对照 Alpha 白名单，非白名单整条替换为英文提示。
         *  hm.a(ax) 还有 length>100 → "Chat message too long"，这里同步截断。
         *  kb100080：PE 侧聊天行是 "§e<名字> §f消息"，§ 颜色码不在 Alpha
         *  白名单内，旧版因此连纯 ASCII 消息都整条替换成 UNSUPPORTED。
         *  先剥离 § 与其后的色码字符，再按白名单判定；中文仍整条替换。 */
        static String sanitize(String s) {
            if (s == null) return "";
            StringBuilder sb = new StringBuilder(s.length());
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '\u00a7') { if (i + 1 < s.length()) i++; continue; }
                sb.append(c);
            }
            String t = sb.toString().trim();
            if (t.length() > 100) t = t.substring(0, 100);
            for (int i = 0; i < t.length(); i++)
                if (CHAT_ALLOWED.indexOf(t.charAt(i)) < 0) return UNSUPPORTED;
            return t;
        }
        /** Alpha 端所有服务端文案默认英文，不吃 zh_CN.lang。 */
        static String english(String zh, String en) { return en; }
    }

    /** Java Alpha 1.0.15 端点：单端口 TCP、每连接一线程、共用 hub.world。 */
    static final class JavaAlphaEndpoint {
        final SessionHub hub;
        final World world;
        final int port;
        final String bindIp;
        ServerSocket sock;
        volatile boolean alive = true;
        /** kb100071：world.loadOrCreate() 完成前为 false。端点已监听但地形未就绪，
         *  登录回执先发（解除 Logging in...），定位与区块等就绪后再补。 */
        volatile boolean worldReady = false;
        final java.util.Set<Client> clients = Collections.newSetFromMap(
                new ConcurrentHashMap<Client, Boolean>());
        final AtomicInteger nextEid = new AtomicInteger(1000);
        /** kb100078：真 FCL 堆栈 bj.a(SourceFile:157) 的 NPE 来自客户端方块注册表
         *  lm.n[id] 为 null 时仍调用 lm.g()（WorldRenderer 渲染循环）。Alpha 1.0.15
         *  的 lm.<clinit> 只注册 1..20 与 35..84（36 空缺），而服务端 World 是
         *  b1.7.3 世代：100049 砂岩基底(24)、洞穴泉/装饰等会带出未注册 id。
         *  下发 0x33 前做白名单折算，PE 侧 World 原样不动。 */
        final AtomicInteger alphaRemapped = new AtomicInteger();
        static boolean alphaBlockKnown(int id) {
            return (id >= 1 && id <= 20) || (id >= 35 && id <= 84 && id != 36);
        }
        static int alphaBlockMap(int id) {
            if (id == 0 || alphaBlockKnown(id)) return id;
            if (id == 24) return 12;   // 砂岩 → 沙，视觉最近的已注册方块
            return 1;                  // 其余未知 → 石头，避免客户端世界破洞
        }
        Thread acceptor;
        Thread keepAliveThread;

        JavaAlphaEndpoint(SessionHub hub, int port, String bindIp) {
            this.hub = hub; this.world = hub.world; this.port = port; this.bindIp = bindIp;
        }

        void bind() throws IOException {
            sock = new ServerSocket();
            InetAddress a = ("0.0.0.0".equals(bindIp) || bindIp == null || bindIp.isEmpty())
                    ? null : InetAddress.getByName(bindIp);
            sock.bind(a == null ? new InetSocketAddress(port) : new InetSocketAddress(a, port));
            acceptor = new Thread(new Runnable() {
                public void run() {
                    while (alive && sock != null && !sock.isClosed()) {
                        try {
                            Socket s = sock.accept();
                            Client c = new Client(s);
                            clients.add(c);
                            Thread t = new Thread(c, "java-alpha-" + s.getPort());
                            t.setDaemon(true); t.start();
                        } catch (Exception e) {
                            if (alive) status("[JavaAlpha] accept: " + e);
                        }
                    }
                }
            }, "java-alpha-accept");
            acceptor.setDaemon(true);
            acceptor.start();
            // kb100070：经典协议 ii(0x00) KeepAlive 由服务端周期下发；
            // 客户端 NetClientHandler 靠它维持连接，不发会停在 Logging in... 超时。
            keepAliveThread = new Thread(new Runnable() {
                public void run() {
                    while (alive) {
                        try { Thread.sleep(1000); } catch (Exception ignored) { break; }
                        for (Client c : new ArrayList<Client>(clients))
                            if (c.loggedIn) c.keepAlive();
                    }
                }
            }, "java-alpha-keepalive");
            keepAliveThread.setDaemon(true);
            keepAliveThread.start();
            status("[JavaAlpha] TCP 端点已监听 " + (bindIp == null ? "0.0.0.0" : bindIp)
                    + ":" + port + "（Alpha " + JavaAlpha.VERSION + "，默认英文）");
        }

        void close() {
            alive = false;
            if (keepAliveThread != null) keepAliveThread.interrupt();
            for (Client c : new ArrayList<Client>(clients)) c.close();
            clients.clear();
            if (sock != null) { try { sock.close(); } catch (Exception ignored) {} }
        }

        /** 下行聊天：PE 0x93 / 控制台文案 → 所有 Alpha 客户端的 0x03。
         *  kb100080：§ 颜色码剥离后中文才整条变英文提示，纯 ASCII 原样下发。 */
        void broadcastChat(String line) {
            String s = JavaAlpha.sanitize(line);
            for (Client c : new ArrayList<Client>(clients))
                if (c.loggedIn) c.sendChat(s);
        }

        // ============ kb100081：第二阶段 —— 双向实体 / 方块同步 ============
        /** PE 玩家 eid 映射到 Alpha 端独立 eid 空间，避开 Alpha 自身 1000+ 段。 */
        static int peEid(long entityId) {
            return 0x40000000 | (int) (entityId & 0x0fffffffL);
        }
        /** 0x14 Named Entity Spawn（c）。except 是发起者自己时可传 null。 */
        void broadcastSpawn(int eid, String name, double x, double y, double z,
                            Client except) {
            for (Client c : new ArrayList<Client>(clients))
                if (c.loggedIn && c != except)
                    c.sendSpawnPlayer(eid, name, x, y, z);
        }
        /** 0x22 Entity Teleport（by）。 */
        void broadcastTeleport(int eid, double x, double y, double z, Client except) {
            for (Client c : new ArrayList<Client>(clients))
                if (c.loggedIn && c != except) c.sendEntityTeleport(eid, x, y, z);
        }
        /** 0x1d Destroy Entity（cm）。 */
        void broadcastDestroy(int eid, Client except) {
            for (Client c : new ArrayList<Client>(clients))
                if (c.loggedIn && c != except) c.sendDestroyEntity(eid);
        }
        /** 0x35 Block Change（eh）。下发给 Alpha 前做与 0x33 同源的世代折算，
         *  否则 b1.7.3 新增方块会让客户端 lm.n[id] 空槽触发 bj.a(157) NPE。 */
        void broadcastBlock(int x, int y, int z, int id, int meta) {
            int mapped = alphaBlockMap(id);
            int m = (mapped == id) ? meta : 0;
            for (Client c : new ArrayList<Client>(clients))
                if (c.loggedIn) c.sendBlockChange(x, y, z, mapped, m);
        }
        // =================================================================

        /** 读 core/java-alpha.conf（补丁不带，MT 可改，升级不覆盖）。 */
        static int readPort(File root, int def) {
            File f = new File(root, "core/java-alpha.conf");
            if (!f.isFile()) return def;
            try {
                java.util.Properties p = new java.util.Properties();
                p.load(new java.io.InputStreamReader(new java.io.FileInputStream(f),
                        StandardCharsets.UTF_8));
                String v = p.getProperty("java-alpha-port", "").trim();
                if (!v.isEmpty()) return Integer.parseInt(v);
            } catch (Exception ignored) {}
            return def;
        }

        /** 0x33 Map Chunk：81920 字节 = blocks 32768 + 3 × nibble 16384，
         *  索引一律 XZY（x*2048 + z*128 + y），与 World.column() 同源；
         *  nibble 低 4 位 = 偶数索引、高 4 位 = 奇数索引，与经典协议一致。 */
        byte[] chunkData(int cx, int cz) {
            byte[] col = world.column(cx, cz);
            byte[] raw = new byte[81920];
            // kb100079：全字节安全下发。真 FCL 堆栈 bj.a(157) 的 NPE 是
            // lm.n[id] 为 null 时调 lm.g()；客户端 fr.b[] 是 signed byte，
            // 解包段一旦错位，nibble 段里 85..127 的字节会被当成方块 id
            // 命中注册表空洞。所以四个段都只用 0x00 / 0xFF / 白名单内的小值：
            // 0 空气(<=0 跳过)、0xFF 带符号 -1(<=0 跳过)、方块段全白名单。
            for (int at = 0; at < 32768; at++) {
                int id = col[at] & 255;
                int mapped = alphaBlockMap(id);
                raw[at] = (byte) mapped;
                if (mapped != id) alphaRemapped.incrementAndGet();
            }
            // meta 与 blockLight 全 0（字节 0x00，被误读也是空气）
            // skyLight 全 15（字节 0xFF，带符号 -1 被 <=0 跳过；客户端天光满值）
            for (int n = 0; n < 16384; n++) raw[65536 + n] = (byte) 0xFF;
            java.util.zip.Deflater d = new java.util.zip.Deflater();
            d.setInput(raw); d.finish();
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            while (!d.finished()) {
                int n = d.deflate(buf);
                if (n <= 0) break;
                o.write(buf, 0, n);
            }
            d.end();
            return o.toByteArray();
        }

        final class Client implements Runnable {
            final Socket s;
            java.io.DataInputStream in;
            java.io.DataOutputStream out;
            volatile boolean loggedIn;
            String name = "AlphaPlayer";
            int eid;
            /** kb100072 诊断：db.g() 切屏后每 20 tick 上行 fz(0x00)。
             *  有心跳 = gn.a(he) 切屏成功；无心跳 = GUI 帧循环在 gn.a(he) 内死掉。 */
            int guiHeartbeats;
            /** kb100070：回执线程 / 区块线程 / KeepAlive 线程共用 out，串行化写+flush。 */
            final Object writeLock = new Object();
            // ---- kb100081：权威位置 / 实体影子 / 增量区块流送 ----
            double px, py, pz;
            float yaw, pitch;
            int lastCX = Integer.MIN_VALUE, lastCZ = Integer.MIN_VALUE;
            /** 已下发的 (cx,cz) 集合，key = cx<<32 | cz。 */
            final java.util.Set<Long> sentChunks = Collections.newSetFromMap(
                    new ConcurrentHashMap<Long, Boolean>());
            /** 待下发队列：{cx, cz, 距离平方}，按距离近的优先。 */
            final java.util.Queue<long[]> pendingChunks = new ConcurrentLinkedQueue<long[]>();
            volatile boolean streaming;
            Thread streamer;
            /** PE 侧影子玩家（进 conns，但不发 UDP）。 */
            Discovery.Conn shadow;

            Client(Socket s) { this.s = s; }

            public void run() {
                try {
                    s.setTcpNoDelay(true);
                    in = new java.io.DataInputStream(new java.io.BufferedInputStream(s.getInputStream()));
                    out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(s.getOutputStream()));
                    while (alive && !s.isClosed()) {
                        int id = in.readUnsignedByte();
                        if (!handle(id)) break;
                    }
                } catch (java.io.EOFException e) {
                    // 正常断开
                } catch (Exception e) {
                    if (alive) status("[JavaAlpha] " + name + " 断开: " + e);
                } finally { close(); }
            }

            /** kb100073 诊断：登录后任意一个上行包都记一条，不局限于 0x00 心跳。
             *  一条都没有 = 客户端帧循环从 gn.a(he) 起就没活过来，与后续下发包无关。 */
            int uplinkAfterLogin;

            /** 返回 false = 断开该连接。 */
            boolean handle(int id) throws IOException {
                if (loggedIn && uplinkAfterLogin++ == 0)
                    log("[JavaAlpha] " + name + " 登录后首个上行包 0x" + Integer.toHexString(id));
                switch (id) {
                    case 0x00: {                                  // KeepAlive / GUI 心跳
                        // kb100072 诊断：真客户端切到 db(Downloading terrain) 后
                        // db.g() 每 20 tick 发 fz(0x00)；停在 mb 则一个上行包都没有。
                        guiHeartbeats++;
                        if (guiHeartbeats == 1 || guiHeartbeats % 10 == 0)
                            // kb100072 诊断：走 log() 直通，不被 kb100061 重复抑制吃掉
                            log("[JavaAlpha] " + name + " GUI 心跳 ×" + guiHeartbeats);
                        return true;
                    }
                    case 0x01: {                                  // x(0x01) Login/Handshake：ha.<clinit> 注册为 x.class
                        int proto = in.readInt();                 // x.a；ek.a(x) 要求 == 13
                        String u = in.readUTF();                 // x.b 用户名
                        in.readUTF();                             // x.c 口令位，忽略
                        if (loggedIn) return true;                // 重复登录包只吞字段，不再回执
                        if (proto != JavaAlpha.PROTOCOL) {
                            kick("Outdated client!"); return false;
                        }
                        name = JavaAlpha.sanitize(u);
                        if (name.isEmpty()) name = "AlphaPlayer";
                        eid = nextEid.incrementAndGet();
                        // kb100070：0x01 回执必须立刻单独 flush。上一版把它压在
                        // BufferedOutputStream 里等 9 个区块 lazy 生成完毕才发，
                        // 客户端 NetClientHandler 一直收不到 handleLogin，卡 Logging in...
                        writeLogin();
                        loggedIn = true;
                        status("[JavaAlpha] " + name + " 登录（Alpha " + JavaAlpha.VERSION + "）");
                        // 跨端：告诉 PE 玩家有 Java 客户端进服（英文文案）
                        if (hub.discovery != null)
                            hub.discovery.broadcastGame(hub.discovery.chat(name, "joined (Java Alpha 1.0.15)"));
                        // kb100077 单次帧循环连发：FCL 真机上 100073/100076 的 1.5s
                        // 间隔要求帧循环活 ≥3 次，而 db 屏幕在 FPS:0 下最多活 1 次，
                        // 于是 0x0d 永远排在收包队列里没人消费，停在 Downloading terrain。
                        // hx.a() 一次最多消费 100 个包、gn.a(eb) 会 Minecraft.a(null)
                        // 关掉 db 屏幕；把 0x03 / 0x0d / 9 组 0x32/0x33 全部在握手线程
                        // 连续写完，客户端只需一次 db.g() 就能一次性消费完并切进有地形的
                        // 世界。撤掉后台线程与所有 sleep，不等 worldReady（起服已生成地形）。
                        try {
                            sendChat(JavaAlpha.english("欢迎来到星落核心",
                                    "Welcome to StarfallCORE (English only)"));
                            sendSpawnLook();
                            int bcx = floorDiv(world.spawnX, 16), bcz = floorDiv(world.spawnZ, 16);
                            for (int dx = -1; dx <= 1; dx++)
                                for (int dz = -1; dz <= 1; dz++) {
                                    int ax = bcx + dx, az = bcz + dz;
                                    sentChunks.add(chunkKey(ax, az));
                                    sendChunk(ax, az);
                                }
                            log("[JavaAlpha] " + name + " 一次性下发完成（0x03/0x0d/9 组 0x32/0x33）"
                                    + " 全字节安全下发（折算 " + alphaRemapped.get() + " 格，nibble 段 0x00/0xFF）");
                        } catch (Exception e) {
                            // 下发异常不掐断读包循环，连接继续由 KeepAlive 维持
                            status("[JavaAlpha] 下发中断（连接保留）: " + e);
                        }
                        // kb100081：一次性连发之后再接第二阶段，绝不破坏
                        // 100077 验证过的单次帧循环消费节奏。
                        px = world.spawnX + 0.5; py = world.spawnY; pz = world.spawnZ + 0.5;
                        if (hub.discovery != null) {
                            shadow = hub.discovery.newJavaShadow(name, eid);
                            hub.discovery.announceJavaPlayer(shadow);   // PE 端看见 Alpha
                            hub.discovery.announcePePlayersTo(this);    // Alpha 端看见 PE
                        }
                        broadcastSpawn(eid, name, px, py, pz, this);   // 其他 Alpha 看见他
                        int bcx2 = floorDiv(world.spawnX, 16), bcz2 = floorDiv(world.spawnZ, 16);
                        startStreaming(bcx2, bcz2);
                        log("[JavaAlpha] " + name + " 第二阶段已就绪（指令/互见/流送半径 "
                                + JavaAlpha.STREAM_R + "）");
                        return true;
                    }
                    case 0x03: {                                  // Chat: String message
                        String msg = JavaAlpha.sanitize(in.readUTF());
                        if (msg.isEmpty()) return true;
                        // kb100081：Alpha 端 "/" 指令 —— 复用控制台 onCommand，
                        // 回执经 sanitize（剥 § 色码 / 中文变英文提示）回两端聊天。
                        if (msg.startsWith("/")) {
                            java.util.List<String> sink = new ArrayList<String>();
                            String prev = hub.gameCommandSource;
                            hub.gameReplySink = sink;
                            hub.gameCommandSource = name;
                            try { hub.onCommand(null, msg); }
                            finally { hub.gameReplySink = null; hub.gameCommandSource = prev; }
                            consoleOnly("[JavaAlpha指令] " + name + ": " + msg);
                            for (String line : sink) {
                                String en = JavaAlpha.sanitize(line);
                                if (en.isEmpty()) continue;
                                broadcastChat(en);
                                if (hub.discovery != null) hub.discovery.udpBroadcast(en);
                            }
                            return true;
                        }
                        String line = "<" + name + "> " + msg;
                        // 上行：Alpha → PE 0x93 / 控制台
                        if (hub.discovery != null) hub.discovery.broadcastGame(hub.discovery.chat(name, msg));
                        hub.broadcastReply("§e" + line);
                        consoleOnly("[JavaAlpha聊天] " + name + ": " + msg);
                        broadcastChat(line);
                        return true;
                    }
                    case 0x0a: skipFully(1); return true;        // fs Flying
                    case 0x0b: {   // w(0x0b) Position：4×double + onGround
                        double x = in.readDouble(), y = in.readDouble();
                        in.readDouble();                          // stance
                        double z = in.readDouble();
                        in.readUnsignedByte();                    // onGround
                        updatePosition(x, y, z);
                        return true;
                    }
                    case 0x0c: skipFully(9); return true;        // fk Look
                    case 0x0d: {   // dh(0x0d) PositionLook：4×double + 2×float + onGround
                        double x = in.readDouble(), y = in.readDouble();
                        in.readDouble();                          // stance
                        double z = in.readDouble();
                        yaw = in.readFloat(); pitch = in.readFloat();
                        in.readUnsignedByte();                    // onGround
                        updatePosition(x, y, z);
                        return true;
                    }
                    case 0x0e: {   // gp(0x0e) Digging：status,x,y,z,face
                        int st = in.readUnsignedByte();
                        int x = in.readInt(), y = in.readUnsignedByte(), z = in.readInt();
                        in.readUnsignedByte();                    // face
                        // status 2 = 破坏完成（服务端 hm.a(gp) 的 iconst_2 分支）
                        if (st == 2 && hub.discovery != null)
                            hub.discovery.setBlockBroadcast(x, y, z, 0, 0);
                        return true;
                    }
                    case 0x0f: {   // es(0x0f) Placement：short item,x,y,z,direction
                        int item = in.readUnsignedShort();
                        int x = in.readInt(), y = in.readUnsignedByte(), z = in.readInt();
                        int dir = in.readUnsignedByte();
                        // dir 255 = 使用物品（非放置）；0..5 对应六个面
                        if (dir >= 0 && dir <= 5 && hub.discovery != null
                                && hub.world.b.defs.containsKey(Integer.valueOf(item))) {
                            int[][] off = {{0,-1,0},{0,1,0},{0,0,-1},
                                           {0,0,1},{-1,0,0},{1,0,0}};
                            hub.discovery.setBlockBroadcast(x + off[dir][0],
                                    y + off[dir][1], z + off[dir][2], item, 0);
                        }
                        return true;
                    }
                    case 0x10: skipFully(6); return true;        // fi HoldingChange
                    case 0x11: skipFully(5); return true;        // eb
                    case 0x12: skipFully(5); return true;        // n  Animation
                    case 0xff: {                                  // hx Disconnect
                        String r = JavaAlpha.sanitize(in.readUTF());
                        status("[JavaAlpha] " + name + " 断开: " + r);
                        return false;
                    }
                    default:
                        // hx(0xff) 回可读原因，避免客户端只看到 End of stream
                        status("[JavaAlpha] 未支持包 0x" + Integer.toHexString(id) + "（第二阶段）");
                        kick("Unsupported packet 0x" + Integer.toHexString(id) + " (stage 2)");
                        return false;
                }
            }

            synchronized void writeLogin() throws IOException {
                // ek：new x("", "", 0) → hm.b(ha)；x.a(in/out) = int + 2×readUTF/writeUTF
                out.writeByte(0x01);
                out.writeInt(0);
                out.writeUTF("");
                out.writeUTF("");
                out.flush();          // kb100070：单独 flush，登录回执不等区块
            }

            /** dh(0x0d)：x, y+1.62, stance(y), z, yaw, pitch, onGround。 */
            synchronized void sendSpawnLook() {
                try {
                    out.writeByte(0x0d);
                    // cd.a(in): a=x, b=脚Y, d=stance, c=z；gn.a(eb) 用 eb.b 设玩家位置。
                    out.writeDouble(world.spawnX + 0.5); out.writeDouble(world.spawnY);
                    out.writeDouble(world.spawnY + 1.62); out.writeDouble(world.spawnZ + 0.5);
                    out.writeFloat(0f); out.writeFloat(0f); out.writeBoolean(false);
                    out.flush();
                } catch (Exception ignored) {}
            }

            /** ii(0x00) KeepAlive，1s 一次，对齐 hm.a() 每 20 tick 的 ii。 */
            synchronized void keepAlive() {
                try { out.writeByte(0x00); out.flush(); } catch (Exception ignored) {}
            }

            synchronized void sendChunk(int cx, int cz) throws IOException {
                // ab：先 ct(0x32) PreChunk(x,z,mode=1)，再 cs(0x33) MapChunk
                out.writeByte(0x32);
                out.writeInt(cx); out.writeInt(cz); out.writeByte(1);
                byte[] comp = chunkData(cx, cz);
                out.writeByte(0x33);
                out.writeInt(cx * 16); out.writeShort(0); out.writeInt(cz * 16);
                out.writeByte(15); out.writeByte(127); out.writeByte(15);
                out.writeInt(comp.length);
                out.write(comp);
                out.flush();
            }

            /** hx(0xff) Disconnect：UTF 原因，客户端显示可读文案而非 End of stream。 */
            synchronized void kick(String reason) {
                try {
                    out.writeByte(0xff);
                    out.writeUTF(JavaAlpha.sanitize(reason));
                    out.flush();
                } catch (Exception ignored) {}
            }

            synchronized void sendChat(String msg) {
                try {
                    out.writeByte(0x03);
                    out.writeUTF(JavaAlpha.sanitize(msg));
                    out.flush();
                } catch (Exception ignored) {}
            }

            // ---------- kb100081：经典协议实体 / 方块包 ----------
            /** 0x14 c(eq)：int eid, UTF name, 3×int(坐标×32), 2×byte(yaw/pitch), short item。 */
            synchronized void sendSpawnPlayer(int eid, String nm,
                                              double x, double y, double z) {
                try {
                    out.writeByte(0x14);
                    out.writeInt(eid);
                    out.writeUTF(JavaAlpha.sanitize(nm));
                    out.writeInt((int) Math.floor(x * 32));
                    out.writeInt((int) Math.floor(y * 32));
                    out.writeInt((int) Math.floor(z * 32));
                    out.writeByte(0); out.writeByte(0); out.writeShort(0);
                    out.flush();
                } catch (Exception ignored) {}
            }
            /** 0x22 by(db)：int eid + 3×int(×32) + byte yaw/pitch。 */
            synchronized void sendEntityTeleport(int eid, double x, double y, double z) {
                try {
                    out.writeByte(0x22);
                    out.writeInt(eid);
                    out.writeInt((int) Math.floor(x * 32));
                    out.writeInt((int) Math.floor(y * 32));
                    out.writeInt((int) Math.floor(z * 32));
                    out.writeByte(0); out.writeByte(0);
                    out.flush();
                } catch (Exception ignored) {}
            }
            /** 0x1d cm(int)：Destroy Entity。 */
            synchronized void sendDestroyEntity(int eid) {
                try { out.writeByte(0x1d); out.writeInt(eid); out.flush(); }
                catch (Exception ignored) {}
            }
            /** 0x35 eh：int x, byte y, int z, byte type, byte meta。 */
            synchronized void sendBlockChange(int x, int y, int z, int id, int meta) {
                try {
                    out.writeByte(0x35);
                    out.writeInt(x); out.writeByte(y); out.writeInt(z);
                    out.writeByte(id); out.writeByte(meta);
                    out.flush();
                } catch (Exception ignored) {}
            }

            // ---------- kb100081：位置跟随 + 增量区块 ----------
            long chunkKey(int cx, int cz) {
                return ((long) cx << 32) | (cz & 0xffffffffL);
            }
            /** 0x0b / 0x0d 上报的权威脚底坐标：同步影子、推旁观者、重排区块队列。 */
            void updatePosition(double x, double y, double z) {
                px = x; py = y; pz = z;
                if (shadow != null) {
                    shadow.px = (float) x; shadow.py = (float) y; shadow.pz = (float) z;
                    if (hub.discovery != null) hub.discovery.syncEntityToOthers(shadow);
                }
                if (hub.javaAlpha != null)
                    hub.javaAlpha.broadcastTeleport(eid, x, y, z, this);
                int cx = floorDiv((int) Math.floor(x), 16);
                int cz = floorDiv((int) Math.floor(z), 16);
                if (cx != lastCX || cz != lastCZ) {
                    lastCX = cx; lastCZ = cz;
                    refill(cx, cz);
                }
            }
            /** 按当前所在区块重排待下发队列：半径 STREAM_R 内、未发过的、近的优先。 */
            void refill(int cx, int cz) {
                java.util.List<long[]> want = new ArrayList<long[]>();
                for (int dx = -JavaAlpha.STREAM_R; dx <= JavaAlpha.STREAM_R; dx++)
                    for (int dz = -JavaAlpha.STREAM_R; dz <= JavaAlpha.STREAM_R; dz++) {
                        int ax = cx + dx, az = cz + dz;
                        if (!sentChunks.contains(chunkKey(ax, az)))
                            want.add(new long[]{ ax, az, (long) (dx * dx + dz * dz) });
                    }
                java.util.Collections.sort(want, new java.util.Comparator<long[]>() {
                    public int compare(long[] a, long[] b) {
                        return a[2] < b[2] ? -1 : (a[2] > b[2] ? 1 : 0);
                    }
                });
                pendingChunks.clear();
                for (long[] w : want) pendingChunks.add(w);
            }
            /** 独立线程按 60ms/组流送，避免一次性砸 160+ 包把 FCL 帧循环挤死。 */
            void startStreaming(int cx, int cz) {
                lastCX = cx; lastCZ = cz;
                refill(cx, cz);
                streaming = true;
                streamer = new Thread(new Runnable() {
                    public void run() {
                        while (alive && streaming && !s.isClosed()) {
                            long[] q = pendingChunks.poll();
                            if (q == null) {
                                try { Thread.sleep(120); } catch (Exception e) { return; }
                                continue;
                            }
                            long key = chunkKey((int) q[0], (int) q[1]);
                            if (sentChunks.contains(key)) continue;
                            sentChunks.add(key);
                            try { sendChunk((int) q[0], (int) q[1]); }
                            catch (Exception e) { return; }
                            try { Thread.sleep(60); } catch (Exception e) { return; }
                        }
                    }
                }, "StarfallCORE-JavaAlpha-Chunks");
                streamer.setDaemon(true);
                streamer.start();
            }

            void skipFully(int n) throws IOException {
                int left = n;
                while (left > 0) {
                    int k = in.skipBytes(left);
                    if (k <= 0) throw new java.io.EOFException();
                    left -= k;
                }
            }

            void close() {
                clients.remove(this);
                streaming = false;
                if (shadow != null && hub.discovery != null)
                    hub.discovery.removeJavaPlayer(shadow);
                if (hub.javaAlpha != null) hub.javaAlpha.broadcastDestroy(eid, this);
                if (hub.discovery != null)
                    hub.discovery.udpBroadcast(name + " left (Java Alpha 1.0.15)");
                try { s.close(); } catch (Exception ignored) {}
            }
        }
    }

    /** r12：20TPS 主循环。时间流动 / 周期同步 / 自动保存 / 断线超时。 */
    static final class GameTick implements Runnable {
        final SessionHub hub;
        volatile boolean alive = true;
        volatile long ticks;
        volatile long lastWall = System.currentTimeMillis();
        volatile double tps = 20.0;

        GameTick(SessionHub hub) { this.hub = hub; }

        public void run() {
            long window = System.currentTimeMillis();
            long inWindow = 0;
            while (alive && hub.running.get()) {
                long t0 = System.currentTimeMillis();
                try { step(); } catch (Exception e) { log("[Tick] ⚠ " + e); }
                ticks++;
                inWindow++;
                long now = System.currentTimeMillis();
                if (now - window >= 1000) {
                    tps = inWindow * 1000.0 / (now - window);
                    window = now; inWindow = 0;
                }
                long sleep = 50 - (now - t0);
                if (sleep > 0) { try { Thread.sleep(sleep); } catch (Exception ignored) {} }
            }
            alive = false;
        }

        private void step() {
            Cfg c = hub.cfg;
            if (c.timeFlow) c.worldTime = (c.worldTime + 1) % 24000;
            int tb = Math.max(1, c.timeBroadcastSeconds) * 20;
            if (ticks > 0 && ticks % tb == 0 && hub.discovery != null)
                hub.discovery.udpTime(c.worldTime);
            int as = Math.max(1, c.autosaveSeconds) * 20;
            if (ticks > 0 && ticks % as == 0) {
                // kb100055：先把在线会话的坐标/物品/快捷栏刷进 players，
                // 再落盘；否则 autosave 只保存上一次退服时的旧状态。
                if (hub.discovery != null) hub.discovery.syncAllPlayerStates();
                hub.world.saveAll();
                hub.world.saveDirty();
                hub.world.writeLevelDat();
                quiet("[自动保存] 玩家 / 脏区块 / level.dat 已落盘（时间=" + c.worldTime + "）");
            }
            if (ticks % 20 == 0 && hub.discovery != null)
                hub.discovery.checkTimeouts(c.sessionTimeout > 0
                        ? c.sessionTimeout * 1000L : 0L);
            // kb100057：b1.7.3 dj.i() 的方块随机刻（80 次 LCG 抽样/区块/tick），
            // 树苗 eu.a 两段式脉动与 eu.b/pn.a 生长都从这里驱动。
            hub.world.tickSaplings();
            if (hub.discovery != null) hub.discovery.broadcastGrowth(hub.world.growthQueue);
            // v0.0.2：服务端重力 / 悬空纠正，20TPS 推进，纠正包自带 150ms 节流
            if (hub.discovery != null) hub.discovery.physicsTick();
        }
    }

    static final class SessionHub {
        final Layout d; final Cfg cfg; final Lang lang; final World world;
        /** UDP 发现/会话层，控制台指令要能给 PE 玩家主动推包。 */
        Discovery discovery;
        /** kb100067：Java Alpha 1.0.15 TCP 端点（共用同一 World）。 */
        JavaAlphaEndpoint javaAlpha;
        final Set<Session> online = Collections.newSetFromMap(new ConcurrentHashMap<Session, Boolean>());
        final AtomicBoolean running = new AtomicBoolean(true);
        ServerSocket server;
        int requestedExit = EXIT_STOP;
        /** r12：游戏内指令的回执收集器（null=控制台，直接 log）。 */
        volatile java.util.List<String> gameReplySink;
        /** r57：游戏内指令发起者名。/say 需要知道是「哪个玩家」发的，
         *  以前 gameCommand 用 onCommand(null, raw) 把名字丢了，一律变 [server]。 */
        volatile String gameCommandSource;
        volatile GameTick tick;
        /** kb100037：根目录 ban.txt / ban_ip.txt 的唯一权威表。 */
        final BanList bans;
        /** kb100040：根目录 ops.txt 的唯一权威表。 */
        final OpList ops;

        /** kb100040：用户钦定的 op 命令全集。/help 也在其中，但非 op 仍可用 ——
         *  只是列表过滤成「自己能用的命令」，不是拦掉命令本身。 */
        static final Set<String> OP_COMMANDS = new HashSet<String>(Arrays.asList(
                "/ban", "/ban-ip", "/help", "/kick", "/reboot", "/rebootb",
                "/reboothelp", "/savenow", "/say", "/seed", "/stop", "/time",
                "/tp", "/unban", "/unban-ip", "/op", "/deop", "/grow"));

        SessionHub(Layout d, Cfg cfg, Lang lang, World world) {
            this.d = d; this.cfg = cfg; this.lang = lang; this.world = world;
            this.bans = new BanList(d.root);
            this.bans.load();
            this.ops = new OpList(d.root);
            this.ops.load();
        }

        /** r26：TCP + PE 的总在线数，满员判断 / /list / /status 统一口径。 */
        int totalOnline() {
            return online.size() + (discovery == null ? 0 : discovery.onlineCountUdp());
        }

        void bind() throws IOException {
            InetAddress addr = "0.0.0.0".equals(cfg.ip)
                    ? null : InetAddress.getByName(cfg.ip);
            // 必须先 setReuseAddress 再 bind，/reboot 软重启才能立刻重新占用同一端口
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(addr, cfg.port), 64);
        }

        int loop(final BufferedReader stdin) throws IOException {
            Thread console = new Thread(new Runnable() {
                public void run() {
                    try {
                        String line;
                        // 复用 main 传入的 reader：向导读过的缓冲不会丢，
                        // stdin 结束（管道测试）也不关服，让 accept 继续。
                        while (running.get() && (line = stdin.readLine()) != null) {
                            onCommand(null, line.trim());
                        }
                    } catch (IOException e) {
                        // stdin EOF，忽略
                    }
                }
            }, "StarfallCORE-Console");
            console.setDaemon(true);
            console.start();

            GameTick gt = new GameTick(this);
            Thread ticker = new Thread(gt, "StarfallCORE-Tick-20TPS");
            ticker.setDaemon(true);
            this.tick = gt;
            ticker.start();
            status("[星落核心] 20TPS 主循环已启动（时间流动 / 自动保存 / 超时检测）");

            while (running.get()) {
                Socket s;
                try { s = server.accept(); }
                catch (SocketException e) { break; }
                Session sess = new Session(this, s);
                Thread t = new Thread(sess, "StarfallCORE-Session-" + s.getPort());
                t.setDaemon(true);
                t.start();
            }
            return requestedExit;
        }

        void onCommand(Session from, String raw) {
            if (raw.isEmpty()) return;
            String line = raw.startsWith("/") ? raw : "/" + raw;
            String[] a = line.split("\\s+");
            String cmd = a[0].toLowerCase(Locale.ROOT);
            // kb100040：控制台（无 TCP 会话、无游戏回执槽）永远视为管理员；
            // 游戏内 / TCP 会话按 ops.txt 判定。权限拒绝只回发令方，
            // 不 log()、不 worldLine()，避免非 op 反复敲命令把日志文件刷屏。
            boolean consoleCmd = (from == null && gameReplySink == null);
            String actor = (from != null) ? from.name : gameCommandSource;
            boolean isOp = consoleCmd || ops.isOp(actor);
            if (!isOp && OP_COMMANDS.contains(cmd) && !"/help".equals(cmd)) {
                reply(from, "你没有权限使用该命令");
                return;
            }
            if ("/stop".equals(cmd)) {
                broadcast("[星落核心] 服务器正在关闭…");
                requestedExit = EXIT_STOP;
                running.set(false);
                closeServer();
            } else if ("/reboot".equals(cmd)) {
                // kb100028：/reboothelp 的四条命令全部落地。
                //   /reboot          正常重启（同 JVM 软重启，沿用旧行为）
                //   /reboot debug    彻底重启并直接打开调试菜单
                //   /reboot updata   进入更新程序（方向键选 core/rom 下的包）
                String sub = a.length >= 2 ? a[1].toLowerCase(Locale.ROOT) : "";
                int exit = EXIT_REBOOT;
                if ("debug".equals(sub)) exit = EXIT_REBOOT_DEBUG;
                else if ("updata".equals(sub)) exit = EXIT_UPDATE;
                else if (!sub.isEmpty()) {
                    reply(from, "用法: /reboot [debug|updata]，输入 /reboothelp 查看说明");
                    return;
                }
                if (exit == EXIT_REBOOT) broadcast("[星落核心] 服务器正在重启…");
                else if (exit == EXIT_REBOOT_DEBUG) broadcast("[星落核心] 正在重启进入调试模式…");
                else broadcast("[星落核心] 正在进入更新程序…");
                requestedExit = exit;
                running.set(false);
                closeServer();
            } else if ("/rebootb".equals(cmd)) {
                broadcast("[星落核心] 正在彻底重启…");
                requestedExit = EXIT_REBOOT_FULL;
                running.set(false);
                closeServer();
            } else if ("/reboothelp".equals(cmd)) {
                // kb100030：纯文案四行，控制台无时间戳、游戏内逐行聊天回执。
                String[] lines = {
                        "/reboot 正常重启",
                        "/reboot debug 重启进入调试模式",
                        "/rebootb 彻底重启",
                        "/reboot updata 进入更新程序"
                };
                boolean toChat = (from != null || gameReplySink != null);
                for (String l : lines) {
                    if (toChat) reply(from, l);
                    else worldLine(l);
                }
            } else if ("/kick".equals(cmd)) {
                // kb100039：/kick <玩家> [原因]，原因允许带空格。
                //  旧版只查 TCP 文本会话（find），PE/UDP 在线玩家一律回「玩家不在线」；
                //  且提示写死「被控制台踢出」，不走 0x91 断开屏。现在两条通道统一：
                //  UDP 发 DisconnectPacket，TCP 文本会话发同一句原文。
                if (a.length < 2) { replyPlain(from, "用法: /kick <玩家> [原因]"); return; }
                String target = a[1], reason = joinArgs(a, 2);
                String msg = reason.isEmpty() ? "你已被踢出" : "你已被踢出，原因: " + reason;
                int n = (discovery == null) ? 0 : discovery.udpDisconnect(target, msg);
                Session s = find(target);
                if (s != null) { s.kick(msg); n++; }
                if (n == 0) { replyPlain(from, "玩家不在线: " + target); return; }
                replyPlain(from, "已将 " + target + " 踢出"
                        + (reason.isEmpty() ? "" : "，原因: " + reason));
            } else if ("/ban".equals(cmd)) {
                // kb100037：/ban <玩家ID> <原因>，原因允许带空格。
                if (a.length < 2) { replyPlain(from, "用法: /ban <玩家ID> <原因>"); return; }
                String target = a[1], reason = joinArgs(a, 2);
                bans.banId(target, reason);
                replyPlain(from, "已将 " + target + " 封禁，原因: " + reason);
                String kickMsg = reason.isEmpty() ? "你已被封禁"
                        : "你已被封禁，原因: " + reason;
                if (discovery != null) discovery.udpDisconnect(target, kickMsg);
                Session s = find(target);
                if (s != null) s.kick(kickMsg);
            } else if ("/ban-ip".equals(cmd)) {
                // kb100037：/ban-ip <玩家ID或IP> <原因>。给玩家 ID 时依次从
                // 在线会话 / 封禁表旧记录 / 内存玩家数据 / Players/<id>.dat 反查 IP。
                if (a.length < 2) { replyPlain(from, "用法: /ban-ip <玩家ID或IP> <原因>"); return; }
                String arg = a[1], reason = joinArgs(a, 2);
                String ip = ipForBanArg(arg);
                if (ip.isEmpty()) {
                    replyPlain(from, "找不到 " + arg + " 的 IP（玩家不在线且无记录）");
                    return;
                }
                bans.banIp(arg, ip, reason);
                replyPlain(from, "已将 " + arg + " 封禁，IP: " + ip + " 原因: " + reason);
                String kickMsg = reason.isEmpty() ? "你IP已被封禁"
                        : "你IP已被封禁，原因: " + reason;
                if (discovery != null) discovery.udpDisconnectIp(ip, kickMsg);
                for (Session s : new ArrayList<Session>(online))
                    if (s.name != null && s.name.equalsIgnoreCase(arg)) s.kick(kickMsg);
            } else if ("/unban".equals(cmd)) {
                if (a.length < 2) { replyPlain(from, "用法: /unban <玩家ID>"); return; }
                bans.unbanId(a[1]);
                replyPlain(from, "已将 " + a[1] + " 解除封禁");
            } else if ("/unban-ip".equals(cmd)) {
                if (a.length < 2) { replyPlain(from, "用法: /unban-ip <玩家ID或IP>"); return; }
                String arg = a[1];
                String ip = bans.unbanIp(arg);
                if (ip.isEmpty()) ip = ipForBanArg(arg);
                if (ip.isEmpty()) ip = arg;
                replyPlain(from, "已将 " + arg + " 解除封禁，IP: " + ip);
            } else if ("/op".equals(cmd)) {
                // kb100040：/op <玩家ID> → <玩家ID> 成为管理员（写 ops.txt，每行一个ID）
                if (a.length < 2) { replyPlain(from, "用法: /op <玩家ID>"); return; }
                String id = a[1];
                ops.op(id);
                replyPlain(from, id + " 成为管理员");
            } else if ("/deop".equals(cmd)) {
                // kb100040：/deop <玩家ID> → <玩家ID> 不再是管理员
                if (a.length < 2) { replyPlain(from, "用法: /deop <玩家ID>"); return; }
                String id = a[1];
                ops.deop(id);
                replyPlain(from, id + " 不再是管理员");
            } else if ("/time".equals(cmd)) {
                if (a.length < 2) { reply(from, "用法: /time <0-24000|day|night>"); return; }
                int t;
                if ("day".equalsIgnoreCase(a[1])) t = 1000;
                else if ("night".equalsIgnoreCase(a[1])) t = 13000;
                else { try { t = Integer.parseInt(a[1]); }
                       catch (Exception e) { reply(from, "时间要是数字 / day / night"); return; } }
                t = Math.max(0, Math.min(24000, t));
                cfg.worldTime = t;
                if (discovery != null) discovery.udpTime(t);
                reply(from, "§a世界时间 → " + t);
            } else if ("/tp".equals(cmd)) {
                // r62：按老玩家贴的通用 /tp 口径补齐相对坐标 ~ / ~N / ~-N。
                //   /tp <x> <y> <z>             把「自己」传到坐标（r61 改订）
                //   /tp <x> <y> <z> <玩家>      把指定玩家传到坐标
                //   /tp <玩家> <x> <y> <z>      把指定玩家传到坐标
                //   /tp <玩家A> <玩家B>         A 传到 B 当前位置
                //   ~ 基准取「被传送目标」自身当前坐标（不是命令执行者），
                //     解析后回执显示绝对坐标；负数 / 小数照常支持。
                // r58：回执统一为纯文案「已将 <玩家名> 传送至 <坐标/玩家>」，
                //      坐标空格分隔、整数不带 .0；控制台无时间戳、无颜色码。
                // r60/r61 钦定的控制台 / TCP 三参数限制不照搬 Java 版，仍然保留。
                if (a.length < 3) {
                    replyPlain(from, "用法: /tp <x> <y> <z> [玩家]  或  /tp <玩家> <玩家>"); return;
                }
                // kb100040：consoleCmd 已在 onCommand 开头按同义口径声明。
                boolean tcpCmd = (from != null && gameReplySink == null);
                if (coordToken(a[1]) && (consoleCmd || (tcpCmd && a.length == 4))) {
                    replyPlain(from, "§c请在游戏内输入");
                    return;
                }
                // 两个非坐标 token = 玩家对玩家
                if (a.length == 3 && !coordToken(a[1]) && !coordToken(a[2])) {
                    String src = a[1], dst = a[2];
                    float[] pos = discovery == null ? null : discovery.udpPosition(dst);
                    if (pos == null) { replyPlain(from, "玩家不在线: " + dst); return; }
                    boolean ok = discovery != null && discovery.udpTeleport(src, pos[0], pos[1], pos[2]);
                    replyPlain(from, ok ? "已将 " + src + " 传送至 " + dst
                            : "玩家不在线: " + src);
                    return;
                }
                String target = null;
                int i = coordToken(a[1]) ? 1 : 2;           // /tp <玩家> x y z
                if (!coordToken(a[1])) target = a[1];
                if (a.length < i + 3 || !coordToken(a[i]) || !coordToken(a[i + 1])
                        || !coordToken(a[i + 2])) {
                    replyPlain(from, "坐标要是数字或 ~ 相对坐标"); return;
                }
                try {
                    // 坐标在前、名字在尾：/tp x y z <玩家>
                    if (target == null && a.length >= i + 4 && !coordToken(a[i + 3]))
                        target = a[i + 3];
                    // 多出来的参数既不是名字也拼不成坐标 → 退回用法，不静默忽略
                    if (target == null && a.length != 4) {
                        replyPlain(from, "用法: /tp <x> <y> <z> [玩家]  或  /tp <玩家> <玩家>");
                        return;
                    }
                    String self = (gameCommandSource != null && !gameCommandSource.isEmpty())
                            ? gameCommandSource : null;
                    // 相对坐标基准 = 被传送目标自身；三参数时目标就是发起者自己。
                    String baseName = (target != null) ? target : self;
                    boolean anyTilde = isTilde(a[i]) || isTilde(a[i + 1]) || isTilde(a[i + 2]);
                    float[] base = anyTilde ? tpBase(baseName) : new float[]{0f, 0f, 0f};
                    if (anyTilde && base == null) {
                        replyPlain(from, baseName == null ? "§c请在游戏内输入"
                                : "玩家不在线: " + baseName);
                        return;
                    }
                    float x = resolveCoord(a[i], base[0]),
                          y = resolveCoord(a[i + 1], base[1]),
                          z = resolveCoord(a[i + 2], base[2]);
                    if (target != null) {
                        boolean ok = discovery != null && discovery.udpTeleport(target, x, y, z);
                        replyPlain(from, ok ? "已将 " + target + " 传送至 " + coords(x, y, z)
                                : "玩家不在线: " + target);
                    } else {
                        // r61：三参数 /tp x y z = 把指令发起者「自己」传到坐标。
                        // 不再是全体传送（r27/r59 的全体回执口径作废）；控制台与 TCP
                        // 会话已在上面拦下，这里必然是游戏内 PE 玩家。
                        if (self == null) { replyPlain(from, "§c请在游戏内输入"); return; }
                        boolean ok = discovery != null && discovery.udpTeleport(self, x, y, z);
                        replyPlain(from, ok ? "已将 " + self + " 传送至 " + coords(x, y, z)
                                : "玩家不在线: " + self);
                    }
                } catch (Exception e) { replyPlain(from, "坐标要是数字或 ~ 相对坐标"); }
            } else if ("/grow".equals(cmd)) {
                // kb100057：直接跑 eu.b(dj,III,Random) 的生长链路，供服主/门禁
                // 验证 b1.7.3 树形；正常游戏内生长仍由 dj.i() 随机刻两段式驱动。
                if (a.length < 4) { replyPlain(from, "用法: /grow <x> <y> <z>"); return; }
                try {
                    int gx = Integer.parseInt(a[1]), gy = Integer.parseInt(a[2]),
                        gz = Integer.parseInt(a[3]);
                    if (world.blockAt(gx, gy, gz) != 6) {
                        replyPlain(from, "该位置没有树苗: " + gx + "," + gy + "," + gz);
                        return;
                    }
                    boolean ok = world.growTree(gx, gy, gz, world.blockRand, world.growthQueue);
                    if (discovery != null) discovery.broadcastGrowth(world.growthQueue);
                    replyPlain(from, ok ? "树苗已长成树 (" + gx + "," + gy + "," + gz + ")"
                            : "生长失败，树苗已恢复 (" + gx + "," + gy + "," + gz + ")");
                } catch (NumberFormatException e) {
                    replyPlain(from, "用法: /grow <x> <y> <z>");
                }
            } else if ("/savenow".equals(cmd) || "/save-all".equals(cmd)) {
                world.saveAll();
                world.saveDirty();
                world.writeLevelDat();
                log("[手动保存] 玩家 / 脏区块 / level.dat 已落盘");
                reply(from, "§a已保存：玩家数据 / 修改过的区块 / 世界时间");
            } else if ("/tps".equals(cmd)) {
                GameTick gt = tick;
                double t = gt == null ? 0 : gt.tps;
                long n = gt == null ? 0 : gt.ticks;
                reply(from, "§aTPS=" + String.format(Locale.ROOT, "%.1f", t)
                        + " | 已运行 " + n + " tick | 世界时间=" + cfg.worldTime);
            } else if ("/say".equals(cmd)) {
                if (a.length < 2) { reply(from, "用法: /say <消息>"); return; }
                String msg = line.substring(line.indexOf(' ') + 1);
                // r57：用户钦定格式 —— [玩家名或 server] 消息，纯文案无颜色码、
                // 无「[广播]」前缀、无时间戳。控制台 / TCP 会话 / PE 三路同一条。
                String src = "server";
                if (from != null && from.name != null && !from.name.isEmpty())
                    src = from.name;                                   // TCP 文本会话
                else if (gameReplySink != null && gameCommandSource != null
                        && !gameCommandSource.isEmpty())
                    src = gameCommandSource;                           // 游戏内 PE 玩家
                broadcastSay("[" + src + "] " + msg);
            } else if ("/list".equals(cmd)) {
                java.util.List<String> names = new ArrayList<String>();
                for (Session s : online) if (s.name != null) names.add(s.name + "(TCP)");
                if (discovery != null)
                    for (String n : discovery.udpNames()) names.add(n + "(PE)");
                reply(from, "§e在线 " + totalOnline() + "/" + cfg.maxPlayers + "："
                        + (names.isEmpty() ? "（空）" : String.join("、", names)));
            } else if ("/seed".equals(cmd)) {
                reply(from, "§e世界种子：" + cfg.seed + " | 世界名：" + cfg.worldName);
            } else if ("/status".equals(cmd)) {
                reply(from, "§e===== 运行状态（真机卡住时把这页发回来）=====");
                reply(from, "MC " + MC_VERSION + " (协议 " + PROTOCOL + ") | "
                        + cfg.ip + ":" + cfg.port + " | 世界 " + cfg.worldName);
                reply(from, "模式=" + cfg.gamemode + "(" + Discovery.gamemodeName(cfg.gamemode)
                        + ") 难度=" + cfg.difficulty + " 时间=" + cfg.worldTime
                        + " 飞行=" + (cfg.allowFlight ? 1 : 0)
                        + " 实体ID=" + (cfg.entityId >= 0 ? cfg.entityId : "自动(正ID)"));
                reply(from, "layout=" + cfg.packetLayout + " chunk-format=" + cfg.chunkFormat
                        + " len-prefix=" + cfg.chunkLengthPrefix
                        + " order-byte=" + (cfg.chunkOrderByte ? 1 : 0));
                reply(from, "debug-udp=" + (cfg.debugUdp ? 1 : 0)
                        + " console-status=" + (cfg.consoleStatus ? 1 : 0)
                        + " extra-packets=" + (cfg.extraPackets ? 1 : 0)
                        + " push-on-login=" + (cfg.pushOnLogin ? 1 : 0)
                        + " wrapper-8e=" + (cfg.wrapper8e ? 1 : 0)
                        + " chunk-radius=" + cfg.chunkRadius
                        + " player-sync=" + (cfg.playerSync ? 1 : 0)
                        + " use-client-skin=" + (cfg.useClientSkin ? 1 : 0)
                        + " skin-force-opaque=" + (cfg.skinForceOpaque ? 1 : 0)
                        + " chat=" + (cfg.chatEnabled ? 1 : 0)
                        + " build=" + (cfg.buildEnabled ? 1 : 0)
                        + " real-terrain=" + (cfg.realTerrain ? 1 : 0)
                        + " time-flow=" + (cfg.timeFlow ? 1 : 0)
                        + " autosave=" + cfg.autosaveSeconds + "s"
                        + " | 在线 " + totalOnline());
            } else if ("/ver".equals(cmd) || "/version".equals(cmd)) {
                // r54：控制台走 worldLine 纯文案（与横幅同款，无时间戳、无颜色码）；
                // 游戏内 / 指令走 reply，逐行作为聊天回执发给发令方。
                boolean toChat = (from != null || gameReplySink != null);
                for (String l : About.lines()) {
                    if (toChat) reply(from, l);
                    else worldLine(l);
                }
            } else if ("/help".equals(cmd) || "/?".equals(cmd)) {
                // r23：按用户给定格式重做 —— 一行 §6 标题 + 每页最多 6 行 §2/ 指令，
                // 指令按 abc（字典序）排列，支持 /help <页码> 翻页。
                // 不再追加版本横幅 / 在线人数 / 聊天说明等自设内容。
                final int perPage = 6;
                // 列顺序无关：下面统一按 [0] 指令名排序，保证严格 abc。
                String[][] table = {
                    {"stop", "", "关闭"},
                    {"reboot", "", "软重启"},
                    {"rebootb", "", "彻底重启"},
                    {"reboothelp", "", "重启相关指令说明"},
                    {"kick", "<玩家>", "踢出"},
                    {"time", "<0-24000|day|night>", "改时间"},
                    {"tp", "<x> <y> <z> [玩家]", "传送 / 玩家对玩家"},
                    {"grow", "<x> <y> <z>", "让树苗长成树"},
                    {"say", "<消息>", "全服广播"},
                    {"list", "", "在线"},
                    {"seed", "", "种子"},
                    {"status", "", "打印全部协议参数"},
                    {"tps", "", "实时 TPS"},
                    {"savenow", "", "立即保存"},
                    {"help", "[页码]", "指令列表"},
                    {"ver", "", "关于信息"},
                    {"version", "", "关于信息（/ver 同义）"},
                    {"ban", "<玩家ID> <原因>", "封禁玩家ID"},
                    {"ban-ip", "<玩家ID或IP> <原因>", "封禁玩家IP"},
                    {"unban", "<玩家ID>", "解封"},
                    {"unban-ip", "<玩家ID或IP>", "解封IP"},
                    {"op", "<玩家ID>", "设为管理员"},
                    {"deop", "<玩家ID>", "取消管理员"},
                };
                List<String[]> cmds = new ArrayList<String[]>(Arrays.asList(table));
                Collections.sort(cmds, new Comparator<String[]>() {
                    public int compare(String[] x, String[] y) {
                        return x[0].compareTo(y[0]);
                    }
                });
                if (!isOp) {
                    // kb100040：非 op 的 /help 只列自己能用的命令；
                    // /help 自身保留（否则列表里连「怎么看列表」都找不到）。
                    for (java.util.Iterator<String[]> it = cmds.iterator(); it.hasNext();) {
                        String[] e = it.next();
                        if (OP_COMMANDS.contains("/" + e[0]) && !"help".equals(e[0])) it.remove();
                    }
                }
                int total = (cmds.size() + perPage - 1) / perPage;
                int page = 1;
                if (a.length >= 2) {
                    try { page = Integer.parseInt(a[1]); }
                    catch (NumberFormatException ignored) { page = 1; }
                }
                if (page < 1 || page > total) page = 1;   // 越界静默回退第 1 页，不多打提示
                reply(from, "§6========= 指令列表 页 " + page + "/" + total
                        + " ( /help <页码> ) ========");
                int lo = (page - 1) * perPage;
                int hi = Math.min(lo + perPage, cmds.size());
                for (int i = lo; i < hi; i++) {
                    String[] e = cmds.get(i);
                    reply(from, "§2/" + e[0]
                            + (e[1].isEmpty() ? "" : " " + e[1])
                            + (e[2].isEmpty() ? "" : " " + e[2]));
                }
            } else {
                reply(from, "未知指令: " + cmd + "，输入 /help");
            }
        }

        private void reply(Session s, String msg) {
            if (s != null) s.send(msg);
            else if (gameReplySink != null) gameReplySink.add(msg);
            else log(msg);
        }
        /** r58：/tp 回执专用，与 /say 同款纯文案通道 —— 控制台无时间戳、无颜色码，
         *  TCP 会话 / 游戏内指令仍走原 send / sink，不重复发两遍。 */
        private void replyPlain(Session s, String msg) {
            if (s != null) s.send(msg);
            else if (gameReplySink != null) gameReplySink.add(msg);
            else worldLine(msg);
        }

        Session find(String name) {
            for (Session s : online) if (s.name != null && s.name.equalsIgnoreCase(name)) return s;
            return null;
        }

        /** kb100037：原因允许多词，拼回单个字符串；没给原因就是空串。 */
        private static String joinArgs(String[] a, int from) {
            if (a.length <= from) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < a.length; i++) {
                if (i > from) sb.append(' ');
                sb.append(a[i]);
            }
            return sb.toString();
        }
        /** IPv4 点分十进制 / 含冒号的 IPv6 形态；玩家名一般不含这些。 */
        private static boolean looksLikeIp(String s) {
            if (s == null || s.isEmpty()) return false;
            if (s.indexOf(':') >= 0) return true;
            String[] p = s.split("\\.", -1);
            if (p.length != 4) return false;
            for (String q : p) {
                if (q.isEmpty() || q.length() > 3) return false;
                for (int i = 0; i < q.length(); i++)
                    if (q.charAt(i) < '0' || q.charAt(i) > '9') return false;
                if (Integer.parseInt(q) > 255) return false;
            }
            return true;
        }
        /** /ban-ip / /unban-ip 的参数 → 实际 IP；找不到返回空串。 */
        private String ipForBanArg(String arg) {
            if (looksLikeIp(arg)) return arg;
            if (discovery != null) {
                String ip = discovery.udpIpOf(arg);
                if (!ip.isEmpty()) return ip;
            }
            String rec = bans.recordedIp(arg);
            if (!rec.isEmpty()) return rec;
            Map<String, Object> p = world.players.get(arg);
            if (p != null) {
                Object o = p.get("ip");
                if (o != null) { String v = String.valueOf(o); if (!v.isEmpty()) return v; }
            }
            return world.playerIpFromDisk(arg);
        }

        /** r47：/tp 参数分流用，避免把玩家名误当坐标。 */
        private static boolean numeric(String s) {
            if (s == null || s.isEmpty()) return false;
            try { Float.parseFloat(s); return true; }
            catch (Exception e) { return false; }
        }
        /** r62：坐标 token = 数字（含负数/小数）或 ~ / ~N / ~-N。 */
        private static boolean coordToken(String s) {
            if (s == null || s.isEmpty()) return false;
            if (numeric(s)) return true;
            return isTilde(s) && (s.length() == 1 || numeric(s.substring(1)));
        }
        private static boolean isTilde(String s) {
            return s != null && !s.isEmpty() && s.charAt(0) == '~';
        }
        /** r62：解析成绝对坐标；~ 以 base 为基准，~N / ~-N 做加减。 */
        private static float resolveCoord(String s, float base) {
            if (!isTilde(s)) return Float.parseFloat(s);
            if (s.length() == 1) return base;
            return base + Float.parseFloat(s.substring(1));
        }
        /** r62：相对坐标基准取「被传送目标」自身当前位置（UDP 移动上报回写的 px/py/pz）。 */
        private float[] tpBase(String name) {
            return (discovery == null || name == null) ? null : discovery.udpPosition(name);
        }
        /** r58：整数坐标不显示 ".0"，与服主示例「xx xx xx」一致；小数仍保留。 */
        private static String coord(float v) {
            if (!Float.isNaN(v) && !Float.isInfinite(v)
                    && v == (long) v && Math.abs(v) < 9.007199254740992E15f)
                return String.valueOf((long) v);
            return String.valueOf(v);
        }
        private static String coords(float x, float y, float z) {
            return coord(x) + " " + coord(y) + " " + coord(z);
        }

        /** r57：/say 专用广播。控制台走 worldLine（与横幅同款纯文案，无时间戳），
         *  TCP 文本会话与 PE 客户端收到同一条原文，不带颜色码、不重复发两遍。 */
        void broadcastSay(String line) {
            worldLine(line);
            for (Session s : online) s.send(line);
            if (discovery != null) discovery.udpBroadcast(line);
        }

        void broadcast(String msg) {
            log(msg);
            for (Session s : online) s.send(msg);
        }
        /** kb100040：玩家侧的聊天 / 游戏内指令回执只发 TCP 会话，不写
         *  logs/server.log —— 与 consoleOnly 一起堵住日志文件刷屏。 */
        void broadcastReply(String msg) {
            for (Session s : online) s.send(msg);
        }

        /** 原子化注册：并发下人数上限也不会被冲破。返回 false = 服务器已满。 */
        synchronized boolean register(Session s) {
            if (totalOnline() >= cfg.maxPlayers) return false;
            online.add(s);
            world.playerJoin(s.name, s.addr);
            // r16：入服文字只有用户指定的 join.message 一条，不再自己拼横幅 / 欢迎语
            broadcast(lang.join(s.name));
            return true;
        }
        void unregister(Session s) {
            if (!online.remove(s)) return;
            world.playerLeave(s.name);
            broadcast(lang.leave(s.name));          // §e<玩家> 退出了服务器
        }

        void shutdown(String reason) {
            running.set(false);
            closeServer();
            // 关服 / 软重启时，在线玩家也算「退出」：逐个触发退出提示并保存 .dat。
            // 之前直接 online.clear() 会吞掉正在断开的连接，退出广播丢失。
            for (Session s : new ArrayList<Session>(online)) {
                unregister(s);
                s.closeQuietly();
            }
            online.clear();
            status("[星落核心] " + reason + "，已保存 world/Players 数据");
        }
        private void closeServer() {
            try { if (server != null && !server.isClosed()) server.close(); }
            catch (Exception ignored) {}
        }
    }

    static final class Session implements Runnable {
        final SessionHub hub; final Socket sock; final String addr;
        BufferedReader in; PrintWriter out;
        volatile String name;
        volatile boolean alive = true;

        Session(SessionHub hub, Socket sock) {
            this.hub = hub; this.sock = sock;
            this.addr = sock.getInetAddress() == null ? "?" : sock.getInetAddress().getHostAddress();
        }
        void send(String s) {
            PrintWriter w = out;
            if (w != null) { w.println(s); w.flush(); }
        }
        void kick(String msg) {
            // kb100039：原样下发完整句，不再硬拼「你已被踢出: 」前缀
            // （/ban /ban-ip /kick 现在都自己带主语）。
            send(msg);
            closeQuietly();
        }
        void closeQuietly() {
            alive = false;
            try { sock.close(); } catch (Exception ignored) {}
        }

        public void run() {
            try {
                in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                out = new PrintWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8), true);
                // r16：不再自己拼服务器名 / 版本 / motd 横幅；只留登录所需的功能指引
                send("§e请发送 LOGIN <玩家ID>");
                String first;
                while (alive && (first = in.readLine()) != null) {
                    String line = first.trim();
                    if (line.isEmpty()) continue;
                    if (hub.totalOnline() >= hub.cfg.maxPlayers) {
                        send("§c服务器已满 (" + hub.totalOnline() + "/"
                                + hub.cfg.maxPlayers + ")，请稍后再试");
                        return;
                    }
                    String id;
                    if (line.regionMatches(true, 0, "LOGIN ", 0, 6)) id = line.substring(6).trim();
                    else id = line;
                    if (!id.matches("[A-Za-z0-9_]{1,16}")) {
                        send("§c玩家ID 非法（1-16 位字母/数字/下划线）");
                        continue;
                    }
                    if (hub.find(id) != null) {
                        send("§c该玩家已在线");
                        continue;
                    }
                    name = id;
                    if (!hub.register(this)) {
                        name = null;
                        send("§c服务器已满 (" + hub.totalOnline() + "/"
                                + hub.cfg.maxPlayers + ")，请稍后再试");
                        return;
                    }
                    break;
                }
                if (name == null) return;
                String line;
                while (alive && (line = in.readLine()) != null) {
                    String t = line.trim();
                    if (t.isEmpty()) continue;
                    if (t.startsWith("/")) hub.onCommand(this, t);
                    else hub.broadcast("§7<" + name + "> " + t);
                }
            } catch (IOException e) {
                // 断开
            } finally {
                if (name != null) hub.unregister(this);
                closeQuietly();
            }
        }
    }

    // =====================================================================
    // 小工具
    // =====================================================================
    /** 关键日志：控制台 + 文件。横幅 / 错误告警 / 指令回执 / 进程退出用它。 */
    static void log(String s) {
        String line = stamp(s);
        consoleLine(line);
        appendLogDirect(line);
    }
    /** r19：状态日志：默认只写 logs/server.log，控制台不显示；
     *  console-status=1 时恢复打印控制台（验证 / 排查用）。 */
    static void status(String s) {
        String line = stamp(s);
        if (CONSOLE_STATUS.get()) consoleLine(line);
        appendLog(line);
    }
    /** r51：内部存档流水（自动保存 / 玩家数据 / level.dat 写入）只写 logs/server.log，
     *  任何情况下都不进终端 —— 正常服务端不会在控制台刷周期存档细节。
     *  与 status() 的区别：即便 console-status=1 也保持静音（那个开关是给
     *  会话/协议/TPS 等排障状态行用的）。错误仍走 log()，手动 /save 回执仍走 log()。 */
    static void quiet(String s) {
        appendLog(stamp(s));
    }
    /**
     * r20：世界加载三行文案 —— 用户钦定格式，纯文案、不带 [HH:mm:ss] 前缀。
     * 与产品横幅同级：开服阶段一次性输出，始终进控制台 + 文件，
     * 不受 console-status / debug-udp 影响；周期状态行仍按 r19 保持静音。
     */
    static void worldLine(String s) {
        consoleLine(s);
        appendLogDirect(s);
    }
    /** kb100040：高频流水只进控制台、不落 logs/server.log —— 不让日志文件被
     *  聊天 / 游戏指令刷屏。错误、横幅、指令回执仍走 log()/worldLine()。 */
    static void consoleOnly(String s) {
        consoleLine(stamp(s));
    }
    static String stamp(String s) {
        return "[" + new SimpleDateFormat("HH:mm:ss").format(new Date()) + "] " + s;
    }
    // kb100061：控制台干净靠 console-status=0 / quiet() 不进终端 / consoleOnly()
    // 不落文件；但 status()/quiet() 默认全量写 logs/server.log，老存档读回区块
    // 失败、自动保存、玩家数据写入这类流水会在文件里堆成刷屏。日志侧补两层：
    //   log()/worldLine() 走直通（横幅、错误、回执与控制台逐行一致，不判重）；
    //   ① 连续同类行抑制：首条照写，之后每 LOG_DUP_FLUSH 条或跨过
    //      LOG_DUP_GAP_MS 写一条带计数的汇总行，不丢「发生过」这个事实；
    //   ② 首次打开时按大小轮转，避免 append 模式把手机存储吃掉。
    // 归一化只用于判重（时间戳、坐标、耗时、计数等数字 → N），原文首条不改写，
    // 因此门禁里按文案找关键事件的口径完全不受影响。
    private static final int LOG_DUP_FLUSH = 20;
    private static final long LOG_DUP_GAP_MS = 60000L;
    private static final long LOG_ROTATE_BYTES = 512L * 1024L;
    private static String LOG_LAST_KEY = null;
    private static int LOG_DUP_COUNT = 0;
    private static long LOG_DUP_SINCE = 0L;
    private static int LOG_DUP_REPORTED = 0;

    /** 判重键：去掉 [HH:mm:ss] 前缀，再把所有数字归一成 N。 */
    static String logDedupKey(String line) {
        String k = line.replaceFirst("^\\[\\d\\d:\\d\\d:\\d\\d\\] ", "");
        return k.replaceAll("-?\\d+", "N").trim();
    }

    private static void writeRaw(String line) {
        try {
            if (LOG_OUT == null) {
                java.io.File dir = new java.io.File("logs");
                if (!dir.isDirectory()) dir.mkdirs();
                java.io.File f = new java.io.File(dir, "server.log");
                if (f.isFile() && f.length() > LOG_ROTATE_BYTES) {
                    java.io.File bak = new java.io.File(dir, "server.log.1");
                    if (bak.isFile()) bak.delete();
                    f.renameTo(bak);
                }
                LOG_OUT = new java.io.PrintWriter(new java.io.OutputStreamWriter(
                        new java.io.FileOutputStream(f, true), StandardCharsets.UTF_8));
            }
            LOG_OUT.println(line);
            LOG_OUT.flush();
        } catch (Exception ignored) {}
    }

    /** 关键日志直通：不判重、不计数，只做轮转。 */
    static void appendLogDirect(String line) {
        if (!LOG_FILE.get()) return;
        try {
            synchronized (StarfallServer.class) {
                LOG_LAST_KEY = null; LOG_DUP_COUNT = 0;
                writeRaw(line);
            }
        } catch (Exception ignored) {}
    }

    static void appendLog(String line) {
        if (!LOG_FILE.get()) return;
        try {
            synchronized (StarfallServer.class) {
                String key = logDedupKey(line);
                long now = System.currentTimeMillis();
                if (!key.equals(LOG_LAST_KEY)) {
                    if (LOG_DUP_COUNT > 1 && LOG_DUP_COUNT != LOG_DUP_REPORTED)
                        writeRaw(stamp("[日志] 抑制重复行 ×" + LOG_DUP_COUNT + "：" + LOG_LAST_KEY));
                    LOG_LAST_KEY = key; LOG_DUP_COUNT = 1; LOG_DUP_SINCE = now;
                    LOG_DUP_REPORTED = 0;
                    writeRaw(line);
                    return;
                }
                LOG_DUP_COUNT++;
                if (LOG_DUP_COUNT % LOG_DUP_FLUSH == 0
                        || now - LOG_DUP_SINCE >= LOG_DUP_GAP_MS) {
                    writeRaw(stamp("[日志] 抑制重复行 ×" + LOG_DUP_COUNT + "：" + key));
                    LOG_DUP_REPORTED = LOG_DUP_COUNT;
                    LOG_DUP_SINCE = now;
                }
            }
        } catch (Exception ignored) {}
    }
    static int floorDiv(int a, int b) {
        int q = a / b;
        if ((a % b != 0) && ((a < 0) != (b < 0))) q--;
        return q;
    }
    static byte[] fill(byte[] a, byte v) { Arrays.fill(a, v); return a; }
    static byte[] readAll(File f) throws IOException {
        return Files.readAllBytes(f.toPath());
    }
    static void writeAll(File f, byte[] b) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        Files.write(f.toPath(), b);
    }
    static void close(Closeable c) { if (c != null) try { c.close(); } catch (Exception ignored) {} }
}
