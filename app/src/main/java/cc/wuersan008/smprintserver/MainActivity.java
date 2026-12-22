package cc.wuersan008.smprintserver;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.bluetooth.BluetoothAdapter;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Matrix;
import android.os.Bundle;
import android.os.Handler;
import android.support.design.widget.AppBarLayout;
import android.support.design.widget.CollapsingToolbarLayout;
import android.support.design.widget.FloatingActionButton;
import android.support.design.widget.Snackbar;
import android.support.v4.view.animation.FastOutSlowInInterpolator;
import android.support.v7.app.AppCompatActivity;
import android.support.v7.widget.SwitchCompat;
import android.view.View;
import android.view.ViewAnimationUtils;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

public class MainActivity extends AppCompatActivity implements ServerEngine.Listener {

    private ServerEngine engine;
    private Prefs prefs;

    private AppBarLayout appBar;
    private CollapsingToolbarLayout collapsing;
    private View headerBg;
    private View headerReveal;
    private View toolbarBg;
    private View toolbarReveal;
    private FloatingActionButton fabPower;

    private SwitchCompat swBoot;
    private SwitchCompat swSumup;
    private SwitchCompat swRoot;
    private RadioGroup rgLanguage;
    private TextView tvServerState;
    private TextView tvBtInfo;
    private TextView tvDiscoverable;
    private TextView tvListening;
    private TextView tvClient;
    private TextView tvCounters;
    private TextView tvPrinterState;
    private TextView tvPrinterInfo;
    private TextView tvRootStatus;
    private TextView tvLog;
    private ScrollView logScroll;
    private View coordinator;

    private boolean updatingUi = false;
    private String lastLog = "";
    private Boolean lastFabRunning = null;
    private Boolean lastHeaderEnabled = null;

    private boolean headerInitialized = false;
    private boolean headerAnimRunning = false;
    private int appliedHeaderColor = 0;
    private int targetHeaderColor = 0;
    private int targetHeaderDark = 0;
    private int appBarOffset = 0;
    private Animator headerAnim1;
    private Animator headerAnim2;

    private final Handler uiHandler = new Handler();
    private final Runnable periodicRefresh = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            uiHandler.postDelayed(this, 1000);
        }
    };

    private final Runnable logNotifier = new Runnable() {
        @Override
        public void run() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    refreshLog();
                }
            });
        }
    };

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(AppLocale.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        engine = ServerEngine.get(this);
        prefs = engine.getPrefs();

        coordinator = findViewById(R.id.coordinator);
        appBar = (AppBarLayout) findViewById(R.id.appbar);
        collapsing = (CollapsingToolbarLayout) findViewById(R.id.collapsing);
        headerBg = findViewById(R.id.header_bg);
        headerReveal = findViewById(R.id.header_reveal);
        toolbarBg = findViewById(R.id.toolbar_bg);
        toolbarReveal = findViewById(R.id.toolbar_reveal);
        fabPower = (FloatingActionButton) findViewById(R.id.fab_power);

        swBoot = (SwitchCompat) findViewById(R.id.sw_boot);
        swSumup = (SwitchCompat) findViewById(R.id.sw_sumup);
        swRoot = (SwitchCompat) findViewById(R.id.sw_root);
        rgLanguage = (RadioGroup) findViewById(R.id.rg_language);
        tvServerState = (TextView) findViewById(R.id.tv_server_state);
        tvBtInfo = (TextView) findViewById(R.id.tv_bt_info);
        tvDiscoverable = (TextView) findViewById(R.id.tv_discoverable);
        tvListening = (TextView) findViewById(R.id.tv_listening);
        tvClient = (TextView) findViewById(R.id.tv_client);
        tvCounters = (TextView) findViewById(R.id.tv_counters);
        tvPrinterState = (TextView) findViewById(R.id.tv_printer_state);
        tvPrinterInfo = (TextView) findViewById(R.id.tv_printer_info);
        tvRootStatus = (TextView) findViewById(R.id.tv_root_status);
        tvLog = (TextView) findViewById(R.id.tv_log);
        logScroll = (ScrollView) findViewById(R.id.log_scroll);

        collapsing.setTitle(getString(R.string.app_name));
        collapsing.setExpandedTitleColor(Color.WHITE);
        collapsing.setCollapsedTitleTextColor(Color.WHITE);

        appBar.addOnOffsetChangedListener(new AppBarLayout.OnOffsetChangedListener() {
            @Override
            public void onOffsetChanged(AppBarLayout appBarLayout, int verticalOffset) {
                onAppBarOffsetChanged(appBarLayout, verticalOffset);
            }
        });

        updatingUi = true;
        swBoot.setChecked(prefs.isAutoStart());
        swSumup.setChecked(prefs.isSumupMode());
        swRoot.setChecked(prefs.isRootFeatures());
        String language = prefs.getLanguage();
        if (Prefs.LANG_ENGLISH.equals(language)) {
            rgLanguage.check(R.id.rb_language_en);
        } else if (Prefs.LANG_CHINESE.equals(language)) {
            rgLanguage.check(R.id.rb_language_zh);
        } else {
            rgLanguage.check(R.id.rb_language_system);
        }
        updatingUi = false;

        fabPower.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (engine.isServerStarted()) {
                    PrintServerService.stop(MainActivity.this);
                    snackbar(getString(R.string.snack_stopping_server));
                } else {
                    PrintServerService.start(MainActivity.this);
                    snackbar(getString(R.string.snack_starting_server));
                }
                uiHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refreshUi();
                    }
                }, 250);
            }
        });

        swBoot.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (updatingUi) return;
                prefs.setAutoStart(isChecked);
            }
        });

        swSumup.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (updatingUi) return;
                engine.setSumupModeEnabled(isChecked);
                refreshUi();
                snackbar(getString(isChecked
                        ? R.string.snack_sumup_on
                        : R.string.snack_sumup_off));
            }
        });

        swRoot.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (updatingUi) return;
                engine.setRootFeaturesEnabled(isChecked);
                refreshUi();
                snackbar(getString(isChecked
                        ? R.string.snack_root_on
                        : R.string.snack_root_off));
            }
        });

        Button btnDiscoverable = (Button) findViewById(R.id.btn_discoverable);
        btnDiscoverable.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestDiscoverable();
            }
        });

        Button btnTestPrint = (Button) findViewById(R.id.btn_test_print);
        btnTestPrint.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                engine.testPrint();
                snackbar(getString(engine.isPrinterBound()
                        ? R.string.snack_test_sent
                        : R.string.snack_printer_not_ready));
            }
        });

        Button btnCopyLog = (Button) findViewById(R.id.btn_copy_log);
        btnCopyLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyLogToClipboard();
            }
        });

        Button btnClearLog = (Button) findViewById(R.id.btn_clear_log);
        btnClearLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                LogStore.clear();
            }
        });

        rgLanguage.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                if (updatingUi) return;
                String selected;
                if (checkedId == R.id.rb_language_en) {
                    selected = Prefs.LANG_ENGLISH;
                } else if (checkedId == R.id.rb_language_zh) {
                    selected = Prefs.LANG_CHINESE;
                } else {
                    selected = Prefs.LANG_SYSTEM;
                }
                if (selected.equals(prefs.getLanguage())) return;
                prefs.setLanguage(selected);
                if (engine.isServerStarted()) {
                    PrintServerService.refresh(MainActivity.this);
                }
                recreate();
            }
        });
    }

    private void requestDiscoverable() {
        BluetoothAdapter adapter = engine.getAdapter();
        if (adapter == null) {
            snackbar(getString(R.string.snack_no_adapter));
            return;
        }
        if (!adapter.isEnabled()) {
            snackbar(getString(R.string.snack_bt_off));
            return;
        }
        if (engine.isRootHelperReady()) {
            engine.requestDiscoverable();
            snackbar(getString(R.string.snack_discoverable_root));
            return;
        }
        if (engine.tryKeepDiscoverable() || engine.isDiscoverable()) {
            snackbar(getString(R.string.snack_discoverable_kept));
            return;
        }
        try {
            Intent intent = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
            intent.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300);
            startActivity(intent);
        } catch (Throwable t) {
            snackbar(getString(R.string.snack_discoverable_error, String.valueOf(t.getMessage())));
        }
    }

    private void snackbar(String text) {
        try {
            Snackbar.make(coordinator, text, Snackbar.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private void copyLogToClipboard() {
        String text = LogStore.getText();
        if (text.length() == 0) {
            snackbar(getString(R.string.snack_log_empty));
            return;
        }
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                snackbar(getString(R.string.snack_log_copy_error,
                        getString(R.string.clipboard_unavailable)));
                return;
            }
            cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.clip_log_label), text));
            snackbar(getString(R.string.snack_log_copied));
        } catch (Throwable t) {
            snackbar(getString(R.string.snack_log_copy_error, String.valueOf(t.getMessage())));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        engine.addListener(this);
        LogStore.addListener(logNotifier);
        uiHandler.removeCallbacks(periodicRefresh);
        uiHandler.post(periodicRefresh);
        refreshUi();
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(periodicRefresh);
        engine.removeListener(this);
        LogStore.removeListener(logNotifier);
        super.onPause();
    }

    @Override
    public void onServerStateChanged() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                refreshUi();
            }
        });
    }

    private void onAppBarOffsetChanged(AppBarLayout layout, int verticalOffset) {
        appBarOffset = verticalOffset;
        if (toolbarBg != null) {
            if (headerAnimRunning) {
                toolbarBg.setVisibility(verticalOffset == 0 ? View.INVISIBLE : View.VISIBLE);
                if (verticalOffset == 0) toolbarReveal.setVisibility(View.INVISIBLE);
            } else {
                toolbarBg.setBackgroundColor(appliedHeaderColor);
                toolbarBg.setVisibility(verticalOffset == 0 ? View.INVISIBLE : View.VISIBLE);
                toolbarReveal.setVisibility(View.INVISIBLE);
            }
        }
    }

    private void refreshUi() {
        if (engine == null) return;
        updatingUi = true;
        swBoot.setChecked(prefs.isAutoStart());
        swSumup.setChecked(prefs.isSumupMode());
        swRoot.setChecked(prefs.isRootFeatures());
        updatingUi = false;

        boolean running = engine.isServerStarted();
        updateHeaderState(running);
        updateFab(running);

        // Server state headline
        if (!running) {
            tvServerState.setText(R.string.state_stopped);
            tvServerState.setTextColor(getResources().getColor(R.color.text_secondary));
        } else if (!engine.isBluetoothOn()) {
            tvServerState.setText(R.string.state_waiting_bt);
            tvServerState.setTextColor(getResources().getColor(R.color.state_warn));
        } else if (engine.isClientConnected()) {
            tvServerState.setText(getString(R.string.state_printing_for, engine.getClientDisplay()));
            tvServerState.setTextColor(getResources().getColor(R.color.state_good));
        } else if (engine.isListening()) {
            tvServerState.setText(R.string.state_waiting_client);
            tvServerState.setTextColor(getResources().getColor(R.color.state_good));
        } else if (engine.getListenError() != null && engine.getListenError().length() > 0) {
            tvServerState.setText(getString(R.string.state_bt_error, engine.getListenError()));
            tvServerState.setTextColor(getResources().getColor(R.color.state_bad));
        } else {
            tvServerState.setText(R.string.state_starting);
            tvServerState.setTextColor(getResources().getColor(R.color.state_warn));
        }

        if (engine.getAdapter() == null) {
            tvBtInfo.setText(R.string.bt_unavailable);
        } else {
            StringBuilder bt = new StringBuilder();
            bt.append(getString(engine.isBluetoothOn() ? R.string.bt_on : R.string.bt_off));
            if (engine.getAdapterName().length() > 0) {
                bt.append(" — ").append(engine.getAdapterName());
            }
            if (engine.getAdapterAddress().length() > 0) {
                bt.append(" (").append(engine.getAdapterAddress()).append(")");
            }
            tvBtInfo.setText(getString(R.string.bt_info, bt.toString()));
        }
        tvDiscoverable.setText(engine.isDiscoverable()
                ? R.string.discoverable_yes : R.string.discoverable_no);
        String listenerState = getString(engine.isListening()
                ? R.string.listener_active : R.string.listener_idle);
        if (engine.getListenError().length() > 0 && engine.isServerStarted()) {
            tvListening.setText(getString(R.string.listener_status_error,
                    listenerState, engine.getListenError()));
        } else {
            tvListening.setText(getString(R.string.listener_status, listenerState));
        }
        if (engine.isClientConnected()) {
            if (engine.getClientAddress().length() > 0) {
                tvClient.setText(getString(R.string.client_connected_addr,
                        engine.getClientDisplay(), engine.getClientAddress()));
            } else {
                tvClient.setText(getString(R.string.client_connected, engine.getClientDisplay()));
            }
        } else {
            tvClient.setText(R.string.client_none);
        }
        tvCounters.setText(getString(R.string.counters_format,
                formatBytes(engine.getBytesReceived()),
                formatBytes(engine.getBytesForwarded()),
                engine.getTotalJobs()));

        // Printer state
        if (engine.isPrinterBound()) {
            int st = engine.getPrinterState();
            tvPrinterState.setText(getString(R.string.printer_state_connected,
                    SunmiPrinterClient.stateName(this, st)));
            tvPrinterState.setTextColor(getResources().getColor(
                    st == 1 ? R.color.state_good : (st <= 0 ? R.color.text_secondary : R.color.state_warn)));
        } else {
            tvPrinterState.setText(R.string.printer_not_connected);
            tvPrinterState.setTextColor(getResources().getColor(R.color.state_bad));
        }
        StringBuilder top = new StringBuilder();
        appendPart(top, getString(R.string.printer_model_label), engine.getPrinterModal());
        appendPart(top, getString(R.string.printer_fw_label), engine.getPrinterVersion());
        appendPart(top, getString(R.string.printer_svc_label), engine.getServiceVersion());
        StringBuilder info = new StringBuilder(top);
        if (engine.getPrinterSerial().length() > 0) {
            if (info.length() > 0) info.append('\n');
            info.append(getString(R.string.printer_serial, engine.getPrinterSerial()));
        }
        if (engine.getLastPrinterError().length() > 0) {
            if (info.length() > 0) info.append('\n');
            info.append(getString(R.string.printer_last_error, engine.getLastPrinterError()));
        }
        tvPrinterInfo.setText(info.length() > 0 ? info.toString() : "—");

        // Root status
        boolean rootOn = prefs.isRootFeatures();
        tvRootStatus.setText(engine.getRootStatus());
        tvRootStatus.setTextColor(getResources().getColor(
                rootOn && engine.isRootHelperReady() ? R.color.state_good : R.color.text_secondary));

        refreshLog();
    }

    private void updateFab(boolean running) {
        if (lastFabRunning != null && lastFabRunning == running) return;
        boolean animate = lastFabRunning != null;
        lastFabRunning = running;
        fabPower.setImageResource(running ? R.drawable.ic_stop_24dp : R.drawable.ic_play_arrow_24dp);
        // design 28: after the anchored FAB auto-hides and shows, its internal image-matrix
        // scale can stay at 0, so the next setImageResource would shrink the icon to nothing.
        fabPower.setImageMatrix(new Matrix());
        fabPower.setContentDescription(getString(running ? R.string.fab_stop : R.string.fab_start));
        if (animate) {
            fabPower.animate().cancel();
            fabPower.setScaleX(0.82f);
            fabPower.setScaleY(0.82f);
            fabPower.animate().scaleX(1f).scaleY(1f).setDuration(180).start();
        }
    }

    private void updateHeaderState(boolean enabled) {
        int color = getResources().getColor(enabled ? R.color.header_enabled : R.color.header_disabled);
        int dark = getResources().getColor(enabled ? R.color.header_enabled_dark : R.color.header_disabled_dark);
        if (lastHeaderEnabled == null) {
            lastHeaderEnabled = enabled;
            applyHeaderColorImmediate(color, dark);
        } else if (lastHeaderEnabled != enabled) {
            lastHeaderEnabled = enabled;
            animateHeaderTo(color, dark);
        }
    }

    private void applyHeaderColorImmediate(int color, int dark) {
        cancelHeaderAnimatorsSilently();
        headerInitialized = true;
        appliedHeaderColor = color;
        targetHeaderColor = color;
        targetHeaderDark = dark;
        headerBg.setBackgroundColor(color);
        toolbarBg.setBackgroundColor(color);
        headerReveal.setVisibility(View.INVISIBLE);
        toolbarReveal.setVisibility(View.INVISIBLE);
        toolbarBg.setVisibility(appBarOffset == 0 ? View.INVISIBLE : View.VISIBLE);
        setStatusBarColor(dark);
    }

    private void animateHeaderTo(int color, int dark) {
        if (!headerInitialized || headerBg.getWidth() == 0) {
            applyHeaderColorImmediate(color, dark);
            return;
        }
        if (headerAnimRunning) {
            finishHeaderAnimationImmediate();
        }
        if (color == appliedHeaderColor) {
            targetHeaderColor = color;
            targetHeaderDark = dark;
            setStatusBarColor(dark);
            return;
        }
        targetHeaderColor = color;
        targetHeaderDark = dark;
        headerAnimRunning = true;

        headerReveal.setBackgroundColor(color);
        headerReveal.setVisibility(View.VISIBLE);
        int w = headerReveal.getWidth();
        int h = headerReveal.getHeight();
        // Expand from behind the FAB, which is centered on the header's bottom edge.
        int cx = revealCenterX(w);
        int cy = h;
        float maxR = (float) Math.hypot(Math.max(cx, w - cx), Math.max(cy, h - cy));
        Animator a1 = ViewAnimationUtils.createCircularReveal(headerReveal, cx, cy, 0f, maxR);
        a1.setDuration(450);
        a1.setInterpolator(new FastOutSlowInInterpolator());

        Animator a2 = null;
        if (appBarOffset != 0) {
            toolbarBg.setBackgroundColor(appliedHeaderColor);
            toolbarBg.setVisibility(View.VISIBLE);
            toolbarReveal.setBackgroundColor(color);
            toolbarReveal.setVisibility(View.VISIBLE);
            int tw = toolbarReveal.getWidth();
            int th = toolbarReveal.getHeight();
            int tcx = revealCenterX(tw);
            int tcy = th;
            float tr = (float) Math.hypot(Math.max(tcx, tw - tcx), Math.max(tcy, th - tcy));
            a2 = ViewAnimationUtils.createCircularReveal(toolbarReveal, tcx, tcy, 0f, tr);
            a2.setDuration(450);
            a2.setInterpolator(new FastOutSlowInInterpolator());
        }

        final int animCount = a2 == null ? 1 : 2;
        final int[] remaining = {animCount};
        final Animator fa1 = a1;
        final Animator fa2 = a2;
        AnimatorListenerAdapter listener = new AnimatorListenerAdapter() {
            private boolean cancelled = false;

            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (cancelled) return;
                if (--remaining[0] == 0) {
                    headerAnimRunning = false;
                    headerAnim1 = null;
                    headerAnim2 = null;
                    appliedHeaderColor = targetHeaderColor;
                    headerBg.setBackgroundColor(appliedHeaderColor);
                    toolbarBg.setBackgroundColor(appliedHeaderColor);
                    headerReveal.setVisibility(View.INVISIBLE);
                    toolbarReveal.setVisibility(View.INVISIBLE);
                    toolbarBg.setVisibility(appBarOffset == 0 ? View.INVISIBLE : View.VISIBLE);
                    setStatusBarColor(targetHeaderDark);
                }
            }
        };
        a1.addListener(listener);
        if (a2 != null) a2.addListener(listener);
        headerAnim1 = fa1;
        headerAnim2 = fa2;
        a1.start();
        if (a2 != null) a2.start();
    }

    private void finishHeaderAnimationImmediate() {
        if (!headerAnimRunning) return;
        cancelHeaderAnimatorsSilently();
        headerAnimRunning = false;
        appliedHeaderColor = targetHeaderColor;
        headerBg.setBackgroundColor(appliedHeaderColor);
        toolbarBg.setBackgroundColor(appliedHeaderColor);
        headerReveal.setVisibility(View.INVISIBLE);
        toolbarReveal.setVisibility(View.INVISIBLE);
        toolbarBg.setVisibility(appBarOffset == 0 ? View.INVISIBLE : View.VISIBLE);
        setStatusBarColor(targetHeaderDark);
    }

    private void cancelHeaderAnimatorsSilently() {
        if (headerAnim1 != null) {
            headerAnim1.removeAllListeners();
            headerAnim1.cancel();
            headerAnim1 = null;
        }
        if (headerAnim2 != null) {
            headerAnim2.removeAllListeners();
            headerAnim2.cancel();
            headerAnim2 = null;
        }
        headerAnimRunning = false;
    }

    private void setStatusBarColor(int color) {
        try {
            getWindow().setStatusBarColor(color);
        } catch (Throwable ignored) {
        }
    }

    private int revealCenterX(int width) {
        float x;
        if (fabPower != null && fabPower.getWidth() > 0) {
            x = fabPower.getX() + fabPower.getWidth() / 2f;
        } else {
            // FAB centre = 16dp end margin + 28dp half of the 56dp normal FAB.
            x = width - dp(44f);
        }
        return Math.max(0, Math.min(width, Math.round(x)));
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private void refreshLog() {
        String text = LogStore.getText();
        if (!text.equals(lastLog)) {
            lastLog = text;
            tvLog.setText(text);
            logScroll.post(new Runnable() {
                @Override
                public void run() {
                    logScroll.fullScroll(View.FOCUS_DOWN);
                }
            });
        }
    }

    private static void appendPart(StringBuilder sb, String label, String value) {
        if (value == null || value.length() == 0) return;
        if (sb.length() > 0) sb.append("  •  ");
        sb.append(label).append(' ').append(value);
    }

    private static String formatBytes(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        return String.format(Locale.US, "%.2f MB", n / (1024.0 * 1024.0));
    }
}
