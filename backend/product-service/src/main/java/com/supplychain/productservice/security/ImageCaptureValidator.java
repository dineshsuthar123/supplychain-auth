package com.supplychain.productservice.security;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;

public final class ImageCaptureValidator {
    private static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final int MAX_PIXELS = 16_000_000;
    private ImageCaptureValidator() { }

    /** Inspects headers before any raster allocation; the embedding implementation must decode the image. */
    public static void validate(byte[] image) {
        read(image, false);
    }

    /** A single bounded decode, shared by production preprocessing and decoder regression tests. */
    public static BufferedImage decode(byte[] image) {
        return read(image, true);
    }

    private static BufferedImage read(byte[] image, boolean decode) {
        if (image == null || image.length == 0 || image.length > MAX_BYTES) throw new IllegalArgumentException("Image must be between 1 byte and 10 MB");
        boolean jpeg = image.length >= 3 && (image[0] & 0xff) == 0xff && (image[1] & 0xff) == 0xd8 && (image[2] & 0xff) == 0xff;
        boolean png = image.length >= 8 && image[0] == (byte)137 && image[1] == 80 && image[2] == 78 && image[3] == 71 && image[4] == 13 && image[5] == 10 && image[6] == 26 && image[7] == 10;
        if (!jpeg && !png) throw new IllegalArgumentException("Only binary JPEG and PNG captures are accepted");
        // MemoryCacheImageInputStream avoids ImageIO's global disk-cache setting.
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(image))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IllegalArgumentException("Unable to decode image capture");
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 16 || height < 16 || (long) width * height > MAX_PIXELS) {
                    throw new IllegalArgumentException("Unsupported image dimensions");
                }
                if (!decode) return null;
                BufferedImage decoded = reader.read(0);
                if (decoded == null) throw new IllegalArgumentException("Unable to decode image capture");
                return decoded;
            } finally {
                reader.dispose();
            }
        } catch (java.io.IOException e) { throw new IllegalArgumentException("Unable to decode image capture", e); }
    }
}
