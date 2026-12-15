// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** The phone's logical size and the pixels drawn per point, fixed for one boot. */
final class PhoneDisplay {
    static final String PREFS = "phone-display", WIDTH = "points", SCALE = "scale";
    static final String PIXEL_PERFECT = "pixel-perfect";
    /** Settings' Dynamic Island (experimental): the panel is an iPhone 14 Pro's, and fwprep island. */
    static final String ISLAND = "island";
    static final int AUTO = -1;
    static final int[] WIDTHS = {320, 346, 390, 406, 460, 520};
    /** An iPhone 14 Pro's panel: 393 x 852 points at 3x, 460 ppi, the island's artwork (2556). */
    static final String ISLAND_PANEL = "1179x2556@460";
    private final int shortSide, longSide;
    final int points, quality, scale, width, height;
    final boolean island;

    PhoneDisplay(int requested, int quality) {
        this(requested, quality, false);
    }

    PhoneDisplay(int requested, int quality, boolean saving) {
        this(requested, quality, saving, 0, 0);
    }

    PhoneDisplay(int requested, int quality, boolean saving, int shortSide, int longSide) {
        this.shortSide = shortSide;
        this.longSide = longSide;
        int valid = 390;
        for (int w : WIDTHS) if (w == requested) valid = w;
        points = valid;
        this.quality = quality == AUTO || quality == 2 ? quality : 3;
        scale = this.quality == AUTO ? (saving ? 2 : 3) : this.quality;
        width = points * scale;
        // Round in points first so both backing scales have the same layout and even pixels.
        // Extend the iPhone layout on tall phones, up to 21:9. Keep the stock
        // layout on tablets, foldable inner displays and unusually long screens.
        float ratio = shortSide > 0 ? (float) longSide / shortSide : 0;
        if (ratio < 844f / 390 || ratio > 21f / 9) ratio = 844f / 390;
        height = 2 * Math.round(points * ratio / 2) * scale;
        island = false;
    }

    private PhoneDisplay() {
        shortSide = 0;
        longSide = 0;
        points = 393;
        quality = scale = 3;
        width = 1179;
        height = 2556;
        island = true;
    }

    /** The Dynamic Island's display: an iPhone 14 Pro's, whatever the interface size chosen. */
    static PhoneDisplay island() { return new PhoneDisplay(); }

    String spec() { return mode() + "@" + scale; }

    /** Snap an initial contact at the host rim to the corresponding edge of a 1:1 frame. */
    static float snapToHostRim(float y, int hostHeight, float top, float bottom, float band) {
        if (y >= hostHeight - band) return bottom;
        if (y <= band) return top;
        return y;
    }

    /**
     * ikernel's options for this display: the island's panel is not one of --phone-display's
     * sizes (the iPhone 14's shape), so it is the panel itself.
     */
    String[] kernelArgs() {
        return island ? new String[]{"--panel", ISLAND_PANEL} : new String[]{"--phone-display", spec()};
    }

    PhoneDisplay effective(java.util.List<String> args) {
        int i = args.lastIndexOf("--phone-display");
        // A display ikernel.args names wins over the island's, as over any other choice.
        if (island) return i < 0 && !args.contains("--panel") ? this : new PhoneDisplay(390, 3).effective(args);
        if (i < 0 && args.contains("--panel")) return null;
        if (i < 0) return standard() ? null : this;
        if (i + 1 < args.size()) {
            for (int w : WIDTHS) for (int s = 2; s <= 3; s++) {
                PhoneDisplay candidate = new PhoneDisplay(w, s);
                if (candidate.spec().equals(args.get(i + 1))) return candidate;
                candidate = new PhoneDisplay(w, s, false, shortSide, longSide);
                if (candidate.spec().equals(args.get(i + 1))) return candidate;
            }
        }
        throw new IllegalArgumentException("Invalid --phone-display");
    }

    // MobileGestalt saves the scale from /chosen across boots, even when the panel
    // has changed. Drop just its generated cache before launchd starts any clients.
    static boolean refreshScale(java.io.File root, int previous, int scale) {
        if (previous == scale) return true;
        java.io.File cache = new java.io.File(root, "private/var/containers/Shared/SystemGroup/"
                + "systemgroup.com.apple.mobilegestaltcache/Library/Caches/com.apple.MobileGestalt.plist");
        return cache.delete() || !cache.exists();
    }

    boolean standard() { return !island && width == 1170 && height == 2532; }
    String mode() { return width + "x" + height; }
}
