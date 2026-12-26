package run.halo.members.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AiStudentCountExtractorTest {

    @SuppressWarnings("unchecked")
    private AiStudentCountExtractor.Extraction parse(String raw, Set<String> allowed) throws Exception {
        Method m = AiStudentCountExtractor.class.getDeclaredMethod("parse", String.class, Set.class);
        m.setAccessible(true);
        return (AiStudentCountExtractor.Extraction) m.invoke(new AiStudentCountExtractor(null), raw, allowed);
    }

    @Test
    void acceptsStringCountAndSchemeInsensitiveWhitelist() throws Exception {
        String raw = "{\"count\":\"3,600\",\"sourceTitle\":\"简介\",\"sourceUrl\":\"https://WWW.Example.com/a/\",\"sourceDate\":\"2026\",\"estimated\":false,\"basis\":\"\"}";
        // extract() 在调用 parse 前已对 allowedUrls 逐个执行 normalizeUrl
        var ex = parse(raw, Set.of("www.example.com/a"));
        assertThat(ex.found()).isTrue();
        assertThat(ex.count()).isEqualTo(3600);
    }

    @Test
    void stillRejectsInventedUrlAndOutOfRangeCount() throws Exception {
        String badUrl = "{\"count\":3000,\"sourceUrl\":\"https://invented.com/x\"}";
        assertThat(parse(badUrl, Set.of("http://www.example.com/a")).found()).isFalse();

        String badCount = "{\"count\":999999,\"sourceUrl\":\"http://www.example.com/a\"}";
        assertThat(parse(badCount, Set.of("http://www.example.com/a")).found()).isFalse();
    }
}
