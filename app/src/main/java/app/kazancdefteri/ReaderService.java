package app.kazancdefteri;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.regex.Pattern;

/**
 * Sadece kullanıcı "Migpack'ten oku" düğmesine bastıktan sonraki 5 dakika boyunca
 * ve sadece Migpack uygulamasının ekranında çalışır.
 *
 * Geçmiş Siparişlerim > Günlük ekranında kapalı gün kartlarını tek tek açar,
 * aşağı kaydırır ve her ekranda görünen yazıları ayrı bir "ekran görüntüsü" olarak saklar.
 * Veri telefonda kalır, internete gönderilmez (uygulamada internet izni yok).
 */
public class ReaderService extends AccessibilityService {

    /** "01 Ekim Perşembe" gibi gün başlıkları */
    private static final Pattern HEADER = Pattern.compile(
            "^\\d{1,2}\\s+(Ocak|Şubat|Mart|Nisan|Mayıs|Haziran|Temmuz|Ağustos|Eylül|Ekim|Kasım|Aralık)\\s+\\p{L}+(,\\s*[\\p{L}\\p{N}_]+)?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private static final int MAX_ACTIONS = 150;
    private static final long MAX_MS = 4 * 60 * 1000L;

    private static class Item {
        int top;
        int left;
        String text;
        AccessibilityNodeInfo node;
    }

    private static final Comparator<Item> BY_TOP = new Comparator<Item>() {
        @Override
        public int compare(Item a, Item b) {
            return a.top - b.top;
        }
    };

    private static final Comparator<Item> BY_LEFT = new Comparator<Item>() {
        @Override
        public int compare(Item a, Item b) {
            return a.left - b.left;
        }
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable stepRunnable = new Runnable() {
        @Override
        public void run() {
            step();
        }
    };

    private static ReaderService instance;
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            try {
                step();
            } catch (Exception e) {
                // bir sonraki turda tekrar dene
            }
            handler.postDelayed(this, 1400);
        }
    };

    private WindowManager wm;
    private FrameLayout overlay;
    private WindowManager.LayoutParams overlayLp;
    private ProgressBar ovSpin;
    private TextView ovTick;
    private TextView ovTitle;
    private TextView ovSub;
    private Button ovBtn;

    private final HashSet<String> done = new HashSet<String>();
    private String runId = "";
    private int actions = 0;
    private int idle = 0;
    private int lastDone = 0;
    private boolean finished = false;
    private boolean announced = false;
    private boolean overlayDone = false;
    private boolean clicked = false;
    private int clicks = 0;
    private int clickTick = 0;
    private int tail = 0;
    private String lastSig = "";
    private long runStart = 0L;

    /** Gün başlığının adı: "2 Ekim Cuma, 40" veya "2 Ekim Cuma, chevron_down" -> "2 Ekim Cuma". */
    private static String headKey(String t) {
        int c = t.indexOf(',');
        return (c >= 0 ? t.substring(0, c) : t).trim();
    }

    /** Kart açıldığında görünen satırlar (yeni sürüm: "Aktif çalışma süresi", eski sürüm: "Paketler"). */
    private static boolean isDetail(String t) {
        String l = t.toLowerCase(java.util.Locale.ROOT);
        return l.startsWith("paketler") || l.startsWith("aktif çal") || l.startsWith("aktif cal")
                || l.startsWith("kay\u0131p s") || l.startsWith("kayıp s");
    }

    /** Kart açık mı? Açıkken başlıkta paket sayısı görünür ("1 Ekim Perşembe, 37") ya da detay satırları vardır. */
    private static boolean isExpanded(Item h, ArrayList<Item> items, int limit) {
        if (Pattern.compile(",\\s*\\d+$").matcher(h.text).find()) {
            return true;
        }
        for (Item it : items) {
            if (it.top > h.top && it.top < limit && isDetail(it.text)) {
                return true;
            }
        }
        return false;
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("reader", MODE_PRIVATE);
    }

    private void toast(String text) {
        Toast.makeText(getApplicationContext(), text, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        handler.removeCallbacks(ticker);
        handler.postDelayed(ticker, 1400);
        handler.removeCallbacks(navTicker);
        handler.postDelayed(navTicker, 900);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(ticker);
        handler.removeCallbacks(navTicker);
        hideNav();
        hideAsk();
        removeOverlay();
        if (instance == this) {
            instance = null;
        }
        super.onDestroy();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        handler.removeCallbacks(ticker);
        handler.removeCallbacks(navTicker);
        hideNav();
        hideAsk();
        removeOverlay();
        if (instance == this) {
            instance = null;
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // İş, düzenli çalışan zamanlayıcıyla yapılıyor (ticker).
    }

    @Override
    public void onInterrupt() {
    }

    public static boolean isAlive() {
        return instance != null;
    }

    /** Uygulama öne gelince çağrılır: okuma ekranını kaldırır. */
    public static void dismissOverlay() {
        final ReaderService s = instance;
        if (s != null) {
            s.handler.post(new Runnable() {
                @Override
                public void run() {
                    s.removeOverlay();
                }
            });
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void showOverlay() {
        if (overlay != null) {
            return;
        }
        try {
            wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            overlay = new FrameLayout(this);
            overlay.setBackgroundColor(0xAA000000);

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(dp(24), dp(28), dp(24), dp(24));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.WHITE);
            bg.setCornerRadius(dp(20));
            card.setBackground(bg);

            ovSpin = new ProgressBar(this);
            card.addView(ovSpin, new LinearLayout.LayoutParams(dp(56), dp(56)));

            ovTick = new TextView(this);
            ovTick.setText("\u2714");
            ovTick.setTextSize(30);
            ovTick.setTextColor(Color.WHITE);
            ovTick.setGravity(Gravity.CENTER);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(0xFF2E9E5B);
            ovTick.setBackground(circle);
            ovTick.setVisibility(View.GONE);
            card.addView(ovTick, new LinearLayout.LayoutParams(dp(64), dp(64)));

            ovTitle = new TextView(this);
            ovTitle.setTextSize(19);
            ovTitle.setTextColor(0xFF1B1B1B);
            ovTitle.setGravity(Gravity.CENTER);
            ovTitle.setPadding(0, dp(16), 0, dp(4));
            card.addView(ovTitle);

            ovSub = new TextView(this);
            ovSub.setTextSize(14);
            ovSub.setTextColor(0xFF555555);
            ovSub.setGravity(Gravity.CENTER);
            card.addView(ovSub);

            ovBtn = new Button(this);
            ovBtn.setText("Tamam");
            ovBtn.setTextColor(Color.WHITE);
            GradientDrawable bb = new GradientDrawable();
            bb.setColor(0xFF2E9E5B);
            bb.setCornerRadius(dp(12));
            ovBtn.setBackground(bb);
            ovBtn.setVisibility(View.GONE);
            ovBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    removeOverlay();
                    Intent i = new Intent(ReaderService.this, MainActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    try {
                        startActivity(i);
                    } catch (Exception e) {
                        toast("Kazanç Defteri'ni elle aç.");
                    }
                }
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
            blp.topMargin = dp(20);
            card.addView(ovBtn, blp);

            FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
            clp.leftMargin = dp(28);
            clp.rightMargin = dp(28);
            overlay.addView(card, clp);

            overlayLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
            wm.addView(overlay, overlayLp);
        } catch (Exception e) {
            overlay = null;
        }
    }

    private void setOverlay(boolean finishedOk, String title, String sub) {
        overlayDone = finishedOk;
        showOverlay();
        if (overlay == null) {
            return;
        }
        ovTitle.setText(title);
        ovSub.setText(sub);
        ovSpin.setVisibility(finishedOk ? View.GONE : View.VISIBLE);
        ovTick.setVisibility(finishedOk ? View.VISIBLE : View.GONE);
        ovBtn.setVisibility(finishedOk ? View.VISIBLE : View.GONE);
        boolean touchable = (overlayLp.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0;
        if (finishedOk == touchable) {
            return;
        }
        try {
            if (finishedOk) {
                overlayLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            } else {
                overlayLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            }
            wm.updateViewLayout(overlay, overlayLp);
        } catch (Exception e) {
            // önemli değil
        }
    }

    private void removeOverlay() {
        if (overlay != null) {
            try {
                wm.removeView(overlay);
            } catch (Exception e) {
                // zaten kalkmış
            }
            overlay = null;
        }
    }

    /** Başlık satırı olarak tıklanabilen öğe (içindeki yazı parçaları değil). */
    private static boolean isHeadNode(Item it) {
        AccessibilityNodeInfo c = it.node;
        for (int g = 0; c != null && g < 3; g++) {
            if (c.isClickable()) {
                return true;
            }
            c = c.getParent();
        }
        return false;
    }

    private void step() {
        SharedPreferences p = prefs();
        long now = System.currentTimeMillis();
        if (now > p.getLong("armed_until", 0L)) {
            if (!overlayDone) {
                removeOverlay();
            }
            return;
        }

        String rid = p.getString("run_id", "");
        if (!rid.equals(runId)) {
            runId = rid;
            done.clear();
            actions = 0;
            idle = 0;
            lastDone = 0;
            finished = false;
            announced = false;
            overlayDone = false;
            clicked = false;
            clicks = 0;
            clickTick = 0;
            tail = 0;
            lastSig = "";
            runStart = now;
        }

        String mig = p.getString("mig_pkg", "");
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return;
        }
        CharSequence rp = root.getPackageName();
        if (rp == null || !mig.equals(rp.toString())) {
            if (!overlayDone) {
                removeOverlay();
            }
            return;
        }

        ArrayList<Item> items = new ArrayList<Item>();
        walk(root, items, 0);
        if (items.isEmpty()) {
            return;
        }
        Collections.sort(items, BY_TOP);
        saveSnapshot(p, buildRows(items));

        ArrayList<Item> headers = new ArrayList<Item>();
        for (Item it : items) {
            if (HEADER.matcher(it.text).matches() && isHeadNode(it)) {
                boolean dup = false;
                for (Item h0 : headers) {
                    if (headKey(h0.text).equals(headKey(it.text))) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    headers.add(it);
                }
            }
        }
        if (finished) {
            return;
        }
        if (headers.isEmpty()) {
            if (autoGoToDaily(root, items, now)) {
                setOverlay(false, "Günlük ekrana gidiliyor", "Telefona dokunma. " + goInfo);
                return;
            }
            setOverlay(false, "Okuma için hazır",
                    "Migpack'te Geçmiş Siparişler > Günlük sekmesini aç. Günler görünce okuma başlayacak."
                            + (goInfo.length() > 0 ? " (Son deneme: " + goInfo + ")" : ""));
            return;
        }
        boolean todayMode = "today".equals(p.getString("mode", "all"));
        if (todayMode) {
            setOverlay(false, "Bugün okunuyor, lütfen bekleyin", "Telefona dokunma.");
            handleToday(p, root, headers, items, now);
            return;
        }
        setOverlay(false, "Okuma yapılıyor, lütfen bekleyin",
                done.size() + " gün okundu. Telefona dokunma.");

        // Hangi gün kartı açık, hangisi kapalı?
        Item target = null;
        for (int i = 0; i < headers.size(); i++) {
            Item h = headers.get(i);
            int limit = (i + 1 < headers.size()) ? headers.get(i + 1).top : Integer.MAX_VALUE;
            boolean expanded = isExpanded(h, items, limit);
            if (expanded) {
                done.add(headKey(h.text));
            } else if (target == null && !done.contains(headKey(h.text))) {
                target = h;
            }
        }

        if (actions >= MAX_ACTIONS || now - runStart > MAX_MS) {
            finish(p);
            return;
        }

        if (target != null) {
            click(target.node);
            done.add(headKey(target.text));
            actions++;
            return;
        }

        // Görünen bütün günler açıldı: aşağı kaydır
        if (done.size() == lastDone) {
            idle++;
        } else {
            idle = 0;
        }
        lastDone = done.size();
        if (idle >= 2) {
            finish(p);
            return;
        }
        if (scrollForward(root)) {
            actions++;
            return;
        }
        finish(p);
    }

    /** Sadece bugünün gün kartını bulur, açar, içeriğini görünür hale getirir ve bitirir. */
    private void handleToday(SharedPreferences p, AccessibilityNodeInfo root, ArrayList<Item> headers,
                             ArrayList<Item> items, long now) {
        if (actions >= MAX_ACTIONS || now - runStart > 90 * 1000L) {
            finish(p);
            return;
        }
        Pattern pat = Pattern.compile(p.getString("today_pat", "^$"),
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        Item th = null;
        int idx = -1;
        for (int i = 0; i < headers.size(); i++) {
            if (pat.matcher(headers.get(i).text).matches()) {
                th = headers.get(i);
                idx = i;
                break;
            }
        }
        if (th == null) {
            if (scrollForward(root)) {
                actions++;
                return;
            }
            finish(p);
            return;
        }
        int limit = (idx + 1 < headers.size()) ? headers.get(idx + 1).top : Integer.MAX_VALUE;
        boolean expanded = isExpanded(th, items, limit);
        if (!expanded) {
            if (clicks >= 2 && actions - clickTick >= 3) {
                finish(p);
                return;
            }
            if (!clicked || actions - clickTick >= 3) {
                clicks++;
                click(th.node);
                clicked = true;
                clickTick = actions;
            }
            actions++;
            return;
        }
        if (tail < 3 && scrollForward(root)) {
            tail++;
            actions++;
            return;
        }
        finish(p);
    }

    private int goTries = 0;
    private long goAt = 0L;
    private String goSig = "";
    private String goInfo = "";

    /**
     * Günler görünmüyorsa Migpack'te kendisi gider: ana sayfa > profil simgesi > "Geçmiş Siparişler" > "Günlük".
     * Başka bir sayfadaysa geri tuşuyla ana sayfaya döner. Ekran değiştikçe deneme sayacı sıfırlanır;
     * aynı ekranda 6 denemede sonuç yoksa vazgeçer (false) ve nedeni goInfo'da kalır.
     */
    private boolean autoGoToDaily(AccessibilityNodeInfo root, ArrayList<Item> items, long now) {
        StringBuilder sg = new StringBuilder();
        for (Item it : items) {
            sg.append(it.text).append('|');
        }
        String sig = String.valueOf(sg.toString().hashCode());
        if (!sig.equals(goSig) || now - goAt > 60000L) {
            goSig = sig;
            goTries = 0;
        }
        if (goTries >= 6) {
            return false;
        }
        Item daily = null;
        Item hist = null;
        boolean home = false;
        for (Item it : items) {
            String f = NavHelper.fold(it.text).trim();
            if (f.equals("gunluk") && daily == null) {
                daily = it;
            } else if ((f.equals("gecmis siparisler") || f.equals("gecmis siparislerim")) && hist == null) {
                hist = it;
            } else if (f.equals("cevrim ici") || f.equals("cevrim disi")) {
                home = true; // ana sayfanın üstündeki durum kartı
            }
        }
        if (now - goAt < 1500L) {
            return true; // az önce dokunduk, ekranın değişmesini bekle
        }
        Item target = daily != null ? daily : hist;
        if (target != null) {
            goAt = now;
            goTries++;
            String how = tap(target.node);
            goInfo = (daily != null ? "Günlük" : "Geçmiş Siparişler") + " dokunuşu: " + how;
            return true;
        }
        if (!home) {
            goAt = now;
            goTries++;
            performGlobalAction(GLOBAL_ACTION_BACK); // ana sayfaya dön
            goInfo = "Geri tuşu";
            return true;
        }
        // Ana sayfa: sol üstteki profil simgesi (yazısı yok, en küçük tıklanabilir öğe)
        AccessibilityNodeInfo icon = findProfileIcon(root);
        if (icon == null) {
            goInfo = "Profil simgesi bulunamadı";
            return false;
        }
        goAt = now;
        goTries++;
        goInfo = "Profil simgesi dokunuşu: " + tap(icon);
        return true;
    }

    /** Önce tıklanabilir üst öğelere tık, olmazsa ekranda o noktaya dokunuş hareketi. Hangi yolun işlediğini döndürür. */
    private String tap(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo c = n;
        for (int i = 0; i < 8 && c != null; i++) {
            if (c.isClickable() && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return "tık";
            }
            c = c.getParent();
        }
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        if (r.width() > 0 && r.height() > 0) {
            try {
                android.graphics.Path path = new android.graphics.Path();
                path.moveTo(r.exactCenterX(), r.exactCenterY());
                android.accessibilityservice.GestureDescription.Builder gb =
                        new android.accessibilityservice.GestureDescription.Builder();
                gb.addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 60));
                if (dispatchGesture(gb.build(), null, null)) {
                    return "hareket";
                }
            } catch (Exception e) {
                // aşağıda başarısız döner
            }
        }
        return "olmadı";
    }

    private AccessibilityNodeInfo findProfileIcon(AccessibilityNodeInfo root) {
        Rect scr = new Rect();
        root.getBoundsInScreen(scr);
        ArrayList<AccessibilityNodeInfo> found = new ArrayList<AccessibilityNodeInfo>();
        collectIconCandidates(root, scr, found, 0);
        AccessibilityNodeInfo best = null;
        long bestArea = Long.MAX_VALUE;
        Rect r = new Rect();
        for (AccessibilityNodeInfo n : found) {
            n.getBoundsInScreen(r);
            long area = (long) r.width() * (long) r.height();
            if (area < bestArea) {
                bestArea = area;
                best = n;
            }
        }
        return best;
    }

    private void collectIconCandidates(AccessibilityNodeInfo n, Rect scr, ArrayList<AccessibilityNodeInfo> out, int depth) {
        if (n == null || depth > 40) {
            return;
        }
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        int w = scr.width();
        int h = scr.height();
        if (n.isClickable() && r.width() >= w / 20 && r.height() >= w / 20
                && r.right <= scr.left + (int) (w * 0.35) && r.top >= scr.top + (int) (h * 0.05)
                && r.bottom <= scr.top + (int) (h * 0.22)) {
            out.add(n);
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            collectIconCandidates(n.getChild(i), scr, out, depth + 1);
        }
    }

    private void finish(SharedPreferences p) {
        finished = true;
        p.edit().putString("crawl", "done").putLong("armed_until", 0L).apply();
        if ("today".equals(p.getString("mode", "all"))) {
            setOverlay(true, "Okuma tamamlandı",
                    "Bugünün verisi okundu. Tamam'a basınca Kazanç Defteri'ne aktarılacak.");
        } else {
            setOverlay(true, "Okuma tamamlandı",
                    done.size() + " gün okundu. Tamam'a basınca veriler Kazanç Defteri'ne aktarılacak.");
        }
    }

    private void click(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo c = n;
        int guard = 0;
        while (c != null && !c.isClickable() && guard < 6) {
            c = c.getParent();
            guard++;
        }
        if (c == null) {
            c = n;
        }
        c.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private boolean scrollForward(AccessibilityNodeInfo root) {
        ArrayList<AccessibilityNodeInfo> list = new ArrayList<AccessibilityNodeInfo>();
        collectScrollable(root, list, 0);
        AccessibilityNodeInfo best = null;
        long bestArea = -1;
        Rect r = new Rect();
        for (AccessibilityNodeInfo s : list) {
            s.getBoundsInScreen(r);
            long area = (long) r.width() * (long) r.height();
            if (area > bestArea) {
                bestArea = area;
                best = s;
            }
        }
        if (best == null) {
            return false;
        }
        return best.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
    }

    private void collectScrollable(AccessibilityNodeInfo n, ArrayList<AccessibilityNodeInfo> out, int depth) {
        if (n == null || depth > 50) {
            return;
        }
        if (n.isScrollable()) {
            out.add(n);
        }
        int c = n.getChildCount();
        for (int i = 0; i < c; i++) {
            AccessibilityNodeInfo ch = n.getChild(i);
            if (ch != null) {
                collectScrollable(ch, out, depth + 1);
            }
        }
    }

    /** Yukarıdan aşağı sıralı öğeleri satırlara çevirir; aynı satırdakiler " | " ile birleşir. */
    private ArrayList<String> buildRows(ArrayList<Item> sortedByTop) {
        ArrayList<String> rows = new ArrayList<String>();
        int i = 0;
        while (i < sortedByTop.size()) {
            int rowTop = sortedByTop.get(i).top;
            ArrayList<Item> group = new ArrayList<Item>();
            while (i < sortedByTop.size() && sortedByTop.get(i).top - rowTop <= 16) {
                group.add(sortedByTop.get(i));
                i++;
            }
            Collections.sort(group, BY_LEFT);
            StringBuilder sb = new StringBuilder();
            String last = null;
            for (Item it : group) {
                if (it.text.equals(last)) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(it.text);
                last = it.text;
            }
            if (sb.length() > 0) {
                rows.add(sb.toString());
            }
        }
        return rows;
    }

    /** Her ekranı ayrı kaydeder (gün başlığı ile içeriği birbirine karışmasın diye). */
    private void saveSnapshot(SharedPreferences p, ArrayList<String> rows) {
        String sig = rows.toString();
        if (sig.equals(lastSig)) {
            return;
        }
        lastSig = sig;
        try {
            JSONArray all = new JSONArray(p.getString("snaps", "[]"));
            JSONArray one = new JSONArray();
            for (String r : rows) {
                one.put(r);
            }
            all.put(one);
            if (all.length() > 80) {
                JSONArray cut = new JSONArray();
                for (int i = all.length() - 80; i < all.length(); i++) {
                    cut.put(all.get(i));
                }
                all = cut;
            }
            p.edit().putString("snaps", all.toString()).apply();
        } catch (Exception e) {
            // kaydedilemediyse bu ekranı atla
        }
    }

    private void walk(AccessibilityNodeInfo n, ArrayList<Item> out, int depth) {
        walk(n, out, depth, 200);
    }

    private void walk(AccessibilityNodeInfo n, ArrayList<Item> out, int depth, int maxLen) {
        if (n == null || depth > 50 || out.size() > 1500) {
            return;
        }
        if (n.isVisibleToUser()) {
            CharSequence t = n.getText();
            if (t == null || t.length() == 0) {
                t = n.getContentDescription();
            }
            if (t != null) {
                String s = t.toString().trim();
                if (s.length() > 0 && s.length() < maxLen) {
                    Rect r = new Rect();
                    n.getBoundsInScreen(r);
                    Item it = new Item();
                    it.top = r.top;
                    it.left = r.left;
                    it.text = s;
                    it.node = n;
                    out.add(it);
                }
            }
        }
        int c = n.getChildCount();
        for (int i = 0; i < c; i++) {
            AccessibilityNodeInfo ch = n.getChild(i);
            if (ch != null) {
                walk(ch, out, depth + 1, maxLen);
            }
        }
    }

    // ---------------------------------------------------------------------
    // "Navi'ye Git" düğmesi: Migpack > Görev Detayı ekranında belirir.
    // Sadece Migpack'in ekranına bakar; adres telefondan çıkmaz.
    // ---------------------------------------------------------------------

    private final Runnable navTicker = new Runnable() {
        @Override
        public void run() {
            try {
                navStep();
            } catch (Exception e) {
                // bir sonraki turda tekrar dene
            }
            handler.postDelayed(this, 900);
        }
    };

    private Button navBtn;
    private WindowManager.LayoutParams navLp;

    private boolean isMigpackPkg(String pkg) {
        try {
            if (pkg.toLowerCase(java.util.Locale.ROOT).contains("migpack")) {
                return true;
            }
            CharSequence label = getPackageManager().getApplicationLabel(
                    getPackageManager().getApplicationInfo(pkg, 0));
            return label != null
                    && label.toString().toLowerCase(java.util.Locale.ROOT).replace(" ", "").contains("migpack");
        } catch (Exception e) {
            return false;
        }
    }

    /** Ekrandaki Teslimat Adresi yazısı; Görev Detayı ekranında değilsek null. */
    private String readAddress(AccessibilityNodeInfo root) {
        ArrayList<Item> items = new ArrayList<Item>();
        walk(root, items, 0, 600);
        if (items.isEmpty()) {
            return null;
        }
        Collections.sort(items, BY_TOP);
        Item head = null;
        for (Item it : items) {
            if (it.text.equalsIgnoreCase("Teslimat Adresi")) {
                head = it;
                break;
            }
        }
        if (head == null) {
            return null;
        }
        for (Item it : items) {
            // Yeşil ok düğmesinin gizli etiketi ("last-mile-...-button") gibi yazıları atla,
            // sadece gerçekten adrese benzeyen satırı al.
            if (it.top >= head.top && NavHelper.looksLikeAddress(it.text)) {
                return it.text;
            }
        }
        return null;
    }

    private void navStep() {
        if (overlay != null) {
            // okuma ekranı açıkken düğme görünmesin
            hideNav();
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return;
        }
        CharSequence rp = root.getPackageName();
        if (rp == null) {
            return;
        }
        String pkg = rp.toString();
        SharedPreferences p = prefs();
        String mig = p.getString("mig_pkg", "");
        if (mig.length() == 0) {
            if (isMigpackPkg(pkg)) {
                p.edit().putString("mig_pkg", pkg).apply();
                mig = pkg;
            }
        }
        if (!pkg.equals(mig)) {
            hideNav();
            return;
        }
        String addr = readAddress(root);
        if (addr != null) {
            lastAddr = addr;
            lastAddrAt = System.currentTimeMillis();
            String on = orderNoOf(root);
            lastOrderNo = on;
            if (on != null) {
                orderAddr.put(on, addr);
            }
        } else if (isDeliveredScreen(root)) {
            recordDelivery(root);
        }
        if (addr == null || NavHelper.parse(addr) == null) {
            hideNav();
            return;
        }
        showNav();
    }

    // --- Teslim edilen binanın konumunu kaydet ---
    private String lastAddr = null;
    private long lastAddrAt = 0L;
    private String lastOrderNo = null;
    private final java.util.HashMap<String, String> orderAddr = new java.util.HashMap<String, String>();
    private final java.util.HashSet<String> savedKeys = new java.util.HashSet<String>();

    /** Ekrandaki sipariş numarası (en üstteki 9-12 haneli sayı), yoksa null. */
    private String orderNoOf(AccessibilityNodeInfo root) {
        ArrayList<Item> items = new ArrayList<Item>();
        walk(root, items, 0, 40);
        Item best = null;
        for (Item it : items) {
            if (it.text.matches("^\\d{9,12}$") && (best == null || it.top < best.top)) {
                best = it;
            }
        }
        return best == null ? null : best.text;
    }

    /** Migpack'te "Sipariş ... teslim edildi" tikli ekranı (Göreve Dön / Mola Ver) mı? */
    private boolean isDeliveredScreen(AccessibilityNodeInfo root) {
        ArrayList<Item> items = new ArrayList<Item>();
        walk(root, items, 0, 300);
        boolean done = false;
        boolean other = false;
        for (Item it : items) {
            String f = NavHelper.fold(it.text);
            if (f.contains("teslim edildi")) {
                done = true;
            }
            if (f.contains("goreve don") || f.contains("yolda gecen sure") || f.contains("mola ver")) {
                other = true;
            }
        }
        return done && other;
    }

    /** Son konum kaydı denemesinin sonucu (Migpack sekmesinde gösterilir). */
    private void dbg(String msg, boolean showToast) {
        try {
            String t = new java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
                    .format(new java.util.Date());
            getSharedPreferences("nav", MODE_PRIVATE).edit().putString("dbg", t + " " + msg).apply();
        } catch (Exception e) {
            // önemli değil
        }
        if (showToast) {
            toast(msg);
        }
    }

    private void recordDelivery(AccessibilityNodeInfo root) {
        long now = System.currentTimeMillis();
        String on = orderNoOf(root);
        String addr = null;
        if (on != null) {
            addr = orderAddr.get(on);
        }
        if (addr == null && lastAddr != null && now - lastAddrAt < 10 * 60 * 1000L) {
            // Sipariş numarası iki ekranda aynı okunamadıysa (ör. telefon numarası üstte kalmış): son görülen adres
            addr = lastAddr;
        }
        String dedupe = on != null ? on : String.valueOf(lastAddrAt);
        if (savedKeys.contains(dedupe)) {
            return;
        }
        savedKeys.add(dedupe);
        if (addr == null) {
            dbg("Konum kaydı yok: bu siparişin adresi ekranda hiç görülmedi.", true);
            return;
        }
        NavHelper.Query q = NavHelper.parse(addr);
        if (q == null || q.bkey.length() == 0) {
            dbg("Konum kaydı yok: adreste bina no bulunamadı.", true);
            return;
        }
        if (checkSelfPermission("android.permission.ACCESS_FINE_LOCATION")
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            dbg("Konum kaydı yok: konum izni kapalı. Kazanç Defteri > Migpack sekmesinden aç.", true);
            return;
        }
        final String bkey = q.bkey;
        final NavHelper.Query dq = q;
        indexName(addr, bkey);
        grabLocation(new LocCb() {
            @Override
            public void got(android.location.Location l) {
                if (l == null) {
                    boolean bg = android.os.Build.VERSION.SDK_INT >= 29
                            && checkSelfPermission("android.permission.ACCESS_BACKGROUND_LOCATION")
                            != android.content.pm.PackageManager.PERMISSION_GRANTED;
                    dbg(bg ? "Konum alınamadı: izin sadece uygulama açıkken. 'Her zaman izin ver' gerekli."
                            : "Konum alınamadı: GPS konumu gelmedi.", true);
                    return;
                }
                afterDelivery(bkey, l, dq);
            }
        });
    }

    // --- Konum doğrulama: teslimden sonra "Konum doğru muydu?" ve Evet'te "Harita mı, bulunduğun yer mi?" ---
    private View askView = null;
    private String askKey = null;
    private android.location.Location askLoc = null;
    private boolean askFirst = false;
    /** 1: Evet/Yakın/Hayır sorusu, 2: Harita/Bulunduğum yer sorusu. */
    private int askStage = 0;
    /** İkinci soru için haritadaki nokta (Navi'nin götürdüğü yer). */
    private double[] askMap = null;
    private final Runnable askTimeout = new Runnable() {
        @Override
        public void run() {
            if (askStage == 2) {
                // Evet denmiş ama yer seçilmemiş: Navi'nin götürdüğü noktayı doğrula
                answerPlace('M');
            } else {
                // Cevap gelmediyse eskisi gibi ortalamaya ekle
                answerAsk('Y', true);
            }
        }
    };

    /** Teslim anındaki konum geldi: gerekiyorsa sor, gerekmiyorsa eskisi gibi kaydet. */
    private void afterDelivery(String bkey, android.location.Location l, NavHelper.Query q) {
        double[] here = new double[]{l.getLatitude(), l.getLongitude()};
        double[] ver = loadVerified(bkey);
        SharedPreferences np = getSharedPreferences("nav", MODE_PRIVATE);
        if (ver != null && np.contains("sus_" + bkey)) {
            // Doğrulanmış konum "sorunlu" işaretlenmişti: gerçek teslim yeri ölçülür
            double d = NavHelper.dist(ver, here);
            if (d <= 30.0) {
                np.edit().remove("sus_" + bkey).apply();
                dbg("Doğrulanmış konum aslında doğruymuş (" + Math.round(d) + " m), sorun işareti kalktı ✓", true);
                return;
            }
            if (l.getAccuracy() <= 30f) {
                saveVerified(bkey, here, l.getAccuracy());
                dbg("Sorunlu konum düzeltildi: teslim ettiğin yer doğrulandı ✓ (eskisi " + Math.round(d) + " m uzaktaydı).", true);
                return;
            }
            // GPS zayıf: kendi başına karar verme, sor
            showAsk(bkey, l, "Sorunlu işaretlenen konum buraya " + Math.round(d) + " m. GPS doğruluğu "
                    + Math.round(l.getAccuracy()) + " m.", false);
            return;
        }
        if (ver == null) {
            double[] g = autoPoint(q);
            if (g != null) {
                double dg = NavHelper.dist(g, here);
                if (dg <= 50.0 && l.getAccuracy() <= 40f) {
                    // Adres sorunsuz ayıklandı, harita aynı yeri buldu ve teslim de orada yapıldı: sormadan doğrula
                    saveVerified(bkey, g, 0f);
                    dbg("Otomatik doğrulandı ✓ (adres, harita ve teslim yeri uyuştu, " + Math.round(dg) + " m).", true);
                    return;
                }
            }
        }
        if (ver != null) {
            double d = NavHelper.dist(ver, here);
            if (d <= 150.0) {
                // Doğrulanmış bina: konum kilitli, ortalama alınmaz
                dbg("Doğrulanmış konumda teslim (" + Math.round(d) + " m), konum değişmedi.", false);
                return;
            }
            showAsk(bkey, l, "Doğrulanmış konumdan " + Math.round(d) + " m uzaktasın.", false);
            return;
        }
        double[] kc = loadCoord(bkey);
        if (kc == null) {
            // İlk teslimat: şu anki konum binanın yeri mi diye sor
            showAsk(bkey, l, "Bu binaya ilk teslimat (GPS doğruluğu " + Math.round(l.getAccuracy()) + " m).", true);
            return;
        }
        double d = NavHelper.dist(new double[]{kc[0], kc[1]}, here);
        showAsk(bkey, l, "Kayıtlı konum (" + (int) kc[2] + " teslimat) buraya " + Math.round(d) + " m.", false);
    }

    /**
     * Otomatik doğrulama için haritadaki kesin nokta: adres veritabanında sokak + no + mahalle birebir
     * eşleşmiş ve tek yerde toplanmışsa; değilse null.
     */
    private double[] autoPoint(NavHelper.Query q) {
        if (q == null || q.strK.length() == 0 || q.no.length() == 0 || q.mahK.length() == 0) {
            return null;
        }
        try {
            AddrMatch.Result r = AddrDb.find(getApplicationContext(), q);
            if (r != null && r.auto && r.conf >= 87) {
                return new double[]{r.lat, r.lon};
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    /** Binayı verilen noktada doğrular; kayıtlı noktalar da bu noktayla yeniden başlar, sorun işareti kalkar. */
    private void saveVerified(String bkey, double[] p, float ac) {
        try {
            org.json.JSONObject v = new org.json.JSONObject();
            v.put("la", p[0]);
            v.put("lo", p[1]);
            v.put("t", System.currentTimeMillis());
            JSONArray pts = new JSONArray();
            pts.put(pointJson(p[0], p[1], ac));
            getSharedPreferences("nav", MODE_PRIVATE).edit()
                    .putString("ver_" + bkey, v.toString())
                    .putString("loc_" + bkey, pts.toString())
                    .remove("pend_" + bkey).remove("sus_" + bkey).apply();
        } catch (Exception e) {
            // aşağıda dbg ile bildirilir
        }
    }

    // --- Doğrulanmış adreste uzun basış: "Sorun mu var?" ---
    private String susAddr = null;
    private String susBkey = null;
    private String susAsked = "";
    private final Runnable susTimeout = new Runnable() {
        @Override
        public void run() {
            answerSus('H');
        }
    };

    private void showSus(String addr, String bkey) {
        if (askKey != null) {
            askTimeout.run(); // bekleyen teslim sorusu varsayılanla kapanır
        }
        susAddr = addr;
        susBkey = bkey;
        showCard("Doğrulanmış konumda sorun mu var?",
                "Evet: başka yolla açarım, teslim ettiğin yer yeni konum olur · Hayır: sadece başka yolla aç",
                new Object[][]{
                        {"Evet, sorunlu", Integer.valueOf(0xFFC62828), Character.valueOf('E')},
                        {"Hayır", Integer.valueOf(0xFF455A64), Character.valueOf('H')}},
                3);
    }

    private void answerSus(char ans) {
        hideAsk();
        String a = susAddr;
        String b = susBkey;
        susAddr = null;
        susBkey = null;
        if (a == null) {
            return;
        }
        susAsked = a;
        if (ans == 'E' && b != null) {
            getSharedPreferences("nav", MODE_PRIVATE).edit()
                    .putLong("sus_" + b, System.currentTimeMillis()).apply();
            toast("Sorunlu işaretlendi. Teslim edince bulunduğun yer kaydedilecek.");
            goNavi(false); // doğrulanmış konum artık sonda: ilk sıradaki diğer yol açılır
            return;
        }
        goNavi(true);
    }

    /** Soru kartı: başlık, açıklama ve yan yana düğmeler ({yazı, renk, cevap}). */
    private void showCard(String title, String info, Object[][] btns, final int stage) {
        hideAsk();
        try {
            if (wm == null) {
                wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            }
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(16), dp(14), dp(16), dp(14));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xF2202124);
            bg.setCornerRadius(dp(18));
            bg.setStroke(dp(2), 0xFFFFC400);
            box.setBackground(bg);
            box.setElevation(dp(8));

            TextView t = new TextView(this);
            t.setText(title);
            t.setTextColor(Color.WHITE);
            t.setTextSize(18);
            t.setGravity(Gravity.CENTER);
            box.addView(t);

            TextView s = new TextView(this);
            s.setText(info);
            s.setTextColor(0xFFCFCFCF);
            s.setTextSize(12);
            s.setGravity(Gravity.CENTER);
            s.setPadding(0, dp(4), 0, dp(10));
            box.addView(s);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (Object[] b : btns) {
                row.addView(askBtn((String) b[0], ((Integer) b[1]).intValue(),
                        ((Character) b[2]).charValue(), stage), askBtnLp());
            }
            box.addView(row);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.CENTER;
            lp.horizontalMargin = 0.04f;
            wm.addView(box, lp);
            askView = box;
            handler.removeCallbacks(askTimeout);
            handler.postDelayed(stage == 3 ? susTimeout : askTimeout, stage == 3 ? 20000L : 60000L);
        } catch (Exception e) {
            askView = null;
            if (stage == 3) {
                answerSus('H');
            } else if (stage == 2) {
                answerPlace('M');
            } else {
                answerAsk('Y', true);
            }
        }
    }

    private void showAsk(String bkey, android.location.Location l, String info, boolean first) {
        if (askKey != null) {
            // Önceki soru cevapsız kaldıysa (art arda teslim) varsayılanla kapat
            askTimeout.run();
        }
        askKey = bkey;
        askLoc = l;
        askFirst = first;
        askStage = 1;
        askMap = null;
        showCard(first ? "Şu an binanın önünde misin?" : "Konum doğru muydu?",
                info + (first
                        ? "\nEvet: doğrula · Yakın: kaydet, ortalama alınır · Hayır: kaydetme"
                        : "\nEvet: doğrula ve kilitle · Yakın: ortalamaya devam · Hayır: buradaki konumu kaydet"),
                new Object[][]{
                        {"Evet", Integer.valueOf(0xFF2E7D32), Character.valueOf('E')},
                        {"Yakın", Integer.valueOf(0xFFF9A825), Character.valueOf('Y')},
                        {"Hayır", Integer.valueOf(0xFFC62828), Character.valueOf('H')}},
                1);
    }

    private LinearLayout.LayoutParams askBtnLp() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, dp(52), 1f);
        p.setMargins(dp(4), 0, dp(4), 0);
        return p;
    }

    private Button askBtn(String text, int color, final char ans, final int stage) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(Color.WHITE);
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(14));
        b.setBackground(g);
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (stage == 3) {
                    answerSus(ans);
                } else if (stage == 2) {
                    answerPlace(ans);
                } else {
                    answerAsk(ans, false);
                }
            }
        });
        return b;
    }

    private void hideAsk() {
        handler.removeCallbacks(askTimeout);
        handler.removeCallbacks(susTimeout);
        if (askView != null) {
            try {
                wm.removeView(askView);
            } catch (Exception e) {
                // zaten kalkmış
            }
            askView = null;
        }
    }

    private void clearAsk() {
        hideAsk();
        askKey = null;
        askLoc = null;
        askFirst = false;
        askStage = 0;
        askMap = null;
    }

    /**
     * Haritadaki nokta: bu bina için son 3 saatte Navi'nin koordinatla açtığı yer;
     * yoksa doğrulanmış ya da kayıtlı konum. Hiçbiri yoksa (Navi yazıyla aramışsa) null.
     */
    private double[] mapPoint(String bkey) {
        try {
            String v = getSharedPreferences("nav", MODE_PRIVATE).getString("nv_" + bkey, null);
            if (v != null) {
                org.json.JSONObject o = new org.json.JSONObject(v);
                if (System.currentTimeMillis() - o.getLong("t") < 3 * 3600 * 1000L) {
                    return new double[]{o.getDouble("la"), o.getDouble("lo")};
                }
            }
        } catch (Exception e) {
            // aşağıdakilere bak
        }
        double[] ver = loadVerified(bkey);
        if (ver != null) {
            return ver;
        }
        double[] kc = loadCoord(bkey);
        return kc == null ? null : new double[]{kc[0], kc[1]};
    }

    /** E: doğrula (önce harita mı bulunduğun yer mi sorulur), Y: ortalamaya ekle, H: eski noktaları sil / ilk teslimatta kaydetme. */
    private void answerAsk(char ans, boolean auto) {
        String bkey = askKey;
        android.location.Location l = askLoc;
        boolean first = askFirst;
        if (bkey == null || l == null) {
            clearAsk();
            return;
        }
        if (ans == 'E' && !auto) {
            double[] map = mapPoint(bkey);
            double[] here = new double[]{l.getLatitude(), l.getLongitude()};
            if (map == null) {
                // Navi yazıyla aradıysa haritadaki noktayı bilmiyoruz: bulunduğun yer doğrulanır
                askStage = 2;
                answerPlace('B');
                return;
            }
            double d = NavHelper.dist(map, here);
            if (d < 15.0) {
                // İkisi zaten aynı yer: sormaya gerek yok
                askStage = 2;
                askMap = map;
                answerPlace('B');
                return;
            }
            askStage = 2;
            askMap = map;
            showCard("Hangisi doğru?",
                    "Haritadaki nokta ile bulunduğun yer arası " + Math.round(d) + " m (GPS doğruluğu "
                            + Math.round(l.getAccuracy()) + " m).\nHarita: Navi'nin götürdüğü nokta · Bulunduğum yer: şu anki konumun",
                    new Object[][]{
                            {"Harita", Integer.valueOf(0xFF1565C0), Character.valueOf('M')},
                            {"Bulunduğum yer", Integer.valueOf(0xFF2E7D32), Character.valueOf('B')}},
                    2);
            return;
        }
        clearAsk();
        SharedPreferences np = getSharedPreferences("nav", MODE_PRIVATE);
        try {
            if (ans == 'H') {
                if (first) {
                    dbg("Konum kaydedilmedi (binanın önünde değildin).", true);
                    return;
                }
                org.json.JSONObject o = pointJson(l.getLatitude(), l.getLongitude(), l.getAccuracy());
                JSONArray fresh = new JSONArray();
                fresh.put(o);
                np.edit().putString("loc_" + bkey, fresh.toString())
                        .remove("ver_" + bkey).remove("pend_" + bkey).remove("sus_" + bkey).apply();
                dbg("Eski konum silindi, buradaki konum kaydedildi (doğruluk "
                        + Math.round(l.getAccuracy()) + " m).", true);
                return;
            }
            // Y (ya da cevapsız kalan soru)
            boolean wasVer = np.contains("ver_" + bkey);
            if (wasVer && auto) {
                dbg("Cevap verilmedi, doğrulanmış konum korundu.", false);
                return;
            }
            if (wasVer) {
                // Doğrulanmış konum "yakın" denirse kilit açılır, ortalamaya geri dönülür
                np.edit().remove("ver_" + bkey).remove("sus_" + bkey).apply();
            }
            if (saveLocation(bkey, l)) {
                dbg((auto ? "Cevap verilmedi, " : "")
                        + "konum ortalamaya eklendi (doğruluk " + Math.round(l.getAccuracy()) + " m).", !auto);
            } else {
                dbg("Konum kaydı yazılamadı.", true);
            }
        } catch (Exception e) {
            dbg("Konum kaydı yazılamadı.", true);
        }
    }

    /** İkinci soru: M = haritadaki nokta doğrulanır, B = bulunduğun yer doğrulanır. */
    private void answerPlace(char ans) {
        String bkey = askKey;
        android.location.Location l = askLoc;
        double[] map = askMap;
        clearAsk();
        if (bkey == null || l == null) {
            return;
        }
        double[] p;
        String what;
        if (ans == 'M' && map != null) {
            p = map;
            what = "haritadaki nokta";
        } else {
            p = new double[]{l.getLatitude(), l.getLongitude()};
            what = "bulunduğun yer";
        }
        try {
            // Kayıtlı noktalar da doğrulanan yerle başlar: ileride "Yakın" denirse ortalama buradan devam eder
            saveVerified(bkey, p, ans == 'M' && map != null ? 0f : l.getAccuracy());
            dbg("Konum doğrulandı ✓ (" + what + "). Navi'ye Git artık buraya gider.", true);
        } catch (Exception e) {
            dbg("Konum kaydı yazılamadı.", true);
        }
    }

    private org.json.JSONObject pointJson(double la, double lo, float ac) throws org.json.JSONException {
        org.json.JSONObject o = new org.json.JSONObject();
        o.put("la", la);
        o.put("lo", lo);
        o.put("ac", (double) ac);
        o.put("t", System.currentTimeMillis());
        return o;
    }

    /** Doğrulanmış konum {lat, lon}; yoksa null. */
    private double[] loadVerified(String bkey) {
        try {
            String v = getSharedPreferences("nav", MODE_PRIVATE).getString("ver_" + bkey, null);
            if (v == null) {
                return null;
            }
            org.json.JSONObject o = new org.json.JSONObject(v);
            return new double[]{o.getDouble("la"), o.getDouble("lo")};
        } catch (Exception e) {
            return null;
        }
    }

    // --- Doğrulanmış konuma gidilirken ekranda büyük, silik bir tik ---
    private void showTick() {
        try {
            if (wm == null) {
                wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            }
            final TextView tv = new TextView(this);
            tv.setText("✓");
            tv.setTextSize(220);
            tv.setTextColor(0xFF2E7D32);
            tv.setGravity(Gravity.CENTER);
            tv.setAlpha(0.45f);
            // Tam ekran değil, sadece tik boyutunda (tam ekran kaplama güvenlik taramasında şüpheli görünür)
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.CENTER;
            wm.addView(tv, lp);
            tv.animate().alpha(0f).setStartDelay(1600).setDuration(900).withEndAction(new Runnable() {
                @Override
                public void run() {
                    try {
                        wm.removeView(tv);
                    } catch (Exception e) {
                        // zaten kalkmış
                    }
                }
            }).start();
        } catch (Exception e) {
            // gösterilemediyse önemli değil
        }
    }

    private interface LocCb {
        void got(android.location.Location l);
    }

    /** Son 90 saniyede alınmış, yeterince doğru bir konum varsa onu; yoksa yeni konum ister. */
    private void grabLocation(final LocCb cb) {
        final android.location.LocationManager lm =
                (android.location.LocationManager) getSystemService(LOCATION_SERVICE);
        if (lm == null) {
            cb.got(null);
            return;
        }
        android.location.Location best = null;
        try {
            for (String pv : lm.getProviders(true)) {
                android.location.Location l = null;
                try {
                    l = lm.getLastKnownLocation(pv);
                } catch (SecurityException se) {
                    l = null;
                }
                if (l == null) {
                    continue;
                }
                long ageMs = (android.os.SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos()) / 1000000L;
                if (ageMs > 90000L || l.getAccuracy() > 60f) {
                    continue;
                }
                if (best == null || l.getAccuracy() < best.getAccuracy()) {
                    best = l;
                }
            }
        } catch (Exception e) {
            best = null;
        }
        if (best != null) {
            cb.got(best);
            return;
        }
        String pv = lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)
                ? android.location.LocationManager.GPS_PROVIDER
                : android.location.LocationManager.NETWORK_PROVIDER;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                lm.getCurrentLocation(pv, null, new java.util.concurrent.Executor() {
                    @Override
                    public void execute(Runnable r) {
                        handler.post(r);
                    }
                }, new java.util.function.Consumer<android.location.Location>() {
                    @Override
                    public void accept(android.location.Location l) {
                        cb.got(l);
                    }
                });
            } else {
                lm.requestSingleUpdate(pv, new android.location.LocationListener() {
                    @Override
                    public void onLocationChanged(android.location.Location l) {
                        cb.got(l);
                    }

                    @Override
                    public void onStatusChanged(String provider, int status, android.os.Bundle extras) {
                    }

                    @Override
                    public void onProviderEnabled(String provider) {
                    }

                    @Override
                    public void onProviderDisabled(String provider) {
                    }
                }, Looper.getMainLooper());
            }
        } catch (Exception e) {
            cb.got(null);
        }
    }

    /** Binanın kayıtlı noktalarına ekler (en fazla 5). */
    private boolean saveLocation(String bkey, android.location.Location l) {
        try {
            SharedPreferences np = getSharedPreferences("nav", MODE_PRIVATE);
            JSONArray arr = new JSONArray(np.getString("loc_" + bkey, "[]"));
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("la", l.getLatitude());
            o.put("lo", l.getLongitude());
            o.put("ac", (double) l.getAccuracy());
            o.put("t", System.currentTimeMillis());
            // Aykırı nokta koruması: binanın en az 2 kaydı varsa ve yeni nokta 150 m'den uzaksa hemen kabul etme;
            // ikinci bir teslimat da aynı yeri (100 m içinde) gösterirse bina gerçekten oradadır, kayıtlar yenilenir.
            if (arr.length() >= 2) {
                ArrayList<double[]> old = new ArrayList<double[]>();
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject p0 = arr.getJSONObject(i);
                    old.add(new double[]{p0.getDouble("la"), p0.getDouble("lo")});
                }
                double[] now = new double[]{l.getLatitude(), l.getLongitude()};
                if (NavHelper.dist(NavHelper.medoid(old), now) > 150.0) {
                    String pk = "pend_" + bkey;
                    org.json.JSONObject pend = null;
                    try {
                        pend = new org.json.JSONObject(np.getString(pk, "null"));
                    } catch (Exception e) {
                        pend = null;
                    }
                    if (pend != null && NavHelper.dist(new double[]{pend.getDouble("la"), pend.getDouble("lo")}, now) <= 100.0) {
                        JSONArray fresh = new JSONArray();
                        fresh.put(pend);
                        fresh.put(o);
                        np.edit().putString("loc_" + bkey, fresh.toString()).remove(pk).apply();
                    } else {
                        np.edit().putString(pk, o.toString()).apply();
                    }
                    return true;
                }
                np.edit().remove("pend_" + bkey).apply();
            }
            arr.put(o);
            if (arr.length() > 5) {
                JSONArray cut = new JSONArray();
                for (int i = arr.length() - 5; i < arr.length(); i++) {
                    cut.put(arr.get(i));
                }
                arr = cut;
            }
            np.edit().putString("loc_" + bkey, arr.toString()).apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // --- Bina/site adı modu: "Saltanatlı Sitesi", "Dilber Apt." gibi adlar teslim edilen binalarla eşleştirilir ---

    /** Teslim edilen adresteki bina adını bu binaya bağlar (aynı ad birden fazla binada olabilir, en fazla 8). */
    private void indexName(String addr, String bkey) {
        String[] nm = NavHelper.buildingName(addr);
        if (nm == null || bkey == null || bkey.length() == 0) {
            return;
        }
        try {
            SharedPreferences np = getSharedPreferences("nav", MODE_PRIVATE);
            SharedPreferences.Editor ed = np.edit();
            for (int i = 1; i < nm.length; i++) {
                JSONArray arr = new JSONArray(np.getString("bn_" + nm[i], "[]"));
                boolean has = false;
                for (int j = 0; j < arr.length(); j++) {
                    if (bkey.equals(arr.getString(j))) {
                        has = true;
                    }
                }
                if (has) {
                    continue;
                }
                arr.put(bkey);
                if (arr.length() > 8) {
                    JSONArray cut = new JSONArray();
                    for (int j = arr.length() - 8; j < arr.length(); j++) {
                        cut.put(arr.get(j));
                    }
                    arr = cut;
                }
                ed.putString("bn_" + nm[i], arr.toString());
            }
            ed.apply();
        } catch (Exception e) {
            // önemli değil
        }
    }

    /**
     * Adresteki bina adı daha önce teslim edilen bir binaya aitse oranın konumu:
     * {lat, lon, bina sayısı}; ad bilinmiyorsa ya da aynı ad birbirinden uzak yerlerdeyse (belirsiz) null.
     */
    private double[] nameCoord(String[] nm) {
        if (nm == null) {
            return null;
        }
        try {
            SharedPreferences np = getSharedPreferences("nav", MODE_PRIVATE);
            for (int i = 1; i < nm.length; i++) {
                JSONArray arr = new JSONArray(np.getString("bn_" + nm[i], "[]"));
                ArrayList<double[]> pts = new ArrayList<double[]>();
                for (int j = 0; j < arr.length(); j++) {
                    double[] c = naviCoord(arr.getString(j));
                    if (c != null) {
                        pts.add(new double[]{c[0], c[1]});
                    }
                }
                if (pts.isEmpty()) {
                    continue;
                }
                double[] m = NavHelper.medoid(pts);
                for (double[] p : pts) {
                    if (NavHelper.dist(m, p) > 250.0) {
                        return null; // aynı ad farklı yerlerde (ör. birden fazla TOKİ): ada güvenme
                    }
                }
                return new double[]{m[0], m[1], pts.size()};
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    /** Navi'nin koordinatla götürdüğü noktayı bina için hatırlar (teslimde "Harita" seçeneği için); yazıyla aramada siler. */
    private void rememberMapPoint(String bkey, char kind, double[] kc, double[] nc, double[] gc) {
        if (bkey == null || bkey.length() == 0) {
            return;
        }
        double[] p = kind == 'K' ? kc : kind == 'N' ? nc : kind == 'G' ? gc : null;
        SharedPreferences.Editor ed = getSharedPreferences("nav", MODE_PRIVATE).edit();
        if (p == null) {
            ed.remove("nv_" + bkey).apply();
            return;
        }
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("la", p[0]);
            o.put("lo", p[1]);
            o.put("t", System.currentTimeMillis());
            ed.putString("nv_" + bkey, o.toString()).apply();
        } catch (Exception e) {
            // önemli değil
        }
    }

    /** Navi için bina konumu: {lat, lon, nokta sayısı, doğrulandı(1/0)}; doğrulanmış konum öncelikli. */
    private double[] naviCoord(String bkey) {
        double[] v = loadVerified(bkey);
        if (v != null) {
            return new double[]{v[0], v[1], 0, 1};
        }
        double[] kc = loadCoord(bkey);
        return kc == null ? null : new double[]{kc[0], kc[1], kc[2], 0};
    }

    /** Binanın kayıtlı noktalarının ortası: {lat, lon, nokta sayısı}; yoksa null. */
    private double[] loadCoord(String bkey) {
        try {
            JSONArray arr = new JSONArray(getSharedPreferences("nav", MODE_PRIVATE)
                    .getString("loc_" + bkey, "[]"));
            ArrayList<double[]> pts = new ArrayList<double[]>();
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.getJSONObject(i);
                pts.add(new double[]{o.getDouble("la"), o.getDouble("lo")});
            }
            double[] m = NavHelper.medoid(pts);
            return m == null ? null : new double[]{m[0], m[1], pts.size()};
        } catch (Exception e) {
            return null;
        }
    }

    private void showNav() {
        if (navBtn != null) {
            return;
        }
        try {
            if (wm == null) {
                wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            }
            navBtn = new Button(this);
            navBtn.setText("Navi'ye Git ➤");
            navBtn.setAllCaps(false);
            navBtn.setTextSize(15);
            navBtn.setTextColor(0xFF1B1B1B);
            navBtn.setPadding(dp(18), dp(8), dp(18), dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFFFFC400);
            bg.setCornerRadius(dp(26));
            bg.setStroke(dp(2), 0xFF1B1B1B);
            navBtn.setBackground(bg);
            navBtn.setElevation(dp(6));
            navBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    goNavi(false);
                }
            });
            navBtn.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    goNavi(true);
                    return true;
                }
            });
            navLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT);
            navLp.gravity = Gravity.BOTTOM | Gravity.END;
            navLp.x = dp(12);
            navLp.y = dp(175);
            wm.addView(navBtn, navLp);
        } catch (Exception e) {
            navBtn = null;
        }
    }

    private void hideNav() {
        if (navBtn != null) {
            try {
                wm.removeView(navBtn);
            } catch (Exception e) {
                // zaten kalkmış
            }
            navBtn = null;
        }
    }

    // --- Navi'ye Git: hangi yolun işe yaradığını hatırlar, zor adresleri biriktirir ---
    private String lastOpenAddr = "";
    private long lastOpenAt = 0L;
    private String navAddr = "";
    private int navStart = 0;
    private int navLong = 0;
    private String pendKey = null;
    private char pendKind = 'A';
    private final Runnable navCommit = new Runnable() {
        @Override
        public void run() {
            commitLearn();
        }
    };

    /** Son açılan yol 2 dakika içinde tekrar denenmediyse "işe yaradı" sayılır ve bu sokak için hatırlanır. */
    private void commitLearn() {
        handler.removeCallbacks(navCommit);
        // Kayıtlı konum (K) ve veritabanı (G) kendi başına güvenilir: sokak için "öğrenilen yol" olarak yazılmaz
        if (pendKey != null && pendKey.length() > 0 && pendKind != 'K' && pendKind != 'G' && pendKind != 'N') {
            getSharedPreferences("nav", MODE_PRIVATE).edit()
                    .putString("k_" + pendKey, String.valueOf(pendKind)).apply();
        }
        pendKey = null;
    }

    private void logHard(String addr, NavHelper.Query q, int idx) {
        try {
            SharedPreferences np = getSharedPreferences("nav", MODE_PRIVATE);
            JSONArray all = new JSONArray(np.getString("log", "[]"));
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("t", System.currentTimeMillis());
            o.put("adres", addr);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < q.texts.size(); i++) {
                sb.append(q.kinds.get(i)).append(": ").append(q.texts.get(i)).append("\n");
            }
            o.put("yollar", sb.toString().trim());
            o.put("denenen", String.valueOf(q.kinds.get(idx)));
            all.put(o);
            if (all.length() > 60) {
                JSONArray cut = new JSONArray();
                for (int i = all.length() - 60; i < all.length(); i++) {
                    cut.put(all.get(i));
                }
                all = cut;
            }
            np.edit().putString("log", all.toString()).apply();
        } catch (Exception e) {
            // kaydedilemediyse önemli değil
        }
    }

    /**
     * Kısa basış: bu sokakta daha önce işe yarayan yol (yoksa A: sokak+no).
     * Uzun basış: her seferinde sıradaki başka yol (B mahalleli, C müşterinin tarifi ...).
     */
    private void goNavi(boolean longPress) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        String addr = root == null ? null : readAddress(root);
        NavHelper.Query q = NavHelper.parse(addr);
        if (q == null || q.texts.isEmpty()) {
            toast("Adres okunamadı.");
            return;
        }
        final double[] kc = q.bkey.length() > 0 ? naviCoord(q.bkey) : null;
        // Yerel adres veritabanı (OpenStreetMap): sadece güvenli ve tek yerde toplanan eşleşme ilk yol olur
        AddrMatch.Result gr = null;
        try {
            gr = AddrDb.find(getApplicationContext(), q);
        } catch (Exception e) {
            gr = null;
        }
        final double[] gc = gr != null && gr.auto ? new double[]{gr.lat, gr.lon} : null;
        if (gc != null) {
            q.texts.add(0, "Adres veritabanı: " + gr.desc);
            q.kinds.add(0, Character.valueOf('G'));
        }
        // Bina adı modu: bu binanın kendi kaydı yoksa adresteki site/apartman adına bakılır.
        // Karşılaştırma koordinatla yapılır, numarayla değil: eski-yeni numara farkı (720 / 13022) tek başına sayılmaz.
        double[] ncTmp = null;
        String[] nm = NavHelper.buildingName(addr);
        if (kc == null) {
            ncTmp = nameCoord(nm);
        }
        final double[] nc = ncTmp;
        if (nc != null) {
            boolean agree = gc != null && NavHelper.dist(gc, new double[]{nc[0], nc[1]}) <= 300.0;
            String lbl = "Bina adı: " + nm[0] + " (teslimattan bilinen)";
            if (agree || gc == null) {
                // Veritabanı yoksa ya da ikisi aynı yeri gösteriyorsa ad öncelikli değil ama ilk sıralarda
                int at = agree ? 1 : 0;
                q.texts.add(at, lbl);
                q.kinds.add(at, Character.valueOf('N'));
            } else {
                // Veritabanının bulduğu yer bina adının yerinden çok uzak: bariz yanlış, ad baz alınır
                q.texts.add(0, lbl);
                q.kinds.add(0, Character.valueOf('N'));
            }
        }
        boolean sus = kc != null && kc[3] > 0
                && getSharedPreferences("nav", MODE_PRIVATE).contains("sus_" + q.bkey);
        if (kc != null && !sus) {
            q.texts.add(0, kc[3] > 0 ? "Doğrulanmış konum ✓" : "Kayıtlı konum (" + (int) kc[2] + " teslimat)");
            q.kinds.add(0, Character.valueOf('K'));
        } else if (sus) {
            // Sorunlu işaretli doğrulanmış konum en sona: önce diğer yollar denenir
            q.texts.add("Doğrulanmış konum (sorunlu işaretli)");
            q.kinds.add(Character.valueOf('K'));
        }
        if (longPress && kc != null && kc[3] > 0 && !sus && !addr.equals(susAsked) && q.texts.size() > 1) {
            showSus(addr, q.bkey);
            return;
        }
        int n = q.texts.size();
        if (!addr.equals(navAddr)) {
            if (pendKey != null) {
                commitLearn();
            }
            navAddr = addr;
            navLong = 0;
            navStart = 0;
            String lk = kc != null || gc != null || nc != null ? "" : getSharedPreferences("nav", MODE_PRIVATE).getString("k_" + q.key, "");
            if (lk.length() == 1) {
                int ix = q.kinds.indexOf(Character.valueOf(lk.charAt(0)));
                if (ix >= 0) {
                    navStart = ix;
                }
            }
        }
        int idx = navStart;
        if (longPress) {
            if (n < 2) {
                toast("Başka yol yok, aynı adres açılıyor.");
            } else {
                navLong++;
                int k = (navLong - 1) % (n - 1);
                idx = k >= navStart ? k + 1 : k;
            }
        } else {
            navLong = 0;
        }
        String text = q.texts.get(idx);
        // Aynı adreste 3 dakika içinde tekrar basılıyorsa Navi önceki konumda takılmış olabilir: baştan aç
        long nowMs = System.currentTimeMillis();
        boolean fresh = addr.equals(lastOpenAddr) && nowMs - lastOpenAt < 180000L;
        lastOpenAddr = addr;
        lastOpenAt = nowMs;
        boolean opened;
        if (q.kinds.get(idx).charValue() == 'K' && kc != null) {
            opened = NavHelper.openCoord(getApplicationContext(), kc[0], kc[1], fresh);
            if (opened && kc[3] > 0 && !sus) {
                showTick();
            }
        } else if (q.kinds.get(idx).charValue() == 'N' && nc != null) {
            opened = NavHelper.openCoord(getApplicationContext(), nc[0], nc[1], fresh);
        } else if (q.kinds.get(idx).charValue() == 'G' && gc != null) {
            opened = NavHelper.openCoord(getApplicationContext(), gc[0], gc[1], fresh);
        } else {
            opened = NavHelper.open(getApplicationContext(), text, fresh);
        }
        if (!opened) {
            toast("Yandex Navi açılamadı.");
            return;
        }
        rememberMapPoint(q.bkey, q.kinds.get(idx).charValue(), kc, nc, gc);
        pendKey = q.key;
        pendKind = q.kinds.get(idx).charValue();
        handler.removeCallbacks(navCommit);
        handler.postDelayed(navCommit, 120000L);
        if (idx != navStart || longPress) {
            logHard(addr, q, idx);
        }
        toast((idx + 1) + "/" + n + ": " + text);
    }
}
