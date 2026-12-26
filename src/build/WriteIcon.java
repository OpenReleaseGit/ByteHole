import app.greedy.ui.Icon;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import javax.imageio.ImageIO;

/** Build step: saves the app icon as a 256-pixel PNG for the exe. */
public class WriteIcon {
    public static void main(String[] args) throws Exception {
        int size = 256;
        ByteBuffer pixels = ByteBuffer.allocate(size * size * 4);
        Icon.paint(size, pixels);
        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < size * size; i++) {
            int r = pixels.get() & 255, g = pixels.get() & 255, b = pixels.get() & 255, a = pixels.get() & 255;
            image.setRGB(i % size, i / size, a << 24 | r << 16 | g << 8 | b);
        }
        ImageIO.write(image, "png", new File(args[0]));
    }
}
