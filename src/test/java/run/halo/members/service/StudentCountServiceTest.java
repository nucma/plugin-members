package run.halo.members.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;
import run.halo.members.service.AiStudentCountExtractor.Extraction;
import run.halo.members.service.SettingConfigMember.BasicConfig;
import run.halo.members.service.StudentCountStore.Entry;
import run.halo.members.service.StudentCountStore.Snapshot;
import run.halo.members.service.WebSearchClient.Hit;

/** 自动重算必须先把 RUNNING 落盘，否则结果会被 commitWhenUnchanged 当成中途改动丢弃。 */
@ExtendWith(MockitoExtension.class)
class StudentCountServiceTest {

    @Mock
    private StudentCountStore store;
    @Mock
    private WebSearchClient web;
    @Mock
    private ObjectProvider<AiStudentCountExtractor> extractorProvider;
    @Mock
    private AiStudentCountExtractor extractor;
    @Mock
    private AffinitySchoolResolver schoolResolver;
    @Mock
    private SettingConfigMember settingConfigMember;

    @Test
    @SuppressWarnings("unchecked")
    void runOnePersistsRunningThenCommitsResult() throws Exception {
        var pending = new Entry("测试大学", 0, "ai", "PENDING", "", "", "",
            false, "", 0, "", Instant.now().toString(), "");
        var snapshot = new Snapshot(List.of(pending), 0, 0, "");
        List<List<Entry>> saved = new ArrayList<>();

        when(store.save(anyList(), anyLong(), anyLong())).thenAnswer(invocation -> {
            var entries = new ArrayList<>((List<Entry>) invocation.getArgument(0));
            saved.add(entries);
            return Mono.just(new Snapshot(entries, 0, 0, ""));
        });
        when(store.load()).thenAnswer(invocation -> {
            var entries = saved.isEmpty() ? snapshot.entries() : saved.get(saved.size() - 1);
            return Mono.just(new Snapshot(entries, 0, 0, ""));
        });
        when(extractorProvider.getIfAvailable()).thenReturn(extractor);
        when(web.search(anyString())).thenReturn(Mono.just(List.of(
            new Hit("测试大学简介", "https://www.test.edu.cn/intro", "在校生 12000 人"))));
        when(web.fetchExcerpt(anyString(), anyString()))
            .thenReturn(Mono.just("现有在校学生 12000 人"));
        when(extractor.extract(anyString(), anyString(), anyList()))
            .thenReturn(Mono.just(new Extraction(12000, "测试大学简介",
                "https://www.test.edu.cn/intro", "2026-01-01", false, "")));

        var service = new StudentCountService(store, web, extractorProvider,
            schoolResolver, settingConfigMember);
        Method runOne = StudentCountService.class.getDeclaredMethod("runOne",
            Snapshot.class, Entry.class, BasicConfig.class);
        runOne.setAccessible(true);

        ((Mono<Void>) runOne.invoke(service, snapshot, pending, new BasicConfig())).block();

        assertThat(saved).hasSize(2);
        assertThat(saved.get(0).get(0).status()).isEqualTo("RUNNING");
        assertThat(saved.get(1).get(0).status()).isEqualTo("DONE");
        assertThat(saved.get(1).get(0).count()).isEqualTo(12000);
    }
}
