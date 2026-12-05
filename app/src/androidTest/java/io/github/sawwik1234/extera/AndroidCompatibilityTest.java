package io.github.sawwik1234.extera;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Insets;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class AndroidCompatibilityTest {
  @Test
  public void opensLauncherAndRendersTheToolbar() {
    try (ActivityScenario<MainActivity> app = ActivityScenario.launch(MainActivity.class)) {
      app.onActivity(
          activity -> {
            assertNotNull(activity.getActionBar());
            assertEquals(29, activity.getApplicationInfo().minSdkVersion);
            assertEquals(37, activity.getApplicationInfo().targetSdkVersion);
          });
    }
  }

  @Test
  public void nativeDraftSurvivesRestart() throws IOException {
    Context context = ApplicationProvider.getApplicationContext();
    File file = new File(context.getFilesDir(), "saved-draft.txt");
    byte[] previous = file.isFile() ? Files.readAllBytes(file.toPath()) : null;
    String sample = "Android " + Build.VERSION.SDK_INT + " · Привет 🦀";
    try {
      try (ActivityScenario<DraftActivity> first = ActivityScenario.launch(DraftActivity.class)) {
        first.onActivity(
            activity -> {
              EditText editor = activity.findViewById(1);
              editor.setText(sample);
              ViewGroup parent = (ViewGroup) editor.getParent();
              for (int i = 0; i < parent.getChildCount(); i++)
                if (parent.getChildAt(i) instanceof Button) {
                  parent.getChildAt(i).performClick();
                  return;
                }
              fail("Save button missing");
            });
      }
      try (ActivityScenario<DraftActivity> second = ActivityScenario.launch(DraftActivity.class)) {
        second.onActivity(
            activity -> {
              EditText editor = activity.findViewById(1);
              assertEquals(sample, editor.getText().toString());
            });
      }
    } finally {
      if (previous == null) Files.deleteIfExists(file.toPath());
      else Files.write(file.toPath(), previous);
    }
  }

  @Test
  public void edgeToEdgeReservesKeyboardAndSystemBars() {
    org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 35);
    try (ActivityScenario<DraftActivity> app = ActivityScenario.launch(DraftActivity.class)) {
      app.onActivity(
          activity -> {
            View host = ((ViewGroup) activity.findViewById(android.R.id.content)).getChildAt(0);
            WindowInsets bars =
                new WindowInsets.Builder()
                    .setInsets(WindowInsets.Type.systemBars(), Insets.of(0, 32, 0, 24))
                    .setInsets(WindowInsets.Type.displayCutout(), Insets.of(7, 0, 0, 0))
                    .build();
            WindowInsets keyboard =
                new WindowInsets.Builder(bars)
                    .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 260))
                    .build();
            host.dispatchApplyWindowInsets(keyboard);
            assertEquals(260, host.getPaddingBottom());
            assertEquals(32, host.getPaddingTop());
            assertEquals(7, host.getPaddingLeft());
            host.dispatchApplyWindowInsets(bars);
            assertEquals(24, host.getPaddingBottom());
          });
    }
  }
}
