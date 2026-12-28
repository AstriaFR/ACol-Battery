package cn.astriafr.acobattery;

import android.app.AlertDialog;
import android.content.Context;
import android.util.TypedValue;
import android.view.Window;
import android.widget.Button;
import android.widget.TextView;

/** Size only the caption. The surrounding control keeps its layout and touch target. */
final class ButtonText {
    private ButtonText() {}

    static <T extends TextView> T fit(T label) {
        int max = Math.max(2, Math.round(label.getTextSize()));
        int min = Math.max(1, Math.min(max * 3 / 4, Math.round(8 * label.getResources().getDisplayMetrics().density)));
        label.setMaxLines(1);
        // A horizontally scrolling TextView measures against unbounded width.
        label.setHorizontallyScrolling(false);
        label.setAutoSizeTextTypeUniformWithConfiguration(min, max, 1, TypedValue.COMPLEX_UNIT_PX);
        return label;
    }

    static Button create(Context context) {
        return fit(new Button(context));
    }

    static Button create(Context context, int sizeSp) {
        Button button = new Button(context);
        button.setTextSize(sizeSp);
        return fit(button);
    }

    // Inflate the alert before attaching its window so buttons and bounds are final on frame one.
    static void prepare(AlertDialog dialog) {
        dialog.create();
        Window window=dialog.getWindow();
        if(window!=null)window.setWindowAnimations(0);
        for (int which : new int[]{AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL}) {
            Button button = dialog.getButton(which);
            if (button != null) fit(button);
        }
    }

    static void show(AlertDialog dialog) {
        prepare(dialog);
        dialog.show();
    }

    static void showPanel(AlertDialog dialog,int width) {
        prepare(dialog);
        Window window=dialog.getWindow();
        if(window!=null){
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.setLayout(width,android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
    }
}
