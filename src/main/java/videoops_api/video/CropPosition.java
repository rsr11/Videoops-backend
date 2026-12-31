package videoops_api.video;

/**
 * Which part of the video is kept when a format is narrower or shorter than the source.
 * One number is enough, because a crop only has room to move in one direction:
 * 0 keeps the left (or top) edge, 50 the centre, 100 the right (or bottom) edge.
 * It means the same as CSS "object-position: p% p%", so a browser preview matches the result.
 */
public final class CropPosition {
    public static final int MIN = 0;
    public static final int MAX = 100;
    public static final int CENTER = 50;

    private CropPosition() {}

    public static int orCenter(Integer position) {
        return position == null ? CENTER : require(position);
    }

    public static int require(int position) {
        if (position < MIN || position > MAX) {
            throw new IllegalArgumentException("Crop position must be 0-100, got " + position);
        }
        return position;
    }
}