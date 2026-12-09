package com.supplychain.productservice.security;

import org.junit.jupiter.api.Test;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.zip.CRC32;
import static org.assertj.core.api.Assertions.*;

class ImageCaptureValidatorTest {
    @Test
    void validatesDimensionsBeforeTryingToDecodeMissingRaster() throws Exception {
        // Valid PNG signature/IHDR with huge dimensions, and no IDAT data at all.
        byte[] header = pngHeader(100_000, 100_000);
        assertThatIllegalArgumentException().isThrownBy(() -> ImageCaptureValidator.decode(header))
                .withMessage("Unsupported image dimensions");
    }

    @Test
    void acceptsRealPngAndJpegAndRejectsUndecodableData() throws Exception {
        for (String format : new String[]{"png", "jpeg"}) {
            var bytes = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(32, 48, BufferedImage.TYPE_INT_RGB), format, bytes);
            ImageCaptureValidator.validate(bytes.toByteArray());
            assertThat(ImageCaptureValidator.decode(bytes.toByteArray()).getWidth()).isEqualTo(32);
        }
        assertThatIllegalArgumentException().isThrownBy(() -> ImageCaptureValidator.decode(pngHeader(32, 32)))
                .withMessage("Unable to decode image capture");
        assertThatIllegalArgumentException().isThrownBy(() -> ImageCaptureValidator.validate(new byte[10 * 1024 * 1024 + 1]));
    }

    private static byte[] pngHeader(int width, int height) throws Exception {
        var output = new ByteArrayOutputStream();
        output.write(new byte[]{(byte)137, 80, 78, 71, 13, 10, 26, 10});
        byte[] chunk = ByteBuffer.allocate(17).putInt(0x49484452).putInt(width).putInt(height)
                .put((byte)8).put((byte)2).put((byte)0).put((byte)0).put((byte)0).array();
        var crc = new CRC32();
        crc.update(chunk);
        output.write(ByteBuffer.allocate(4).putInt(13).array());
        output.write(chunk);
        output.write(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
        return output.toByteArray();
    }
}
