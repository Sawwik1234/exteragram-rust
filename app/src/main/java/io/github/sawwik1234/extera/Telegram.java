package io.github.sawwik1234.extera;

import java.io.IOException;
import org.json.JSONException;
import org.json.JSONObject;

final class Telegram {
  static {
    System.loadLibrary("extera_drafts");
  }

  static native long revision();

  static native String cached(String dir, long chat) throws IOException;

  static native String request(String dir, String command) throws IOException;

  static JSONObject command(String op, Object... fields) {
    try {
      JSONObject json = new JSONObject().put("op", op);
      for (int i = 0; i < fields.length; i += 2) json.put((String) fields[i], fields[i + 1]);
      return json;
    } catch (JSONException e) {
      throw new IllegalArgumentException(e);
    }
  }

  static JSONObject call(String dir, JSONObject command) throws Exception {
    return new JSONObject(request(dir, command.toString()));
  }
}
