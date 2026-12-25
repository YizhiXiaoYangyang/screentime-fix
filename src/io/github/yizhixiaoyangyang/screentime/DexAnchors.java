package io.github.yizhixiaoyangyang.screentime;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 轻量 DEX 引用扫描（纯 Java，不依赖 Android 隐藏 API）。
 *
 * 目的：小米设置升级换混淆名后，仍按「谁的方法体直接碰到了模型类」找到查询入口。
 * 做法：从 APK / split APK 里读出 classes*.dex，解析 DEX 头部/字符串/类型/方法/类定义，
 * 对每个有代码的方法扫 16 位指令流：
 *   - 指令后紧跟 model 类型的 type index（const-class / check-cast / instance-of / new-instance / new-array）
 *   - invoke-* 的方法引用落在「模型类 / 模型 Kt 帮助类 / 返回或参数含模型类」的方法上
 * 只负责「报候选」，最终是否 hook 由 HookEntry 再做方法签名与运行时结果类型校验。
 */
final class DexAnchors {

    static final class Hit {
        final String className;
        final String methodName;
        final String descriptor;

        Hit(String className, String methodName, String descriptor) {
            this.className = className;
            this.methodName = methodName;
            this.descriptor = descriptor;
        }

        String key() {
            return className + "#" + methodName + descriptor;
        }
    }

    private DexAnchors() {
    }

    /** A5：单个 dex 读入上限（64MB），防坏包/超大 entry 把模块进程内存吃光 */
    private static final int MAX_DEX_BYTES = 64 * 1024 * 1024;

    static List<Hit> scan(String[] apkPaths, String[] modelTypeDescriptors) {
        Map<String, Hit> out = new LinkedHashMap<>();
        if (apkPaths == null || modelTypeDescriptors == null || modelTypeDescriptors.length == 0) {
            return new ArrayList<>(out.values());
        }
        Set<String> targets = new HashSet<>();
        for (String d : modelTypeDescriptors) {
            if (d != null && !d.isEmpty()) targets.add(d);
        }
        for (String path : apkPaths) {
            if (path == null || path.isEmpty() || !new File(path).isFile()) continue;
            ZipFile zf = null;
            try {
                zf = new ZipFile(path);
            } catch (Throwable ignored) {
                continue;
            }
            try {
                Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    String n = ze.getName();
                    // A5：只认 classes.dex / classesN.dex
                    if (!isDexEntry(n)) continue;
                    InputStream in = null;
                    // A5：逐个 entry 独立 try-catch，坏一个 dex 不拖累后面的
                    try {
                        in = zf.getInputStream(ze);
                        byte[] dex = readAll(in);
                        if (dex != null) scanDex(dex, targets, out);
                    } catch (Throwable ignored) {
                    } finally {
                        if (in != null) {
                            try { in.close(); } catch (Throwable ignored) { }
                        }
                    }
                }
            } finally {
                if (zf != null) {
                    try { zf.close(); } catch (Throwable ignored) { }
                }
            }
        }
        return new ArrayList<>(out.values());
    }

    static List<String> listClasses(String[] apkPaths) {
        Set<String> out = new HashSet<>();
        if (apkPaths == null) return new ArrayList<>();
        for (String path : apkPaths) {
            if (path == null || path.isEmpty() || !new File(path).isFile()) continue;
            ZipFile zf = null;
            try {
                zf = new ZipFile(path);
            } catch (Throwable ignored) {
                continue;
            }
            try {
                Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    String n = ze.getName();
                    if (!isDexEntry(n)) continue;
                    InputStream in = null;
                    try {
                        in = zf.getInputStream(ze);
                        byte[] dex = readAll(in);
                        if (dex != null) collectClassNames(dex, out);
                    } catch (Throwable ignored) {
                    } finally {
                        if (in != null) {
                            try { in.close(); } catch (Throwable ignored) { }
                        }
                    }
                }
            } finally {
                if (zf != null) {
                    try { zf.close(); } catch (Throwable ignored) { }
                }
            }
        }
        return new ArrayList<>(out);
    }

    /** A5：只认 classes.dex / classesN.dex（N 全数字）；assets 等其它 entry 不看。 */
    private static boolean isDexEntry(String n) {
        if (n == null) return false;
        if ("classes.dex".equals(n)) return true;
        if (!n.startsWith("classes") || !n.endsWith(".dex")) return false;
        int midLen = n.length() - "classes".length() - ".dex".length();
        if (midLen <= 0) return false;
        for (int i = "classes".length(); i < "classes".length() + midLen; i++) {
            char ch = n.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    /** A5：dex 表是否越界（size 为负 / 偏移或整表超出文件长度都判无效）。 */
    private static boolean tableOk(byte[] dex, int size, int off, int elem) {
        if (size < 0 || off < 0) return false;
        if (size == 0) return true;
        if (off >= dex.length) return false;
        long end = (long) off + (long) size * (long) elem;
        return end <= dex.length;
    }

    private static void collectClassNames(byte[] dex, Set<String> out) {
        try {
            if (dex.length < 0x70) return;
            if (!(dex[0] == 'd' && dex[1] == 'e' && dex[2] == 'x' && dex[3] == '\n')) return;
            int stringIdsSize = readInt(dex, 0x38);
            int stringIdsOff = readInt(dex, 0x3c);
            int typeIdsSize = readInt(dex, 0x40);
            int typeIdsOff = readInt(dex, 0x44);
            int classDefsSize = readInt(dex, 0x60);
            int classDefsOff = readInt(dex, 0x64);
            // A5：表越界（坏包/截断）直接放弃这个 dex
            if (!tableOk(dex, stringIdsSize, stringIdsOff, 4)
                    || !tableOk(dex, typeIdsSize, typeIdsOff, 4)
                    || !tableOk(dex, classDefsSize, classDefsOff, 32)) return;
            if (typeIdsSize <= 0 || typeIdsOff <= 0 || classDefsSize <= 0) return;
            for (int ci = 0; ci < classDefsSize; ci++) {
                int cd = classDefsOff + ci * 32;
                if (cd + 32 > dex.length) break;
                int clsIdx = readInt(dex, cd);
                if (clsIdx < 0 || clsIdx >= typeIdsSize) continue;
                int strIdx = readInt(dex, typeIdsOff + clsIdx * 4);
                String s = readString(dex, stringIdsOff, stringIdsSize, strIdx);
                if (s == null) continue;
                String dot = descToDot(s);
                if (!dot.isEmpty()) out.add(dot);
            }
        } catch (Throwable ignored) {
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            // A5：上限 64MB，超了直接放弃这个 dex（抛给外层逐个 entry 的 catch）
            if (bos.size() + n > MAX_DEX_BYTES) throw new java.io.IOException("dex too large");
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static void scanDex(byte[] dex, Set<String> targets, Map<String, Hit> out) {
        try {
            if (dex.length < 0x70) return;
            if (!(dex[0] == 'd' && dex[1] == 'e' && dex[2] == 'x' && dex[3] == '\n')) return;
            int stringIdsSize = readInt(dex, 0x38);
            int stringIdsOff = readInt(dex, 0x3c);
            int typeIdsSize = readInt(dex, 0x40);
            int typeIdsOff = readInt(dex, 0x44);
            int protoIdsSize = readInt(dex, 0x48);
            int protoIdsOff = readInt(dex, 0x4c);
            int methodIdsSize = readInt(dex, 0x58);
            int methodIdsOff = readInt(dex, 0x5c);
            int classDefsSize = readInt(dex, 0x60);
            int classDefsOff = readInt(dex, 0x64);

            // A5：头部各表的上界校验——任意一张表越界就判这个 dex 无效，别继续按坏偏移读
            if (!tableOk(dex, stringIdsSize, stringIdsOff, 4)
                    || !tableOk(dex, typeIdsSize, typeIdsOff, 4)
                    || !tableOk(dex, protoIdsSize, protoIdsOff, 12)
                    || !tableOk(dex, methodIdsSize, methodIdsOff, 8)
                    || !tableOk(dex, classDefsSize, classDefsOff, 32)) return;

            if (typeIdsSize <= 0 || typeIdsOff <= 0 || classDefsSize <= 0) return;

            Set<Integer> targetTypes = new HashSet<>();
            Map<Integer, String> typeDesc = new HashMap<>();
            for (int i = 0; i < typeIdsSize; i++) {
                int strIdx = readInt(dex, typeIdsOff + i * 4);
                String s = readString(dex, stringIdsOff, stringIdsSize, strIdx);
                if (s == null) continue;
                typeDesc.put(i, s);
                if (targets.contains(s)) targetTypes.add(i);
            }
            if (targetTypes.isEmpty()) return;

            // 方法引用：owner 在模型/Kt 包内，或者返回/参数类型是模型类。
            Set<Integer> targetMethods = new HashSet<>();
            for (int i = 0; i < methodIdsSize; i++) {
                int off = methodIdsOff + i * 8;
                if (off + 8 > dex.length) break;
                int clsIdx = readUShort(dex, off);
                int protoIdx = readUShort(dex, off + 2);
                String owner = typeDesc.get(clsIdx);
                if (owner == null) continue;
                boolean hit = targetTypes.contains(clsIdx);
                if (!hit && protoIdx >= 0 && protoIdx < protoIdsSize && protoIdsOff > 0) {
                    int po = protoIdsOff + protoIdx * 12;
                    if (po + 12 <= dex.length) {
                        int retTypeIdx = readInt(dex, po + 4);
                        if (targetTypes.contains(retTypeIdx)) hit = true;
                        int paramsOff = readInt(dex, po + 8);
                        if (!hit && paramsOff > 0) {
                            int pcount = readInt(dex, paramsOff);
                            // A5：参数个数上界校验，防坏包 pcount 超大导致超长循环
                            if (pcount > 200 || (long) paramsOff + 4L + (long) pcount * 2L > dex.length) {
                                pcount = 0;
                            }
                            for (int p = 0; p < pcount; p++) {
                                int ti = readUShort(dex, paramsOff + 4 + p * 2);
                                if (targetTypes.contains(ti)) {
                                    hit = true;
                                    break;
                                }
                            }
                        }
                    }
                }
                if (hit) targetMethods.add(i);
            }

            for (int ci = 0; ci < classDefsSize; ci++) {
                int cd = classDefsOff + ci * 32;
                if (cd + 32 > dex.length) break;
                int classIdx = readInt(dex, cd);
                int classDataOff = readInt(dex, cd + 24);
                if (classDataOff <= 0 || classDataOff >= dex.length) continue;
                String cls = typeDesc.get(classIdx);
                if (cls == null) continue;
                String dot = descToDot(cls);

                int p = classDataOff;
                int[] q = new int[1];
                p = uleb(dex, p, q);
                int staticFields = q[0];
                p = uleb(dex, p, q);
                int instanceFields = q[0];
                p = uleb(dex, p, q);
                int directMethods = q[0];
                p = uleb(dex, p, q);
                int virtualMethods = q[0];

                for (int f = 0; f < staticFields + instanceFields; f++) {
                    p = uleb(dex, p, q);
                    p = uleb(dex, p, q);
                    if (p < 0 || p >= dex.length) break;
                }
                // direct_methods 与 virtual_methods 各自独立编号：每组第一项是绝对索引，其后是相对上一项的差。
                int[] counts = {directMethods, virtualMethods};
                for (int c = 0; c < 2; c++) {
                    int methodIdx = 0;
                    for (int m = 0; m < counts[c]; m++) {
                        p = uleb(dex, p, q);
                        if (p < 0 || p >= dex.length) break;
                        methodIdx += q[0];
                        p = uleb(dex, p, q);     // access_flags
                        p = uleb(dex, p, q);     // code_off
                        int codeOff = q[0];
                        if (p < 0 || p >= dex.length) break;
                        if (codeOff <= 0 || methodIdx >= methodIdsSize) continue;
                        if (!methodRefsTarget(dex, codeOff, targetTypes, targetMethods)) continue;

                        int mo = methodIdsOff + methodIdx * 8;
                        if (mo + 8 > dex.length) continue;
                        int protoI = readUShort(dex, mo + 2);
                        int nameI = readInt(dex, mo + 4);
                        String name = readString(dex, stringIdsOff, stringIdsSize, nameI);
                        if (name == null) continue;
                        String desc = protoReturnDescriptor(dex, protoIdsOff, protoIdsSize, protoI, typeDesc);
                        Hit h = new Hit(dot, name, desc);
                        out.put(h.key(), h);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean methodRefsTarget(byte[] dex, int codeOff, Set<Integer> targetTypes,
                                            Set<Integer> targetMethods) {
        if (codeOff <= 0 || codeOff + 16 > dex.length) return false;
        int insnsSize = readInt(dex, codeOff + 12);
        if (insnsSize <= 0) return false;
        int base = codeOff + 16;
        long end = (long) base + (long) insnsSize * 2L;
        if (end > dex.length) insnsSize = (dex.length - base) / 2;
        if (insnsSize < 2) return false;
        int prevUnit = -1;
        for (int i = 0; i < insnsSize; i++) {
            int unit = readUShort(dex, base + i * 2);
            if (prevUnit >= 0) {
                int op = prevUnit & 0xff;
                // 21c: const-class / check-cast / instance-of / new-instance / new-array / filled-new-array
                if (op == 0x1c || op == 0x1f || op == 0x20 || op == 0x22 || op == 0x23
                        || op == 0x24 || op == 0x25) {
                    if (targetTypes.contains(unit)) return true;
                }
                // 35c/3rc: invoke-virtual..interface / invoke-*range
                if ((op >= 0x6e && op <= 0x72) || (op >= 0x74 && op <= 0x78)) {
                    if (targetMethods.contains(unit)) return true;
                }
            }
            prevUnit = unit;
        }
        return false;
    }

    private static String protoReturnDescriptor(byte[] dex, int protoIdsOff, int protoIdsSize,
                                                int protoIdx, Map<Integer, String> typeDesc) {
        try {
            if (protoIdx < 0 || protoIdx >= protoIdsSize || protoIdsOff <= 0) return "";
            int po = protoIdsOff + protoIdx * 12;
            if (po + 12 > dex.length) return "";
            int ret = readInt(dex, po + 4);
            String r = typeDesc.get(ret);
            return r == null ? "" : r;
        } catch (Throwable t) {
            return "";
        }
    }

    private static String readString(byte[] dex, int stringIdsOff, int stringIdsSize, int idx) {
        try {
            if (idx < 0 || idx >= stringIdsSize) return null;
            int offPos = stringIdsOff + idx * 4;
            if (offPos + 4 > dex.length) return null;
            int dataOff = readInt(dex, offPos);
            if (dataOff <= 0 || dataOff >= dex.length) return null;
            int p = dataOff;
            int[] q = new int[1];
            p = uleb(dex, p, q);
            if (p < 0 || p >= dex.length) return null;
            int start = p;
            while (p < dex.length && dex[p] != 0) p++;
            int len = p - start;
            if (len <= 0) return "";
            return new String(dex, start, len, "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    private static int uleb(byte[] b, int off, int[] out) {
        try {
            long result = 0;
            int shift = 0;
            int p = off;
            while (p < b.length && shift < 35) {
                int x = b[p++] & 0xff;
                result |= (long) (x & 0x7f) << shift;
                if ((x & 0x80) == 0) break;
                shift += 7;
            }
            out[0] = (int) result;
            return p;
        } catch (Throwable t) {
            out[0] = 0;
            return b.length;
        }
    }

    private static int readInt(byte[] b, int off) {
        if (off < 0 || off + 4 > b.length) return 0;
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    private static int readUShort(byte[] b, int off) {
        if (off < 0 || off + 2 > b.length) return 0;
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static String descToDot(String desc) {
        if (desc == null || desc.length() < 2) return "";
        if (desc.charAt(0) == 'L' && desc.endsWith(";")) {
            return desc.substring(1, desc.length() - 1).replace('/', '.');
        }
        return desc;
    }
}
