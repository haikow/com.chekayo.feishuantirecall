package com.chekayo.feishuantirecall;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Looper;
import android.view.View;
import android.view.animation.RotateAnimation;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.lang.reflect.Field;

/** Runs in an isolated app_process on a real Android device with synthetic identities, not in Feishu. */
public final class RecallTranslationDeviceTest {
    private static int checks;
    private static String account = "1001";

    private static void check(boolean result, String name) {
        if (!result) throw new AssertionError(name);
        checks++;
    }

    public static final class Model {
        final String id;
        Model(String id) { this.id = id; }
        public String getId() { return id; }
        public String getChatId() { return "50"; }
    }

    public static final class AnimationView extends FrameLayout {
        final View child;
        boolean running, attached = true;
        int window = View.VISIBLE;
        AnimationView(Context context) {
            super(context);
            child = new View(context);
            addView(child);
        }
        @Override public boolean isAttachedToWindow() { return attached; }
        @Override public int getWindowVisibility() { return window; }
        @Override public boolean isShown() { return getVisibility() == View.VISIBLE; }
        void startLoading() {
            RotateAnimation rotation = new RotateAnimation(0, 360);
            rotation.setDuration(1000);
            rotation.setRepeatCount(-1);
            child.startAnimation(rotation);
            running = true;
        }
        public void a() {
            child.clearAnimation();
            running = false;
        }
    }

    public static final class Holder {
        public AnimationView mTranslateShowOriginLV;
        Holder(AnimationView view) { mTranslateShowOriginLV = view; }
    }

    public static final class Control extends TextView {
        Control(Context context) { super(context); }
        @Override public boolean isAttachedToWindow() { return true; }
        @Override public int getWindowVisibility() { return View.VISIBLE; }
        @Override public boolean isShown() { return getVisibility() == View.VISIBLE; }
    }

    public static final class ThreadHolder {
        public AnimationView translateShowOriginLv;
        public Control mTranslateShowOriginTV, vLayoutTranslate;
        ThreadHolder(Context context) {
            translateShowOriginLv = new AnimationView(context);
            mTranslateShowOriginTV = new Control(context);
            vLayoutTranslate = new Control(context);
        }
    }

    public static final class Bubble extends View {
        boolean attached = true;
        int window = View.VISIBLE;
        boolean canonical = true;
        final java.util.Map<String, Path> cache = new java.util.HashMap<String, Path>();
        Bubble(Context context) { super(context); }
        @Override public boolean isAttachedToWindow() { return attached; }
        @Override public int getWindowVisibility() { return window; }
        @Override public boolean isShown() { return getVisibility() == View.VISIBLE; }
        public Path outline(float l, float t, float r, float b) {
            canonical &= l == 0 && t == 0 && r == (int) r && b == (int) b;
            String key = (int) (r - l) + ":" + (int) (b - t);
            Path found = cache.get(key);
            if (found == null) {
                found = new Path();
                found.addRoundRect(new RectF(l, t, r, b), new float[]{2, 2, 12, 12, 12, 12, 12, 12}, Path.Direction.CW);
                cache.put(key, found);
            }
            return found;
        }
    }

    static void resetRefresh() throws Exception {
        Field handler = RecallBubbleUi.class.getDeclaredField("handler"); handler.setAccessible(true);
        android.os.Handler current = (android.os.Handler) handler.get(null);
        if (current != null) current.removeCallbacks(RecallBubbleUi.REFRESH);
        Field scheduled = RecallBubbleUi.class.getDeclaredField("scheduled"); scheduled.setAccessible(true);
        scheduled.setBoolean(null, false);
        Field pollUntil = RecallBubbleUi.class.getDeclaredField("pollUntil"); pollUntil.setAccessible(true);
        pollUntil.setLong(null, 0L);
    }

    static boolean scheduled() throws Exception {
        Field field = RecallBubbleUi.class.getDeclaredField("scheduled"); field.setAccessible(true);
        return field.getBoolean(null);
    }

    private static final class Invocation {
        int calls;
    }

    private static Invocation invokeHook(HookBridge.Callback cb, Object receiver, Object[] args, Runnable host) throws Throwable {
        Invocation inv = new Invocation();
        HookBridge.CallFrame frame = new HookBridge.CallFrame(null, receiver, args);
        cb.invokeBefore(frame);
        if (!frame.isReturnEarly()) {
            inv.calls++;
            host.run();
            frame.setNormalResult(null);
            cb.invokeAfter(frame);
        }
        return inv;
    }

    static void auditUi(Context context) throws Throwable {
        final ThreadHolder holder = new ThreadHolder(context);
        final AnimationView view = holder.translateShowOriginLv;
        RecallTranslationUi.BindHook bind = new RecallTranslationUi.BindHook(
                ThreadHolder.class.getField("translateShowOriginLv"),
                ThreadHolder.class.getField("mTranslateShowOriginTV"),
                ThreadHolder.class.getField("vLayoutTranslate"));
        Runnable host = new Runnable() {
            public void run() {
                view.setVisibility(View.VISIBLE); view.startLoading();
                holder.mTranslateShowOriginTV.setVisibility(View.VISIBLE);
                holder.vLayoutTranslate.setVisibility(View.VISIBLE);
                holder.mTranslateShowOriginTV.setText("translating");
                holder.mTranslateShowOriginTV.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {} });
            }
        };
        Invocation normal = invokeHook(bind, null, new Object[]{holder, new Model("80")}, host);
        check(normal.calls == 1 && view.running, "thread ordinary translation binding preserved");
        Config.antirecall = false;
        check(!RecallTranslationUi.refresh(account) && view.running, "disabled anti-recall stops polling while preserving normal translation");
        Config.antirecall = true;
        RecallMessages.markerStore.add("1001", "50", "80");
        RecallTranslationUi.refresh(account);
        check(!view.running && holder.mTranslateShowOriginTV.getVisibility() == View.GONE
                && holder.vLayoutTranslate.getVisibility() == View.GONE, "thread spinner, label and translation container cleared without rebind");
        check(!holder.mTranslateShowOriginTV.callOnClick(), "thread label click cleared");
        Invocation recycled = invokeHook(bind, null, new Object[]{holder, new Model("81")}, host);
        check(recycled.calls == 1 && view.running && holder.mTranslateShowOriginTV.getVisibility() == View.VISIBLE,
                "thread recycled normal row restores translation");
        RecallMessages.markerStore.add("1001", "50", "81");
        Invocation late = invokeHook(new RecallTranslationUi.StartHook(), view, new Object[0], host);
        check(late.calls == 0 && !view.running, "thread late callback cannot restart loading");

        Field outline = RecallBubbleUi.class.getDeclaredField("outline"); outline.setAccessible(true);
        outline.set(null, Bubble.class.getMethod("outline", float.class, float.class, float.class, float.class));
        Bubble bubble = new Bubble(context); bubble.layout(0, 0, 101, 51);
        RecallBubbleUi.Border border = new RecallBubbleUi.Border(bubble, 1f); border.setBounds(0, 0, 101, 51);
        Bitmap bitmap = Bitmap.createBitmap(101, 51, Bitmap.Config.ARGB_8888);
        border.draw(new Canvas(bitmap));
        check(bubble.canonical && bubble.cache.containsKey("101:51") && !bubble.cache.containsKey("100:50"),
                "mdpi outline request uses canonical host key, never neighboring size");
        RectF bounds = new RectF(); bubble.cache.get("101:51").computeBounds(bounds, true);
        check(bounds.equals(new RectF(0, 0, 101, 51)), "cached host Path remains unmodified");
        border.path.computeBounds(bounds, true);
        check(bounds.left > 0 && bounds.right < 101, "module-owned Path is inset after copy");
        bubble.outline(0, 0, 100, 50).computeBounds(bounds, true);
        check(bounds.equals(new RectF(0, 0, 100, 50)), "neighboring bubble obtains its own canonical outline");
        bitmap.recycle();
        RecallMessages.markerStore.add("1001", "50", "90");
        Config.showRecallHint = true;
        RecallBubbleUi.bind(bubble, account, "50", "90");
        bubble.window = View.GONE;
        resetRefresh(); RecallBubbleUi.REFRESH.run();
        check(!scheduled(), "hidden but attached activity stops polling");
        Field map = RecallBubbleUi.class.getDeclaredField("bindings"); map.setAccessible(true);
        RecallBubbleUi.Binding binding = (RecallBubbleUi.Binding) ((java.util.Map<?, ?>) map.get(null)).get(bubble);
        bubble.window = View.VISIBLE; binding.onWindowFocusChanged(true);
        check(scheduled(), "visible window resumes refresh without rebind");
        Config.showRecallHint = false;
        resetRefresh(); RecallBubbleUi.REFRESH.run();
        check(!scheduled() && binding.border == null, "disabling hint clears border and stops bubble-only polling");
        Config.showRecallHint = true; bubble.attached = false;
        resetRefresh(); RecallBubbleUi.REFRESH.run();
        check(!scheduled(), "detached bubble stops polling");
        bubble.attached = true; binding.onViewAttachedToWindow(bubble);
        check(scheduled() && binding.border != null, "reattach restores decoration and refresh");
        RecallBubbleUi.unbind(bubble);
        resetRefresh();
    }

    private static void checkSettingsRows(Context context) {
        final int[] edits = {0};
        Ui.ToggleRow row = Ui.switchRow(context, "测试开关", "测试说明", false, new Ui.OnToggle() {
            @Override public void on(boolean enabled) { edits[0]++; }
        });
        row.bind(true);
        row.bind(true);
        check(row.control.isChecked() && edits[0] == 0, "binding does not write back to storage");
        row.performClick();
        check(!row.control.isChecked() && edits[0] == 1, "single user action produces one edit");
        row.saving(true);
        row.bind(true);
        row.performClick();
        check(!row.control.isChecked() && edits[0] == 1, "pending edit ignores stale refresh and extra tap");
        row.saving(false);
        row.bind(true);
        check(row.control.isChecked() && edits[0] == 1, "failed edit restores source value silently");
        Ui.setRowEnabled(row, false);
        row.saving(true);
        row.saving(false);
        check(!row.control.isEnabled(), "save completion respects disabled parent");
        android.os.Bundle state = new android.os.Bundle();
        state.putInt("active_tab", 2);
        state.putIntArray("tab_offsets", new int[] {12, 43, 64});
        SettingsPanel.Tabs tabs = new SettingsPanel.Tabs(state);
        android.os.Bundle result = new android.os.Bundle();
        tabs.save(result);
        check(result.getInt("active_tab") == 2 && java.util.Arrays.equals(
                result.getIntArray("tab_offsets"), state.getIntArray("tab_offsets")), "retains tab while loading");
        tabs.close();
    }

    public static void main(String[] args) throws Throwable {
        if (args.length != 1 || !args[0].matches("/data/local/tmp/feishukit-translation-test-[a-f0-9]+"))
            throw new IllegalArgumentException("An isolated test directory is required");
        if (Looper.myLooper() == null) Looper.prepareMainLooper();
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        final Context context = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
        checkSettingsRows(context);
        RecallMessages.markerStore = new RecallMarkStore(new java.io.File(args[0], "marks"));
        RecallMessages.applicationReady = true;
        RecallMessages.accountReader = new RecallMessages.AccountReader() {
            public String read() { return account; }
        };
        Config.antirecall = true;
        AntiRecall.TAMPER = 1;
        Field stop = RecallTranslationUi.class.getDeclaredField("stopAnimation");
        stop.setAccessible(true);
        stop.set(null, AnimationView.class.getMethod("a"));
        final AnimationView view = new AnimationView(context);
        Holder holder = new Holder(view);
        final int[] clicks = {0};
        Runnable host = new Runnable() {
            public void run() {
                view.setVisibility(View.VISIBLE);
                view.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) { clicks[0]++; }
                });
                view.setOnLongClickListener(new View.OnLongClickListener() {
                    public boolean onLongClick(View v) { return true; }
                });
                view.startLoading();
            }
        };
        RecallTranslationUi.BindHook bind = new RecallTranslationUi.BindHook(Holder.class.getField("mTranslateShowOriginLV"));
        Invocation normal = invokeHook(bind, null, new Object[]{holder, new Model("1")}, host);
        check(normal.calls == 1 && view.running && view.getVisibility() == View.VISIBLE, "ordinary bind proceeds once");
        check(view.isClickable() && view.isLongClickable(), "ordinary listeners preserved");

        RecallMessages.markerStore.add("1001", "50", "1");
        check(!RecallTranslationUi.refresh(account), "cleaned translation no longer keeps polling alive");
        check(!view.running && view.child.getAnimation() == null, "recall without rebind stops child animation and running flag");
        check(view.getVisibility() == View.GONE && !view.isClickable() && !view.isLongClickable(), "recalled translation entry removed");
        check(!view.callOnClick() && clicks[0] == 0, "old translation click listener cleared");
        Invocation start = invokeHook(new RecallTranslationUi.StartHook(), view, new Object[0], host);
        check(start.calls == 0 && !view.running, "late callback cannot restart recalled animation");

        Config.showRecallHint = false;
        Invocation recalled = invokeHook(bind, null, new Object[]{holder, new Model("1")}, host);
        check(recalled.calls == 0 && view.getVisibility() == View.GONE, "recalled bind skipped even with border hidden");

        Invocation recycled = invokeHook(bind, null, new Object[]{holder, new Model("2")}, host);
        RecallTranslationUi.refresh(account);
        check(recycled.calls == 1 && view.running && view.getVisibility() == View.VISIBLE, "recycled ordinary row restores translation");
        view.callOnClick();
        check(view.isLongClickable() && clicks[0] == 1, "recycled ordinary listeners restored");
        Invocation ordinaryStart = invokeHook(new RecallTranslationUi.StartHook(), view, new Object[0], host);
        check(ordinaryStart.calls == 1, "ordinary animation start proceeds once");

        account = "3003";
        Invocation switched = invokeHook(bind, null, new Object[]{holder, new Model("1")}, host);
        RecallTranslationUi.refresh(account);
        check(switched.calls == 1 && view.running, "same message id in another account is unaffected");
        account = "1001";
        RecallTranslationUi.refresh(account);
        check(view.running, "old-account view cannot inherit active account marker");

        view.attached = false;
        check(!RecallTranslationUi.refresh(account), "detached rows do not keep refresh loop active");
        invokeHook(bind, null, new Object[]{holder, new Model("3")}, host);
        RecallMessages.markerStore.add("1001", "50", "3");
        RecallTranslationUi.refresh(account);
        check(view.running, "detached row is not polled");
        Field bindings = RecallTranslationUi.class.getDeclaredField("bindings");
        bindings.setAccessible(true);
        View.OnAttachStateChangeListener attachment = (View.OnAttachStateChangeListener)
                ((java.util.Map<?, ?>) bindings.get(null)).get(view);
        view.attached = true;
        attachment.onViewAttachedToWindow(view);
        check(!view.running && view.getVisibility() == View.GONE, "reattach without bind clears a recall received offscreen");

        final Runnable nativeBind = host;
        Invocation concurrent = invokeHook(bind, null, new Object[]{holder, new Model("4")}, new Runnable() {
            public void run() {
                nativeBind.run();
                RecallMessages.markerStore.add("1001", "50", "4");
            }
        });
        check(concurrent.calls == 1 && !view.running, "recall arriving during host bind is cleaned afterward");

        invokeHook(bind, null, new Object[]{holder, new Model("5")}, host);
        RecallMessages.markerStore.add("1001", "50", "5");
        new android.os.Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            public void run() {
                try {
                    check(!view.running && view.getVisibility() == View.GONE, "scheduled shared timer cleans recall without host rebind");
                    auditUi(context);
                    RecallMessages.markerStore.closeForTest();
                    System.out.println("PASS: " + checks + " Android translation & bubble UI lifecycle checks on device");
                    System.exit(0);
                } catch (Throwable failure) { failure.printStackTrace(); System.exit(1); }
            }
        }, 1250);
        Looper.loop();
    }
}
