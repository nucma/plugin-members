package run.halo.members.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.members.Member;

class MemberQueryServiceTopKTest {

    @Test
    void keywordQueryUsesBoundedTopKWithAccurateTotal() {
        var client = mock(ReactiveExtensionClient.class);
        var members = new ArrayList<Member>();
        for (int i = 1; i <= 50; i++) {
            var spec = new Member.MemberSpec();
            spec.setDisplayName("校友" + i);
            spec.setStatus("APPROVED");
            var metadata = new Metadata();
            metadata.setName("m" + i);
            var member = new Member();
            member.setMetadata(metadata);
            member.setSpec(spec);
            members.add(member);
        }
        when(client.listAll(eq(Member.class), any(ListOptions.class), any()))
            .thenReturn(Flux.fromIterable(members));

        var service = new MemberQueryService(client);
        var result = service.listMembers(new MemberQueryService.MemberQuery(
            2, 5, "校友", null, null, "name-asc")).block();
        assertThat(result).isNotNull();
        assertThat(result.getTotal()).isEqualTo(50);
        assertThat(result.getItems()).hasSize(5);
        // name-asc 按字符串序："校友1"、"校友10"..."校友19" 排在 "校友2" 之前
        assertThat(result.getItems().stream().map(v -> v.getSpec().getDisplayName()).toList())
            .containsExactly("校友14", "校友15", "校友16", "校友17", "校友18");
    }
}
