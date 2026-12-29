package com.duan.lynkmanager;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends BaseActivity {

    private static final int BG = 0xFF101418;
    private static final int CARD = 0xFF1B2128;
    private static final int TEXT = 0xFFE8EDF2;
    private static final int MUTED = 0xFF8A97A6;
    private static final int OK = 0xFF4CAF50;
    private static final int WARN = 0xFFE6A23C;
    private static final int LINE = 0xFF2C343E;

    /** 反馈邮箱。 */
    private static final String EMAIL = "hjd2002@yeah.net";
    /** 收款码品牌色，用于标签文字。 */
    private static final int WECHAT = 0xFF07C160;
    private static final int ALIPAY = 0xFF1677FF;

    private final List<AppInfo> all = new ArrayList<>();
    private final List<AppInfo> shown = new ArrayList<>();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private AppListAdapter adapter;
    private EditText search;
    private GridView grid;
    private TextView stats;
    private Button adbBtn;
    /** 首次安装引导条：缺 WRITE_SECURE_SETTINGS 时显示。 */
    private TextView setupBanner;
    /** 根布局，供 onWindowFocusChanged 里做高度校正。 */
    private LinearLayout rootLayout;
    /** 正在读取/刷新应用列表，防止重复点击叠加扫描。 */
    private volatile boolean loading = false;
    /** 上一次 getInstalledPackages 返回的原始包数量。-1 表示还没跑过。 */
    private int lastRawCount = -1;
    /** 实际命中的采集来源，显示在统计栏便于现场判断。 */
    private String sourceTag = "";
    private final Button[] chips = new Button[3];
    private int mode = 0; // 0 全部 / 1 用户 / 2 系统

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 回到 1.0.0 的写法：直接 setContentView(buildUi())。
        // 中间几版套过 FrameLayout 外壳 + root.setLayoutParams(MATCH_PARENT)，
        // 结果 grid 高度被算成 0（数据 126 个全在、列数正确，就是一行都不显示）。
        // 1.0.0 在车机上显示正常，证明这条路是通的，不再加壳。
        setContentView(buildUi());
        loadApps();

        // 双保险：把窗口的初始焦点从搜索框挪走，防止一进应用就弹软键盘。
        // 布局里第一个可获焦控件是搜索框，即使它设了 focusable=false，
        // 某些 ROM（含本车机）仍会把焦点落到第一个 EditText 上。
        // 这里主动给根 View 设 focusableInTouchMode 并请求焦点。
        View content = findViewById(android.R.id.content);
        if (content != null) {
            content.setFocusableInTouchMode(true);
            content.requestFocus();
        }
        getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                        | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN);

        // 诊断入口：am start ... --ez probe true
        // 用无害的 persist.sv.debug.lm_probe 验证「应用身份能否 setprop」，
        // 不碰真正的 adb 开关，测完清空。
        if (getIntent() != null && getIntent().getBooleanExtra("probe", false)) {
            final String r = sh("setprop persist.sv.debug.lm_probe 7");
            final String v = prop("persist.sv.debug.lm_probe");
            android.util.Log.i("LynkMgr", "PROBE setprop rc=" + r + " readback=" + v);
        }
    }

    private final Runnable adbRefreshTask = new Runnable() {
        @Override
        public void run() {
            if (!isFinishing() && !isDestroyed()) {
                updateAdbButton();
            }
        }
    };

    private void scheduleAdbRefresh(long delay1Ms, long delay2Ms) {
        ui.removeCallbacks(adbRefreshTask);
        ui.postDelayed(adbRefreshTask, delay1Ms);
        ui.postDelayed(adbRefreshTask, delay2Ms);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateAdbButton();
        // 刚开机就进软件时，开机广播和厂商 USB 服务可能还没跑完，
        // 首帧读到的可能是中间状态。延迟再刷两次，让指示落到真实状态，
        // 不用退出重进。
        scheduleAdbRefresh(2500, 6000);
        // 每次回到主界面都查一次授权状态：用户可能刚在电脑上跑完 adb 命令，
        // 切回来红条应当自动消失，不用重启应用。
        refreshSetupBanner();
        // 自动重扫应用列表：用户从卸载界面/安装器返回后，
        // 列表必须立刻反映真实状态，不能要求手动点刷新。
        // 用 post 延迟一拍，避开 onResume 期间做重型 IO。
        if (!loading) {
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!isFinishing() && !loading) {
                        loadApps(false);
                    }
                }
            }, 300);
        }
        // 布局把网格挤成 0 高时界面看起来是「空的」，但日志里数据是全的。
        // 这里把关键尺寸打出来，方便现场一眼区分「没数据」和「没显示」。
        if (grid != null) {
            grid.postDelayed(new Runnable() {
                @Override
                public void run() {
                    StringBuilder sb = new StringBuilder();
                    sb.append("grid=").append(grid.getWidth()).append("x").append(grid.getHeight())
                            .append(" shown=").append(shown.size())
                            .append(" cols=").append(grid.getNumColumns())
                            .append(" colW=").append(grid.getColumnWidth())
                            .append(" dpi=").append(getResources().getDisplayMetrics().densityDpi)
                            .append(" winH=").append(getWindow().getDecorView().getHeight());
                    android.util.Log.i("LynkMgr", sb.toString());
                    View rootView = grid.getRootView();
                    if (rootView instanceof ViewGroup) {
                        dumpChildHeights((ViewGroup) rootView, "  ", 0);
                    }
                }
            }, 1500);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(adbRefreshTask);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
    }

    /**
     * 窗口拿到焦点时布局已经走完，root 有真实高度。
     * weight 在这台车机的窗口模式下不可靠（会算成 0 高），
     * 所以在这里按「实测剩余空间」给 GridView 定高。
     */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && rootLayout != null) {
            rootLayout.post(new Runnable() {
                @Override
                public void run() {
                    fitGridHeight(rootLayout);
                }
            });
        }
    }

    // ---------------- UI ----------------

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    /** 递归打印子 View 高度，定位「谁把空间占光了」。 */
    private void dumpChildHeights(ViewGroup vg, String indent, int depth) {
        if (depth > 3) {
            return;
        }
        for (int i = 0; i < vg.getChildCount(); i++) {
            View c = vg.getChildAt(i);
            String cls = c.getClass().getSimpleName();
            android.util.Log.i("LynkMgr", indent + cls + " h=" + c.getHeight()
                    + " w=" + c.getWidth()
                    + " measuredH=" + c.getMeasuredHeight());
            if (c instanceof ViewGroup && depth < 3) {
                dumpChildHeights((ViewGroup) c, indent + "  ", depth + 1);
            }
        }
    }

    /**
     * 按实测剩余高度给 GridView 定高。
     *
     * 车机上 weight 分配会把 GridView 算成 0 高（width 正常、height=0），
     * 这里改成：容器高度 - 其它所有子 View 的高度 = GridView 应得高度。
     */
    private void fitGridHeightLegacy(View root) {
        if (!(root instanceof ViewGroup)) {
            return;
        }
        ViewGroup vg = (ViewGroup) root;
        int rootH = vg.getHeight();
        if (rootH <= 0) {
            // 还没量完，下一帧再试
            grid.post(new Runnable() {
                @Override
                public void run() {
                    fitGridHeight(root);
                }
            });
            return;
        }
        int used = 0;
        for (int i = 0; i < vg.getChildCount(); i++) {
            View c = vg.getChildAt(i);
            if (c == grid) {
                continue;
            }
            used += c.getMeasuredHeight();
            ViewGroup.LayoutParams lp = c.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                used += mlp.topMargin + mlp.bottomMargin;
            }
        }
        int target = Math.max(0, rootH - used);
        ViewGroup.LayoutParams lp = grid.getLayoutParams();
        if (lp != null && lp.height != target) {
            lp.height = target;
            grid.setLayoutParams(lp);
            android.util.Log.i("LynkMgr", "fitGridHeight rootH=" + rootH
                    + " used=" + used + " gridH=" + target);
        }
    }

    private GradientDrawable box(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private TextView tv(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(null, Typeface.BOLD);
        }
        return t;
    }

    /** 顶栏小按钮：LINE 底、白字、44dp 高、左右 20dp 内边距，四个按钮共用同一套尺寸。 */
    private Button barBtn(String label) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextSize(13);
        b.setTextColor(0xFFFFFFFF);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        // 中文默认带 font padding，会看起来偏上/偏下，关掉后垂直居中更准
        b.setIncludeFontPadding(false);
        b.setPadding(dp(20), 0, dp(20), 0);
        b.setBackground(box(LINE, 10));
        return b;
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        rootLayout = root;
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        // 和 1.0.0 一致：不显式设 LayoutParams，交给 setContentView 决定。
        // 之前手工塞 ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        // 反而让 weight 分配失效，grid 高度被算成 0。

        // 顶栏布局：左侧放常用功能按钮（驾驶位在左，方便驾驶员操作），
        // 中间标题用 weight=1 撑开，ADB 开关留在最右不变。
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int bp = dp(16);
        bar.setPadding(bp, dp(14), bp, dp(12));
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button transferBtn = barBtn("传文件");
        LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        trlp.rightMargin = dp(8);
        bar.addView(transferBtn, trlp);
        transferBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, LanTransferActivity.class));
            }
        });

        Button fileBtn = barBtn("文件管理");
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        flp.rightMargin = dp(8);
        bar.addView(fileBtn, flp);
        fileBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openFileManager();
            }
        });

        final Button feedBtn = barBtn("反馈");
        LinearLayout.LayoutParams feedLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        feedLp.rightMargin = dp(8);
        bar.addView(feedBtn, feedLp);
        feedBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showFeedback();
            }
        });

        final Button appreciateBtn = barBtn("赞赏");
        LinearLayout.LayoutParams appreciateLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        appreciateLp.rightMargin = dp(8);
        bar.addView(appreciateBtn, appreciateLp);
        appreciateBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAppreciate();
            }
        });

        Button uninstallBtn = barBtn("卸载管家");
        LinearLayout.LayoutParams unlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        unlp.rightMargin = dp(8);
        bar.addView(uninstallBtn, unlp);
        uninstallBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, UninstallActivity.class));
            }
        });

        // 标题放在按钮之后，用 weight=1 占满中间空隙，把 ADB 顶到最右
        TextView title = tv(getString(R.string.app_name), 22, TEXT, true);
        title.setGravity(Gravity.CENTER);
        bar.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        adbBtn = barBtn("ADB");
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        alp.rightMargin = dp(8);
        bar.addView(adbBtn, alp);
        // 单击只查看状态，绝不写设置。
        // 写 ADB_ENABLED 会让 adbd 重启、USB gadget 重新枚举，
        // 正在连着电脑的 adb 连接会当场断掉（车机上尤其明显）。
        adbBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAdbStatus();
            }
        });
        // 长按才允许切换，且必须二次确认。
        adbBtn.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                confirmToggleAdb();
                return true;
            }
        });

        // 首次安装引导条：新车上从 U 盘装完后，本应用还没有
        // WRITE_SECURE_SETTINGS，也就无法自己开无障碍、无法装 APK。
        // 这条红色提示直接把需要执行的 adb 命令摆出来，用户不用去猜。
        setupBanner = tv("", 13, 0xFFFFFFFF, true);
        setupBanner.setPadding(dp(16), dp(12), dp(16), dp(12));
        setupBanner.setBackground(box(0xFFE05B5B, 12));
        setupBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.leftMargin = bp;
        sbLp.rightMargin = bp;
        sbLp.bottomMargin = dp(8);
        root.addView(setupBanner, sbLp);
        setupBanner.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSetupGuide();
            }
        });

        // 搜索
        search = new EditText(this);
        search.setHint("搜索应用名或包名");
        search.setHintTextColor(MUTED);
        search.setTextColor(TEXT);
        search.setTextSize(14);
        search.setSingleLine(true);
        search.setBackground(box(CARD, 10));
        search.setPadding(dp(14), dp(8), dp(14), dp(8));
        // 不要让搜索框在打开应用时自动抢焦点：
        // 它是布局里第一个可获焦控件，Activity 启动时系统会把焦点给它，
        // 于是软键盘自动弹出来，挡住半个应用列表。改为不可主动获焦，
        // 用户主动点击时仍照常输入（点击会隐式请求焦点）。
        search.setFocusableInTouchMode(false);
        search.setFocusable(false);
        search.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 用户点了才真正拿焦点并弹键盘
                search.setFocusableInTouchMode(true);
                search.setFocusable(true);
                search.requestFocus();
                InputMethodManager imm = (InputMethodManager)
                        getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(search, InputMethodManager.SHOW_IMPLICIT);
                }
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = bp;
        slp.rightMargin = bp;
        slp.bottomMargin = dp(8);
        root.addView(search, slp);
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                applyFilter();
            }
        });

        // 筛选
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setGravity(Gravity.CENTER_VERTICAL);
        chipRow.setPadding(bp, 0, bp, dp(8));
        // 高度写死 44dp：实测这台车机把这一行的 WRAP_CONTENT 算成了 1136px，
        // 把 GridView 的剩余空间全吃光（grid 高 0、一行数据都显示不出来）。
        root.addView(chipRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));

        String[] names = {"全部", "用户应用", "系统应用"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            Button c = new Button(this);
            c.setAllCaps(false);
            c.setText(names[i]);
            c.setTextSize(13);
            c.setMinWidth(0);
            c.setMinimumWidth(0);
            c.setPadding(dp(16), 0, dp(16), 0);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
            clp.rightMargin = dp(8);
            chipRow.addView(c, clp);
            c.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    mode = idx;
                    applyFilter();
                }
            });
            chips[i] = c;
        }

        // 刷新按钮已移除：改为 onResume 自动重扫，用户从卸载/安装界面
        // 返回时列表会自动更新，不需要手动点。

        // 网格（图标 + 名称 + 包名）
        // 不能用 height=0 + weight=1：实测这台车机上该组合被结算成 0 高，
        // root 有 1328px 可用空间却一个像素都不分给 GridView（width 却是 2560，
        // 说明它参与了布局，只是高度被算成 0）。
        // 改为先给一个屏幕高度的初始值，真正高度由 fitGridHeight() 在布局完成后校正。
        grid = new GridView(this);
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth(dp(230));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setHorizontalSpacing(dp(12));
        grid.setVerticalSpacing(dp(12));
        grid.setPadding(bp, 0, bp, dp(4));
        grid.setClipToPadding(false);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(0));
        grid.setBackgroundColor(BG);
        grid.setCacheColorHint(0);
        grid.setVerticalScrollBarEnabled(false);
        adapter = new AppListAdapter(this, shown);
        grid.setAdapter(adapter);
        grid.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view,
                                    int position, long id) {
                showActions(adapter.getItem(position));
            }
        });
        // 与 1.0.0 相同的标准写法：height=0 + weight=1，由 LinearLayout 分配剩余空间。
        // 只有在实测到 0 高时，fitGridHeight() 才会兜底改成固定像素。
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(grid, glp);

        // 底部统计
        stats = tv("正在读取应用列表…", 12, MUTED, false);
        stats.setPadding(bp, dp(6), bp, dp(10));
        root.addView(stats);

        // 布局与数据都就绪后再校正一次高度
        root.getViewTreeObserver().addOnGlobalLayoutListener(
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        if (grid.getHeight() > 0) {
                            root.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        } else {
                            fitGridHeight(root);
                        }
                    }
                });

        return root;
    }

    /**
     * 兜底：按「容器高度 - 其它子 View 实测高度」给 GridView 定高。
     *
     * 实车日志：root h=1328，grid 宽 2560（说明参与了布局）但高 0。
     * 说明这台 ROM 上 weight 的剩余空间分配没有生效。
     * 这里直接算出差值写进 LayoutParams，绕开 weight。
     */
    private void fitGridHeight(View root) {
        if (root == null || !(root instanceof ViewGroup) || grid == null) {
            return;
        }
        ViewGroup vg = (ViewGroup) root;
        int rootH = vg.getHeight();
        if (rootH <= 0) {
            return; // 还没量完，等下一次布局回调
        }
        // weight 已经正常分配出高度时不要插手，否则窗口尺寸变化后就失去自适应。
        // 只有实测 0 高（这台车机上出现过的 ROM 缺陷）才兜底。
        ViewGroup.LayoutParams cur = grid.getLayoutParams();
        if (cur != null && cur.height > 0) {
            return;
        }
        int used = 0;
        StringBuilder detail = new StringBuilder();
        for (int i = 0; i < vg.getChildCount(); i++) {
            View c = vg.getChildAt(i);
            if (c == grid) {
                continue;
            }
            int ch = c.getMeasuredHeight();
            used += ch;
            ViewGroup.LayoutParams lp = c.getLayoutParams();
            detail.append(c.getClass().getSimpleName())
                    .append(":lp=").append(lp == null ? "null" : lp.height)
                    .append("/m=").append(ch).append(' ');
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                used += mlp.topMargin + mlp.bottomMargin;
            }
        }
        int target = Math.max(0, rootH - used);
        if (target <= 0) {
            android.util.Log.w("LynkMgr", "fitGridHeight 放弃：rootH=" + rootH
                    + " used=" + used + " [" + detail + "]");
            return;
        }
        ViewGroup.LayoutParams lp = grid.getLayoutParams();
        if (lp != null && lp.height != target) {
            lp.height = target;
            grid.setLayoutParams(lp);
            android.util.Log.i("LynkMgr", "fitGridHeight rootH=" + rootH
                    + " used=" + used + " -> gridH=" + target);
        }
    }

    private void setChips() {
        for (int i = 0; i < chips.length; i++) {
            if (chips[i] == null) {
                continue;
            }
            boolean on = i == mode;
            chips[i].setTextColor(on ? 0xFFFFFFFF : MUTED);
            chips[i].setBackground(box(on ? OK : CARD, 18));
        }
    }

    /** USB 配置里是否真的带 adb 功能（按 token 匹配，避免 "adb_off" 之类子串误判）。 */
    private static boolean hasAdbToken(String cfg) {
        if (cfg == null) {
            return false;
        }
        for (String t : cfg.toLowerCase(java.util.Locale.US).split("[^a-z0-9_]")) {
            if ("adb".equals(t)) {
                return true;
            }
        }
        return false;
    }

    /**
     * ADB 是否真的开着。
     *
     * 实测坑：重启车机后 adb_enabled、persist.sv.debug.adb_enable、
     * persist.sys.usb.config 这些持久值都还在，sys.usb.config 也可能仍写着
     * adb、adbd 也在跑，但厂商 USB 服务开机后会按 persist.vendor.usb.config
     * 重新配 gadget，里面没有 adb 时电脑根本连不上 —— 只看前几项就会显示
     * 「已通」而实际是关的。
     * 所以这里要求四项同时成立才算真开：
     *   ① 厂商开关明确为 1（空/未知不再当成开）
     *   ② adbd 在跑
     *   ③ sys.usb.config 带 adb token
     *   ④ 厂商 USB 配置可读时也必须带 adb token（读不到才不拦）
     */
    private boolean isAdbReallyOn() {
        if (!"1".equals(readVendorAdbEnable())) {
            return false;
        }
        if (!"running".equals(readAdbdState())) {
            return false;
        }
        if (!hasAdbToken(readUsbConfig())) {
            return false;
        }
        String vendorCfg = readVendorUsbConfig();
        boolean vendorCfgKnown = vendorCfg != null
                && !vendorCfg.isEmpty() && !"(空)".equals(vendorCfg) && !"?".equals(vendorCfg);
        return !vendorCfgKnown || hasAdbToken(vendorCfg);
    }

    private void updateAdbButton() {
        if (adbBtn == null) {
            return;
        }
        boolean granted = hasSecurePerm();
        boolean reallyOn = isAdbReallyOn();
        boolean channelUp = !reallyOn && hasAdbToken(readUsbConfig())
                && "running".equals(readAdbdState());

        if (reallyOn) {
            adbBtn.setText("ADB 已通");
            adbBtn.setBackground(box(OK, 10));
        } else if (channelUp) {
            // 属性看着像开、但没全通（典型：重启后厂商配置把 adb 挤掉了）。
            // 显示待开启，长按会重新写一遍把通道真正打开。
            adbBtn.setText("ADB 待开启");
            adbBtn.setBackground(box(0xFFD8A03C, 10));
        } else {
            adbBtn.setText("ADB 未通");
            adbBtn.setBackground(box(0xFFE05B5B, 10));
        }
        adbBtn.setAlpha(granted ? 1f : 0.6f);
    }

    private int readAdb() {
        try {
            return Settings.Global.getInt(getContentResolver(), Settings.Global.ADB_ENABLED, -1);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 读厂商私有的 USB gadget 配置，这决定 adb 到底能不能连上。 */
    private String readUsbConfig() {
        return readProp("sys.usb.config");
    }

    private String readVendorUsbConfig() {
        return readProp("persist.vendor.usb.config");
    }

    /** 厂商自己的 ADB 持久化开关，和 Settings.Global.adb_enabled 是两套。 */
    private String readVendorAdbEnable() {
        return readProp("persist.sv.debug.adb_enable");
    }

    private String readAdbdState() {
        return readProp("init.svc.adbd");
    }

    /** 读系统属性。getprop 走 Runtime，失败返回 "?"。 */
    private String readProp(String key) {
        java.io.BufferedReader br = null;
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"getprop", key});
            br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            String line = br.readLine();
            p.waitFor();
            return line == null || line.trim().isEmpty() ? "(空)" : line.trim();
        } catch (Throwable t) {
            return "?";
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private boolean hasSecurePerm() {
        return checkSelfPermission(AdbSwitchActivity.PERM) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 打开文件管理器。
     *
     * 先确保拿到存储权限：targetSdk=25 下仍走 legacy storage，
     * 只要 READ/WRITE_EXTERNAL_STORAGE 授予就能读写整个 /sdcard。
     * 车机设置里没有权限管理页，所以这里直接 requestPermissions 弹系统框；
     * 若用户之前拒绝过，系统可能不再弹，此时提示去授权。
     */
    private void openFileManager() {
        boolean readOk = checkSelfPermission(
                android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        boolean writeOk = checkSelfPermission(
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;

        if (readOk && writeOk) {
            startActivity(new Intent(this, FileManagerActivity.class));
            return;
        }
        requestPermissions(new String[]{
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        }, REQ_STORAGE);
    }

    private static final int REQ_STORAGE = 0x1001;

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_STORAGE) {
            return;
        }
        boolean ok = grantResults.length > 0;
        for (int r : grantResults) {
            if (r != PackageManager.PERMISSION_GRANTED) {
                ok = false;
                break;
            }
        }
        if (ok) {
            startActivity(new Intent(this, FileManagerActivity.class));
        } else {
            new AlertDialog.Builder(this)
                    .setTitle("需要存储权限")
                    .setMessage("文件管理需要读取和写入存储的权限。\n\n"
                            + "如果系统没有弹出授权框，说明之前拒绝过且被记住了，"
                            + "可以在电脑上执行一次：\n\n"
                            + "adb shell pm grant " + getPackageName()
                            + " android.permission.READ_EXTERNAL_STORAGE\n"
                            + "adb shell pm grant " + getPackageName()
                            + " android.permission.WRITE_EXTERNAL_STORAGE")
                    .setPositiveButton("知道了", null)
                    .show();
        }
    }

    /**
     * 刷新「首次安装引导条」。
     *
     * 新车从 U 盘装完本应用后，还差两件事才能真正装 APK：
     *   1. REQUEST_INSTALL_PACKAGES 允许（否则点安装被拒）
     *   2. WRITE_SECURE_SETTINGS（我们靠它自己开无障碍助手代点「安装」按钮）
     * 两个都只能靠电脑 adb 授权一次。这里检测到缺失就常驻红条，
     * 点开给出完整命令 + 一键复制，避免用户以为"软件坏了"。
     */
    private void refreshSetupBanner() {
        if (setupBanner == null) {
            return;
        }
        final boolean hasSecure = hasSecurePerm();
        final String opMode = readInstallOpModeForMain();
        final boolean installOk = "allow".equals(opMode) || "default".equals(opMode);
        if (hasSecure && installOk) {
            setupBanner.setVisibility(View.GONE);
            return;
        }
        StringBuilder sb = new StringBuilder("⚠ 还需一次性授权才能安装 APK：");
        if (!installOk) {
            sb.append("安装权限已关闭");
        }
        if (!hasSecure) {
            if (!installOk) {
                sb.append(" · ");
            }
            sb.append("缺少 WRITE_SECURE_SETTINGS");
        }
        sb.append("（点这里看怎么执行）");
        setupBanner.setText(sb.toString());
        setupBanner.setVisibility(View.VISIBLE);
    }

    /** 读安装权限状态，和 LanTransferActivity 用同一套逻辑。 */
    private String readInstallOpModeForMain() {
        try {
            android.app.AppOpsManager aom =
                    (android.app.AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) {
                return "unknown";
            }
            int mode = aom.checkOpNoThrow("android:request_install_packages",
                    android.os.Process.myUid(), getPackageName());
            switch (mode) {
                case android.app.AppOpsManager.MODE_ALLOWED:
                    return "allow";
                case android.app.AppOpsManager.MODE_IGNORED:
                    return "ignored";
                case android.app.AppOpsManager.MODE_ERRORED:
                    return "deny";
                default:
                    return "default";
            }
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /**
     * 新车首次使用的授权引导。
     *
     * 只展示命令文本，不再放二维码：
     *   ADB 工具已经提供「一键授权 车机管家」按钮，用户直接点就行，
     *   扫码再到电脑粘贴这套流程成了多余的一步。
     *   保留文本是为了让用户能核对命令内容，或手动粘到任意终端工具里执行。
     */
    private void showSetupGuide() {
        final String pkg = getPackageName();

        // 电脑终端版：带 adb shell 前缀。
        // 用 && 串成单行，粘贴一次两条都跑完；不加引号，避免手机键盘把 " 换成中文引号。
        final String cmdPc =
                "adb shell appops set " + pkg + " REQUEST_INSTALL_PACKAGES allow"
                        + " && adb shell pm grant " + pkg
                        + " android.permission.WRITE_SECURE_SETTINGS";

        // 车机终端工具版（ZCode 等的 shell 模式）：不能带 adb shell。
        // 那些工具本身已经通过 adb 连上车机，再写 adb shell 会让车机去调不存在的 adb 命令，
        // 报 device 'xxx' not found。
        final String cmdOnDevice =
                "appops set " + pkg + " REQUEST_INSTALL_PACKAGES allow"
                        + " && pm grant " + pkg
                        + " android.permission.WRITE_SECURE_SETTINGS";

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(10), dp(20), dp(6));

        // ---- 首选方式：用 ADB 工具一键授权 ----
        TextView recommended = tv(
                "推荐：用 LynkAdbTool 的「⚡ 一键授权 " + getString(R.string.app_name)
                        + "」按钮，点一下就好，"
                        + "不用手打命令。", 12, OK, false);
        recommended.setLineSpacing(dp(3), 1f);
        content.addView(recommended);

        // ---- 备选：手动执行命令 ----
        TextView steps = tv(
                "也可以手动执行下面两条命令（二选一）：\n"
                        + "① 车机连电脑，车机上弹「允许 USB 调试」→ 点允许\n"
                        + "② 选下面的命令粘贴到对应终端执行\n"
                        + "③ 回到本页点「重新检测」",
                12, MUTED, false);
        steps.setPadding(0, dp(10), 0, dp(6));
        steps.setLineSpacing(dp(3), 1f);
        content.addView(steps);

        // ---- 方式一：电脑终端 ----
        content.addView(sectionLabel("方式一 · 电脑终端（cmd / PowerShell / Terminal）"));
        content.addView(codeBox(cmdPc));

        // ---- 方式二：车机终端工具 ----
        content.addView(sectionLabel("方式二 · 车机终端工具（ZCode 等，shell 模式）"));
        content.addView(codeBox(cmdOnDevice));

        TextView tail = tv("两种方式选一个执行即可，效果相同。\n"
                + "注意：车机终端工具（如 ZCode）的 shell 模式不要带 adb shell 前缀，"
                + "否则会报 device not found。", 11, MUTED, false);
        tail.setPadding(0, dp(10), 0, dp(4));
        tail.setLineSpacing(dp(2), 1f);
        content.addView(tail);

        ScrollView sv = new ScrollView(this);
        sv.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("首次使用：两条授权命令")
                .setView(sv)
                .setPositiveButton("重新检测", (d, w) -> refreshSetupBanner())
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 弹窗里的小节标题。 */
    private TextView sectionLabel(String text) {
        TextView t = tv(text, 11, WARN, true);
        t.setPadding(0, dp(8), 0, dp(4));
        return t;
    }

    /** 弹窗里的命令展示块：深色底、等宽字体、可选中。 */
    private TextView codeBox(String cmd) {
        TextView code = tv(cmd, 11, 0xFF9BE08A, false);
        code.setTypeface(Typeface.MONOSPACE);
        code.setTextIsSelectable(true);
        code.setBackground(box(0xFF0C1014, 8));
        int p = dp(10);
        code.setPadding(p, dp(9), p, dp(9));
        code.setLineSpacing(dp(3), 1f);
        return code;
    }

    /**
     * 执行 shell 命令，返回 "rc|stdout|stderr"。
     *
     * 用于 setprop 这类系统操作。这台车机 SELinux 是 Permissive，
     * 实测 shell 身份写 persist.sv.debug.adb_enable 返回 rc=0，
     * 普通应用在 Permissive 下同样不被 SELinux 拦截。
     */
    static String sh(String cmd) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
            StringBuilder out = new StringBuilder();
            StringBuilder err = new StringBuilder();
            java.io.BufferedReader o = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            java.io.BufferedReader e = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getErrorStream()));
            String line;
            while ((line = o.readLine()) != null) {
                out.append(line).append(' ');
            }
            while ((line = e.readLine()) != null) {
                err.append(line).append(' ');
            }
            int rc = p.waitFor();
            return rc + "|" + out.toString().trim() + "|" + err.toString().trim();
        } catch (Throwable t) {
            return "-1||" + t.getClass().getSimpleName();
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 读一个属性，等价于 getprop（供后台线程/接收器复用）。 */
    static String prop(String key) {
        String r = sh("getprop " + key);
        int p1 = r.indexOf('|');
        int p2 = r.indexOf('|', p1 + 1);
        if (p1 < 0 || p2 < 0) {
            return "(空)";
        }
        String v = r.substring(p1 + 1, p2).trim();
        return v.isEmpty() ? "(空)" : v;
    }

    /**
     * 顶栏按钮：纯只读。
     *
     * 为什么不再让单击切换：实测这台车机上写 ADB_ENABLED 会让 USB gadget
     * 从 PID_2D0A（含 ADB 接口的复合设备）重新枚举成 PID_4EE7（诊断单功能设备），
     * ADB 接口当场消失，电脑端只能看到 offline。用户感知就是「掉线」。
     */
    private void showAdbStatus() {
        int v = readAdb();
        boolean granted = hasSecurePerm();

        String settingsVal = v == 1 ? "1（开）" : v == 0 ? "0（关）" : "未知 " + v;
        String usbCfg = readUsbConfig();
        String vendorCfg = readVendorUsbConfig();
        String vendorAdb = readVendorAdbEnable();
        String adbd = readAdbdState();

        StringBuilder sb = new StringBuilder();
        sb.append("系统设置 adb_enabled：").append(settingsVal).append('\n');
        sb.append("厂商 adb 开关：").append(vendorAdb).append('\n');
        sb.append("adbd 服务：").append(adbd).append('\n');
        sb.append("当前 USB 配置：").append(usbCfg).append('\n');
        sb.append("厂商 USB 配置：").append(vendorCfg).append('\n');
        sb.append("写入权限：").append(granted ? "已授予" : "未授予").append('\n');
        sb.append('\n');

        if (isAdbReallyOn()) {
            sb.append("结论：ADB 通道当前是通的。");
        } else {
            sb.append("结论：ADB 当前没真正打开。");
            // 把缺哪一项直接说出来，重启后「显示开、实际关」就是卡在其中一项
            if (!"1".equals(vendorAdb)) {
                sb.append("\n· 厂商开关不是 1（重启会被厂商清掉，adb_enabled 的残留值不算数）");
            }
            if (!"running".equals(adbd)) {
                sb.append("\n· adbd 没在跑");
            }
            if (!hasAdbToken(usbCfg)) {
                sb.append("\n· 当前 USB 配置里没有 adb");
            }
            boolean vendorCfgKnown = vendorCfg != null && !vendorCfg.isEmpty()
                    && !"(空)".equals(vendorCfg) && !"?".equals(vendorCfg);
            if (vendorCfgKnown && !hasAdbToken(vendorCfg)) {
                sb.append("\n· 厂商 USB 配置里没有 adb（开机后 gadget 按它配，电脑连不上）");
            }
            sb.append("\n长按按钮可以重新写一遍，把通道真正打开。");
        }
        sb.append("\n\n单击只读；长按可以直接开启/关闭 ADB（会掉线约 1 分钟）。");

        new AlertDialog.Builder(this)
                .setTitle("ADB 状态（只读）")
                .setMessage(sb.toString())
                .setPositiveButton("知道了", null)
                .setNeutralButton("高级", (d, w) -> confirmToggleAdb())
                .show();
    }

    /**
     * 高级入口：写操作藏在这里，且必须二次确认。
     *
     * 这一步是「A+C 方案」里的 C 部分（诚实化）：
     * 把风险明确写在按钮上，而不是让人误以为是普通开关。
     */
    private void confirmToggleAdb() {
        // 按「是否真通」决定方向：重启后属性残留看着像开、实际没通时，
        // 长按应该是重新打开，而不是顺着残留值去「关闭」。
        final boolean willTurnOn = !isAdbReallyOn();
        String action = willTurnOn ? "开启" : "关闭";

        StringBuilder msg = new StringBuilder();
        if (willTurnOn) {
            msg.append("会把 ADB 真正打开，不需要再进工厂模式：\n\n");
            msg.append("① persist.sv.debug.adb_enable = 1\n");
            msg.append("   车机真正的调试开关，adbd 靠它启动\n\n");
            msg.append("② persist.sys.usb.config = adb\n");
            msg.append("   重启后 USB 仍带 adb 功能\n\n");
            msg.append("③ sys.usb.config = adb\n");
            msg.append("   让 init 立即重配 USB，adbd 当场生效\n\n");
            msg.append("代价：USB 会重新枚举，电脑端掉线约 1 分钟，之后自动恢复。\n\n");
            msg.append("本机 SELinux 是 Permissive，普通应用可以直接 setprop。");
        } else {
            msg.append("会把厂商调试开关写回 0：\n\n");
            msg.append("· persist.sv.debug.adb_enable = 0\n");
            msg.append("· Settings.Global.adb_enabled = 0\n\n");
            msg.append("关掉之后 adbd 不再启动，需要重新开启才能连电脑。");
        }

        new AlertDialog.Builder(this)
                .setTitle(action + " ADB")
                .setMessage(msg.toString())
                .setPositiveButton("确认" + action, (d, w) -> toggleAdb())
                .setNegativeButton("取消", null)
                .show();
    }

    /** 真正写入 Settings.Global.ADB_ENABLED，写后回读校验。只由确认框调用。 */
    /**
     * 真正开关车机 ADB。
     *
     * 决定 adbd 起不停的是厂商属性 persist.sv.debug.adb_enable（工厂模式写的那个），
     * 而本机 SELinux 是 Permissive，普通应用 setprop 不会被拦，
     * 所以能直接落到真正的开关上，不再需要进工厂模式。
     *
     * 顺序：
     *   ① persist.sv.debug.adb_enable  决定 adbd 起不停
     *   ② persist.sys.usb.config=adb   重启后仍带 adb 功能
     *   ③ sys.usb.config=adb           让 init 立即重配 USB（会掉线几十秒）
     */
    private void toggleAdb() {
        final boolean turnOn = !isAdbReallyOn();
        final String flag = turnOn ? "1" : "0";
        Toast.makeText(this, turnOn ? "正在开启 ADB…" : "正在关闭 ADB…",
                Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String r1 = sh("setprop persist.sv.debug.adb_enable " + flag);
                final String r2 = turnOn ? sh("setprop persist.sys.usb.config adb") : "";
                final String r3 = turnOn ? sh("setprop sys.usb.config adb") : "";

                // Settings 值同步一份，让系统设置页显示一致（它不是生效开关，但能避免自相矛盾）
                try {
                    Settings.Global.putInt(getContentResolver(),
                            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1);
                    Settings.Global.putInt(getContentResolver(),
                            Settings.Global.ADB_ENABLED, turnOn ? 1 : 0);
                } catch (Throwable ignored) {
                }

                final String now = readVendorAdbEnable();
                final String adbd = readAdbdState();
                final String usbCfg = readUsbConfig();
                final boolean ok = (turnOn && "1".equals(now)) || (!turnOn && "0".equals(now));
                android.util.Log.i("LynkMgr", "toggleAdb on=" + turnOn
                        + " r1=" + r1 + " r2=" + r2 + " r3=" + r3);

                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        StringBuilder msg = new StringBuilder();
                        msg.append(turnOn ? "已尝试开启" : "已尝试关闭").append('\n');
                        msg.append(ok ? "回读校验：成功\n" : "回读校验：未生效\n");
                        msg.append("厂商开关 = ").append(now).append('\n');
                        msg.append("adbd = ").append(adbd).append('\n');
                        msg.append("USB 配置 = ").append(usbCfg);
                        if (turnOn) {
                            msg.append("\n\nUSB 会重新枚举，电脑端大约 1 分钟后恢复。");
                        }
                        if (!ok) {
                            msg.append("\n\n命令回执：\n").append(r1).append('\n').append(r3);
                        }

                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("ADB " + (turnOn ? "开启" : "关闭"))
                                .setMessage(msg.toString())
                                .setPositiveButton("知道了", null)
                                .show();

                        updateAdbButton();
                        // USB 重新枚举要几秒，立即读到的还是旧状态，延迟再刷两次落定。
                        scheduleAdbRefresh(3000, 8000);
                    }
                });
            }
        }, "lynk-toggle-adb").start();
    }

    // ---------------- 数据 ----------------

    private void loadApps() {
        loadApps(false);
    }

    /**
     * 三路兜底采集已安装包。
     *
     * 车机上遇到过 getInstalledPackages(0) 返回空的情况，原因可能是
     * 包可见性策略、或厂商 ROM 对 QUERY_ALL_PACKAGES 的特殊处理。
     * 这里按「覆盖面从宽到窄」依次尝试，任意一路拿到结果就返回：
     *   ① getInstalledPackages(0)              常规全集
     *   ② getInstalledPackages(MATCH_UNINSTALLED_PACKAGES)  含已卸载残留
     *   ③ queryIntentActivities(LAUNCHER)      只含有桌面入口的（最保守）
     *
     * @return 包列表；三路都拿不到时返回空表
     */
    private List<PackageInfo> collectPackages(PackageManager pm) {
        List<PackageInfo> pkgs = null;

        try {
            pkgs = pm.getInstalledPackages(0);
            android.util.Log.i("LynkMgr", "src1 getInstalledPackages(0) = "
                    + (pkgs == null ? "null" : pkgs.size()));
        } catch (Throwable t) {
            android.util.Log.w("LynkMgr", "src1 failed: " + t, t);
            pkgs = null;
        }
        if (pkgs != null && !pkgs.isEmpty()) {
            sourceTag = "常规";
            return pkgs;
        }

        try {
            List<PackageInfo> p2 = pm.getInstalledPackages(
                    PackageManager.MATCH_UNINSTALLED_PACKAGES);
            android.util.Log.i("LynkMgr", "src2 MATCH_UNINSTALLED = "
                    + (p2 == null ? "null" : p2.size()));
            if (p2 != null && !p2.isEmpty()) {
                sourceTag = "含残留";
                return p2;
            }
        } catch (Throwable t) {
            android.util.Log.w("LynkMgr", "src2 failed: " + t, t);
        }

        // 第三路：只能看到有桌面图标的应用，但至少不会全空
        try {
            Intent launcher = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER);
            List<android.content.pm.ResolveInfo> ris =
                    pm.queryIntentActivities(launcher, 0);
            android.util.Log.i("LynkMgr", "src3 launcher activities = "
                    + (ris == null ? "null" : ris.size()));
            if (ris != null && !ris.isEmpty()) {
                List<PackageInfo> out = new ArrayList<>();
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (android.content.pm.ResolveInfo ri : ris) {
                    String pn = ri.activityInfo == null ? null : ri.activityInfo.packageName;
                    if (pn == null || !seen.add(pn)) {
                        continue;
                    }
                    try {
                        out.add(pm.getPackageInfo(pn, 0));
                    } catch (Throwable ignored) {
                        // 单个包拿不到就跳过
                    }
                }
                if (!out.isEmpty()) {
                    sourceTag = "桌面入口";
                    return out;
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("LynkMgr", "src3 failed: " + t, t);
        }

        sourceTag = "无";
        return new ArrayList<>();
    }

    /** @param isRefresh 用户手动刷新时给一次完成提示，首次加载不提示 */
    private void loadApps(final boolean isRefresh) {
        if (loading) {
            return;
        }
        loading = true;
        setRefreshState(true, "刷新中…");
        stats.setText(isRefresh ? "正在刷新应用列表…" : "正在读取应用列表…");
        // 图标框是 84dp，按当前（1.75 倍）密度换算成实际像素，供图标栅格化使用
        final android.content.res.Resources res = getResources();
        final int iconPx = Math.max(1, Math.round(84 * res.getDisplayMetrics().density));
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<AppInfo> out = new ArrayList<>();
                Throwable error = null;
                int skipped = 0;
                int rawCount = -1;
                try {
                    PackageManager pm = getPackageManager();
                    List<PackageInfo> pkgs = collectPackages(pm);
                    // 记下系统原始返回数量：为 0 说明是包可见性问题，
                    // 不为 0 而列表空说明是我们的代码出了问题。
                    rawCount = pkgs == null ? 0 : pkgs.size();
                    for (PackageInfo pi : pkgs) {
                        // 单包失败必须跳过而不是整体失败：
                        // loadIcon 遇到超大图标可能抛 OOM，一旦冒泡到外层，
                        // 整个列表会变成 0 项，表现为「应用列表空白」。
                        try {
                            ApplicationInfo ai = pi.applicationInfo;
                            if (ai == null) {
                                continue;
                            }
                            AppInfo a = new AppInfo();
                            a.pkg = pi.packageName;
                            try {
                                a.label = String.valueOf(ai.loadLabel(pm));
                            } catch (Throwable t) {
                                a.label = pi.packageName;
                            }
                            try {
                                // 取最高密度资源并按实际显示像素栅格化，避免放大发虚
                                a.icon = IconLoader.load(pm, ai, iconPx, res);
                            } catch (Throwable ignored) {
                                // 图标拿不到就留空，名字和包名照常显示
                            }
                            a.versionName = pi.versionName;
                            a.versionCode = pi.versionCode;
                            a.system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                            a.sourceDir = ai.sourceDir;
                            a.enabled = ai.enabled;
                            a.size = ai.sourceDir == null ? 0 : new File(ai.sourceDir).length();
                            out.add(a);
                        } catch (Throwable t) {
                            skipped++;
                            android.util.Log.w("LynkMgr",
                                    "skip pkg " + pi.packageName + ": " + t, t);
                        }
                    }
                    out.sort(new java.util.Comparator<AppInfo>() {
                        @Override
                        public int compare(AppInfo x, AppInfo y) {
                            if (x.system != y.system) {
                                return x.system ? 1 : -1;
                            }
                            return String.valueOf(x.label)
                                    .compareToIgnoreCase(String.valueOf(y.label));
                        }
                    });
                } catch (Throwable t) {
                    error = t;
                }
                final Throwable err = error;
                final int skipCount = skipped;
                final int raw = rawCount;
                android.util.Log.i("LynkMgr", "loadApps raw=" + raw + " built=" + out.size()
                        + " skipped=" + skipCount + " src=" + sourceTag + " err=" + err);

                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        loading = false;
                        setRefreshState(false, "刷新");
                        if (err != null) {
                            // 失败也要解锁按钮，否则刷新入口会永久卡死
                            stats.setText("读取失败：" + err.getClass().getSimpleName()
                                    + " · 点「刷新」重试");
                            toast("读取应用列表失败，请重试");
                            return;
                        }
                        all.clear();
                        all.addAll(out);
                        lastRawCount = raw;
                        if (adapter != null) {
                            adapter.clearIconCache();
                        }
                        applyFilter();
                        // 数据到位后再校正一次网格高度：
                        // 部分 ROM 上 weight 失效，会导致「有数据但显示不出来」。
                        grid.post(new Runnable() {
                            @Override
                            public void run() {
                                fitGridHeight(grid.getParent() instanceof View
                                        ? (View) grid.getParent() : null);
                            }
                        });
                        if (skipCount > 0) {
                            toast("已跳过 " + skipCount + " 个读取失败的包");
                        } else if (isRefresh) {
                            toast("已刷新 · 共 " + all.size() + " 个应用");
                        }
                    }
                });
            }
        }).start();
    }

    /** 刷新按钮：重扫已安装应用，保留当前搜索词与筛选档位。 */
    private void refreshApps() {
        if (loading) {
            toast("正在刷新，请稍候");
            return;
        }
        loadApps(true);
    }

    private void setRefreshState(boolean busy, String label) {
        // 刷新按钮已移除，这里只维护 loading 标志，
        // 避免 loadApps 里的调用点报错。
        loading = busy;
    }

    private void applyFilter() {
        String q = search == null ? "" : search.getText().toString().trim()
                .toLowerCase(java.util.Locale.ROOT);
        shown.clear();
        for (AppInfo a : all) {
            if (mode == 1 && a.system) {
                continue;
            }
            if (mode == 2 && !a.system) {
                continue;
            }
            if (!q.isEmpty()) {
                String label = a.label == null ? "" : a.label.toLowerCase(java.util.Locale.ROOT);
                String pkg = a.pkg == null ? "" : a.pkg.toLowerCase(java.util.Locale.ROOT);
                if (!label.contains(q) && !pkg.contains(q)) {
                    continue;
                }
            }
            shown.add(a);
        }
        setChips();
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        if (stats != null) {
            if (all.isEmpty()) {
                // 区分「系统没给包」和「给了但全部读取失败」，这是两种完全不同的故障
                if (lastRawCount == 0) {
                    stats.setText("系统返回 0 个包 · 包可见性被限制，点「刷新」重试");
                } else if (lastRawCount > 0) {
                    stats.setText("系统返回 " + lastRawCount + " 个包，但全部读取失败 · 点「刷新」重试");
                } else {
                    stats.setText("未读取到任何应用 · 点「刷新」重试");
                }
            } else if (shown.isEmpty()) {
                stats.setText("共 " + all.size() + " 个应用 · 当前筛选无结果");
            } else {
                stats.setText("共 " + all.size() + " 个应用 · 当前显示 " + shown.size()
                        + " · 来源" + sourceTag);
            }
        }
    }

    // ---------------- 操作 ----------------

    private void showActions(final AppInfo a) {
        // 系统应用不提供卸载入口：无 root 无法真正卸载，误点只会拉起失败的卸载界面。
        final boolean sys = a.system;
        // 「打开」放第一项：最常用，且对系统/用户应用都适用。
        // 其余项顺序保持原样，用户习惯不变。
        final String[] items = sys
                ? new String[]{"打开", "强制停止", "导出 APK", "应用详情"}
                : new String[]{"打开", "强制停止", "卸载", "导出 APK", "应用详情"};
        new AlertDialog.Builder(this)
                .setTitle(a.label + "\n" + a.pkg)
                .setItems(items, (d, which) -> {
                    // 按名称分发而不是下标：以后增删菜单项不会错位
                    String pick = items[which];
                    switch (pick) {
                        case "打开":
                            launchApp(a);
                            break;
                        case "强制停止":
                            forceStop(a);
                            break;
                        case "卸载":
                            uninstall(a);
                            break;
                        case "导出 APK":
                            exportApk(a);
                            break;
                        case "应用详情":
                            details(a);
                            break;
                        default:
                            break;
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 打开应用主界面。
     *
     * 用 getLaunchIntentForPackage 拿它自己的启动入口，而不是硬拼 ACTION_MAIN 的 Intent：
     *   · 启动入口的 Activity 名各应用不同，硬拼容易匹配到多个候选
     *   · getLaunchIntentForPackage 会带上正确的 category 和 flags
     *
     * 拿不到 launcher intent 说明这个包没有可启动界面（服务类/库类应用），
     * 这种情况给出明确提示，而不是抛异常。
     */
    private void launchApp(AppInfo a) {
        try {
            Intent it = getPackageManager().getLaunchIntentForPackage(a.pkg);
            if (it == null) {
                toast(a.label + " 没有可启动的界面");
                return;
            }
            // 从本应用启动时补 NEW_TASK，避免因 taskAffinity 导致的重建问题
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable t) {
            toast("打开失败：" + t.getClass().getSimpleName());
        }
    }

    private void forceStop(AppInfo a) {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            am.killBackgroundProcesses(a.pkg);
            toast("已发送停止指令：" + a.label);
        } catch (Throwable t) {
            toast("停止失败：" + t.getClass().getSimpleName());
        }
    }

    private void uninstall(AppInfo a) {
        if (a.system) {
            toast("系统应用不能卸载（无 root）");
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + a.pkg)));
        } catch (Throwable t) {
            toast("无法打开卸载界面");
        }
    }

    private void details(AppInfo a) {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + a.pkg)));
        } catch (Throwable t) {
            toast("无法打开系统详情页");
        }
    }

    // ---------------- 反馈 / 赞赏 ----------------

    private void showFeedback() {
        new AlertDialog.Builder(this)
                .setTitle("反馈与联系")
                .setMessage("遇到 bug、想加功能，欢迎直接发邮件：\n\n" + EMAIL
                        + "\n\n附上机型、系统版本和复现步骤，处理会快很多。")
                .setPositiveButton("发邮件", (d, w) -> sendMail())
                .setNeutralButton("复制邮箱", (d, w) -> copyEmail())
                .setNegativeButton("关闭", null)
                .show();
    }

    private void copyEmail() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("邮箱", EMAIL));
            }
            toast("已复制：" + EMAIL);
        } catch (Throwable t) {
            toast("复制失败，请手动记录：" + EMAIL);
        }
    }

    private void sendMail() {
        try {
            Intent i = new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + EMAIL));
            i.putExtra(Intent.EXTRA_SUBJECT, getString(R.string.app_name) + " 反馈");
            startActivity(i);
        } catch (Throwable t) {
            copyEmail();
            toast("没有可用的邮件客户端，已复制邮箱");
        }
    }

    /** 赞赏面板：微信 / 支付宝收款码并排。 */
    private void showAppreciate() {
        final Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(26), dp(22), dp(26), dp(18));
        root.setMinimumWidth(dp(420));
        root.setBackground(box(CARD, 18));

        TextView title = tv("赞赏一杯茶", 18, TEXT, true);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        TextView sub = tv("扫码赞赏开发者，金额随意", 12, MUTED, false);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, dp(6), 0, dp(18));
        root.addView(sub);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        root.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout wc = qrCard(R.drawable.pay_wechat, "微信", WECHAT);
        LinearLayout.LayoutParams wclp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        wclp.rightMargin = dp(14);
        row.addView(wc, wclp);

        row.addView(qrCard(R.drawable.pay_alipay, "支付宝", ALIPAY),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView close = tv("关闭", 13, MUTED, false);
        close.setGravity(Gravity.CENTER);
        close.setPadding(0, dp(16), 0, 0);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dlg.dismiss();
            }
        });
        root.addView(close);

        dlg.setContentView(root);
        dlg.show();
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            w.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    /** 单张收款码卡片：深色底 + 二维码 + 品牌色标签。 */
    private LinearLayout qrCard(int resId, String label, int brandColor) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.setBackground(box(BG, 14));
        c.setPadding(dp(12), dp(12), dp(12), dp(12));

        ImageView iv = new ImageView(this);
        iv.setImageResource(resId);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        c.addView(iv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(200)));

        TextView l = tv(label, 13, brandColor, true);
        l.setGravity(Gravity.CENTER);
        l.setPadding(0, dp(10), 0, 0);
        c.addView(l);
        return c;
    }

    private void exportApk(final AppInfo a) {
        if (a.sourceDir == null) {
            toast("拿不到 APK 路径");
            return;
        }
        // 直接落到公共下载目录，和「传文件」页的「导出文件」是同一处，
        // 避免导出后要等下次打开传文件页才看得到（旧版写私有目录再迁移）。
        File base = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS);
        if (base == null) {
            base = getExternalFilesDir(null);
        }
        if (base == null) {
            toast("外部存储不可用");
            return;
        }
        final File dir = new File(base, "导出文件");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        toast("正在导出 " + a.label + "…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String msg;
                try {
                    String ver = a.versionName == null ? "unknown" : a.versionName;
                    File out = new File(dir, a.pkg + "-" + ver + ".apk");
                    copy(new File(a.sourceDir), out);
                    msg = "已导出：" + out.getName() + "，在「传文件」页点启动服务后用浏览器下载";
                } catch (Throwable t) {
                    msg = "导出失败：" + t.getMessage();
                }
                final String m = msg;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        toast(m);
                    }
                });
            }
        }).start();
    }

    private static void copy(File src, File dst) throws Exception {
        InputStream in = new FileInputStream(src);
        OutputStream os = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
            try {
                os.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
