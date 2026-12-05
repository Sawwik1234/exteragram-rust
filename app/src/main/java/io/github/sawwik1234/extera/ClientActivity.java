package io.github.sawwik1234.extera;

import android.annotation.TargetApi;
import android.app.Activity;
import android.graphics.Insets;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toolbar;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/** Owns the system insets and navigation shared by both client screens. */
abstract class ClientActivity extends Activity {
  private FrameLayout body;
  private ModernBack modernBack;

  @Override
  public void setContentView(View content) {
    if (body == null) {
      LinearLayout window = new LinearLayout(this);
      window.setOrientation(LinearLayout.VERTICAL);
      Toolbar toolbar = new Toolbar(this);
      window.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));
      body = new FrameLayout(this);
      window.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
      if (Build.VERSION.SDK_INT >= 35) {
        getWindow().setDecorFitsSystemWindows(false);
        window.setOnApplyWindowInsetsListener(
            (view, insets) -> {
              int types =
                  WindowInsets.Type.systemBars()
                      | WindowInsets.Type.displayCutout()
                      | WindowInsets.Type.ime();
              Insets safe = insets.getInsets(types);
              view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
              return WindowInsets.CONSUMED;
            });
      }
      super.setContentView(window);
      setActionBar(toolbar);
      window.requestApplyInsets();
    }
    body.removeAllViews();
    body.addView(content);
  }

  protected boolean interceptBack() {
    return false;
  }

  protected void navigateBack() {}

  @SuppressWarnings("deprecation")
  @Override
  public void onBackPressed() {
    if (interceptBack()) navigateBack();
    else super.onBackPressed();
  }

  protected final void updateBackHandler() {
    if (Build.VERSION.SDK_INT >= 33) {
      if (modernBack == null) modernBack = new ModernBack();
      modernBack.setEnabled(this, interceptBack());
    }
  }

  @Override
  protected void onDestroy() {
    if (Build.VERSION.SDK_INT >= 33 && modernBack != null) modernBack.setEnabled(this, false);
    super.onDestroy();
  }

  @TargetApi(33)
  private static final class ModernBack {
    private OnBackInvokedCallback callback;

    void setEnabled(ClientActivity host, boolean enabled) {
      if (enabled && callback == null) {
        callback = host::navigateBack;
        host.getOnBackInvokedDispatcher()
            .registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
      } else if (!enabled && callback != null) {
        host.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(callback);
        callback = null;
      }
    }
  }
}
