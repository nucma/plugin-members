package run.halo.members.service;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.members.Member;

/**
 * 关系网参与学校与「成员 → 学校」的统一解析。
 *
 * <p>全量基线、增量任务、后台单人重算都读这一处，避免三处各写一遍筛选条件后口径漂移。</p>
 *
 * @since 0.0.50
 */
@Component
@RequiredArgsConstructor
public class AffinitySchoolResolver {

    /** 与旧全量口径一致：最多 40 所学校，超出部分不进分析。 */
    public static final int MAX_SCHOOLS = 40;

    private final ReactiveExtensionClient client;

    /** 参与分析的学校：只取已通过成员，去空去重，最多 40 所。 */
    public Mono<List<String>> currentSchools() {
        return client.list(Member.class,
                member -> member.getSpec() != null
                    && "APPROVED".equals(member.getSpec().getStatus()), null)
            .map(member -> schoolOf(member))
            .filter(school -> !school.isEmpty())
            .distinct()
            .collectList()
            .map(list -> list.size() > MAX_SCHOOLS ? list.subList(0, MAX_SCHOOLS) : list);
    }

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
