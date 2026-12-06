package io.github.sawwik1234.extera;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

public final class PluginsActivity extends ClientActivity {
  static {
    System.loadLibrary("extera_drafts");
  }

  private static final ExecutorService DISK = Executors.newSingleThreadExecutor();
  private static native String nativeRequest(String directory, String command) throws IOException;
  private static final int PICK_PLUGIN = 1;
  private static final int LIMIT = 8 * 1024 * 1024;
  private final ArrayList<JSONObject> plugins = new ArrayList<>();
  private ArrayAdapter<String> rows;
  private Button pick;
  private ListView list;
  private TextView status;
  private Uri pendingUri;
  private volatile File staged;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    setTitle("Плагины");
    LinearLayout root = new LinearLayout(this);
    int pad = Math.round(16 * getResources().getDisplayMetrics().density);
    root.setPadding(pad, pad, pad, pad);
    root.setOrientation(LinearLayout.VERTICAL);
    pick = new Button(this);
    pick.setText("Добавить плагин");
    pick.setAllCaps(false);
    pick.setOnClickListener(v -> {
      Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
      intent.addCategory(Intent.CATEGORY_OPENABLE);
      intent.setType("*/*");
      startActivityForResult(intent, PICK_PLUGIN);
    });
    root.addView(pick);
    status = new TextView(this);
    status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
    root.addView(status);
    list = new ListView(this);
    rows = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
    list.setAdapter(rows);
    list.setOnItemClickListener((parent, v, position, id) -> details(plugins.get(position)));
    root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
    setContentView(root);
    String uri = state == null ? null : state.getString("pending");
    refresh(uri == null ? null : Uri.parse(uri));
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request == PICK_PLUGIN && result == RESULT_OK && data != null && data.getData() != null) {
      preview(data.getData());
    }
  }

  private JSONObject command(String op, Object... pairs) throws Exception {
    JSONObject cmd = new JSONObject().put("op", op);
    for (int i = 0; i < pairs.length; i += 2) cmd.put((String) pairs[i], pairs[i + 1]);
    return new JSONObject(nativeRequest(getFilesDir().getAbsolutePath(), cmd.toString()));
  }

  private interface Callback {
    void accept(JSONObject value) throws Exception;
  }

  private void work(Callable<JSONObject> task, Callback callback) {
    pick.setEnabled(false);
    list.setEnabled(false);
    status.setText("Загрузка…");
    DISK.execute(() -> {
      try {
        JSONObject value = task.call();
        runOnUiThread(() -> {
          if (isFinishing() || isDestroyed()) return;
          pick.setEnabled(true);
          list.setEnabled(true);
          try {
            callback.accept(value);
          } catch (Exception e) {
            failure(e);
          }
        });
      } catch (Exception e) {
        runOnUiThread(() -> {
          if (!isFinishing() && !isDestroyed()) failure(e);
        });
      }
    });
  }

  private void failure(Exception error) {
    discard();
    pick.setEnabled(true);
    list.setEnabled(true);
    status.setText(error.getMessage() == null ? "Не удалось открыть файл" : error.getMessage());
  }

  private void refresh(Uri restore) {
    work(() -> command("list"), value -> {
      JSONArray entries = value.getJSONArray("plugins");
      plugins.clear();
      rows.clear();
      for (int i = 0; i < entries.length(); i++) {
        JSONObject p = entries.getJSONObject(i);
        plugins.add(p);
        rows.add(p.getString("name") + " · " + p.getString("id"));
      }
      showStatus();
      if (restore != null) preview(restore);
    });
  }

  private void showStatus() {
    status.setText(plugins.isEmpty() ? "Сохранённых плагинов пока нет."
        : "Файлы сохранены на устройстве. Запуск Python пока недоступен.");
  }

  private JSONObject stage(Uri uri) throws Exception {
    File file = File.createTempFile("plugin-", ".tmp", getCacheDir());
    staged = file;
    try (InputStream input = getContentResolver().openInputStream(uri);
         FileOutputStream output = new FileOutputStream(file)) {
      if (input == null) throw new IOException("Не удалось открыть файл");
      int count, total = 0;
      byte[] buffer = new byte[16384];
      while ((count = input.read(buffer)) != -1) {
        total += count;
        if (total > LIMIT) throw new IOException("Файл больше 8 МиБ");
        output.write(buffer, 0, count);
      }
    }
    return command("preview", "path", file.getAbsolutePath());
  }

  private void preview(Uri uri) {
    pendingUri = uri;
    work(() -> stage(uri), result -> {
      JSONObject p = result.getJSONObject("plugin");
      JSONObject old = result.optJSONObject("previous");
      showStatus();
      String action = old == null ? "Сохранить" : "Заменить";
      String detail = description(p);
      if (old != null) detail += "\n\nУже сохранён: " + old.getString("name")
          + " · " + old.optString("version", "версия не указана");
      final File file = staged;
      AlertDialog dialog = new AlertDialog.Builder(this)
          .setTitle(p.getString("name"))
          .setMessage(detail + "\n\nКод плагина пока не запускается.")
          .setPositiveButton(action, (d, w) -> {
            pendingUri = null;
            work(() -> command("import", "path", file.getAbsolutePath(),
                    "expected", old == null ? JSONObject.NULL : old.getString("revision")),
                ignored -> { discard(); refresh(null); });
          })
          .setNegativeButton("Отмена", (d, w) -> discard())
          .create();
      dialog.setOnCancelListener(d -> discard());
      dialog.show();
    });
  }

  private static String description(JSONObject p) {
    StringBuilder s = new StringBuilder("ID: ").append(p.optString("id"));
    String[][] labels = {{"format", "Формат"}, {"version", "Версия"}, {"author", "Автор"},
        {"app_version", "exteraGram"}, {"sdk_version", "SDK"}, {"requirements", "Зависимости"}};
    for (String[] field : labels) {
      String value = p.optString(field[0]);
      if (!value.isEmpty()) s.append("\n").append(field[1]).append(": ").append(value);
    }
    String description = p.optString("description");
    if (!description.isEmpty()) s.append("\n\n").append(description);
    return s.toString();
  }

  private void details(JSONObject p) {
    new AlertDialog.Builder(this)
        .setTitle(p.optString("name"))
        .setMessage(description(p))
        .setNegativeButton("Закрыть", null)
        .setPositiveButton("Удалить", (dialog, button) ->
            new AlertDialog.Builder(this)
                .setTitle("Удалить «" + p.optString("name") + "»?")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Удалить", (d, w) -> work(
                    () -> command("remove", "id", p.getString("id"), "expected", p.getString("revision")),
                    ignored -> refresh(null)))
                .show())
        .show();
  }

  private void discard() {
    pendingUri = null;
    final File file = staged;
    staged = null;
    if (file != null) DISK.execute(file::delete);
  }

  @Override
  protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    if (pendingUri != null) out.putString("pending", pendingUri.toString());
  }

  @Override
  protected void onDestroy() {
    DISK.execute(() -> { File file = staged; if (file != null) file.delete(); });
    super.onDestroy();
  }
}
