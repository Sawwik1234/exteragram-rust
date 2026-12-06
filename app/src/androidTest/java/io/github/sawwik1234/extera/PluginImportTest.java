package io.github.sawwik1234.extera;

import static org.junit.Assert.*;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class PluginImportTest {
  private static final long TIMEOUT = 10000;

  @Test
  public void previewsSavesReopensAndDeletesPython() throws Exception {
    importAndRemove(false);
  }

  @Test
  public void previewsSavesReopensAndDeletesElyx() throws Exception {
    importAndRemove(true);
  }

  private void importAndRemove(boolean archive) throws Exception {
    Context context = ApplicationProvider.getApplicationContext();
    File file = File.createTempFile("example-", archive ? ".elyx" : ".plugin", context.getCacheDir());
    String id = "example" + Long.toHexString(System.nanoTime());
    String title = "Пример · " + id;
    String source = "__id__ = '" + id + "'\n__name__ = 'Пример'\n__author__ = 'local-test'\n";
    if (archive) {
      try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file.toPath()))) {
        zip.putNextEntry(new ZipEntry("metainfo.yml"));
        String metadata = "id: " + id + "\nname: Пример\nauthor: local-test\n";
        zip.write(metadata.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    } else {
      Files.write(file.toPath(), source.getBytes(StandardCharsets.UTF_8));
    }
    UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
    try (ActivityScenario<PluginsActivity> screen = ActivityScenario.launch(PluginsActivity.class)) {
      assertTrue(device.wait(Until.hasObject(By.clazz("android.widget.Button").enabled(true)), TIMEOUT));
      screen.onActivity(a -> a.onActivityResult(1, Activity.RESULT_OK,
          new Intent().setData(Uri.fromFile(file))));
      assertTrue(device.wait(Until.hasObject(By.textContains("local-test")), TIMEOUT));
      clickPositive(device);
      assertTrue(device.wait(Until.hasObject(By.text(title)), TIMEOUT));
      screen.recreate();
      UiObject2 row = device.wait(Until.findObject(By.text(title)), TIMEOUT);
      assertNotNull(row);
      row.click();
      assertTrue(device.wait(Until.hasObject(By.textContains("local-test")), TIMEOUT));
      clickPositive(device);
      assertTrue(device.wait(Until.hasObject(By.text("Удалить «Пример»?")), TIMEOUT));
      clickPositive(device);
      assertTrue(device.wait(Until.gone(By.text(title)), TIMEOUT));
      screen.recreate();
      assertTrue(device.wait(Until.hasObject(By.clazz("android.widget.Button").enabled(true)), TIMEOUT));
      assertNull(device.findObject(By.text(title)));
    } finally {
      Files.deleteIfExists(file.toPath());
    }
  }

  private static void clickPositive(UiDevice device) {
    UiObject2 button = device.wait(Until.findObject(By.res("android", "button1")), TIMEOUT);
    assertNotNull(button);
    button.click();
  }
}
