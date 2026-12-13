package com.infinifolder;

import android.graphics.PointF;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;

/** Coordinates inside Folder's view tree, independent of a client's hosted screen offset. */
public final class BrowserViewCoordinates {
    private BrowserViewCoordinates() {}
    public static Rect boundsIn(ViewGroup root, View view) {
        if (view == null) return null;
        if (view == root) return new Rect(0, 0, root.getWidth(), root.getHeight());
        View ancestor = view;
        while (ancestor != root && ancestor.getParent() instanceof View)
            ancestor = (View) ancestor.getParent();
        if (ancestor != root) return null;
        Rect bounds = new Rect();
        // Drawing bounds include the source view's own scroll. Mapping cancels
        // that scroll while retaining every ancestor's viewport displacement.
        view.getDrawingRect(bounds);
        root.offsetDescendantRectToMyCoords(view, bounds);
        return bounds;
    }
    public static PointF pointIn(ViewGroup root, View source, float x, float y) {
        Rect bounds = boundsIn(root, source);
        return bounds == null ? null : new PointF(bounds.left + x, bounds.top + y);
    }
}
