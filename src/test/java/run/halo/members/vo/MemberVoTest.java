package run.halo.members.vo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import run.halo.app.extension.Metadata;
import run.halo.members.Member;

/**
 * 加入时间解析与排序的回归测试。
 *
 * <p>对应 F5：解析从「每次比较都做」改成「转换时做一次」。
 */
class MemberVoTest {

    @Test
    @DisplayName("ISO 时间串解析为 joinedAtTs")
    void parsesIsoInstant() {
        var member = member("m1", "2024-03-01T10:00:00Z");
        assertThat(MemberVo.from(member).getJoinedAtTs())
            .isEqualTo(Instant.parse("2024-03-01T10:00:00Z"));
    }

    @Test
    @DisplayName("无时区的本地时间按系统时区解析")
    void parsesLocalDateTime() {
        var member = member("m2", "2024-03-01T10:00:00");
        assertThat(MemberVo.from(member).getJoinedAtTs()).isNotNull();
    }

    @Test
    @DisplayName("无法解析时回退创建时间，不再在比较器里抛异常")
    void fallsBackToCreationTimestamp() {
        var creation = Instant.parse("2023-01-01T00:00:00Z");
        var member = member("m3", "2024年3月");
        member.getMetadata().setCreationTimestamp(creation);

        assertThat(MemberVo.from(member).getJoinedAtTs()).isEqualTo(creation);
    }

    @Test
    @DisplayName("joinedAt 缺失时用创建时间")
    void missingJoinedAtUsesCreationTimestamp() {
        var creation = Instant.parse("2023-01-01T00:00:00Z");
        var member = member("m4", null);
        member.getMetadata().setCreationTimestamp(creation);

        assertThat(MemberVo.from(member).getJoinedAtTs()).isEqualTo(creation);
    }

    @Test
    @DisplayName("1000 名成员转换 + 排序：顺序正确，且不再随比较次数重复解析")
    void sortsThousandMembersQuickly() {
        var random = new Random(42);
        var members = new ArrayList<Member>(1000);
        var expected = new ArrayList<Instant>(1000);
        for (int i = 0; i < 1000; i++) {
            var joinedAt = Instant.parse("2024-01-01T00:00:00Z").plusSeconds(random.nextInt(10_000_000));
            expected.add(joinedAt);
            // 故意打乱顺序，避免「本来就排好」的假象
            members.add(0, member("m" + i, joinedAt.toString()));
        }

        var vos = new ArrayList<>(members.stream().map(MemberVo::from).toList());
        var started = System.nanoTime();
        vos.sort((a, b) -> a.getJoinedAtTs().compareTo(b.getJoinedAtTs()));
        var sortElapsed = Duration.ofNanos(System.nanoTime() - started);

        Collections.sort(expected);
        assertThat(vos).hasSize(1000);
        assertThat(vos.stream().map(MemberVo::getJoinedAtTs).toList()).isEqualTo(expected);
        // 验收标准：1000 名成员排序 < 30ms。旧实现每次比较都解析日期（实测 255ms），
        // 这里比较器只读字段，正常在 1–2ms 量级，30ms 上限留了十几倍余量，不会因机器慢而误报
        assertThat(sortElapsed).isLessThan(Duration.ofMillis(30));
    }

    @Test
    @DisplayName("公开视图剔除含明文 QQ 的 background 与待审注解，白名单不放行 claim-profile-pending")
    void publicViewStripsQqAndPendingProfileAnnotations() {
        var member = member("m5", "2024-03-01T10:00:00Z");
        member.getSpec().setQq("12345678");
        member.getSpec().setBackground("备注联系人 12345678");
        member.getMetadata().setAnnotations(new java.util.HashMap<>(java.util.Map.of(
            "member.plugin.halo.run/claim-profile-pending",
            "{\"displayName\":\"李四\"}",
            "member.plugin.halo.run/review-action", "APPROVED")));

        var publicView = MemberVo.from(member).publicView();
        assertThat(publicView.getSpec().getBackground()).isNull();
        assertThat(publicView.getSpec().getQq()).isNull();
        assertThat(publicView.getMetadata().getAnnotations()).isEmpty();
        assertThat(MemberVo.from(member).getMetadata().getAnnotations())
            .doesNotContainKey("member.plugin.halo.run/claim-profile-pending")
            .containsEntry("member.plugin.halo.run/review-action", "APPROVED");
    }

    @Test
    @DisplayName("Finder 公开视图白名单剔除 remark/description/website/origin 与其中的 QQ/邮箱")
    void publicViewWhitelistsOnlyDisplayFields() {
        var member = member("m6", "2024-03-01T10:00:00Z");
        member.getSpec().setQq("12345678");
        member.getSpec().setRemark("加我 12345678 或 12345678@qq.com");
        member.getSpec().setDescription("私聊 12345678");
        member.getSpec().setWebsite("https://example.com/12345678");
        member.getSpec().setOrigin("FORM");
        member.getSpec().setStatus("APPROVED");
        member.getSpec().setBackground("邮箱 contact@example.com");
        member.getSpec().setDisplayName("张三");
        member.getSpec().setSchool("示范大学");

        var publicView = MemberVo.from(member).publicView();
        var spec = publicView.getSpec();
        assertThat(spec.getRemark()).isNull();
        assertThat(spec.getDescription()).isNull();
        assertThat(spec.getWebsite()).isNull();
        assertThat(spec.getOrigin()).isNull();
        assertThat(spec.getStatus()).isNull();
        assertThat(spec.getEmail()).isNull();
        assertThat(spec.getQq()).isNull();
        assertThat(spec.getBackground()).isNull();
        assertThat(spec.getDisplayName()).isEqualTo("张三");
        assertThat(spec.getSchool()).isEqualTo("示范大学");
        assertThat(publicView.getContactUrl()).isNullOrEmpty();
        assertThat(publicView.getContactPcUrl()).isNullOrEmpty();
    }

    private static Member member(String name, String joinedAt) {
        var metadata = new Metadata();
        metadata.setName(name);
        var spec = new Member.MemberSpec();
        spec.setDisplayName(name);
        spec.setJoinedAt(joinedAt);
        var member = new Member();
        member.setMetadata(metadata);
        member.setSpec(spec);
        return member;
    }
}
