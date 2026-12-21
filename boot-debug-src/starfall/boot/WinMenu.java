package starfall.boot;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.FileDescriptor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * kb100032：调试模式纯文本界面（用户给定版式，默认英文）。
 * 主菜单 6 项、语言可即时切换 CN/EN；server.properties 编辑页分「参数说明 / 参数」两段。
 * 方向键或 ww/ss 移动光标，enter 或 kk 确认，esc 或 xx 返回上一页。
 * 恢复出厂设置：三轮确认（每轮清屏），逐条打印删除日志，只删指定四项，完成后脚本自动重启。
 * 控制台编码仍由 Cjk.consoleCharset() 决定，配置读写固定 UTF-8。
 * 退出码：0 = 关闭菜单继续启动 / esc 返回；1 = 不保存并退出，不起服；
 *         2 = 恢复出厂设置完成，由脚本循环自动重启。
 */
public final class WinMenu {

    private static final String LINE_CN = "——————————————";
    private static final String LINE_EN = "------------------------------";

    /** 恢复出厂设置只删这四项，其余目录一律不动。 */
    private static final String[] FACTORY_TARGETS = {
        "./worlds", "server.properties", "./logs", "./core/first-launch.conf"
    };

    /** 恢复出厂设置用的 8 行默认配置，与主包 server.properties 逐字一致（仅作参考）。 */
    private static final String[] DEFAULT_PROPS = {
        "server-name=星落核心",
        "chunk-render-simulation-range=16",
        "server-port=19132",
        "server-ip=0.0.0.0",
        "max-players=20",
        "chunk-length-prefix=int",
        "world-name=world",
        "level-seed="
    };

    private static final String[] KEY_NOTES_EN = {
        "Name shown in server list", "Sim/view distance, spawn pregen", "UDP/TCP port, default 19132",
        "Bind address, 0.0.0.0 = all", "Max players, written into pong", "0 survival 1 creative 2 adventure",
        "Entity id, -1 = auto", "Difficulty 0-3", "Allow flight", "In-game slash commands",
        "Start world tick 0-24000", "Per-packet debug log, off by default", "Console status line, file only",
        "Extra attributes and entity packets", "Send all chunks at login once", "0.14 0x8e wrapper prefix",
        "Requested radius, drives chunk count", "Chunks per resend round", "Player list and entity sync",
        "Echo client-uploaded real skin", "Force skin alpha opaque", "World time flows",
        "SetTime broadcast interval (s)", "Auto-save interval (s)", "No-response logout seconds, 0 off",
        "Write logs/server.log", "Chat broadcast", "Place and break blocks",
        "Real terrain, 0 = flat template", "layered or columns", "Chunk length int or short",
        "Chunk index byte switch", "nukkit or legacy layout", "World name and save folder",
        "Seed, blank = random", "Server list subtitle"
    };
    private static final String[] KEY_NOTES_CN = {
        "服务器列表显示的名称", "模拟视距，影响预生成范围", "UDP/TCP 端口，默认 19132",
        "绑定地址，0.0.0.0 为全网卡", "人数上限，写进 pong 串", "0 生存 1 创造 2 冒险",
        "实体 ID，-1 为自动分配", "难度 0-3", "是否允许飞行", "游戏内 / 指令开关",
        "起始世界刻 0-24000", "逐包诊断日志，排错时才开", "控制台状态行，默认只写文件",
        "附加属性与实体数据包", "登录时一次发满区块", "0.14 的 0x8e 前缀封装",
        "请求半径，决定区块数量", "每轮补发的区块个数", "玩家列表与实体同步",
        "回显客户端上传的真实皮肤", "皮肤 alpha 强制不透明", "世界时间是否流动",
        "SetTime 广播间隔（秒）", "自动保存间隔（秒）", "无响应登出秒数，0 关闭",
        "写 logs/server.log", "聊天广播开关", "放置与破坏方块开关",
        "真实地形，0 回退平坦模板", "layered 或 columns", "区块长度字段 int 或 short",
        "区块序号字节开关", "nukkit 或 legacy 字段布局", "世界名与存档目录名",
        "种子，留空随机生成", "服务器列表副标题"
    };

    /** 仅用于「识别」个别终端发来的方向键序列，绝不输出到控制台。 */
    private static final String ESC = String.valueOf((char) 27);

    private final File cfg;
    private final LinkedHashMap<String, String> kv = new LinkedHashMap<String, String>();
    private final List<String> order = new ArrayList<String>();
    private final PrintStream out;
    private final BufferedReader in;
    /** 界面默认英文；切换只在本次会话内有效，恢复出厂后回到默认英文。 */
    private boolean ascii = true;
    private int sel = 0;
    private boolean editing = false;
    private int editSel = 0;
    private boolean dirty = false;
    private String hint = "";
    private boolean done = false;
    private int doneRc = 0;

    private WinMenu(File f) throws Exception {
        cfg = f;
        String cs = Cjk.consoleCharset();
        out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, cs);
        in = new BufferedReader(new InputStreamReader(System.in, cs));
        load();
    }

    public static void main(String[] args) throws Exception {
        drain();
        WinMenu m = new WinMenu(new File("server.properties"));
        int rc = m.loop();
        System.exit(rc);
    }

    private static void drain() {
        try {
            long t = System.currentTimeMillis() + 80;
            while (System.currentTimeMillis() < t) {
                if (System.in.available() > 0) System.in.read();
                else Thread.sleep(6);
            }
        } catch (Exception ignored) { }
    }

    // ---- 语言相关文案，全部按当前 ascii 状态即时取 ----

    private String sep() { return ascii ? LINE_EN : LINE_CN; }

    private String title() { return ascii ? "Debug mode" : "调试模式"; }

    private String help() {
        return ascii
            ? "Please use the arrow keys or ww/ss to move the cursor, enter or kk to confirm, and esc or xx to go back to the previous page."
            : "请使用方向键或 ww/ss 移动光标，enter 或 kk 确认，esc 或 xx 返回上一页。";
    }

    private String[] opts() {
        return ascii
            ? new String[]{"Switch language CN/EN", "Save and Close", "Save and start",
                           "Discard and exit", "Edit server.properties", "Restore factory settings"}
            : new String[]{"切换语言 CN/EN", "保存并关闭", "保存并启动",
                           "不保存并退出", "编辑 server.properties", "恢复出厂设置"};
    }

    private String editTitle() {
        return ascii ? "server.properties text editing" : "server.properties文本编辑";
    }

    private String editHelp() {
        return ascii
            ? "Type xx or press Esc to go back, type kk or Enter to start editing parameters,"
            : "输入xx或按esc键返回，输入kk或回车开始编辑参数，";
    }

    private String custom() { return ascii ? "custom key" : "自定义配置键"; }

    private String dirtyTag() { return ascii ? "  [modified, unsaved]" : "  [已修改，未保存]"; }

    private String hintBad() { return ascii ? "Use ww / ss / kk / esc / xx" : "输入 ww / ss / kk / esc / xx"; }

    private String hintSaved() { return ascii ? "modified, unsaved" : "已修改，未保存"; }

    private String editTip() {
        return ascii ? "  New value + Enter / true / false / esc : "
                     : "  输入新值后回车 · true / false · esc 返回 : ";
    }

    private String langHint() { return ascii ? "Language switched to EN" : "语言已切换为 CN"; }

    private String cancelHint() { return ascii ? "Cancelled" : "已取消"; }

    private String factoryDone() { return ascii ? "Factory reset complete, restarting…" : "恢复出厂设置完成，正在自动重启…"; }

    // ---- 配置读写 ----

    private void load() throws Exception {
        kv.clear(); order.clear();
        if (!cfg.isFile()) return;
        BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(cfg), "UTF-8"));
        try {
            String l;
            while ((l = r.readLine()) != null) {
                if (l.trim().isEmpty() || l.trim().startsWith("#")) continue;
                int p = l.indexOf('=');
                if (p < 0) continue;
                String k = l.substring(0, p).trim(), v = l.substring(p + 1);
                if (!kv.containsKey(k)) order.add(k);
                kv.put(k, v);
            }
        } finally { r.close(); }
    }

    private void save() throws Exception {
        OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(cfg), "UTF-8");
        try { for (String k : order) w.write(k + "=" + kv.get(k) + "\n"); }
        finally { w.close(); }
    }

    private void line(String s) { out.println(s); }

    /** 不用 ANSI VT（cmd 不认），靠空行把上一屏推走，达到清屏提示效果。 */
    private void clearScreen() {
        for (int i = 0; i < 50; i++) out.println();
        out.flush();
    }

    // ---- 恢复出厂设置：三轮确认 ----

    private String fq1() {
        return ascii ? "Are you sure you want to restore factory settings?"
                     : "你确定要恢复出厂设置吗？";
    }
    private String fq2() {
        return ascii
            ? "Do you really want to reset to factory settings? Doing so will permanently erase the data in your server directory."
            : "你真的要恢复出厂设置吗？那样的话会使你服务器目录下的数据永远丢失";
    }
    private String fYN() { return ascii ? "Please enter Y or N:" : "请输入Y或N:"; }
    private String fFinal() {
        return ascii ? "Please enter \"I confirm to restore factory settings\" or N:"
                     : "请输入\"我确定恢复出厂设置\"或N:";
    }
    private String fYes() { return ascii ? "y" : "y"; }
    private String fConfirmPhrase() {
        return ascii ? "I confirm to restore factory settings" : "我确定恢复出厂设置";
    }

    private String readLine() throws Exception {
        String s = in.readLine();
        return s == null ? null : s.trim();
    }

    /** @return true 表示三轮全部确认通过 */
    private boolean factoryConfirm() throws Exception {
        // 第一轮
        clearScreen();
        line(fq1()); line(sep()); line(fYN()); out.flush();
        String s = readLine();
        if (s == null || !s.equalsIgnoreCase("y")) { hint = cancelHint(); return false; }
        // 第二轮
        clearScreen();
        line(fq2()); line(sep()); line(fYN()); out.flush();
        s = readLine();
        if (s == null || !s.equalsIgnoreCase("y")) { hint = cancelHint(); return false; }
        // 第三轮：警告文案与第二轮一致，输入提示换成确认短语
        clearScreen();
        line(fq2()); line(sep()); line(fFinal()); out.flush();
        s = readLine();
        if (s == null || s.equalsIgnoreCase("n")) { hint = cancelHint(); return false; }
        String phrase = fConfirmPhrase();
        String q = s;
        if (q.length() >= 2 && ((q.startsWith("\"") && q.endsWith("\""))
                || (q.startsWith("“") && q.endsWith("”")))) {
            q = q.substring(1, q.length() - 1).trim();
        }
        if (!q.equals(phrase)) { hint = cancelHint(); return false; }
        return true;
    }

    /** 递归收集待删项（显示路径 + 实际 File），只用于打印日志与倒序删除。 */
    private void collect(File f, String disp, List<String> paths, List<File> files) {
        if (!f.exists()) return;
        paths.add(disp); files.add(f);
        if (f.isDirectory()) {
            File[] ch = f.listFiles();
            if (ch != null) {
                for (File c : ch) collect(c, disp + "/" + c.getName(), paths, files);
            }
        }
    }

    /** 确定后逐条打印删除日志，只删 FACTORY_TARGETS，完成后交给脚本自动重启。 */
    private void factoryReset() throws Exception {
        List<String> paths = new ArrayList<String>();
        List<File> files = new ArrayList<File>();
        for (String t : FACTORY_TARGETS) collect(new File(t), t, paths, files);
        String verb = ascii ? "Deleting" : "正在删除";
        for (String p : paths) line(verb + p);
        for (int i = files.size() - 1; i >= 0; i--) {
            try { files.get(i).delete(); } catch (Exception ignored) { }
        }
        line(sep());
        line(factoryDone());
        out.flush();
        ascii = true;          // 恢复出厂后界面回到默认英文
        done = true; doneRc = 2;
    }

    // ---- 渲染 ----

    private void render() {
        if (editing) {
            line(editTitle());
            line(editHelp());
            line(sep());
            String[] notes = ascii ? KEY_NOTES_EN : KEY_NOTES_CN;
            String note = editSel < notes.length ? notes[editSel] : custom();
            if (editSel < order.size()) note = order.get(editSel) + " : " + note;
            line(note);
            line(sep());
            int i = 0;
            for (String k : order) {
                if (i < editSel - 8) { i++; continue; }
                if (i > editSel + 8) break;
                line((i == editSel ? ">" : " ") + k + " = " + kv.get(k));
                i++;
            }
        } else {
            line(title() + (dirty ? dirtyTag() : ""));
            line(help());
            line(sep());
            String[] o = opts();
            for (int i = 0; i < o.length; i++) line((i == sel ? ">" : " ") + o[i]);
        }
        if (!hint.isEmpty()) line("  >> " + hint);
        line(sep());
        out.flush();
        hint = "";
    }

    private int loop() throws Exception {
        render();
        while (true) {
            String s = readLine();
            if (s == null) return 0;
            if (s.equals(ESC + "[A") || s.equalsIgnoreCase("ww")) {
                move(-1); render(); continue;
            }
            if (s.equals(ESC + "[B") || s.equalsIgnoreCase("ss")) {
                move(1); render(); continue;
            }
            if (s.equalsIgnoreCase("esc") || s.equalsIgnoreCase("xx")) {
                if (editing) { editing = false; render(); continue; }
                return 0;
            }
            if (s.isEmpty() || s.equalsIgnoreCase("kk") || s.equalsIgnoreCase("enter")) {
                confirm();
                if (done) return doneRc;
                render();
                continue;
            }
            if (!editing && s.matches("[1-6]")) {
                sel = Integer.parseInt(s) - 1; render(); continue;
            }
            if (editing && (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false")
                    || s.equals("0") || s.equals("1"))) {
                String k = order.get(editSel);
                kv.put(k, flip(kv.get(k), s));
                dirty = true; hint = hintSaved(); render(); continue;
            }
            hint = editing ? editTip().trim() : hintBad();
            render();
        }
    }

    private void move(int d) {
        if (editing) editSel = Math.max(0, Math.min(order.size() - 1, editSel + d));
        else sel = (sel + d + opts().length) % opts().length;
    }

    private void confirm() throws Exception {
        if (editing) {
            if (order.isEmpty()) return;
            String k = order.get(editSel);
            out.print(editTip()); out.flush();
            String nv = readLine();
            if (nv == null || nv.isEmpty() || nv.equalsIgnoreCase("esc") || nv.equalsIgnoreCase("xx")) return;
            kv.put(k, apply(k, kv.get(k), nv));
            dirty = true; hint = hintSaved();
            return;
        }
        switch (sel) {
            case 0:                       // 切换语言 CN/EN（仅本次会话）
                ascii = !ascii; hint = langHint(); return;
            case 1:                       // 保存并关闭（关闭菜单，继续启动）
                save(); done = true; doneRc = 0; return;
            case 2:                       // 保存并启动
                save(); done = true; doneRc = 0; return;
            case 3:                       // 不保存并退出（丢弃本次改动、不起服）
                done = true; doneRc = 1; return;
            case 4:                       // 编辑 server.properties
                editing = true; editSel = 0; return;
            case 5:                       // 恢复出厂设置
                if (factoryConfirm()) factoryReset();
                return;
            default:
                return;
        }
    }

    private static String apply(String k, String old, String nv) {
        String o = old == null ? "" : old.trim();
        boolean oldBool = o.equals("0") || o.equals("1")
                || o.equalsIgnoreCase("true") || o.equalsIgnoreCase("false");
        boolean newBool = nv.equals("0") || nv.equals("1")
                || nv.equalsIgnoreCase("true") || nv.equalsIgnoreCase("false");
        if (oldBool && newBool) return flip(o, nv);
        return nv;
    }

    private static String flip(String old, String s) {
        String o = old == null ? "" : old.trim();
        if (o.equals("0") || o.equalsIgnoreCase("false")) {
            return (s.equals("1") || s.equalsIgnoreCase("true")) ? "1" : "0";
        }
        if (o.equals("1") || o.equalsIgnoreCase("true")) {
            return (s.equals("0") || s.equalsIgnoreCase("false")) ? "0" : "1";
        }
        return s;
    }
}
