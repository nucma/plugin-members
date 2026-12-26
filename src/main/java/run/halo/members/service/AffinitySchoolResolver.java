package run.halo.members.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.members.Member;

/**
 * 「成员 → 学校」的统一解析，供覆盖在校生统计（StudentCountService）复用。
 *
 * @since 0.0.50
 */
@Component
@RequiredArgsConstructor
public class AffinitySchoolResolver {

    private final ReactiveExtensionClient client;

    /** 按 Halo 资源名查成员学校；没有学校返回空串。 */
    public Mono<String> schoolOfMember(String memberName) {
        if (memberName == null || memberName.isBlank()) {
            return Mono.just("");
        }
        return client.fetch(Member.class, memberName.trim())
            .map(this::schoolOf)
            .defaultIfEmpty("");
    }

    public String schoolOf(Member member) {
        if (member == null || member.getSpec() == null || member.getSpec().getSchool() == null) {
            return "";
        }
        return member.getSpec().getSchool().trim();
    }
}
