/*
 * 单文件 Xposed 模块：系统更新（com.android.updater）自动复制更新包下载链接
 *
 * 功能：
 *   - 仅在 com.android.updater.UpdateActivity 生效
 *   - 检测到有更新（能从回调参数或缓存对象里提取到下载 URL）时，
 *     把更新包下载 URL 复制到剪贴板，并 Toast 提示
 *
 * 兼容性设计（不写死混淆后的方法名/字段名）：
 *   - 扫描 UpdateActivity 及其同包父类中、参数包含模型类型的全部方法并 Hook
 *     （回调方法用「模型参数 >= 3 且 int 参数 >= 3」的签名形状识别）
 *   - 模型类 / 字段先按候选名找，失败后按参数类型、字段类型、字段值特征推断
 *   - URL 来源依次启发式尝试：OTA(mirrors + version + filename) / COTA / APEX / XMS
 *   - 当前版本的 t4 / I4 / B0.h 等混淆名不出现在定位逻辑里（仅此注释提及）
 *
 * 安装：
 *   AndroidManifest.xml 的 <application> 下添加：
 *     <meta-data android:name="xposedmodule" android:value="true" />
 *     <meta-data android:name="xposeddescription" android:value="系统更新界面检测到更新时，自动复制更新包下载链接并 Toast" />
 *     <meta-data android:name="xposedminversion" android:value="82" />
 *   assets/xposed_init 写入：
 *     com.example.updaterhook.UpdaterUrlHook
 */

package com.example.updaterhook;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class UpdaterUrlHook implements IXposedHookLoadPackage {

    private static final String TAG = "UpdaterUrlHook";
    private static final String PKG = "com.android.updater";

    /** 同一个 Activity 上一次复制的内容，用于抑制重复 Toast。 */
    private static final WeakHashMap<Activity, String> LAST_COPIED =
            new WeakHashMap<Activity, String>();
    private static final Object LOCK = new Object();

    /** 回调方法嵌套深度：回调内部调用的其他模型方法不重复提取。 */
    private static final ThreadLocal<Integer> CALLBACK_DEPTH = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return Integer.valueOf(0);
        }
    };

    /** 正在提取 URL 时置 true，防止反射调用 getter 时重入。 */
    private static final ThreadLocal<Boolean> EXTRACTING = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    // 解析出来的类型（仅初始化时赋值，之后只读）
    private static boolean sInstalled;
    private static Class<?> sActivityClass;
    private static Class<?> sInfoClass;
    private static Class<?> sCotaClass;
    private static Class<?> sApexClass;
    private static Class<?> sXmsClass;
    private static Class<?> sRomClass;

    private static final Set<String> LOGGED_EMPTY = new HashSet<String>();

    // ------------------------------------------------------------------
    // 入口
    // ------------------------------------------------------------------

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || !PKG.equals(lpparam.packageName)) {
            return;
        }
        try {
            install(lpparam.classLoader);
        } catch (Throwable t) {
            log("init failed: " + t);
        }
    }

    private static void install(ClassLoader cl) {
        if (sInstalled) {
            return;
        }

        sActivityClass = findClassAny(cl, "com.android.updater.UpdateActivity");
        if (sActivityClass == null) {
            log("UpdateActivity not found; abort");
            return;
        }

        sInfoClass = findClassAny(cl,
                "com.android.updater.UpdateInfo",
                "com.android.updater.common.models.UpdateInfo",
                "com.android.updater.model.UpdateInfo",
                "com.android.updater.models.UpdateInfo",
                "com.android.updater.bean.UpdateInfo",
                "com.android.updater.beans.UpdateInfo");
        if (sInfoClass == null) {
            sInfoClass = findParamTypeByKeyword(sActivityClass, "updateinfo", "xms");
        }

        sCotaClass = findClassAny(cl,
                "com.android.updater.cota.bean.CotaServerInfo",
                "com.android.updater.cota.CotaServerInfo",
                "com.android.updater.CotaServerInfo",
                "com.android.updater.common.models.CotaServerInfo");
        if (sCotaClass == null) {
            sCotaClass = findParamTypeByKeyword(sActivityClass, "cota", null);
        }

        sApexClass = findClassAny(cl,
                "com.android.updater.apex.bean.ApexServerInfo",
                "com.android.updater.apex.ApexServerInfo",
                "com.android.updater.ApexServerInfo",
                "com.android.updater.common.models.ApexServerInfo");
        if (sApexClass == null) {
            sApexClass = findParamTypeByKeyword(sActivityClass, "apex", null);
        }

        sXmsClass = findClassAny(cl,
                "com.android.updater.xms.bean.XmsDto",
                "com.android.updater.xms.XmsDto",
                "com.android.updater.XmsDto",
                "com.android.updater.common.models.XmsDto",
                "com.android.updater.xms.bean.XmsServerInfo");
        if (sXmsClass == null) {
            sXmsClass = findParamTypeByKeyword(sActivityClass, "xmsdto", null);
        }
        if (sXmsClass == null) {
            sXmsClass = findParamTypeByKeyword(sActivityClass, "xms", "updateinfo");
        }

        if (sInfoClass != null) {
            sRomClass = findClassAny(cl,
                    "com.android.updater.model.RomInfo",
                    "com.android.updater.models.RomInfo",
                    "com.android.updater.common.models.RomInfo",
                    "com.android.updater.bean.RomInfo",
                    "com.android.updater.RomInfo");
            if (sRomClass == null) {
                sRomClass = findFieldTypeByNames(sInfoClass,
                        "incremental", "latest", "current", "pkgRom", "cross");
            }
        }

        log("resolve: activity=" + simpleName(sActivityClass)
                + " info=" + simpleName(sInfoClass)
                + " cota=" + simpleName(sCotaClass)
                + " apex=" + simpleName(sApexClass)
                + " xms=" + simpleName(sXmsClass)
                + " rom=" + simpleName(sRomClass));

        int hookCount = 0;
        int callbackCount = 0;

        for (Class<?> c = sActivityClass; c != null && c != Object.class; c = c.getSuperclass()) {
            if (c != sActivityClass && !c.getName().startsWith(PKG + ".")) {
                break; // 只扫 UpdateActivity 和同包父类，不碰 framework 类
            }

            Method[] methods;
            try {
                methods = c.getDeclaredMethods();
            } catch (Throwable t) {
                continue;
            }

            for (Method m : methods) {
                int mod = m.getModifiers();
                if (Modifier.isStatic(mod) || Modifier.isAbstract(mod) || Modifier.isNative(mod)) {
                    continue;
                }
                if (m.isSynthetic() || m.isBridge()) {
                    continue; // 排除 static synthetic bridge 等
                }

                Class<?>[] pts = m.getParameterTypes();
                boolean hasData = false;
                for (Class<?> p : pts) {
                    if (isDataClass(p)) {
                        hasData = true;
                        break;
                    }
                }
                if (!hasData) {
                    continue;
                }

                Plan plan = planFor(pts);
                try {
                    XposedBridge.hookMethod(m, makeHook(plan));
                    hookCount++;
                    if (plan.callback) {
                        callbackCount++;
                    }
                    log("hook: " + methodSig(m) + (plan.callback ? " [callback]" : ""));
                } catch (Throwable t) {
                    log("hook failed: " + methodSig(m) + " -> " + t);
                }
            }
        }

        sInstalled = true;
        log("installed " + hookCount + " hook(s), " + callbackCount + " callback-like");
    }

    // ------------------------------------------------------------------
    // Hook 分派
    // ------------------------------------------------------------------

    /** 方法签名形状：回调方法的参数位置。 */
    private static final class Plan {
        boolean callback;
        int errIndex = -1;
        int typeIndex = -1;
        int stateIndex = -1;
    }

    private static Plan planFor(Class<?>[] pts) {
        Plan p = new Plan();
        int intCount = 0;
        int dataCount = 0;
        int firstData = -1;
        int lastData = -1;

        for (int i = 0; i < pts.length; i++) {
            if (isIntType(pts[i])) {
                intCount++;
            }
            if (isDataClass(pts[i])) {
                dataCount++;
                if (firstData < 0) {
                    firstData = i;
                }
                lastData = i;
            }
        }

        if (dataCount < 3 || intCount < 3) {
            return p; // 普通的数据方法，只走通用路径
        }

        p.callback = true;

        // 约定：模型参数之前出现的第一个 int 是 errCode
        for (int i = 0; i < firstData; i++) {
            if (isIntType(pts[i])) {
                p.errIndex = i;
                break;
            }
        }

        // 约定：模型参数之后依次是 otaType、state、reason
        int after = 0;
        for (int i = lastData + 1; i < pts.length; i++) {
            if (!isIntType(pts[i])) {
                continue;
            }
            if (after == 0) {
                p.typeIndex = i;
            } else if (after == 1) {
                p.stateIndex = i;
            }
            after++;
        }
        if (after < 2) {
            p.typeIndex = -1;
            p.stateIndex = -1;
        }

        return p;
    }

    private static XC_MethodHook makeHook(final Plan plan) {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (!isTargetActivity(param.thisObject)) {
                        return;
                    }
                    if (plan.callback) {
                        CALLBACK_DEPTH.set(Integer.valueOf(depth() + 1));
                    }
                } catch (Throwable ignored) {
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (!isTargetActivity(param.thisObject)) {
                        return;
                    }
                    if (plan.callback) {
                        int d = depth();
                        if (d > 0) {
                            CALLBACK_DEPTH.set(Integer.valueOf(d - 1));
                        }
                        if (param.getThrowable() == null && depth() == 0) {
                            handleCallback(param, plan);
                        }
                    } else if (depth() == 0 && param.getThrowable() == null) {
                        handleGeneric(param);
                    }
                } catch (Throwable t) {
                    log("afterHookedMethod error: " + t);
                }
            }
        };
    }

    private static int depth() {
        Integer v = CALLBACK_DEPTH.get();
        return v == null ? 0 : v.intValue();
    }

    private static boolean isTargetActivity(Object o) {
        return o != null && sActivityClass != null && sActivityClass.isInstance(o);
    }

    private static void handleCallback(XC_MethodHook.MethodHookParam param, Plan plan) {
        if (EXTRACTING.get().booleanValue()) {
            return;
        }
        if (!(param.thisObject instanceof Activity)) {
            return;
        }
        Activity activity = (Activity) param.thisObject;
        Object[] args = param.args;
        if (args == null || args.length == 0) {
            return;
        }

        // errCode != 0：检查失败；state == 1：checking 中
        if (plan.errIndex >= 0 && asInt(args[plan.errIndex], 0) != 0) {
            return;
        }
        if (plan.stateIndex >= 0 && asInt(args[plan.stateIndex], -1) == 1) {
            return;
        }

        int preferred = plan.typeIndex >= 0 ? asInt(args[plan.typeIndex], 0) : 0;

        EXTRACTING.set(Boolean.TRUE);
        try {
            LinkedHashSet<String> urls = new LinkedHashSet<String>();
            for (Object arg : args) {
                collectFromValue(arg, preferred, urls, 0);
            }
            if (urls.isEmpty()) {
                logEmpty(param);
                return;
            }
            deliver(activity, urls);
        } finally {
            EXTRACTING.set(Boolean.FALSE);
        }
    }

    private static void handleGeneric(XC_MethodHook.MethodHookParam param) {
        if (EXTRACTING.get().booleanValue()) {
            return;
        }
        if (!(param.thisObject instanceof Activity)) {
            return;
        }
        Activity activity = (Activity) param.thisObject;

        EXTRACTING.set(Boolean.TRUE);
        try {
            LinkedHashSet<String> urls = new LinkedHashSet<String>();
            if (param.args != null) {
                for (Object arg : param.args) {
                    collectFromValue(arg, 0, urls, 0);
                }
            }
            Object result = null;
            try {
                result = param.getResult();
            } catch (Throwable ignored) {
            }
            if (result != null) {
                collectFromValue(result, 0, urls, 0);
            }
            if (urls.isEmpty()) {
                return;
            }
            deliver(activity, urls);
        } finally {
            EXTRACTING.set(Boolean.FALSE);
        }
    }

    private static void logEmpty(XC_MethodHook.MethodHookParam param) {
        String sig = methodSig(param.method);
        synchronized (LOGGED_EMPTY) {
            if (!LOGGED_EMPTY.add(sig)) {
                return;
            }
        }
        log("no url extracted from callback: " + sig);
    }

    // ------------------------------------------------------------------
    // 从参数对象提取 URL
    // ------------------------------------------------------------------

    private static void collectFromValue(Object v, int preferred, Set<String> out, int depth) {
        if (v == null || depth > 3) {
            return;
        }

        if (v instanceof CharSequence) {
            String s = v.toString().trim();
            if (isHttpNonImage(s)) {
                out.add(s);
            }
            return;
        }

        if (v instanceof Collection) {
            for (Object e : (Collection<?>) v) {
                collectFromValue(e, preferred, out, depth + 1);
            }
            return;
        }

        Class<?> c = v.getClass();
        if (c.isArray()) {
            if (v instanceof Object[]) {
                for (Object e : (Object[]) v) {
                    collectFromValue(e, preferred, out, depth + 1);
                }
            }
            return;
        }

        if (v instanceof Number || v instanceof Boolean || c.isPrimitive()) {
            return;
        }

        // 对每个对象都尝试四种来源：结构不匹配的会自然返回，URL 用 Set 去重。
        addOtaUrls(v, preferred, out);
        addCotaUrls(v, out);
        addApexUrls(v, out);
        addXmsUrls(v, out);
        addNestedXmsUrls(v, out);
    }

    // ------------------------------------------------------------------
    // 模型类型判断
    // ------------------------------------------------------------------

    private static boolean isIntType(Class<?> t) {
        return t == int.class || t == Integer.class;
    }

    private static boolean isDataClass(Class<?> t) {
        if (t == null) return false;
        if (t == sInfoClass || t == sCotaClass || t == sApexClass
                || t == sXmsClass || t == sRomClass) {
            return true;
        }
        if (t.isPrimitive() || t == String.class || t == Object.class) {
            return false;
        }
        String n = t.getSimpleName().toLowerCase(Locale.US);
        if (n.length() == 0) {
            return false;
        }
        return n.contains("updateinfo") || n.contains("cota") || n.contains("apex")
                || n.contains("xms") || n.contains("rominfo");
    }

    // ------------------------------------------------------------------
    // OTA URL：mirror + "/" + version + "/" + filename
    // ------------------------------------------------------------------

    private static void addOtaUrls(Object info, int preferredType, Set<String> out) {
        if (info == null) {
            return;
        }
        String base = findBaseMirror(info);
        List<Object[]> candidates = getRomCandidates(info, preferredType);

        // 按 preferredType 的先后顺序，取第一条能拼出 URL 的候选
        for (int i = 0; i < candidates.size(); i++) {
            Object rom = candidates.get(i)[0];
            String fieldName = (String) candidates.get(i)[1];
            String url = buildOtaUrl(info, rom, fieldName, base);
            if (url != null) {
                out.add(url);
                return;
            }
        }
    }

    private static String buildOtaUrl(Object info, Object rom, String fieldName, String base) {
        if (rom == null) {
            return null;
        }

        if (rom instanceof CharSequence) {
            String s = rom.toString().trim();
            return isHttp(s) ? s : null;
        }

        String filename = getRomFilename(rom);
        if (isEmpty(filename)) {
            return null;
        }
        filename = filename.trim();

        if (isHttp(filename)) {
            return filename; // filename 本身就是完整 URL
        }
        if (isEmpty(base)) {
            return null;
        }

        String version = getRomVersion(rom);
        boolean incremental = fieldName != null
                && norm(fieldName).contains("increment");

        if (!incremental && !isEmpty(version) && isCurrentVersion(info, version)) {
            return null; // 当前版本不是更新包
        }

        String v = version == null ? "" : version.trim();
        while (v.startsWith("/")) v = v.substring(1);
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        while (filename.startsWith("/")) filename = filename.substring(1);

        String url;
        if (v.length() == 0) {
            url = base + "/" + filename;
        } else {
            url = base + "/" + v + "/" + filename;
        }
        return isHttp(url) ? url : null;
    }

    private static boolean isCurrentVersion(Object info, String version) {
        if (isEmpty(version)) {
            return false;
        }
        String v = version.trim();

        Object cur = getFieldValueAny(info, "current", "currentRom", "currentVersion");
        if (cur instanceof CharSequence) {
            if (v.equalsIgnoreCase(cur.toString().trim())) {
                return true;
            }
        } else if (cur != null) {
            String cv = getRomVersion(cur);
            if (cv != null && v.equalsIgnoreCase(cv.trim())) {
                return true;
            }
        }

        try {
            String inc = Build.VERSION.INCREMENTAL;
            if (inc != null && inc.length() > 0 && v.equalsIgnoreCase(inc.trim())) {
                return true;
            }
        } catch (Throwable ignored) {
        }

        return false;
    }

    /**
     * 按 preferredType 排好序的 RomInfo 候选。返回项：
     *   [0] = RomInfo 对象（或 String），[1] = 来源字段名
     */
    private static List<Object[]> getRomCandidates(Object info, int preferredType) {
        List<Object[]> result = new ArrayList<Object[]>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());

        String[] order = candidateOrder(preferredType);
        for (int i = 0; i < order.length; i++) {
            addCandidate(result, seen, getFieldValueAny(info, order[i]), order[i]);
        }

        // 字段名包含关键字（忽略大小写/下划线）
        for (Field f : allFields(info.getClass())) {
            String nn = norm(f.getName());
            String mapped = null;
            if (nn.contains("increment")) {
                mapped = "incremental";
            } else if (nn.contains("latest")) {
                mapped = "latest";
            } else if (nn.contains("pkgrom") || nn.equals("pkg")) {
                mapped = "pkgRom";
            } else if (nn.contains("cross")) {
                mapped = "cross";
            }
            if (mapped == null) {
                continue;
            }
            addCandidate(result, seen, getFieldValue(f, info), mapped);
        }

        // 结构兜底：长得像 RomInfo 的字段（排除 current / 当前版本）
        for (Field f : allFields(info.getClass())) {
            String nn = norm(f.getName());
            if (nn.contains("current")) {
                continue;
            }
            Object v = getFieldValue(f, info);
            if (v == null) {
                continue;
            }
            if (seen.contains(v)) {
                continue;
            }
            if (!looksLikeRom(v)) {
                continue;
            }
            seen.add(v);
            result.add(new Object[]{v, f.getName()});
        }

        return result;
    }

    private static void addCandidate(List<Object[]> result, Set<Object> seen,
                                     Object value, String fieldName) {
        if (value == null || seen.contains(value)) {
            return;
        }
        if (value instanceof CharSequence && !isHttp(value.toString())) {
            return;
        }
        seen.add(value);
        result.add(new Object[]{value, fieldName});
    }

    private static String[] candidateOrder(int preferredType) {
        if (preferredType == 2) {
            return new String[]{"latest", "incremental", "pkgRom", "cross"};
        }
        if (preferredType == 4) {
            return new String[]{"pkgRom", "incremental", "latest", "cross"};
        }
        if (preferredType == 5) {
            return new String[]{"cross", "incremental", "latest", "pkgRom"};
        }
        return new String[]{"incremental", "latest", "pkgRom", "cross"};
    }

    private static boolean looksLikeRom(Object v) {
        if (v == null) return false;
        Class<?> c = v.getClass();
        if (v instanceof CharSequence || v instanceof Number || v instanceof Boolean
                || v instanceof Collection || c.isArray() || c.isPrimitive()) {
            return false;
        }
        if (sRomClass != null && sRomClass.isInstance(v)) {
            return true;
        }
        if (c.getSimpleName().toLowerCase(Locale.US).contains("rom")) {
            return true;
        }
        return getRomFilename(v) != null;
    }

    private static String getRomFilename(Object rom) {
        if (rom == null) return null;

        Object v = getFieldValueAny(rom,
                "filename", "fileName", "file_name", "romName", "romFileName");
        if (v instanceof CharSequence) {
            String s = v.toString().trim();
            if (s.length() > 0) return s;
        }

        Object g = invokeNoArgAny(rom, "getFilename", "getFileName", "getRomName", "getRomFileName");
        if (g instanceof CharSequence) {
            String s = g.toString().trim();
            if (s.length() > 0) return s;
        }

        // 扩展名特征
        for (Field f : allFields(rom.getClass())) {
            if (f.getType() != String.class) continue;
            Object fv = getFieldValue(f, rom);
            if (fv instanceof String) {
                String s = ((String) fv).trim();
                if (hasPackageSuffix(s)) return s;
            }
        }
        return null;
    }

    private static boolean hasPackageSuffix(String s) {
        if (s == null) return false;
        String t = s.trim().toLowerCase(Locale.US);
        int q = t.indexOf('?');
        if (q >= 0) t = t.substring(0, q);
        int h = t.indexOf('#');
        if (h >= 0) t = t.substring(0, h);
        return t.endsWith(".zip") || t.contains(".zip")
                || t.endsWith(".bin") || t.endsWith(".tgz")
                || t.endsWith(".tar") || t.endsWith(".img") || t.endsWith(".apk")
                || t.endsWith(".dat") || t.endsWith(".ota") || t.endsWith(".payload")
                || t.endsWith(".gz") || t.endsWith(".xz");
    }

    private static String getRomVersion(Object rom) {
        if (rom == null) return null;

        Object v = getFieldValueAny(rom, "version", "ver", "romVersion", "versionName");
        if (v instanceof CharSequence && v.toString().trim().length() > 0) {
            return v.toString().trim();
        }

        for (Field f : allFields(rom.getClass())) {
            if (f.getType() != String.class) continue;
            if (!norm(f.getName()).contains("ver")) continue;
            Object fv = getFieldValue(f, rom);
            if (fv instanceof String && ((String) fv).trim().length() > 0) {
                return ((String) fv).trim();
            }
        }

        for (Field f : allFields(rom.getClass())) {
            if (f.getType() != String.class) continue;
            Object fv = getFieldValue(f, rom);
            if (fv instanceof String && looksLikeVersion((String) fv)) {
                return ((String) fv).trim();
            }
        }
        return null;
    }

    private static boolean looksLikeVersion(String s) {
        if (s == null) return false;
        s = s.trim();
        if (s.length() < 3 || s.length() > 64) return false;
        boolean digit = false;
        boolean dot = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '0' && ch <= '9') {
                digit = true;
            } else if (ch == '.') {
                dot = true;
            } else if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || ch == '_' || ch == '-')) {
                return false;
            }
        }
        return digit && (dot || s.charAt(0) == 'V' || s.charAt(0) == 'v'
                || s.startsWith("OS") || s.startsWith("os"));
    }

    private static String findBaseMirror(Object info) {
        if (info == null) return null;

        Object v = getFieldValueAny(info,
                "mirrors", "mirrorList", "MirrorList", "mirror", "mirrorUrl", "mirrorUrls");
        String s = firstMirrorUrl(v);
        if (s != null) return normalizeBase(s);

        Object m = invokeNoArgAny(info, "getMirrors", "getMirrorList");
        s = firstMirrorUrl(m);
        if (s != null) return normalizeBase(s);

        for (Field f : allFields(info.getClass())) {
            Object fv = getFieldValue(f, info);
            if (fv instanceof String[] || fv instanceof List) {
                s = firstMirrorUrl(fv);
                if (s != null) return normalizeBase(s);
            }
        }
        return null;
    }

    private static String firstMirrorUrl(Object v) {
        if (v == null) return null;
        if (v instanceof CharSequence) {
            String s = v.toString().trim();
            return isHttpNonImage(s) ? s : null;
        }
        if (v instanceof String[]) {
            String[] a = (String[]) v;
            for (int i = 0; i < a.length; i++) {
                if (a[i] != null && isHttpNonImage(a[i].trim())) {
                    return a[i].trim();
                }
            }
            return null;
        }
        if (v instanceof Collection) {
            for (Object e : (Collection<?>) v) {
                if (e instanceof CharSequence) {
                    String s = e.toString().trim();
                    if (isHttpNonImage(s)) return s;
                }
            }
            return null;
        }
        if (v instanceof Object[]) {
            Object[] a = (Object[]) v;
            for (int i = 0; i < a.length; i++) {
                if (a[i] instanceof CharSequence) {
                    String s = a[i].toString().trim();
                    if (isHttpNonImage(s)) return s;
                }
            }
        }
        return null;
    }

    private static String normalizeBase(String s) {
        s = s.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    // ------------------------------------------------------------------
    // COTA / APEX：latestFiles 列表
    // ------------------------------------------------------------------

    private static void addCotaUrls(Object cota, Set<String> out) {
        if (cota == null) return;
        List<?> files = findLatestFiles(cota);
        if (files == null) return;

        for (Object item : files) {
            if (item == null) continue;
            if (item instanceof CharSequence) {
                String s = item.toString().trim();
                if (isHttpNonImage(s)) out.add(s);
                continue;
            }
            if (isApexCurrent(item)) continue;
            String url = findFirstHttpString(item);
            if (url != null) out.add(url);
        }
    }

    private static void addApexUrls(Object apex, Set<String> out) {
        if (apex == null) return;
        List<?> files = findLatestFiles(apex);
        if (files == null) return;

        for (Object item : files) {
            if (item == null) continue;
            if (item instanceof CharSequence) {
                String s = item.toString().trim();
                if (isHttpNonImage(s)) out.add(s);
                continue;
            }
            if (isApexCurrent(item)) continue;
            String url = findFirstHttpString(item);
            if (url != null) out.add(url);
        }
    }

    private static List<?> findLatestFiles(Object serverInfo) {
        if (serverInfo == null) return null;

        Object r = invokeNoArg(serverInfo, "getLatestFiles");
        if (r instanceof List && !((List<?>) r).isEmpty()) return (List<?>) r;

        r = invokeNoArg(serverInfo, "getFiles");
        if (r instanceof List && !((List<?>) r).isEmpty()) return (List<?>) r;

        Object v = getFieldValueAny(serverInfo, "latestFiles", "files");
        if (v instanceof List && !((List<?>) v).isEmpty()) return (List<?>) v;

        for (Field f : allFields(serverInfo.getClass())) {
            String nn = norm(f.getName());
            if (!(nn.equals("latestfiles") || nn.equals("files"))) continue;
            Object fv = getFieldValue(f, serverInfo);
            if (fv instanceof List && !((List<?>) fv).isEmpty()) return (List<?>) fv;
        }

        // 兜底：任意 List 字段，元素为非 String 对象且 item 里有 http 字符串
        for (Field f : allFields(serverInfo.getClass())) {
            Object fv = getFieldValue(f, serverInfo);
            if (!(fv instanceof List)) continue;
            List<?> l = (List<?>) fv;
            if (l.isEmpty()) continue;
            Object first = l.get(0);
            if (first == null || first instanceof CharSequence) continue;
            if (findFirstHttpString(first) != null) return l;
        }
        return null;
    }

    private static String findFirstHttpString(Object item) {
        if (item == null) return null;
        if (item instanceof CharSequence) {
            String s = item.toString().trim();
            return isHttpNonImage(s) ? s : null;
        }

        List<Field> fs = allFields(item.getClass());

        // 1) 名字里带 download / url / link 的 String 字段（download 优先）
        for (Field f : fs) {
            if (f.getType() != String.class) continue;
            String n = f.getName().toLowerCase(Locale.US);
            if (!n.contains("download")) continue;
            Object v = getFieldValue(f, item);
            if (v instanceof String && isHttpNonImage(((String) v).trim())) {
                return ((String) v).trim();
            }
        }
        for (Field f : fs) {
            if (f.getType() != String.class) continue;
            String n = f.getName().toLowerCase(Locale.US);
            if (!(n.contains("url") || n.contains("link"))) continue;
            Object v = getFieldValue(f, item);
            if (v instanceof String && isHttpNonImage(((String) v).trim())) {
                return ((String) v).trim();
            }
        }

        // 2) 任意 String 字段
        for (Field f : fs) {
            if (f.getType() != String.class) continue;
            Object v = getFieldValue(f, item);
            if (v instanceof String && isHttpNonImage(((String) v).trim())) {
                return ((String) v).trim();
            }
        }

        // 3) 名字带 url/download 的无参 String getter
        for (Method m : allMethods(item.getClass())) {
            if (m.getParameterTypes().length != 0) continue;
            if (m.getReturnType() != String.class) continue;
            String n = m.getName().toLowerCase(Locale.US);
            if (!(n.contains("url") || n.contains("download") || n.contains("link"))) continue;
            Object v = invokeMethod(m, item);
            if (v instanceof String && isHttpNonImage(((String) v).trim())) {
                return ((String) v).trim();
            }
        }

        return null;
    }

    private static boolean isApexCurrent(Object item) {
        if (item == null) return false;

        for (Method m : allMethods(item.getClass())) {
            if (m.getParameterTypes().length != 0) continue;
            String n = m.getName().toLowerCase(Locale.US);
            if (!n.contains("current")) continue;
            Class<?> rt = m.getReturnType();
            if (rt != boolean.class && rt != Boolean.class) continue;
            Object v = invokeMethod(m, item);
            if (Boolean.TRUE.equals(v)) return true;
        }

        for (Field f : allFields(item.getClass())) {
            String n = f.getName().toLowerCase(Locale.US);
            if (!n.contains("current")) continue;
            Class<?> t = f.getType();
            if (t != boolean.class && t != Boolean.class) continue;
            Object v = getFieldValue(f, item);
            if (Boolean.TRUE.equals(v)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------
    // XMS：XmsDto.getApkLists() -> XmsApkInfo.getDownloadUrls()
    // ------------------------------------------------------------------

    private static void addXmsUrls(Object xms, Set<String> out) {
        if (xms == null) return;
        List<?> apks = findXmsApks(xms);
        if (apks == null) return;
        for (Object apk : apks) {
            addXmsItemUrls(apk, out);
        }
    }

    private static List<?> findXmsApks(Object xms) {
        Object r = invokeNoArg(xms, "getApkLists");
        if (r instanceof List && !((List<?>) r).isEmpty()) return (List<?>) r;

        Object v = getFieldValueAny(xms, "apkLists", "apkList", "apks");
        if (v instanceof List && !((List<?>) v).isEmpty()) return (List<?>) v;

        for (Field f : allFields(xms.getClass())) {
            String nn = norm(f.getName());
            if (!nn.contains("apk")) continue;
            Object fv = getFieldValue(f, xms);
            if (fv instanceof List && !((List<?>) fv).isEmpty()) return (List<?>) fv;
        }

        for (Field f : allFields(xms.getClass())) {
            Object fv = getFieldValue(f, xms);
            if (!(fv instanceof List)) continue;
            List<?> l = (List<?>) fv;
            if (l.isEmpty()) continue;
            Object first = l.get(0);
            if (first == null || first instanceof CharSequence) continue;
            if (findFirstHttpString(first) != null) return l;
        }
        return null;
    }

    private static boolean addXmsItemUrls(Object item, Set<String> out) {
        if (item == null) return false;

        if (item instanceof CharSequence) {
            String s = item.toString().trim();
            if (isHttpNonImage(s)) {
                out.add(s);
                return true;
            }
            return false;
        }

        Class<?> cls = item.getClass();

        // 1) 无参 getter，名字含 download / url / link
        for (Method m : allMethods(cls)) {
            if (m.getParameterTypes().length != 0) continue;
            String n = m.getName().toLowerCase(Locale.US);
            if (!(n.contains("download") || n.contains("url") || n.contains("link"))) continue;
            String u = firstUrlIn(invokeMethod(m, item));
            if (u != null) {
                out.add(u);
                return true;
            }
        }

        // 2) 字段名含 download / url / link
        for (Field f : allFields(cls)) {
            String n = f.getName().toLowerCase(Locale.US);
            if (!(n.contains("download") || n.contains("url") || n.contains("link"))) continue;
            String u = firstUrlIn(getFieldValue(f, item));
            if (u != null) {
                out.add(u);
                return true;
            }
        }

        // 3) 任意 String / List 字段
        for (Field f : allFields(cls)) {
            String u = firstUrlIn(getFieldValue(f, item));
            if (u != null) {
                out.add(u);
                return true;
            }
        }

        // 4) 任意无参 String getter
        for (Method m : allMethods(cls)) {
            if (m.getParameterTypes().length != 0) continue;
            if (m.getReturnType() != String.class) continue;
            Object v = invokeMethod(m, item);
            if (v instanceof String && isHttpNonImage(((String) v).trim())) {
                out.add(((String) v).trim());
                return true;
            }
        }

        return false;
    }

    private static String firstUrlIn(Object v) {
        if (v == null) return null;
        if (v instanceof CharSequence) {
            String s = v.toString().trim();
            return isHttpNonImage(s) ? s : null;
        }
        if (v instanceof Collection) {
            for (Object e : (Collection<?>) v) {
                if (e instanceof CharSequence) {
                    String s = e.toString().trim();
                    if (isHttpNonImage(s)) return s;
                }
            }
            for (Object e : (Collection<?>) v) {
                if (e != null && !(e instanceof CharSequence)) {
                    String s = findFirstHttpString(e);
                    if (s != null) return s;
                }
            }
            return null;
        }
        if (v instanceof Object[]) {
            Object[] a = (Object[]) v;
            for (int i = 0; i < a.length; i++) {
                if (a[i] instanceof CharSequence) {
                    String s = a[i].toString().trim();
                    if (isHttpNonImage(s)) return s;
                }
            }
        }
        return null;
    }

    private static void addNestedXmsUrls(Object info, Set<String> out) {
        if (info == null) return;
        for (Field f : allFields(info.getClass())) {
            Object v = getFieldValue(f, info);
            if (v == null) continue;
            if (v instanceof CharSequence || v instanceof Number || v instanceof Boolean) continue;
            if (v instanceof Collection || v.getClass().isArray()) continue;

            String cn = v.getClass().getName().toLowerCase(Locale.US);
            String fn = f.getName().toLowerCase(Locale.US);
            if (cn.contains("xms") || fn.contains("xms")) {
                addXmsUrls(v, out);
            }
        }
    }

    // ------------------------------------------------------------------
    // URL 判定
    // ------------------------------------------------------------------

    private static boolean isHttp(String s) {
        if (s == null) return false;
        String t = s.trim().toLowerCase(Locale.US);
        return t.startsWith("http://") || t.startsWith("https://");
    }

    private static boolean isHttpNonImage(String s) {
        if (!isHttp(s)) return false;
        String t = s.trim().toLowerCase(Locale.US);
        int q = t.indexOf('?');
        if (q >= 0) t = t.substring(0, q);
        int h = t.indexOf('#');
        if (h >= 0) t = t.substring(0, h);
        return !(t.endsWith(".png") || t.endsWith(".jpg") || t.endsWith(".jpeg")
                || t.endsWith(".webp") || t.endsWith(".gif") || t.endsWith(".svg")
                || t.endsWith(".ico"));
    }

    // ------------------------------------------------------------------
    // 剪贴板 + Toast + 去重
    // ------------------------------------------------------------------

    private static void deliver(final Activity activity, final LinkedHashSet<String> urls) {
        if (activity == null || urls.isEmpty()) return;
        try {
            if (activity.isFinishing()) return;
        } catch (Throwable ignored) {
        }

        StringBuilder sb = new StringBuilder();
        int index = 0;
        for (String url : urls) {
            if (index > 0) sb.append('\n');
            sb.append(url);
            index++;
        }
        final String payload = sb.toString();

        synchronized (LOCK) {
            String last = LAST_COPIED.get(activity);
            if (last != null && isSameOrSubset(last, payload)) {
                return; // 相同内容 / 子集：不再重复 Toast
            }
            LAST_COPIED.put(activity, payload);
        }

        final String first = urls.iterator().next();
        final int count = urls.size();

        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    ClipboardManager cm = (ClipboardManager) activity
                            .getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("系统更新下载链接", payload));
                    }

                    String tips;
                    if (count == 1) {
                        tips = "已复制更新包下载链接: " + first;
                    } else {
                        tips = "已复制 " + count + " 个更新包下载链接: " + first + " 等";
                    }
                    Toast.makeText(activity.getApplicationContext(), tips, Toast.LENGTH_LONG).show();
                } catch (Throwable t) {
                    log("copy/toast error: " + t);
                }
            }
        });

        log("copied " + count + " url(s): " + first);
    }

    private static boolean isSameOrSubset(String last, String payload) {
        if (last == null) return false;
        if (last.equals(payload)) return true;
        Set<String> prev = new HashSet<String>(Arrays.asList(last.split("\n")));
        String[] now = payload.split("\n");
        for (int i = 0; i < now.length; i++) {
            if (!prev.contains(now[i])) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // 反射工具
    // ------------------------------------------------------------------

    private static Class<?> findClassAny(ClassLoader cl, String... names) {
        for (String n : names) {
            try {
                Class<?> c = Class.forName(n, false, cl);
                if (c != null) return c;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Class<?> findParamTypeByKeyword(Class<?> cls, String keyword, String exclude) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            Method[] ms;
            try {
                ms = c.getDeclaredMethods();
            } catch (Throwable t) {
                continue;
            }
            for (Method m : ms) {
                for (Class<?> p : m.getParameterTypes()) {
                    String sn = p.getSimpleName().toLowerCase(Locale.US);
                    if (!sn.contains(keyword)) continue;
                    if (exclude != null && sn.contains(exclude)) continue;
                    return p;
                }
            }
        }
        return null;
    }

    private static Class<?> findFieldTypeByNames(Class<?> cls, String... names) {
        if (cls == null) return null;
        for (String want : names) {
            Field f = findFieldByAnyName(cls, want);
            if (f != null) return f.getType();
        }
        for (Field f : allFields(cls)) {
            String nn = norm(f.getName());
            for (String want : names) {
                if (nn.contains(norm(want))) return f.getType();
            }
        }
        return null;
    }

    private static List<Field> allFields(Class<?> cls) {
        List<Field> out = new ArrayList<Field>();
        Set<String> seen = new HashSet<String>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            Field[] fs;
            try {
                fs = c.getDeclaredFields();
            } catch (Throwable t) {
                continue;
            }
            for (Field f : fs) {
                if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) continue;
                if (!seen.add(f.getName())) continue;
                out.add(f);
            }
        }
        return out;
    }

    private static Field findFieldByAnyName(Class<?> cls, String... names) {
        if (cls == null) return null;
        List<Field> fields = allFields(cls);
        for (String want : names) {
            String w = norm(want);
            for (Field f : fields) {
                if (norm(f.getName()).equals(w)) return f;
            }
        }
        return null;
    }

    private static Object getFieldValue(Field f, Object obj) {
        if (f == null || obj == null) return null;
        try {
            f.setAccessible(true);
            return f.get(obj);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object getFieldValueAny(Object obj, String... names) {
        if (obj == null) return null;
        for (String want : names) {
            Field f = findFieldByAnyName(obj.getClass(), want);
            if (f == null) continue;
            Object v = getFieldValue(f, obj);
            if (v != null) return v;
        }
        return null;
    }

    private static List<Method> allMethods(Class<?> cls) {
        List<Method> out = new ArrayList<Method>();
        Set<String> seen = new HashSet<String>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            Method[] ms;
            try {
                ms = c.getDeclaredMethods();
            } catch (Throwable t) {
                continue;
            }
            for (Method m : ms) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) {
                    continue;
                }
                StringBuilder key = new StringBuilder(m.getName()).append('(');
                Class<?>[] ps = m.getParameterTypes();
                for (int i = 0; i < ps.length; i++) {
                    key.append(ps[i].getName()).append(',');
                }
                key.append(')');
                if (!seen.add(key.toString())) continue;
                out.add(m);
            }
        }
        return out;
    }

    private static Method findNoArgMethod(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            Method[] ms;
            try {
                ms = c.getDeclaredMethods();
            } catch (Throwable t) {
                continue;
            }
            for (Method m : ms) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) {
                    continue;
                }
                if (m.getParameterTypes().length == 0 && m.getName().equals(name)) {
                    return m;
                }
            }
        }
        return null;
    }

    private static Object invokeNoArg(Object obj, String name) {
        if (obj == null) return null;
        Method m = findNoArgMethod(obj.getClass(), name);
        if (m == null) return null;
        return invokeMethod(m, obj);
    }

    private static Object invokeNoArgAny(Object obj, String... names) {
        if (obj == null) return null;
        for (String n : names) {
            Object v = invokeNoArg(obj, n);
            if (v != null) return v;
        }
        return null;
    }

    private static Object invokeMethod(Method m, Object obj) {
        try {
            m.setAccessible(true);
            return m.invoke(obj);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 其它小工具
    // ------------------------------------------------------------------

    private static String norm(String s) {
        if (s == null) return "";
        String t = s.toLowerCase(Locale.US);
        StringBuilder sb = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (ch != '_' && ch != '-' && ch != ' ') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().length() == 0;
    }

    private static int asInt(Object value, int def) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        return def;
    }

    private static String simpleName(Class<?> c) {
        return c == null ? "null" : c.getSimpleName();
    }

    private static String methodSig(Member member) {
        if (!(member instanceof Method)) {
            return String.valueOf(member);
        }
        Method m = (Method) member;
        StringBuilder sb = new StringBuilder();
        sb.append(m.getDeclaringClass().getSimpleName()).append('#').append(m.getName()).append('(');
        Class<?>[] ps = m.getParameterTypes();
        for (int i = 0; i < ps.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(ps[i].getSimpleName());
        }
        return sb.append(')').toString();
    }

    private static void log(String msg) {
        try {
            XposedBridge.log(TAG + ": " + msg);
        } catch (Throwable ignored) {
        }
    }
}
