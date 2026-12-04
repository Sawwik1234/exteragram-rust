package io.github.sawwik1234.extera;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.io.IOException;

public final class MainActivity extends Activity {
    static { System.loadLibrary("extera_drafts"); }

    private static native String loadDraft(String directory) throws IOException;
    private static native void saveDraft(String directory, String text) throws IOException;
    private EditText editor;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Избранное");
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);

        editor = new EditText(this);
        editor.setId(1); // Stable ID for Android's automatic view state restoration.
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        editor.setHint("Локальный черновик");
        layout.addView(editor, new LinearLayout.LayoutParams(-1, 0, 1));
        Button save = new Button(this);
        save.setText("Сохранить на устройстве");
        layout.addView(save);
        setContentView(layout);

        String directory = getFilesDir().getAbsolutePath();
        try {
            editor.setText(loadDraft(directory));
        } catch (IOException err) {
            save.setEnabled(false);
            editor.setEnabled(false);
            toast("Не удалось открыть сохранённый черновик");
        }
        save.setOnClickListener(v -> {
            try {
                saveDraft(directory, editor.getText().toString());
                toast("Черновик сохранён");
            } catch (IOException err) {
                toast("Не удалось сохранить черновик");
            }
        });
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
