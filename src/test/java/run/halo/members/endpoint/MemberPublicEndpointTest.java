package run.halo.members.endpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import run.halo.app.extension.ListResult;
import run.halo.app.extension.Metadata;
import run.halo.members.Member;
import run.halo.members.MemberGroup;
import run.halo.members.vo.MemberGroupVo;
import run.halo.members.vo.MemberVo;

/**
 * 匿名只读 API 的字段脱敏测试
 */
class MemberPublicEndpointTest {

    private static MemberVo fullMember() {
        Metadata metadata = new Metadata();
        metadata.setName("member-abc");
        metadata.setCreationTimestamp(Instant.parse("2026-10-28T00:00:00Z"));
        metadata.setAnnotations(Map.of(
            "member.plugin.halo.run/submission-notification", "sent"));
        metadata.setFinalizers(Set.of("member.plugin.halo.run/finalizer"));
        metadata.setVersion(7L);

        Member.MemberSpec spec = new Member.MemberSpec();
        spec.setDisplayName("张三");
        spec.setEmail("zhangsan@example.com");
        spec.setQq("12345678");
        spec.setSchool("清华大学");
        spec.setAvatar("https://q1.qlogo.cn/g?b=qq&nk=12345678&s=640");
        spec.setQqFriendLink("https://wpa.qq.com/msgrd?v=3&uin=12345678");
        spec.setGroupName("union");
        spec.setStatus("APPROVED");
        spec.setOrigin("FORM");
        spec.setPriority(9);
        spec.setBackground("https://internal.example.com/bg.png");
        return MemberVo.builder().metadata(metadata).spec(spec).build();
    }

    @Test
    @DisplayName("公开成员列表恢复脱敏前字段，仅邮箱置空")
    void stripsPrivateFields() {
        var result = new ListResult<>(1, 20, 1, List.of(fullMember()));

        var publicResult = MemberPublicEndpoint.toPublicView(result);
        var publicMember = publicResult.getItems().get(0);

        assertEquals("张三", publicMember.getSpec().getDisplayName());
        assertEquals("清华大学", publicMember.getSpec().getSchool());
        assertEquals("union", publicMember.getSpec().getGroupName());
        // HALO-331：QQ 号与 qlogo 头像按公开设计原样下发
        assertEquals("12345678", publicMember.getSpec().getQq());
        assertEquals("https://q1.qlogo.cn/g?b=qq&nk=12345678&s=640",
            publicMember.getSpec().getAvatar());
        assertEquals("https://wpa.qq.com/msgrd?v=3&uin=12345678",
            publicMember.getSpec().getQqFriendLink());

        assertNull(publicMember.getSpec().getEmail());
        // 脱敏前口径：展示相关字段原样保留
        assertEquals("APPROVED", publicMember.getSpec().getStatus());
        assertEquals("FORM", publicMember.getSpec().getOrigin());
        assertEquals(9, publicMember.getSpec().getPriority());
        assertEquals("https://internal.example.com/bg.png", publicMember.getSpec().getBackground());
    }

    @Test
    @DisplayName("只有 QQ 号时公开视图恢复 QQ 加好友兜底链接（HALO-331）")
    void restoresFallbackContactLinksForPublicQq() {
        MemberVo source = fullMember();
        source.getSpec().setQqFriendLink(null);

        var publicMember = MemberPublicEndpoint.toPublicView(source);

        assertEquals("12345678", publicMember.getSpec().getQq());
        assertNull(publicMember.getSpec().getQqFriendLink());
        assertEquals(Boolean.TRUE, publicMember.getContactFallback());
        assertEquals(publicMember.getContactUrl(), publicMember.getContactMobileUrl());
        assertNull(publicMember.getEmail());
    }

    @Test
    @DisplayName("公开成员列表不泄露内部标注与版本")
    void stripsInternalMetadata() {
        var publicMember = MemberPublicEndpoint.toPublicView(fullMember());

        assertEquals("member-abc", publicMember.getMetadata().getName());
        assertEquals(Instant.parse("2026-10-28T00:00:00Z"),
            publicMember.getMetadata().getCreationTimestamp());
        assertNull(publicMember.getMetadata().getAnnotations());
        assertNull(publicMember.getMetadata().getFinalizers());
        assertNull(publicMember.getMetadata().getVersion());
    }

    @Test
    @DisplayName("脱敏不修改缓存中的原始成员对象")
    void doesNotMutateSource() {
        var source = fullMember();
        MemberPublicEndpoint.toPublicView(source);

        assertEquals("zhangsan@example.com", source.getSpec().getEmail());
        assertEquals("APPROVED", source.getSpec().getStatus());
        assertEquals(1, source.getMetadata().getFinalizers().size());
    }

    @Test
    @DisplayName("分页信息保持不变")
    void keepsPagination() {
        var result = new ListResult<>(2, 20, 45, List.of(fullMember()));

        var publicResult = MemberPublicEndpoint.toPublicView(result);

        assertEquals(2, publicResult.getPage());
        assertEquals(20, publicResult.getSize());
        assertEquals(45, publicResult.getTotal());
    }

    private static MemberGroupVo fullGroup() {
        Metadata metadata = new Metadata();
        metadata.setName("union");
        MemberGroup.MemberGroupSpec spec = new MemberGroup.MemberGroupSpec();
        spec.setDisplayName("联盟成员");
        spec.setDescription("内部备注");
        return MemberGroupVo.builder()
            .metadata(metadata)
            .spec(spec)
            .members(List.of(fullMember()))
            .build();
    }

    @Test
    @DisplayName("公开分组接口对分组内成员同样脱敏")
    void stripsPrivateFieldsInsideGroups() {
        var publicGroup = MemberPublicEndpoint.toPublicGroup(fullGroup());
        var member = publicGroup.getMembers().get(0);

        // 展示字段保留
        assertEquals("union", publicGroup.getMetadata().getName());
        assertEquals("联盟成员", publicGroup.getSpec().getDisplayName());
        assertEquals("张三", member.getSpec().getDisplayName());
        assertEquals("清华大学", member.getSpec().getSchool());

        // 邮箱、内部状态等私有字段一个都不能漏；QQ 与头像按公开设计放行
        assertNull(member.getSpec().getEmail());
        assertEquals("12345678", member.getSpec().getQq());
        assertEquals("APPROVED", member.getSpec().getStatus());
        assertEquals("FORM", member.getSpec().getOrigin());
        assertEquals(9, member.getSpec().getPriority());
        assertEquals("https://internal.example.com/bg.png", member.getSpec().getBackground());
        assertNull(member.getMetadata().getAnnotations());
    }

    @Test
    @DisplayName("公开分组视图不修改缓存中的分组对象")
    void doesNotMutateGroupSource() {
        var source = fullGroup();
        MemberPublicEndpoint.toPublicGroup(source);

        assertEquals("zhangsan@example.com", source.getMembers().get(0).getSpec().getEmail());
        assertEquals("APPROVED", source.getMembers().get(0).getSpec().getStatus());
    }
}
