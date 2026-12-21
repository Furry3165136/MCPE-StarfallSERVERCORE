package starfall.boot;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** kb100036：core/build.prop 的唯一读写口径。
 *  旧更新程序把 build 当纯数字文件读写；现在规范成两行
 *  version: <core/version>\nbuild: <n>.<6位kb>\n。
 *  readTrim 对 build.prop 返回其中的 build 值（供水位比较），
 *  write 把旧的纯数字写入自动包装成规范两行。 */
public final class BuildProp {
    private BuildProp() {}

    public static String readTrim(File f) {
        String t = raw(f);
        if (!"build.prop".equals(f.getName())) return t;
        // 旧机器只有纯数字的 core/build；缺 build.prop 时按它读，
        // 这样更新程序的水位比较在迁移前也不会失真。
        if (t.length() == 0) {
            String legacy = raw(new File(f.getParentFile(), "build"));
            if (legacy.length() > 0) return legacy;
        }
        for (String line : t.split("\\r?\\n")) {
            String s = line.trim();
            if (s.startsWith("build:")) return s.substring(6).trim();
        }
        return t;                      // 兼容旧纯数字内容
    }

    public static void write(File f, String content) throws Exception {
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new Exception("mkdir " + parent);
        String out = content;
        if ("build.prop".equals(f.getName()) && !content.contains("build:")) {
            out = "version: " + readVersion(parent) + "\nbuild: "
                    + content.trim() + "\n";
        }
        Files.write(f.toPath(), out.getBytes(StandardCharsets.UTF_8));
        if ("build.prop".equals(f.getName())) {
            try { Files.deleteIfExists(new File(f.getParentFile(), "build").toPath()); }
            catch (Exception ignored) {}   // 迁移完清掉旧纯数字文件，避免双份
        }
    }

    private static String readVersion(File coreDir) {
        try {
            String s = new String(Files.readAllBytes(
                    new File(coreDir, "version").toPath()), StandardCharsets.UTF_8).trim();
            return s.length() == 0 ? "Alpha v0.0.3" : s;
        } catch (Exception e) { return "Alpha v0.0.3"; }
    }

    private static String raw(File f) {
        if (!f.isFile()) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (Exception e) { return ""; }
    }
}
