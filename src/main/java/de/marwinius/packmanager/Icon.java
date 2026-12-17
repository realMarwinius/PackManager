package de.marwinius.packmanager;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

/** Turns any PNG or JPG into a square pack.png. */
final class Icon {

    private static final int SIZE = 128;

    private Icon() {
    }

    /** Null if there is no usable image. */
    static byte[] load(Path file, Logger log) throws IOException {
        if (!Files.isRegularFile(file)) {
            log.warning("Icon " + file + " doesn't exist, the pack has no icon.");
            return null;
        }
        BufferedImage in = ImageIO.read(file.toFile());
        if (in == null) {
            log.warning("Icon " + file + " is not a PNG or JPG, the pack has no icon.");
            return null;
        }
        int side = Math.min(in.getWidth(), in.getHeight());
        int x = (in.getWidth() - side) / 2;
        int y = (in.getHeight() - side) / 2;
        BufferedImage out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        // Small pixel art stays sharp, photos get smoothed.
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, side < SIZE
                ? RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR : RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(in, 0, 0, SIZE, SIZE, x, y, x + side, y + side, null);
        g.dispose();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(out, "png", bytes);
        return bytes.toByteArray();
    }
}
