package com.dsh.wxautolike;

import android.content.ContentValues;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * LSPosed 微信朋友圈「新发动态」自动点赞（libxposed API 102，适配微信 8.0.65）。
 *
 * 微信进程在后台运行时，每 55 秒触发一次官方时间线刷新（h3，NetSceneSnsTimeLine），
 * 把新发布的朋友圈内容拉取并写入 SnsInfo 表；每天 01:00–07:00 暂停；
 * 同时只监听 SnsInfo 表的新写入（模块启动后发布、允许 60 秒时钟误差），
 * 新帖入库后调用微信自带点赞接口（d6.n）。旧朋友圈不会被处理。
 * 无界面、无开关，LSPosed 中勾选并重启微信即生效。
 */
public final class AutoLikeModule extends XposedModule {
    private static final String TAG = "WxAutoLike";
    private static final String WECHAT_PKG = "com.tencent.mm";
    private static final String SNS_INFO = "com.tencent.mm.plugin.sns.storage.SnsInfo";
    private static final long NEW_POST_GRACE_SEC = 60L;
    private static final long MAX_POST_AGE_SEC = 3600L;
    /** 后台轮询间隔：55 秒一次官方 SnsSync 增量同步 + 时间线刷新兜底 */
    private static final long POLL_INTERVAL_MS = 55000L;

    private final Map<String, Boolean> seen = new LinkedHashMap<String, Boolean>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 2000;
        }
    };

    private final AtomicBoolean installed = new AtomicBoolean(false);
    private HandlerThread pollThread;
    private Handler pollHandler;
    private volatile long lastRefreshAt;
    private volatile String processName = "";
    private ClassLoader cl;
    private Class<?> snsInfoClass;
    private long bootSec;
    private Handler mainHandler;
    private volatile String selfWxid = "";

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        try {
            processName = param.getProcessName();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!WECHAT_PKG.equals(param.getPackageName())) return;
        // 只在微信主进程安装 hook 和后台轮询；appbrand/xweb/push 等子进程不参与，
        // 避免子进程里拿不到网络发送器而反复报错。
        String pn = processName;
        if (pn == null || pn.length() == 0) pn = param.getPackageName();
        if (!WECHAT_PKG.equals(pn)) return;
        if (!installed.compareAndSet(false, true)) return;
        cl = param.getClassLoader();
        bootSec = System.currentTimeMillis() / 1000L;
        mainHandler = new Handler(Looper.getMainLooper());
        try {
            snsInfoClass = Class.forName(SNS_INFO, false, cl);
            int n = 0;
            n += hookDatabase("com.tencent.wcdb.database.SQLiteDatabase");
            n += hookDatabase("com.tencent.wcdb.compat.SQLiteDatabase");
            hookTimelineResponse();
            startBackgroundPolling();
            log(Log.INFO, TAG, "installed db hooks=" + n + ", pid=" + android.os.Process.myPid());
        } catch (Throwable t) {
            log(Log.WARN, TAG, "install failed", t);
        }
    }

    private int hookDatabase(String className) {
        try {
            Class<?> db = Class.forName(className, false, cl);
            int count = 0;
            try {
                Method m = db.getDeclaredMethod("insertWithOnConflict",
                        String.class, String.class, ContentValues.class, int.class);
                hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object result = chain.proceed();
                        try {
                            handleWrite((String) chain.getArg(0), (ContentValues) chain.getArg(2), result);
                        } catch (Throwable t) {
                            log(Log.WARN, TAG, "insert handler error", t);
                        }
                        return result;
                    }
                });
                count++;
            } catch (Throwable t) {
                log(Log.WARN, TAG, className + " insertWithOnConflict not hooked", t);
            }
            try {
                Method m = db.getDeclaredMethod("updateWithOnConflict",
                        String.class, ContentValues.class, String.class, String[].class, int.class);
                hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object result = chain.proceed();
                        try {
                            handleWrite((String) chain.getArg(0), (ContentValues) chain.getArg(1), result);
                        } catch (Throwable t) {
                            log(Log.WARN, TAG, "update handler error", t);
                        }
                        return result;
                    }
                });
                count++;
            } catch (Throwable t) {
                log(Log.WARN, TAG, className + " updateWithOnConflict not hooked", t);
            }
            return count;
        } catch (Throwable t) {
            log(Log.WARN, TAG, "db class not found: " + className, t);
            return 0;
        }
    }

    /**
     * 后台轮询：微信进程常驻时，每 55 秒主动触发一次官方增量同步（NetSceneSnsSync, type=1）
     * 并调用官方时间线刷新（d6.e）兜底；新帖入库后由数据库 hook 立即走点赞流程。
     * 这样不依赖用户打开朋友圈，也不依赖列表绑定。
     */
    private void startBackgroundPolling() {
        try {
            pollThread = new HandlerThread("WxAutoLikePoll");
            pollThread.start();
            pollHandler = new Handler(pollThread.getLooper());
            pollHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!isQuietHours()) {
                            refreshMoments();
                        }
                    } catch (Throwable t) {
                        log(Log.WARN, TAG, "background refresh error", t);
                    }
                    if (pollHandler != null) pollHandler.postDelayed(this, POLL_INTERVAL_MS);
                }
            }, 3000L);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "startBackgroundPolling failed", t);
        }
    }

    /**
     * 后台主动拉取朋友圈时间线：走微信打开朋友圈时同一条时间线请求（h3，NetSceneSnsTimeLine）。
     * 之前使用的 NetSceneSnsSync（c3）只同步"有没有新动态"状态，不会把新帖内容写入 SnsInfo，
     * 所以必须改为时间线刷新，才能在微信后台真正把新帖内容拉到本地数据库。
     */
    private void refreshMoments() {
        if (isQuietHours()) return;
        long now = System.currentTimeMillis();
        if (now - lastRefreshAt < POLL_INTERVAL_MS - 2000L) return;
        lastRefreshAt = now;
        try {
            if (triggerTimelineViaService()) return;
        } catch (Throwable t) {
            log(Log.WARN, TAG, "timeline: d6.e failed: " + t);
        }
        try {
            triggerTimelineDirect();
        } catch (Throwable t) {
            log(Log.WARN, TAG, "timeline: direct h3 failed: " + t);
        }
    }

    /** 调用官方时间线刷新入口 d6.e(1, "", false, false, 0)。注意它开头有 llz0.o1.f 开关。 */
    private boolean triggerTimelineViaService() throws Throwable {
        boolean guarded = false;
        try {
            Class<?> o1 = Class.forName("llz0.o1", false, cl);
            Field f = o1.getDeclaredField("f");
            f.setAccessible(true);
            guarded = f.getBoolean(null);
        } catch (Throwable ignored) {
        }
        if (guarded) {
            log(Log.INFO, TAG, "timeline: d6.e guarded by llz0.o1.f=true, use direct h3");
            return false;
        }
        Class<?> l4 = Class.forName("com.tencent.mm.plugin.sns.model.l4", false, cl);
        Method uc = l4.getDeclaredMethod("uc");
        uc.setAccessible(true);
        Object d6 = uc.invoke(null);
        if (d6 == null) return false;
        Method e = d6.getClass().getDeclaredMethod("e",
                int.class, String.class, boolean.class, boolean.class, int.class);
        e.setAccessible(true);
        e.invoke(d6, Integer.valueOf(1), "", Boolean.FALSE, Boolean.FALSE, Integer.valueOf(0));
        log(Log.INFO, TAG, "timeline: d6.e invoked");
        return true;
    }

    /** 直接用 h3(0,0,0) 时间线场景，复刻 d6.e 的流程，绕过 d6.e 可能存在的开关。 */
    private void triggerTimelineDirect() throws Throwable {
        Class<?> h3 = Class.forName("com.tencent.mm.plugin.sns.model.h3", false, cl);
        Method kMethod = h3.getDeclaredMethod("K", String.class);
        kMethod.setAccessible(true);
        Object locked = kMethod.invoke(null, "@__weixintimtline");
        if (!(locked instanceof Boolean) || !((Boolean) locked).booleanValue()) {
            log(Log.INFO, TAG, "timeline: h3 request already in flight, skip");
            return;
        }
        try {
            Class<?> l4 = Class.forName("com.tencent.mm.plugin.sns.model.l4", false, cl);
            Method ncMethod = l4.getDeclaredMethod("Nc");
            ncMethod.setAccessible(true);
            Object b7 = ncMethod.invoke(null);
            if (b7 != null) {
                Field q = b7.getClass().getDeclaredField("q");
                q.setAccessible(true);
                q.setInt(b7, 2);
            }
        } catch (Throwable ignored) {
        }
        java.lang.reflect.Constructor<?> ctor = h3.getDeclaredConstructor(long.class, long.class, int.class);
        ctor.setAccessible(true);
        Object scene = ctor.newInstance(Long.valueOf(0L), Long.valueOf(0L), Integer.valueOf(0));
        Object dispatcher = getDispatcher();
        if (dispatcher == null) throw new IllegalStateException("dispatcher unavailable");
        Method g = dispatcher.getClass().getDeclaredMethod("g",
                Class.forName("com.tencent.mm.modelbase.n1", false, cl));
        g.setAccessible(true);
        Object ret = g.invoke(dispatcher, scene);
        log(Log.INFO, TAG, "timeline: h3 sent ret=" + ret);
    }

    /** 记录时间线请求的返回码，用于验证后台拉取是否真的成功。 */
    private void hookTimelineResponse() {
        try {
            Class<?> h3 = Class.forName("com.tencent.mm.plugin.sns.model.h3", false, cl);
            Method t = null;
            for (Method m : h3.getDeclaredMethods()) {
                if ("onGYNetEnd".equals(m.getName()) && m.getParameterTypes().length == 6) {
                    t = m;
                    break;
                }
            }
            if (t == null) {
                log(Log.WARN, TAG, "timeline: h3.onGYNetEnd not found");
                return;
            }
            hook(t).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        log(Log.INFO, TAG, "timeline: h3 response errType=" + chain.getArg(0)
                                + " errCode=" + chain.getArg(1) + " msg=" + chain.getArg(2));
                    } catch (Throwable ignored) {
                    }
                    return result;
                }
            });
        } catch (Throwable t) {
            log(Log.WARN, TAG, "timeline: response hook failed: " + t);
        }
    }

    /** 每天 01:00–07:00 暂停：不轮询、不处理新写入，也不执行延迟点赞。 */
    private boolean isQuietHours() {
        try {
            int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
            return hour >= 1 && hour < 7;
        } catch (Throwable t) {
            return false;
        }
    }

    private Object getDispatcher() {
        try {
            Class<?> j1 = Class.forName("dh0.j1", false, cl);
            Method n = j1.getDeclaredMethod("n");
            n.setAccessible(true);
            Object y = n.invoke(null);
            if (y == null) return null;
            Field b = y.getClass().getDeclaredField("b");
            b.setAccessible(true);
            return b.get(y);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 数据库写入完成后：仅当是 SnsInfo 表、写入成功、帖子是新发布的，才排队点赞。 */
    private void handleWrite(String table, ContentValues cv, Object result) {
        if (isQuietHours()) return;
        if (!"SnsInfo".equals(table) || cv == null || result == null) return;
        long affected;
        try {
            affected = ((Number) result).longValue();
        } catch (Throwable t) {
            return;
        }
        if (affected <= 0) return;

        long snsId = getLong(cv, "snsId", "field_snsId", "svrId");
        if (snsId == 0) return;
        long createSec = getLong(cv, "createTime", "field_createTime", "create_time");
        if (createSec <= 0) return;

        long now = System.currentTimeMillis() / 1000L;
        // 只接受模块启动之后新发布的帖子（允许少量时钟误差），不处理列表里翻出来的旧朋友圈。
        if (createSec < bootSec - NEW_POST_GRACE_SEC) return;
        if (now - createSec > MAX_POST_AGE_SEC) return;

        String userName = getString(cv, "userName", "field_userName");
        String key = String.valueOf(snsId);
        synchronized (seen) {
            if (seen.containsKey(key)) return;
            seen.put(key, Boolean.TRUE);
        }
        log(Log.INFO, TAG, "new post detected snsId=" + snsId + " user=" + userName + " createTime=" + createSec);
        scheduleLike(snsId, 0);
    }

    /** 同步到主线程并延迟几秒，等 SnsInfo 落库、帖子状态稳定后再点赞。 */
    private void scheduleLike(final long snsId, final int attempt) {
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (isQuietHours()) return;
                    Object sns = loadSnsInfo(snsId);
                    if (sns == null) {
                        if (attempt < 3) {
                            scheduleLike(snsId, attempt + 1);
                        } else {
                            log(Log.WARN, TAG, "SnsInfo not found snsId=" + snsId);
                        }
                        return;
                    }
                    like(sns);
                } catch (Throwable t) {
                    log(Log.WARN, TAG, "scheduled like error snsId=" + snsId, t);
                }
            }
        }, 2500L + attempt * 1500L);
    }

    /** 微信 8.0.65：l4.nc() 返回 SnsInfoStorage，Q2(long) 按 snsId 取 SnsInfo。 */
    private Object loadSnsInfo(long snsId) throws Throwable {
        Class<?> l4 = Class.forName("com.tencent.mm.plugin.sns.model.l4", false, cl);
        Method nc = l4.getDeclaredMethod("nc");
        nc.setAccessible(true);
        Object storage = nc.invoke(null);
        if (storage == null) return null;
        Method q2 = storage.getClass().getDeclaredMethod("Q2", long.class);
        q2.setAccessible(true);
        return q2.invoke(storage, snsId);
    }

    /** 调用微信官方点赞接口：SnsInfo.setLikeFlag(1) 后走 SnsServer 的 d6.n(SnsInfo, op=1, null, 0)。 */
    private void like(Object sns) {
        if (sns == null) return;
        try {
            if ((Boolean) call(sns, "isAd", new Object[0])) return;
            String user = String.valueOf(call(sns, "getUserName", new Object[0]));
            if (selfWxid.length() == 0) selfWxid = resolveSelfWxid();
            if (selfWxid.length() > 0 && selfWxid.equals(user)) return;
            int flag = ((Number) call(sns, "getLikeFlag", new Object[0])).intValue();
            if (flag != 0) return;

            call(sns, "setLikeFlag", new Object[]{Integer.valueOf(1)});
            Class<?> d6 = Class.forName("com.tencent.mm.plugin.sns.model.d6", false, cl);
            Method likeMethod = null;
            for (Method m : d6.getDeclaredMethods()) {
                if (!"n".equals(m.getName())) continue;
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length == 4 && pts[0] == snsInfoClass && pts[1] == int.class && pts[3] == int.class) {
                    likeMethod = m;
                    break;
                }
            }
            if (likeMethod == null) {
                log(Log.WARN, TAG, "d6.n not found");
                return;
            }
            likeMethod.setAccessible(true);
            likeMethod.invoke(null, sns, Integer.valueOf(1), null, Integer.valueOf(0));
            log(Log.INFO, TAG, "liked snsId=" + call(sns, "getSnsId", new Object[0]) + " user=" + user);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "like failed", t);
        }
    }

    private String resolveSelfWxid() {
        for (String cls : new String[]{"zt0.x1", "com.tencent.mm.storage.ConfigStorageLogic"}) {
            try {
                Class<?> c = Class.forName(cls, false, cl);
                for (String mn : new String[]{"m", "s"}) {
                    try {
                        Method m = c.getDeclaredMethod(mn);
                        m.setAccessible(true);
                        Object v = m.invoke(null);
                        if (v != null && String.valueOf(v).length() > 0) return String.valueOf(v);
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    private long getLong(ContentValues cv, String... keys) {
        for (String k : keys) {
            try {
                Long v = cv.getAsLong(k);
                if (v != null && v.longValue() != 0) return v.longValue();
            } catch (Throwable ignored) {
            }
        }
        return 0L;
    }

    private String getString(ContentValues cv, String... keys) {
        for (String k : keys) {
            try {
                String v = cv.getAsString(k);
                if (v != null && v.length() > 0) return v;
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    private Object call(Object target, String name, Object[] args) throws Throwable {
        Method m = null;
        Class<?> c = target.getClass();
        while (c != null && m == null) {
            for (Method x : c.getDeclaredMethods()) {
                if (x.getName().equals(name) && x.getParameterTypes().length == args.length) {
                    m = x;
                    break;
                }
            }
            c = c.getSuperclass();
        }
        if (m == null) throw new NoSuchMethodException(target.getClass().getName() + "." + name);
        m.setAccessible(true);
        return m.invoke(target, args);
    }
}
