import android.content.Context;
import android.graphics.PointF;
import android.graphics.Rect;
import android.os.Looper;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import com.infinifolder.BrowserViewCoordinates;

/** Real Android view-tree geometry with a host offset and a scrolled browser. */
public final class BrowserCoordinatesRuntimeCheck {
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    static void bounds(FrameLayout root, View card, int left, int top, int right, int bottom) {
        Rect actual = BrowserViewCoordinates.boundsIn(root, card);
        check(new Rect(left, top, right, bottom).equals(actual), "card bounds: " + actual);
    }
    public static void main(String[] args) {
        try {
            // app_process lacks zygote application shared-memory setup on Android 16.
            try {
                Class<?> memory = Class.forName("com.android.internal.os.ApplicationSharedMemory");
                Object shared = memory.getMethod("create").invoke(null);
                memory.getMethod("setInstance", memory).invoke(null, shared);
            } catch (ClassNotFoundException olderAndroid) { }
            Looper.prepareMainLooper();
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object main = thread.getMethod("systemMain").invoke(null);
            Context context = (Context) thread.getMethod("getSystemContext").invoke(main);
            FrameLayout host = new FrameLayout(context);
            FrameLayout root = new FrameLayout(context);
            ScrollView scroll = new ScrollView(context);
            FrameLayout grid = new FrameLayout(context);
            View first = new View(context), second = new View(context);
            host.addView(root); root.addView(scroll); scroll.addView(grid);
            grid.addView(first); grid.addView(second);
            host.layout(0, 0, 1000, 1800);
            root.layout(83, 271, 883, 1471); // Client app bars / embedded surface offset.
            scroll.layout(20, 90, 780, 1090);
            grid.layout(0, 0, 760, 2000);
            first.layout(15, 200, 315, 280);
            second.layout(15, 300, 315, 380);
            Rect oldAnchor = new Rect();
            root.offsetDescendantRectToMyCoords(first, oldAnchor);
            check(oldAnchor.height() == 0, "original empty-rectangle anchor reproduced");
            bounds(root, first, 35, 290, 335, 370);
            bounds(root, second, 35, 390, 335, 470);
            scroll.scrollTo(0, 160);
            bounds(root, first, 35, 130, 335, 210);
            bounds(root, second, 35, 230, 335, 310);
            PointF p = BrowserViewCoordinates.pointIn(root, scroll, 40, 180);
            check(p.x == 60 && p.y == 270, "viewport touch: " + p);
            check(BrowserViewCoordinates.boundsIn(root, second).contains((int)p.x, (int)p.y), "touch targets second file");
            check(!BrowserViewCoordinates.boundsIn(root, first).contains((int)p.x, (int)p.y), "touch does not target first file");
            // Moving the client's surface must not change the selected file or menu anchor.
            root.offsetLeftAndRight(30); root.offsetTopAndBottom(220);
            bounds(root, second, 35, 230, 335, 310);
            grid.removeView(second);
            check(BrowserViewCoordinates.boundsIn(root, second) == null, "replaced card must not be reused");
            check(BrowserViewCoordinates.boundsIn(root, new View(context)) == null, "foreign anchor rejected");
            check(BrowserViewCoordinates.boundsIn(root, null) == null, "missing anchor rejected");
            System.out.println("PASS browser coordinates: host offset, viewport scroll, correct row, full menu anchor, detached cards");
            System.exit(0);
        } catch (Throwable error) { error.printStackTrace(); System.exit(1); }
    }
}
