package run.halo.members.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.members.Member;
import run.halo.members.MemberGroup;

class MemberDataValidatorTest {

    @Test
    void validatesModelConstraints() {
        assertThat(MemberDataValidator.validGroupName("计算机学院 校友")).isTrue();
        assertThat(MemberDataValidator.validGroupName("")).isFalse();
        assertThat(MemberDataValidator.validGroupName("a".repeat(100))).isTrue();
        assertThat(MemberDataValidator.validGroupName("a".repeat(101))).isFalse();
        assertThat(MemberDataValidator.validGroupName("bad\nname")).isFalse();
        assertThat(MemberDataValidator.validDisplayName("bad\nname")).isFalse();
        assertThat(MemberDataValidator.validDisplayName("张三")).isTrue();
        assertThat(MemberDataValidator.validDisplayName("张\t三")).isFalse();
        assertThat(MemberDataValidator.validStatus("APPROVED")).isTrue();
        assertThat(MemberDataValidator.validStatus("UNKNOWN")).isFalse();
    }

    @Test
    void reportsDirtyDataWithoutMutating() {
        var client = mock(ExtensionClient.class);
        var groupA = new MemberGroup();
        groupA.setMetadata(meta("g1"));
        groupA.setSpec(new MemberGroup.MemberGroupSpec());
        groupA.getSpec().setDisplayName("重复名");
        var groupB = new MemberGroup();
        groupB.setMetadata(meta("g2"));
        groupB.setSpec(new MemberGroup.MemberGroupSpec());
        groupB.getSpec().setDisplayName("重复名");

        var member = new Member();
        member.setMetadata(meta("m1"));
        var spec = new Member.MemberSpec();
        spec.setDisplayName("张三");
        spec.setGroupName("ghost-group");
        spec.setStatus("BOGUS");
        member.setSpec(spec);

        when(client.listBy(eq(MemberGroup.class), any(ListOptions.class), any()))
            .thenReturn(new run.halo.app.extension.ListResult<>(1, 500, 2, List.of(groupA, groupB)));
        when(client.listBy(eq(Member.class), any(ListOptions.class), any()))
            .thenReturn(new run.halo.app.extension.ListResult<>(1, 500, 1, List.of(member)));

        var report = MemberDataValidator.dirtyDataReport(client);
        assertThat(report).anyMatch(s -> s.contains("重复名"))
            .anyMatch(s -> s.contains("ghost-group"))
            .anyMatch(s -> s.contains("BOGUS"));
    }

    private static Metadata meta(String name) {
        var metadata = new Metadata();
        metadata.setName(name);
        return metadata;
    }
}
