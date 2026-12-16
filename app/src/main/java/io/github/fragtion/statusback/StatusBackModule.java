package io.github.fragtion.statusback;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.TextView;

import java.lang.ClassLoader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * Lets chosen status-bar slots through Samsung's home-bar "simplification" gate
 * (StatusBarIconControllerImpl.hideBySimplification). The slot list lives in
 * Settings.Secure[KEY] (comma-separated) and is written by MainActivity; changes
 * apply live via a ContentObserver + refreshIconGroups().
 */
public final class StatusBackModule extends XposedModule {
    private static final String TAG = "StatusBack";
    // keep in sync with MainActivity.KEY / DEFAULT
    private static final String KEY = "statusback_restore_slots";
    private static final String DEFAULT = "ims_volte,ims_volte2,bluetooth,bluetooth_connected";

    private static final String PKG = "com.android.systemui.statusbar.phone.ui.";

    /**
     * Lock screen "pill only": with notification style = Cards, never show the cards and
     * collapse every notification into the compact pill (SystemUI's overflow shelf), the same
     * state SystemUI itself uses when the large clock leaves no room for cards.
     * Set to false to disable the hook without touching anything else.
     */
    private static final boolean PILL_ONLY = true;

    /**
     * Old behaviour: force the notification style to "Icons". Off by default because the
     * pill lives inside the "Cards" style; with this on, SystemUI would flip the style back
     * to Icons every time it restarts.
     */
    private static final boolean FORCE_ICONS_MODE = false;

    private static final Pattern OLD_CARRIER =
        Pattern.compile("k[o\\u00f6]lbi", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final String NEW_CARRIER = "LIBERTY";

    private static volatile Set<String> restore = parse(DEFAULT);
    private static final Set<String> SEEN = Collections.synchronizedSet(new HashSet<>());
    private static Field locField, ctxField, ctlField;
    private static Method refresh;
    private static Object controller;
    private static boolean observing;

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!"com.android.systemui".equals(param.getPackageName())) {
            return;
        }

        ClassLoader cl = param.getDefaultClassLoader();
        unboldClock(cl);
        unboldBattery(cl);
        renameCarrier();
        pillOnly(cl);
        try {
            Class<?> impl = cl.loadClass(PKG + "StatusBarIconControllerImpl");
            Class<?> mgr = cl.loadClass(PKG + "IconManager");
            locField = field(mgr, "mLocation");
            ctxField = field(mgr, "mContext");
            ctlField = field(mgr, "mController");
            refresh = impl.getDeclaredMethod("refreshIconGroups", int.class);
            refresh.setAccessible(true);
            Method target = impl.getDeclaredMethod("hideBySimplification", mgr, String.class);
            target.setAccessible(true);

            hook(target)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    List<?> args = chain.getArgs();
                    Object manager = args.get(0);
                    String slot = args.get(1) instanceof String ? (String) args.get(1) : "";
                    if (isHome(manager)) {
                        attach(manager);
                        boolean show = restore.contains(slot);
                        if (SEEN.add(slot)) {
                            log(Log.INFO, TAG, "HOME slot: " + slot + (show ? " -> shown" : " -> hidden"));
                        }
                        if (show) return false;
                    }
                    return chain.proceed();
                });

            log(Log.INFO, TAG, "Installed home status-bar slot hook in SystemUI.");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Could not install hook; firmware class/method may differ.", t);
        }
    }

    /**
     * Regular weight for the status-bar clock while the system "bold font" setting is
     * off; with it on, SystemUI's own styling is left alone.
     */
    private void unboldClock(ClassLoader cl) {
        try {
            Class<?> view = cl.loadClass("com.android.systemui.statusbar.policy.QSClockIndicatorView");
            Method draw = TextView.class.getDeclaredMethod("onDraw", Canvas.class);
            draw.setAccessible(true);

            hook(draw)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object self = chain.getThisObject();
                    if (!boldSetting() && view.isInstance(self)) {
                        Paint paint = ((TextView) self).getPaint();
                        Typeface t = paint.getTypeface();
                        if (t != null && t.getWeight() != 400) paint.setTypeface(regular(t));
                        paint.setFakeBoldText(false);
                    }
                    return chain.proceed();
                });

            log(Log.INFO, TAG, "Installed status-bar clock weight hook.");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Could not install clock hook.", t);
        }
    }

    /**
     * Lock screen pill only. SystemUI computes how many notification cards fit
     * (SharedNotificationContainerViewModel.getMaxNotifications -> SharedNotificationContainerBinder)
     * and applies it through NotificationStackScrollLayoutController.setMaxDisplayedNotifications(int).
     * A positive value means "show that many cards, rest in the shelf/pill"; 0 means "no cards,
     * everything in the pill" (what happens by itself with the large clock); -1 means unlimited
     * (shade, drag-down, bouncer-to-gone). Only positive values are turned into 0, so -1 and
     * the controller's own keyguard/drag-down/bypass checks keep working unchanged.
     */
    private void pillOnly(ClassLoader cl) {
        if (!PILL_ONLY) return;
        try {
            Class<?> nsslc = cl.loadClass(
                "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutController");
            Method m = nsslc.getDeclaredMethod("setMaxDisplayedNotifications", int.class);
            m.setAccessible(true);

            hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object n = chain.getArg(0);
                    if (n instanceof Integer && (Integer) n > 0) {
                        return chain.proceed(new Object[] { 0 });
                    }
                    return chain.proceed();
                });

            log(Log.INFO, TAG, "Installed lock-screen pill-only hook.");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Could not install pill-only hook.", t);
        }
    }

    /** Renames the carrier label on the lock screen and quick panel (display only). */
    private void renameCarrier() {
        try {
            Method setText = TextView.class.getDeclaredMethod(
                "setText", CharSequence.class, TextView.BufferType.class);

            hook(setText)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object text = chain.getArg(0);
                    if (text == null || !OLD_CARRIER.matcher(text.toString()).find()
                            || !isCarrierLabel((TextView) chain.getThisObject())) {
                        return chain.proceed();
                    }
                    return chain.proceed(new Object[] { NEW_CARRIER, chain.getArg(1) });
                });

            log(Log.INFO, TAG, "Installed carrier name hook.");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Could not install carrier name hook.", t);
        }
    }

    /** Limits the rename to carrier views, so notification text is never touched. */
    private static boolean isCarrierLabel(TextView v) {
        if (v.getClass().getName().contains("Carrier")) return true;
        try {
            return v.getId() != View.NO_ID
                && v.getResources().getResourceEntryName(v.getId()).contains("carrier");
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Regular weight for the battery percentage. SystemUI has two renderers:
     * the classic drawable and the Compose view, so both are covered.
     */
    private void unboldBattery(ClassLoader cl) {
        try {
            Class<?> drawable = cl.loadClass("com.android.systemui.battery.SamsungBatteryMeterDrawable");
            Method resolve = drawable.getDeclaredMethod("resolveTypeface");
            resolve.setAccessible(true);
            hook(resolve)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> boldSetting()
                    ? chain.proceed() : regular((Typeface) chain.proceed()));
            log(Log.INFO, TAG, "Installed battery drawable weight hook.");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Could not install battery drawable hook.", t);
        }

        try {
            Class<?> compose = cl.loadClass("com.android.systemui.battery.view.SamsungBatteryComposeViewKt");
            final ThreadLocal<Boolean> inBattery = new ThreadLocal<>();
            int found = 0;
            for (Method m : compose.getDeclaredMethods()) {
                if (!"SamsungBatteryComposeView".equals(m.getName())) continue;
                m.setAccessible(true);
                hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Boolean before = inBattery.get();
                        inBattery.set(Boolean.TRUE);
                        try {
                            return chain.proceed();
                        } finally {
                            inBattery.set(before);
                        }
                    });
                found++;
            }
            if (found == 0) throw new NoSuchMethodException("SamsungBatteryComposeView");

            // Only changes typefaces set while the battery view is being composed.
            hook(Paint.class.getDeclaredMethod("setTypeface", Typeface.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (boldSetting() || !Boolean.TRUE.equals(inBattery.get())) return chain.proceed();
                    return chain.proceed(new Object[] { regular((Typeface) chain.getArg(0)) });
                });
            log(Log.INFO, TAG, "Installed battery compose weight hook.");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Could not install battery compose hook.", t);
        }
    }

    /** True while the system "bold font" setting is on. */
    private static boolean boldSetting() {
        int adj = Resources.getSystem().getConfiguration().fontWeightAdjustment;
        return adj > 0 && adj != Configuration.FONT_WEIGHT_ADJUSTMENT_UNDEFINED;
    }

    private static Typeface regular(Typeface t) {
        return t == null ? null : Typeface.create(t, 400, false);
    }

    /**
     * Writes "Icons" (1) for the lock-screen / quick-panel notification style
     * (Settings.System "lockscreen_minimizing_notification": 0 = Cards, 1 = Icons,
     * 2 = Dot), the same key and value SystemUI's own "Notification style" screen
     * writes. Done once; left alone after that so the person can still change it
     * from Settings.
     */
    private static void forceIconOnlyNotifications(ContentResolver cr) {
        try {
            String key = "lockscreen_minimizing_notification";
            int current = Settings.System.getInt(cr, key, 0);
            if (current != 1) {
                Settings.System.putInt(cr, key, 1);
                Log.i(TAG, "Set lock-screen notification style to Icons (was " + current + ").");
            }
        } catch (Throwable t) {
            Log.e(TAG, "Could not set lock-screen notification style.", t);
        }
    }

    /** First HOME call: grab controller + Context, load config, watch for changes. */
    private static void attach(Object manager) {
        try {
            if (controller == null) controller = ctlField.get(manager);
            if (observing) return;
            Context ctx = (Context) ctxField.get(manager);
            if (ctx == null) return;
            observing = true;
            Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            final ContentResolver cr = app.getContentResolver();
            reload(cr);
            if (FORCE_ICONS_MODE) forceIconOnlyNotifications(cr);
            cr.registerContentObserver(Settings.Secure.getUriFor(KEY), false,
                new ContentObserver(new Handler(Looper.getMainLooper())) {
                    @Override
                    public void onChange(boolean selfChange) {
                        reload(cr);
                        try {
                            if (controller != null) refresh.invoke(controller, 0);
                        } catch (Throwable t) {
                            Log.w(TAG, "refreshIconGroups failed", t);
                        }
                    }
                });
        } catch (Throwable t) {
            Log.w(TAG, "attach failed", t);
        }
    }

    private static void reload(ContentResolver cr) {
        String v = Settings.Secure.getString(cr, KEY);
        restore = parse(v == null ? DEFAULT : v);
    }

    private static Set<String> parse(String s) {
        Set<String> out = new HashSet<>();
        if (s != null) {
            for (String p : s.split(",")) {
                p = p.trim();
                if (!p.isEmpty()) out.add(p);
            }
        }
        return out;
    }

    private static Field field(Class<?> c, String name) throws NoSuchFieldException {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static boolean isHome(Object manager) {
        try {
            Object l = locField.get(manager);
            return l != null && "HOME".equals(l.toString());
        } catch (Throwable t) {
            return false;
        }
    }
}
