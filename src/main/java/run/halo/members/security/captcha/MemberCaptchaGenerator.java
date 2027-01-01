package run.halo.members.security.captcha;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;
import javax.imageio.ImageIO;
import org.springframework.stereotype.Component;

/**
 * Renders the 6-character graphic challenge used by the anonymous member application.
 *
 * @author Sky
 * @since 1.5.0
 */
@Component
public class MemberCaptchaGenerator {

    static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    static final int WIDTH = 184;
    static final int HEIGHT = 52;
    static final int ANSWER_LENGTH = 6;
    private static final String FONT_RESOURCE = "/fonts/JetBrainsMono-Bold.ttf";

    private final RandomGenerator random;
    private final Supplier<Font> fontLoader;
    private volatile Font font;

    public MemberCaptchaGenerator() {
        this(new SecureRandom(), MemberCaptchaGenerator::loadPackagedFont);
    }

    MemberCaptchaGenerator(RandomGenerator random, Font font) {
        this(random, () -> font);
    }

    MemberCaptchaGenerator(RandomGenerator random, Supplier<Font> fontLoader) {
        this.random = random;
        this.fontLoader = fontLoader;
    }

    public GeneratedCaptcha generate() {
        Font renderingFont = loadFont();
        String answer = generateAnswer();
        var image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setColor(new Color(245, 247, 250));
            graphics.fillRect(0, 0, WIDTH, HEIGHT);
            drawNoise(graphics);
            drawAnswer(graphics, renderingFont, answer);
        } finally {
            graphics.dispose();
        }

        try (var output = new ByteArrayOutputStream()) {
            if (!ImageIO.write(image, "png", output)) {
                throw new IllegalStateException("No PNG image writer is available");
            }
            return new GeneratedCaptcha(answer, output.toByteArray());
        } catch (IOException error) {
            throw new IllegalStateException("Failed to encode CAPTCHA image", error);
        }
    }

    Font loadFont() {
        Font current = font;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (font == null) {
                font = fontLoader.get();
            }
            return font;
        }
    }

    private String generateAnswer() {
        var answer = new StringBuilder(ANSWER_LENGTH);
        for (int index = 0; index < ANSWER_LENGTH; index++) {
            answer.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return answer.toString();
    }

    private void drawNoise(Graphics2D graphics) {
        // 背景干扰：曲线 + 斜线 + 噪点，提高批量 OCR 的分割与识别成本（HALO-060 加强噪声）
        for (int index = 0; index < 7; index++) {
            graphics.setColor(randomColor(130, 195));
            int arcWidth = 60 + random.nextInt(WIDTH - 60);
            int arcHeight = 24 + random.nextInt(HEIGHT - 24);
            graphics.drawArc(random.nextInt(WIDTH) - arcWidth / 2,
                random.nextInt(HEIGHT) - arcHeight / 2, arcWidth, arcHeight,
                random.nextInt(360), 90 + random.nextInt(180));
        }
        for (int index = 0; index < 15; index++) {
            graphics.setColor(randomColor(140, 200));
            graphics.drawLine(random.nextInt(WIDTH), random.nextInt(HEIGHT),
                random.nextInt(WIDTH), random.nextInt(HEIGHT));
        }
        for (int index = 0; index < 110; index++) {
            graphics.setColor(randomColor(110, 200));
            int size = 1 + random.nextInt(3);
            graphics.fillOval(random.nextInt(WIDTH), random.nextInt(HEIGHT), size, size);
        }
    }

    private void drawAnswer(Graphics2D graphics, Font renderingFont, String answer) {
        graphics.setFont(renderingFont.deriveFont(Font.BOLD, 26f));
        int step = (WIDTH - 20) / answer.length();
        for (int index = 0; index < answer.length(); index++) {
            AffineTransform original = graphics.getTransform();
            double angle = Math.toRadians(random.nextInt(25) - 12);
            int x = 10 + index * step + random.nextInt(4);
            int y = 38 + random.nextInt(7) - 3;
            graphics.rotate(angle, x + 10, y - 12);
            graphics.setColor(randomColor(25, 100));
            graphics.drawString(String.valueOf(answer.charAt(index)), x, y);
            graphics.setTransform(original);
        }
    }

    private Color randomColor(int minimum, int maximumExclusive) {
        int range = maximumExclusive - minimum;
        return new Color(minimum + random.nextInt(range),
            minimum + random.nextInt(range),
            minimum + random.nextInt(range));
    }

    private static Font loadPackagedFont() {
        try (InputStream input =
            MemberCaptchaGenerator.class.getResourceAsStream(FONT_RESOURCE)) {
            if (input == null) {
                throw new IllegalStateException("Packaged CAPTCHA font is missing");
            }
            return Font.createFont(Font.TRUETYPE_FONT, input);
        } catch (IOException | FontFormatException error) {
            throw new IllegalStateException("Failed to load packaged CAPTCHA font", error);
        }
    }

    public record GeneratedCaptcha(String answer, byte[] png) {
    }
}
