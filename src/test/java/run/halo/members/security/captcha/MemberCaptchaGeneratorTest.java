package run.halo.members.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Font;
import java.io.ByteArrayInputStream;
import java.util.random.RandomGenerator;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class MemberCaptchaGeneratorTest {

    @Test
    void shouldGenerateFixedAnswerAndPngDimensions() throws Exception {
        var generator = new MemberCaptchaGenerator(new ZeroRandom(),
            new Font(Font.MONOSPACED, Font.BOLD, 30));

        var captcha = generator.generate();
        var image = ImageIO.read(new ByteArrayInputStream(captcha.png()));

        assertThat(captcha.answer()).isEqualTo("AAAAAA");
        assertThat(captcha.answer()).hasSize(MemberCaptchaGenerator.ANSWER_LENGTH);
        assertThat(captcha.answer().chars())
            .allMatch(character -> MemberCaptchaGenerator.ALPHABET.indexOf(character) >= 0);
        assertThat(MemberCaptchaGenerator.ALPHABET)
            .doesNotContain("0", "O", "1", "I", "l");
        assertThat(image.getWidth()).isEqualTo(184);
        assertThat(image.getHeight()).isEqualTo(52);
    }

    @Test
    void shouldLoadPackagedFontInHeadlessMode() {
        var generator = new MemberCaptchaGenerator();

        assertThat(generator.loadFont().getFamily()).isEqualTo("JetBrains Mono");
    }

    private static final class ZeroRandom implements RandomGenerator {

        @Override
        public long nextLong() {
            return 0;
        }
    }
}
