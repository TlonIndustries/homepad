package app.homepad;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

final class HomeViews {
    static final int ORANGE = 0xffff9051, BROWN = 0xff291a13, DECK = 0xff101115, KEY = 0xff28292f;
    final int ink, muted, card, line, signal, spot;
    private final Activity activity;
    private final Typeface face;

    HomeViews(Activity activity) {
        this.activity = activity;
        face = activity.getResources().getFont(R.font.manrope);
        ink = activity.getColor(R.color.ink);
        muted = activity.getColor(R.color.muted);
        card = activity.getColor(R.color.card);
        line = activity.getColor(R.color.line);
        signal = activity.getColor(R.color.signal);
        spot = activity.getColor(R.color.spot);
    }

    int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    GradientDrawable round(int color, int radius, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    void pad(View view, int horizontal, int vertical) {
        view.setPadding(dp(horizontal), dp(vertical), dp(horizontal), dp(vertical));
    }

    LinearLayout line(boolean horizontal) {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(horizontal ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        if (horizontal) layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    void stack(LinearLayout parent, View view, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    void flex(LinearLayout row, View view, int start) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1);
        params.setMarginStart(dp(start));
        row.addView(view, params);
    }

    private void style(TextView text, String label, int size, int weight, int color) {
        text.setText(label);
        text.setTextSize(size);
        text.setTextColor(color);
        text.setTypeface(Typeface.create(face, weight, false));
        text.setLetterSpacing(size >= 22 ? -0.045f : 0);
        text.setIncludeFontPadding(false);
    }

    TextView text(String label, int size, int weight, int color) {
        TextView text = new TextView(activity);
        style(text, label, size, weight, color);
        return text;
    }

    Button button(String label, int background, int foreground, Runnable action) {
        Button button = new Button(activity);
        button.setAllCaps(false);
        button.setStateListAnimator(null);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setLayoutParams(new ViewGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40ff9051),
                round(background, 24, background == card ? line : 0), null));
        style(button, label, 15, 800, foreground);
        pad(button, 14, 10);
        if (action == null) {
            button.setEnabled(false);
            button.setAlpha(0.45f);
        } else button.setOnClickListener(view -> action.run());
        return button;
    }
}
