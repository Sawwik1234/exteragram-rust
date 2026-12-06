package io.github.sawwik1234.extera;

import static io.github.sawwik1234.extera.Telegram.command;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class MainActivity extends ClientActivity {
  private static final int PICK = 10, SAVE = 11;
  private static final ExecutorService NETWORK = Executors.newSingleThreadExecutor();
  private static final ExecutorService DISK = Executors.newSingleThreadExecutor();
  private final Handler timer = new Handler(Looper.getMainLooper());
  private SharedPreferences settings, drafts;
  private String directory, page = "", stage = "", query = "", chatName = "", phone = "";
  private int operation, lastRead, generation, replyId, editId, fileId, forwardId;
  private long chatId, forwardFrom;
  private long revision, lastRefresh;
  private boolean automatic, mutation;
  private int pendingTransfer;
  private Uri pendingUri;
  private boolean busy, foreground, moreDialogs, moreHistory;
  private LinearLayout root;
  private TextView status, context;
  private ListView list;
  private EditText composer;
  private Button older, send, attach;
  private final LinkedHashMap<Long, JSONObject> dialogs = new LinkedHashMap<>();
  private final TreeMap<Integer, JSONObject> messages = new TreeMap<>();

  @Override
  public void onCreate(Bundle saved) {
    settings = getSharedPreferences("account", MODE_PRIVATE);
    String theme = settings.getString("theme", "system");
    boolean dark =
        "dark".equals(theme)
            || ("system".equals(theme) && (getResources().getConfiguration().uiMode & 48) == 32);
    setTheme(
        dark
            ? android.R.style.Theme_Material_NoActionBar
            : android.R.style.Theme_Material_Light_NoActionBar);
    super.onCreate(saved);
    String session = settings.getString("session", "");
    if (session.isEmpty()) {
      session = UUID.randomUUID().toString();
      settings.edit().putString("session", session).commit();
    }
    File dir = new File(getNoBackupFilesDir(), session);
    dir.mkdirs();
    directory = dir.getAbsolutePath();
    drafts = getSharedPreferences("compose-" + session, MODE_PRIVATE);
    if (saved != null) {
      chatId = saved.getLong("chat");
      chatName = saved.getString("name", "");
      replyId = saved.getInt("reply");
      fileId = saved.getInt("file");
      query = saved.getString("query", "");
    }
    if (saved != null && saved.getString("transferUri") != null) {
      pendingUri = Uri.parse(saved.getString("transferUri"));
      pendingTransfer = saved.getInt("transferType");
    }
    start();
  }

  private void start() {
    if (busy && "start".equals(page)) return;
    int key = settings.getInt("apiId", 0);
    if (key == 0) {
      setup();
      return;
    }
    screen("start", "exteraGram Rust");
    if (settings.getBoolean("knownSession", false))
      button(
          root,
          "Открыть без сети",
          v -> {
            stage = "offline";
            openDialogs();
          });
    button(root, "Подключиться", v -> start());
    button(root, "Локальный черновик", v -> localDraft());
    request(command("connect", "api_id", key), "Подключение…", this::authorization);
  }

  private void editApi() {
    request(command("reset_login"), "Настройки…", r -> setup());
  }

  private void setup() {
    screen("setup", "Подключение Telegram");
    label(
        root,
        "Введите API ID и API Hash своего приложения с my.telegram.org. Они сохраняются на этом"
            + " устройстве.");
    EditText id = field(root, "API ID", InputType.TYPE_CLASS_NUMBER);
    EditText hash =
        field(root, "API Hash", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    int existing = settings.getInt("apiId", 0);
    if (existing > 0) id.setText(Integer.toString(existing));
    hash.setText(settings.getString("apiHash", ""));
    button(
        root,
        "Подключиться",
        v -> {
          String h = hash.getText().toString().trim();
          int key;
          try {
            key = Integer.parseInt(id.getText().toString().trim());
          } catch (NumberFormatException e) {
            error("Проверьте API ID");
            return;
          }
          if (key <= 0 || !h.matches("[a-fA-F0-9]{32}")) {
            error("Проверьте API ID и API Hash");
            return;
          }
          settings.edit().putInt("apiId", key).putString("apiHash", h).apply();
          start();
        });
    button(root, "Локальный черновик", v -> localDraft());
  }

  private void authorization(JSONObject result) {
    stage = result.optString("stage");
    if ("ready".equals(stage)) {
      settings.edit().putBoolean("knownSession", true).apply();
      if (chatId != 0) openChat(chatId, chatName, true);
      else openDialogs();
      return;
    }
    settings.edit().remove("knownSession").apply();
    authScreen(stage);
  }

  private void authScreen(String step) {
    screen("auth", "Вход в Telegram");
    boolean number = step.equals("phone"), password = step.equals("password");
    String title =
        number ? "Номер телефона с кодом страны" : password ? "Облачный пароль" : "Код из Telegram";
    EditText input =
        field(
            root,
            title,
            number
                ? InputType.TYPE_CLASS_PHONE
                : password
                    ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                    : InputType.TYPE_CLASS_NUMBER);
    if (number) input.setText(phone);
    button(
        root,
        number ? "Получить код" : "Войти",
        v -> {
          String value = input.getText().toString();
          if (value.isEmpty()) {
            error("Заполните поле");
            return;
          }
          JSONObject action;
          if (number) {
            phone = value;
            action =
                command("phone", "number", value, "api_hash", settings.getString("apiHash", ""));
          } else action = command(step, step, value);
          request(action, "Проверка…", this::authorization);
        });
    if (!number) button(root, "Запросить новый код", v -> authScreen("phone"));
    button(root, "Локальный черновик", v -> localDraft());
  }

  private void openDialogs() {
    moreDialogs = false;
    saveComposer();
    chatId = 0;
    query = "";
    replyId = editId = 0;
    screen("dialogs", offline() ? "Чаты · без сети" : forwardId == 0 ? "Чаты" : "Переслать в чат");
    list = new ListView(this);
    root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
    list.setOnItemClickListener(
        (parent, view, index, id) -> {
          JSONObject row = new ArrayList<>(dialogs.values()).get(index);
          chooseChat(row.optLong("id"), row.optString("name"));
        });
    older = button(root, "Ещё чаты", v -> loadDialogs(false));
    dialogs.clear();
    renderDialogs();
    loadDialogs(true);
  }

  private void loadDialogs(boolean restart) {
    loadDialogs(restart, false);
  }

  private void loadDialogs(boolean restart, boolean quiet) {
    request(
        command("dialogs", "restart", restart),
        quiet ? "" : "Загрузка чатов…",
        r -> {
          if (restart) dialogs.clear();
          JSONArray rows = r.optJSONArray("items");
          for (int i = 0; i < rows.length(); i++) {
            JSONObject obj = rows.getJSONObject(i);
            dialogs.put(obj.getLong("id"), obj);
          }
          moreDialogs = r.getBoolean("more");
          renderDialogs();
          if (dialogs.isEmpty()) status.setText("Чатов пока нет");
        });
  }

  private void renderDialogs() {
    list.setAdapter(new ChatRows(dialogs.values(), false));
    older.setVisibility(moreDialogs ? View.VISIBLE : View.GONE);
  }

  private void chooseChat(long id, String name) {
    if (forwardId == 0) {
      openChat(id, name, false);
      return;
    }
    new AlertDialog.Builder(this)
        .setMessage("Переслать сообщение в «" + name + "»?")
        .setNegativeButton("Отмена", null)
        .setPositiveButton(
            "Переслать",
            (d, w) ->
                request(
                    command("forward", "chat", forwardFrom, "id", forwardId, "to", id),
                    "Пересылка…",
                    r -> {
                      forwardId = 0;
                      openChat(id, name, false);
                    }))
        .show();
  }

  private void openChat(long id, String name, boolean restoring) {
    if (!restoring) {
      saveComposer();
      replyId = editId = 0;
      query = "";
    }
    chatId = id;
    chatName = name;
    screen("chat", offline() ? name + " · без сети" : name);
    older = button(root, "Предыдущие сообщения", v -> loadHistory(true, false));
    older.setVisibility(View.GONE);
    list = new ListView(this);
    list.setStackFromBottom(true);
    list.setDivider(null);
    root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
    context = label(root, "");
    context.setOnClickListener(v -> clearInputMode());
    composer =
        field(
            root,
            "Сообщение",
            InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
    composer.setMaxLines(5);
    composer.setText(drafts.getString(Long.toString(id), ""));
    LinearLayout row = new LinearLayout(this);
    root.addView(row);
    attach = button(row, "Файл", v -> pickFile());
    send = button(row, "Отправить", v -> sendText());
    lastRead = 0;
    if (offline()) {
      row.setVisibility(View.GONE);
      composer.setVisibility(View.GONE);
    }
    messages.clear();
    moreHistory = false;
    modeLabel();
    renderMessages(false, 0);
    list.setOnItemLongClickListener(
        (p, v, index, itemId) -> {
          JSONObject msg = new ArrayList<>(messages.values()).get(index);
          messageMenu(msg);
          return true;
        });
    loadHistory(false, false);
  }

  private void loadHistory(boolean previous, boolean quiet) {
    int before = previous && !messages.isEmpty() ? messages.firstKey() : 0;
    boolean atBottom = list.getCount() == 0 || list.getLastVisiblePosition() >= list.getCount() - 1;
    int anchor = firstVisibleId();
    int top = list.getChildCount() > 0 ? list.getChildAt(0).getTop() : 0;
    request(
        command("history", "chat", chatId, "before", before, "query", query),
        quiet ? "" : "Загрузка сообщений…",
        r -> {
          JSONArray rows = r.getJSONArray("items");
          boolean more = r.getBoolean("more");
          if (!previous) {
            if (rows.length() == 0 || !more) {
              messages.clear();
              moreHistory = false;
            } else {
              int floor = rows.getJSONObject(rows.length() - 1).getInt("id");
              if (messages.isEmpty() || floor <= messages.firstKey()) moreHistory = true;
              messages.tailMap(floor, true).clear();
            }
          } else moreHistory = more;
          for (int i = 0; i < rows.length(); i++) {
            JSONObject msg = rows.getJSONObject(i);
            messages.put(msg.getInt("id"), msg);
          }
          renderMessages(!previous && atBottom, anchor);
          if ((previous || !atBottom) && anchor != 0)
            list.setSelectionFromTop(messages.headMap(anchor).size(), top);
          if (messages.isEmpty())
            status.setText(query.isEmpty() ? "Сообщений пока нет" : "Совпадений нет");
          if (pendingUri != null && foreground) {
            completeTransfer();
            return;
          }
          if (!offline()
              && !previous
              && atBottom
              && query.isEmpty()
              && foreground
              && !messages.isEmpty()
              && lastRead < messages.lastKey()) {
            int newest = messages.lastKey();
            request(command("read", "chat", chatId), "", ignored -> lastRead = newest);
          }
        });
  }

  private int firstVisibleId() {
    int first = list.getFirstVisiblePosition();
    return first >= 0 && first < messages.size()
        ? new ArrayList<>(messages.keySet()).get(first)
        : 0;
  }

  private void renderMessages(boolean bottom, int anchor) {
    list.setAdapter(new ChatRows(messages.values(), true));
    if (bottom && !messages.isEmpty()) list.setSelection(messages.size() - 1);
    else if (anchor != 0) list.setSelection(messages.headMap(anchor).size());
    older.setVisibility(moreHistory ? View.VISIBLE : View.GONE);
  }

  private void messageMenu(JSONObject m) {
    if (busy || offline()) return;
    int id = m.optInt("id");
    List<String> choices = new ArrayList<>(Arrays.asList("Ответить", "Переслать", "Копировать"));
    if (m.optBoolean("restricted")) {
      choices.remove("Копировать");
      choices.remove("Переслать");
    }
    if (!m.isNull("file") && !m.optBoolean("restricted")) choices.add("Сохранить вложение");
    if (m.optBoolean("out") && m.isNull("file") && !m.optString("body").isEmpty())
      choices.add("Редактировать");
    choices.add("Удалить");
    new AlertDialog.Builder(this)
        .setItems(
            choices.toArray(new String[0]),
            (d, n) -> {
              switch (choices.get(n)) {
                case "Ответить":
                  clearInputMode();
                  replyId = id;
                  modeLabel();
                  composer.requestFocus();
                  break;
                case "Переслать":
                  forwardId = id;
                  forwardFrom = chatId;
                  openDialogs();
                  break;
                case "Копировать":
                  android.content.ClipboardManager cb =
                      (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                  cb.setPrimaryClip(
                      android.content.ClipData.newPlainText("Сообщение", m.optString("text")));
                  break;
                case "Сохранить вложение":
                  fileId = id;
                  Intent intent =
                      new Intent(Intent.ACTION_CREATE_DOCUMENT)
                          .setType("application/octet-stream")
                          .addCategory(Intent.CATEGORY_OPENABLE)
                          .putExtra(Intent.EXTRA_TITLE, new File(m.optString("file")).getName());
                  startActivityForResult(intent, SAVE);
                  break;
                case "Редактировать":
                  saveComposer();
                  editId = id;
                  replyId = 0;
                  composer.setText(m.optString("body"));
                  modeLabel();
                  break;
                case "Удалить":
                  new AlertDialog.Builder(this)
                      .setMessage("Удалить это сообщение для участников чата?")
                      .setNegativeButton("Отмена", null)
                      .setPositiveButton(
                          "Удалить",
                          (dialog, w) ->
                              request(
                                  command("delete", "chat", chatId, "id", id),
                                  "Удаление…",
                                  r -> {
                                    messages.remove(id);
                                    renderMessages(false, 0);
                                    loadHistory(false, false);
                                  }))
                      .show();
                  break;
              }
            })
        .show();
  }

  private void sendText() {
    String body = composer.getText().toString();
    if (body.trim().isEmpty()) {
      error("Введите сообщение");
      return;
    }
    boolean editing = editId != 0;
    JSONObject cmd =
        editing
            ? command("edit", "chat", chatId, "id", editId, "text", body)
            : command("send", "chat", chatId, "text", body, "reply", replyId == 0 ? null : replyId);
    request(
        cmd,
        editing ? "Сохранение…" : "Отправка…",
        r -> {
          if (editing) clearInputMode();
          else {
            composer.setText("");
            replyId = 0;
            saveComposer();
            modeLabel();
          }
          loadHistory(false, false);
        });
  }

  private void modeLabel() {
    String text =
        editId != 0
            ? "Редактирование · отменить"
            : replyId != 0 ? "Ответ на #" + replyId + " · отменить" : "";
    context.setText(text);
    context.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    send.setText(editId != 0 ? "Сохранить" : "Отправить");
    attach.setVisibility(editId != 0 ? View.GONE : View.VISIBLE);
  }

  private void clearInputMode() {
    if (editId != 0) composer.setText(drafts.getString(Long.toString(chatId), ""));
    editId = replyId = 0;
    modeLabel();
  }

  private void saveComposer() {
    if (offline()) return;
    if ("chat".equals(page) && chatId != 0 && composer != null && editId == 0)
      drafts.edit().putString(Long.toString(chatId), composer.getText().toString()).apply();
  }

  private void pickFile() {
    startActivityForResult(
        new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .setType("*/*")
            .addCategory(Intent.CATEGORY_OPENABLE),
        PICK);
  }

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (resultCode != RESULT_OK || data == null || data.getData() == null || chatId == 0) return;
    if (requestCode != PICK && requestCode != SAVE) return;
    pendingUri = data.getData();
    pendingTransfer = requestCode;
    if ("chat".equals(page) && !busy) completeTransfer();
  }

  private void completeTransfer() {
    final Uri uri = pendingUri;
    final int requestCode = pendingTransfer;
    pendingUri = null;
    long target = chatId;
    int reply = replyId, downloadId = fileId;
    String dir = directory;
    String caption =
        composer == null
            ? drafts.getString(Long.toString(target), "")
            : composer.getText().toString();
    work(
        "Передача файла…",
        () -> {
          File tmp = File.createTempFile("transfer-", ".tmp", getCacheDir());
          try {
            if (requestCode == PICK) {
              String name = "file";
              try (Cursor c =
                  getContentResolver()
                      .query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst() && !c.isNull(0)) name = c.getString(0);
              }
              try (InputStream in = getContentResolver().openInputStream(uri);
                  OutputStream out = new FileOutputStream(tmp)) {
                copy(in, out);
              }
              return Telegram.call(
                  dir,
                  command(
                      "upload",
                      "path",
                      tmp.getAbsolutePath(),
                      "name",
                      name,
                      "chat",
                      target,
                      "reply",
                      reply == 0 ? null : reply,
                      "caption",
                      caption));
            }
            JSONObject result =
                Telegram.call(
                    dir,
                    command(
                        "download",
                        "path",
                        tmp.getAbsolutePath(),
                        "chat",
                        target,
                        "id",
                        downloadId));
            try (InputStream in = new FileInputStream(tmp);
                OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
              copy(in, out);
            }
            return result;
          } finally {
            tmp.delete();
          }
        },
        r -> {
          if (requestCode == PICK && composer != null) {
            composer.setText("");
            replyId = 0;
            saveComposer();
            modeLabel();
            loadHistory(false, false);
          } else Toast.makeText(this, "Файл сохранён", Toast.LENGTH_SHORT).show();
        });
  }

  private static void copy(InputStream in, OutputStream out) throws IOException {
    if (in == null || out == null) throw new IOException("Не удалось открыть файл");
    byte[] buffer = new byte[65536];
    int n;
    while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
  }

  @Override
  public boolean onCreateOptionsMenu(Menu menu) {
    if (offline()) menu.add("Подключиться к Telegram");
    if (page.equals("dialogs") && !offline()) {
      menu.add("Избранное");
      menu.add("Открыть по @имени");
      menu.add("Обновить");
    }
    if (page.equals("chat") && !offline()) {
      menu.add("Поиск по чату");
      if (!query.isEmpty()) menu.add("Сбросить поиск");
      menu.add("Обновить");
    }
    if (page.equals("auth") || page.equals("start")) menu.add("Параметры API");
    menu.add("Локальный черновик");
    menu.add("Плагины");
    menu.add("Тема");
    if (stage.equals("ready")) menu.add("Выйти из аккаунта");
    return true;
  }

  @Override
  public boolean onOptionsItemSelected(MenuItem item) {
    if ("Плагины".contentEquals(item.getTitle())) {
      startActivity(new Intent(this, PluginsActivity.class));
      return true;
    }
    if (busy) return true;
    String name = item.getTitle().toString();
    switch (name) {
      case "Подключиться к Telegram":
        stage = "";
        start();
        break;
      case "Избранное":
        request(
            command("saved"), "Загрузка…", r -> chooseChat(r.getLong("id"), r.getString("name")));
        break;
      case "Параметры API":
        editApi();
        break;
      case "Открыть по @имени":
        prompt(
            "Имя пользователя",
            "@",
            v ->
                request(
                    command("resolve", "username", v),
                    "Поиск…",
                    r -> chooseChat(r.getLong("id"), r.getString("name"))));
        break;
      case "Поиск по чату":
        prompt("Поиск по чату", query, this::search);
        break;
      case "Сбросить поиск":
        search("");
        break;
      case "Обновить":
        if (page.equals("chat")) loadHistory(false, false);
        else loadDialogs(true);
        break;
      case "Локальный черновик":
        localDraft();
        break;
      case "Тема":
        String[] themes = {"system", "light", "dark"};
        new AlertDialog.Builder(this)
            .setTitle("Тема")
            .setItems(
                new String[] {"Как в системе", "Светлая", "Тёмная"},
                (d, i) -> {
                  settings.edit().putString("theme", themes[i]).apply();
                  recreate();
                })
            .show();
        break;
      case "Выйти из аккаунта":
        new AlertDialog.Builder(this)
            .setMessage("Завершить сеанс на этом устройстве?")
            .setNegativeButton("Отмена", null)
            .setPositiveButton(
                "Выйти",
                (d, w) ->
                    request(
                        command("logout"),
                        "Выход…",
                        r -> {
                          drafts.edit().clear().commit();
                          settings.edit().remove("session").remove("knownSession").commit();
                          File sessionDir = new File(directory);
                          NETWORK.execute(() -> eraseSession(sessionDir));
                          chatId = 0;
                          stage = "";
                          page = "";
                          finish();
                          startActivity(new Intent(this, MainActivity.class));
                        }))
            .show();
        break;
      default:
        return super.onOptionsItemSelected(item);
    }
    return true;
  }

  private static void eraseSession(File dir) {
    File[] files = dir.listFiles();
    if (files != null) for (File f : files) f.delete();
    dir.delete();
  }

  private void search(String value) {
    query = value.trim();
    messages.clear();
    moreHistory = false;
    renderMessages(false, 0);
    older.setVisibility(View.GONE);
    setTitle(query.isEmpty() ? chatName : "Поиск · " + chatName);
    invalidateOptionsMenu();
    loadHistory(false, false);
  }

  private interface TextAction {
    void run(String value);
  }

  private void prompt(String title, String initial, TextAction action) {
    EditText input = new EditText(this);
    input.setSingleLine(true);
    input.setText(initial);
    input.setSelection(initial.length());
    new AlertDialog.Builder(this)
        .setTitle(title)
        .setView(input)
        .setNegativeButton("Отмена", null)
        .setPositiveButton("Найти", (d, w) -> action.run(input.getText().toString()))
        .show();
  }

  @Override
  protected boolean interceptBack() {
    return mutation || page.equals("chat") || (page.equals("dialogs") && forwardId != 0);
  }

  @Override
  protected void navigateBack() {
    if (mutation) {
      error("Дождитесь завершения операции");
      return;
    }
    if (page.equals("chat")) {
      if (editId != 0 || replyId != 0) clearInputMode();
      else if (!query.isEmpty()) search("");
      else openDialogs();
    } else if (page.equals("dialogs") && forwardId != 0) {
      forwardId = 0;
      openDialogs();
    }
  }

  @Override
  protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    saveComposer();
    out.putLong("chat", chatId);
    out.putString("name", chatName);
    out.putInt("reply", replyId);
    if (pendingUri != null) {
      out.putString("transferUri", pendingUri.toString());
      out.putInt("transferType", pendingTransfer);
    }
    out.putInt("file", fileId);
    out.putString("query", query);
  }

  @Override
  protected void onResume() {
    super.onResume();
    foreground = true;
    timer.postDelayed(refresh, 2500);
  }

  @Override
  protected void onPause() {
    foreground = false;
    timer.removeCallbacks(refresh);
    saveComposer();
    super.onPause();
  }

  private final Runnable refresh =
      new Runnable() {
        public void run() {
          if (!foreground) return;
          if (!busy && !automatic && stage.equals("ready")) {
            long current = Telegram.revision(), now = SystemClock.elapsedRealtime();
            if (current != revision || now - lastRefresh > 60000) {
              revision = current;
              lastRefresh = now;
              if (page.equals("chat") && query.isEmpty()) loadHistory(false, true);
              else if (page.equals("dialogs")
                  && dialogs.size() <= 40
                  && list.getFirstVisiblePosition() == 0) loadDialogs(true, true);
            }
          }
          timer.postDelayed(this, 2500);
        }
      };

  private void localDraft() {
    startActivity(new Intent(this, DraftActivity.class));
  }

  private interface Reply {
    void done(JSONObject value) throws Exception;
  }

  private boolean offline() {
    return "offline".equals(stage);
  }

  private void request(JSONObject cmd, String progress, Reply reply) {
    String dir = directory;
    if (offline()) {
      String op = cmd.optString("op");
      if (!op.equals("dialogs") && !op.equals("history")) return;
      long id = cmd.optLong("chat", 0);
      work(progress, () -> new JSONObject(Telegram.cached(dir, id)), reply);
    } else work(progress, () -> Telegram.call(dir, cmd), reply);
  }

  private void work(String progress, Callable<JSONObject> task, Reply reply) {
    boolean silent = progress.isEmpty();
    if (busy || (silent && automatic)) {
      if (!silent) error("Дождитесь завершения операции");
      return;
    }
    int version = generation, serial = ++operation;
    automatic = silent;
    busy = !silent;
    boolean mutating =
        progress.equals("Отправка…")
            || progress.equals("Сохранение…")
            || progress.equals("Передача файла…");
    mutation =
        mutating
            || progress.equals("Выход…")
            || progress.equals("Удаление…")
            || progress.equals("Пересылка…");
    updateBackHandler();
    if (mutating && composer != null) composer.setEnabled(false);
    if (!progress.isEmpty()) status.setText(progress);
    (offline() ? DISK : NETWORK)
        .execute(
            () -> {
              JSONObject value = null;
              Exception failure = null;
              try {
                value = task.call();
              } catch (Exception e) {
                failure = e;
              }
              JSONObject result = value;
              Exception problem = failure;
              runOnUiThread(
                  () -> {
                    if (isFinishing()
                        || isDestroyed()
                        || version != generation
                        || serial != operation) return;
                    busy = false;
                    automatic = false;
                    mutation = false;
                    updateBackHandler();
                    if (mutating && composer != null) composer.setEnabled(true);
                    if (problem != null) {
                      error(problem.getMessage());
                      return;
                    }
                    status.setText("");
                    try {
                      reply.done(result);
                    } catch (Exception e) {
                      error(e.getMessage());
                    }
                  });
            });
  }

  private void screen(String target, String title) {
    generation++;
    busy = false;
    automatic = false;
    mutation = false;
    page = target;
    composer = null;
    setTitle(title);
    root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    int pad = Math.round(12 * getResources().getDisplayMetrics().density);
    root.setPadding(pad, pad, pad, pad);
    root.setFocusableInTouchMode(true);
    status = label(root, "");
    status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    setContentView(root);
    updateBackHandler();
    invalidateOptionsMenu();
  }

  private void error(String msg) {
    status.setText(msg == null || msg.isEmpty() ? "Не удалось выполнить запрос" : msg);
  }

  private Button button(LinearLayout host, String title, View.OnClickListener action) {
    Button b = new Button(this);
    b.setText(title);
    b.setAllCaps(false);
    b.setOnClickListener(action);
    host.addView(b);
    return b;
  }

  private TextView label(LinearLayout host, String text) {
    TextView v = new TextView(this);
    v.setText(text);
    host.addView(v);
    return v;
  }

  private EditText field(LinearLayout host, String hint, int type) {
    EditText f = new EditText(this);
    f.setHint(hint);
    f.setInputType(type);
    f.setSaveEnabled(false);
    host.addView(f);
    return f;
  }
}
