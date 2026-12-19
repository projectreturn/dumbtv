package tv.dumbtv.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.widget.TextView;

/** Small monochrome icons: no emoji fonts, image assets or extra libraries. */
final class HeaderButton extends TextView {
    enum Icon { APPEARANCE, SETTINGS, TV }

    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path shape = new Path();

    HeaderButton(Context context, Icon icon) {
        super(context);
        if (icon == Icon.SETTINGS) {
            setContentDescription(Language.text(context, "Einstellungen"));
            shape.setFillType(Path.FillType.EVEN_ODD);
            for (int i = 0; i < 48; i++) {
                double a = i * Math.PI / 24;
                float r = i % 6 == 0 || i % 6 == 5 ? 8f : 10.5f;
                float x = 12 + r * (float) Math.cos(a);
                float y = 12 + r * (float) Math.sin(a);
                if (i == 0) shape.moveTo(x, y); else shape.lineTo(x, y);
            }
            shape.close();
            shape.addCircle(12, 12, 3.5f, Path.Direction.CW);
        } else if (icon == Icon.TV) {
            setContentDescription(Language.text(context, "Sony-Startseite"));
            shape.moveTo(1.5f, 9.5f);
            shape.lineTo(1.5f, 5.3f);
            shape.quadTo(1.5f, 3.5f, 3.3f, 3.5f);
            shape.lineTo(20.7f, 3.5f);
            shape.quadTo(22.5f, 3.5f, 22.5f, 5.3f);
            shape.lineTo(22.5f, 18.7f);
            shape.quadTo(22.5f, 20.5f, 20.7f, 20.5f);
            shape.lineTo(3.3f, 20.5f);
            shape.quadTo(1.5f, 20.5f, 1.5f, 18.7f);
            shape.lineTo(1.5f, 14.5f);
            shape.lineTo(3.5f, 14.5f);
            shape.lineTo(3.5f, 18.5f);
            shape.lineTo(20.5f, 18.5f);
            shape.lineTo(20.5f, 5.5f);
            shape.lineTo(3.5f, 5.5f);
            shape.lineTo(3.5f, 9.5f);
            shape.close();
            shape.moveTo(1.5f, 11);
            shape.lineTo(11, 11);
            shape.lineTo(11, 8.3f);
            shape.lineTo(14.8f, 12);
            shape.lineTo(11, 15.7f);
            shape.lineTo(11, 13);
            shape.lineTo(1.5f, 13);
            shape.close();
        } else {
            setContentDescription(Language.text(context, "Gestaltung"));
            shape.moveTo(9, 13); shape.lineTo(18, 3);
            shape.cubicTo(20, 1, 23, 4, 21, 6);
            shape.lineTo(12, 16); shape.close();
            shape.moveTo(10, 15);
            shape.cubicTo(3, 12, 6, 20, 2, 21);
            shape.cubicTo(10, 24, 15, 19, 10, 15); shape.close();
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        ink.setColor(getCurrentTextColor());
        float size = Ui.dp(getContext(), 24);
        canvas.save();
        canvas.translate((getWidth() - size) / 2, (getHeight() - size) / 2);
        canvas.scale(size / 24, size / 24);
        canvas.drawPath(shape, ink);
        canvas.restore();
    }
}
