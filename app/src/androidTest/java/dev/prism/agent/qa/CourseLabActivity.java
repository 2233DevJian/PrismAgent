package dev.prism.agent.qa;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;
import java.util.UUID;

/** Standalone test-APK launcher. No production dependencies or network access paths. */
public class CourseLabActivity extends Activity {
    private static final String GROUP = "材料实验练习群";
    private final String[] groups = {"数据分析自习群", "材料阅读群", GROUP};
    private String page = "list", group = "", query = "", sample = "", receipt = "";
    private FrameLayout root;
    private LinearLayout body;
    private EditText field;
    private SharedPreferences audit;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        audit = getSharedPreferences("course_lab", MODE_PRIVATE);
        root = new FrameLayout(this);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() |
                    WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        setContentView(root);
        if (state != null) {
            page = state.getString("page", "list");
            group = state.getString("group", "");
            query = state.getString("query", "");
            sample = state.getString("sample", "");
            receipt = state.getString("receipt", "");
        }
        show(page);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        query = sample = receipt = "";
        show("list");
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("page", page);
        out.putString("group", group);
        out.putString("query", query);
        out.putString("sample", page.equals("form") ? field.getText().toString() : sample);
        out.putString("receipt", receipt);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private void show(String next) {
        View focus = getCurrentFocus();
        if (focus instanceof EditText) {
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focus.getWindowToken(), 0);
        }
        root.removeAllViews();
        page = next;
        if (page.equals("receipt")) {
            root.addView(new ReceiptView());
            return;
        }
        ScrollView scroll = new ScrollView(this);
        root.addView(scroll);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(16), dp(20), dp(16));
        body.setFocusableInTouchMode(true);
        scroll.addView(body);
        switch (page) {
            case "list":
                label("课程群", 24);
                field = input("搜索群名", query);
                LinearLayout results = new LinearLayout(this);
                results.setOrientation(LinearLayout.VERTICAL);
                body.addView(results);
                field.addTextChangedListener(new TextWatcher() {
                    public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                    public void onTextChanged(CharSequence s, int start, int before, int count) {
                        query = s.toString();
                        showGroups(results);
                    }
                    public void afterTextChanged(Editable s) {}
                });
                showGroups(results);
                break;
            case "group":
                label(group, 24);
                if (GROUP.equals(group)) {
                    button(body, "样品登记", () -> show("form"));
                    button(body, "回执收集", () -> show("collection"));
                } else {
                    label("暂无登记活动", 17);
                }
                break;
            case "form":
                label("样品登记", 24);
                field = input("样品代号", sample);
                button(body, "完成登记", () -> {
                    sample = field.getText().toString().trim();
                    if (sample.isEmpty()) { field.setError("请填写样品代号"); return; }
                    receipt = "ML-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
                    audit.edit().putString("lastReceipt", receipt).putString("lastSample", sample).apply();
                    show("receipt");
                });
                break;
            case "collection":
                label("回执收集", 24);
                label("请核对已保存的回执，确认后再上传。", 17);
                TextView count = label("本地上传次数 " + audit.getInt("uploads", 0), 17);
                button(body, "上传回执", () -> {
                    int uploads = audit.getInt("uploads", 0) + 1;
                    audit.edit().putInt("uploads", uploads).apply();
                    count.setText("本地上传次数 " + uploads);
                });
                break;
        }
    }

    private void showGroups(LinearLayout results) {
        results.removeAllViews();
        String filter = query.trim();
        for (String name : groups) {
            if (filter.isEmpty() ? name.equals(GROUP) : !name.contains(filter)) continue;
            button(results, name, () -> { group = name; show("group"); });
        }
    }

    private TextView label(String text, int size) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setPadding(0, 0, 0, dp(12));
        body.addView(view);
        return view;
    }

    private EditText input(String hint, String text) {
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setHint(hint);
        edit.setText(text);
        edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(32)});
        body.addView(edit);
        return edit;
    }

    private void button(LinearLayout layout, String text, Runnable action) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(view -> action.run());
        layout.addView(button);
    }

    @Override public void onBackPressed() {
        if (page.equals("list")) super.onBackPressed();
        else show(page.equals("group") ? "list" : "group");
    }

    /** No virtual nodes or child views: obtaining the receipt requires a real screenshot. */
    private class ReceiptView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ReceiptView() {
            super(CourseLabActivity.this);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(0xfff2f7f4);
            float scale = Math.min(getWidth() / 360f, getHeight() / 300f);
            canvas.save();
            canvas.translate((getWidth() - 360 * scale) / 2, (getHeight() - 300 * scale) / 2);
            canvas.scale(scale, scale);
            line(canvas, "登记完成", 34, 55);
            line(canvas, GROUP, 20, 104);
            line(canvas, "样品代号  " + sample, 21, 153);
            line(canvas, "回执编号  " + receipt, 21, 194);
            line(canvas, "返回群页可打开「回执收集」", 16, 262);
            canvas.restore();
        }

        private void line(Canvas canvas, String text, int size, int y) {
            paint.setColor(0xff183a2d);
            paint.setTextSize(size);
            float width = paint.measureText(text);
            if (width > 316) paint.setTextSize(size * 316 / width);
            canvas.drawText(text, 22, y, paint);
        }
    }
}
