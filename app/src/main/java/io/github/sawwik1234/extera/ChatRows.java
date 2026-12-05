package io.github.sawwik1234.extera;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.text.DateFormat;
import java.util.*;
import org.json.JSONObject;

/** Rows grow with their content, including large messages and system font sizes. */
final class ChatRows extends BaseAdapter {
  private final List<JSONObject> items;
  private final boolean conversation;
  private final DateFormat date =
      DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);

  ChatRows(Collection<JSONObject> items, boolean conversation) {
    this.items = new ArrayList<>(items);
    this.conversation = conversation;
  }

  public int getCount() {
    return items.size();
  }

  public JSONObject getItem(int position) {
    return items.get(position);
  }

  public long getItemId(int position) {
    return getItem(position).optLong("id");
  }

  public boolean hasStableIds() {
    return true;
  }

  private static int dp(Context context, int value) {
    return Math.round(context.getResources().getDisplayMetrics().density * value);
  }

  public View getView(int position, View recycled, ViewGroup parent) {
    Context c = parent.getContext();
    Holder row;
    if (recycled == null) {
      row = new Holder(c);
      recycled = row.frame;
      recycled.setTag(row);
    } else row = (Holder) recycled.getTag();
    JSONObject m = items.get(position);
    int pad = dp(c, 12);
    if (!conversation) {
      row.align(Gravity.START);
      row.header.setTextSize(17);
      row.header.setText(m.optString("name"));
      row.body.setTextSize(14);
      row.body.setMaxLines(2);
      row.body.setEllipsize(TextUtils.TruncateAt.END);
      row.body.setText(m.optString("preview"));
      row.body.setVisibility(row.body.length() == 0 ? View.GONE : View.VISIBLE);
    } else {
      boolean outgoing = m.optBoolean("out");
      row.align(outgoing ? Gravity.END : Gravity.START);
      String sender = outgoing ? "Вы" : m.optString("sender");
      String header =
          (sender.isEmpty() ? "" : sender + " · ")
              + date.format(new Date(m.optLong("time") * 1000L));
      if (!m.isNull("reply")) header += " · ответ #" + m.optInt("reply");
      row.header.setTextSize(12);
      row.header.setText(header);
      row.body.setTextSize(16);
      String body = m.optString("text");
      if (!m.isNull("file") && !m.optString("file").equals(body))
        body += "\n📎 " + m.optString("file");
      row.body.setText(body);
      float density = c.getResources().getDisplayMetrics().density;
      int width =
          parent.getWidth() > 0
              ? parent.getWidth()
              : c.getResources().getDisplayMetrics().widthPixels;
      row.body.setMaxWidth(Math.max((int) (120 * density), (int) (0.87 * width) - 2 * pad));
      TypedValue value = new TypedValue();
      c.getTheme().resolveAttribute(android.R.attr.colorAccent, value, true);
      GradientDrawable shape = new GradientDrawable();
      int tint = outgoing ? value.data : Color.GRAY;
      shape.setColor(
          Color.argb(outgoing ? 44 : 23, Color.red(tint), Color.green(tint), Color.blue(tint)));
      shape.setCornerRadius(dp(c, 14));
      row.box.setBackground(shape);
    }
    return recycled;
  }

  private static final class Holder {
    final FrameLayout frame;
    final LinearLayout box;
    final TextView header, body;

    void align(int gravity) {
      FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) box.getLayoutParams();
      params.gravity = gravity;
      box.setLayoutParams(params);
    }

    Holder(Context c) {
      frame = new FrameLayout(c);
      int x = dp(c, 12), y = dp(c, 8);
      frame.setPadding(0, dp(c, 3), 0, dp(c, 3));
      box = new LinearLayout(c);
      box.setOrientation(LinearLayout.VERTICAL);
      box.setPadding(x, y, x, y);
      header = new TextView(c);
      header.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
      body = new TextView(c);
      box.addView(header);
      box.addView(body);
      frame.addView(box, new FrameLayout.LayoutParams(-2, -2));
    }
  }
}
