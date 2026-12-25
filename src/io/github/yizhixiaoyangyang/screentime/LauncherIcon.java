package io.github.yizhixiaoyangyang.screentime;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

/**
 * 桌面图标开关：通过启停 AndroidManifest 里的 activity-alias（LauncherAlias）实现。
 * 启用状态存在系统组件设置里，不写 SharedPreferences；每次读都现查 PackageManager，
 * 外部用 adb 改过也能对齐。
 */
final class LauncherIcon {

    /** 与 AndroidManifest.xml 里 activity-alias 的 android:name 保持一致。 */
    static final String ALIAS = "io.github.yizhixiaoyangyang.screentime.LauncherAlias";

    private LauncherIcon() {
    }

    private static ComponentName aliasComponent(Context ctx) {
        return new ComponentName(ctx.getPackageName(), ALIAS);
    }

    /** 桌面图标是否处于隐藏状态（DISABLED / DISABLED_USER / DISABLED_UNTIL_USED 都算隐藏）。 */
    static boolean isIconHidden(Context ctx) {
        try {
            int state = ctx.getPackageManager().getComponentEnabledSetting(aliasComponent(ctx));
            return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                    || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 隐藏 / 恢复桌面图标。必须带 DONT_KILL_APP，否则改组件状态会杀自己的进程。
     * 写入后回读校验，成功返回 true。
     */
    static boolean setIconHidden(Context ctx, boolean hidden) {
        try {
            ComponentName cn = aliasComponent(ctx);
            ctx.getPackageManager().setComponentEnabledSetting(cn,
                    hidden ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
            return isIconHidden(ctx) == hidden;
        } catch (Throwable t) {
            return false;
        }
    }
}
