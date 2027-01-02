package run.halo.members.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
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

/** 覆盖在校生：成功落盘推进总数，失败/未搜到绝不清零，手动重算不依赖 @Scheduled。 */
@ExtendWith(MockitoExtension.class)
class StudentCountServiceTest {

    private static final String OLD_TIME = "2026-12-01T00:00:00Z";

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
    @Mock
    private MemberQueryService memberQueryService;

    private AtomicReference<Snapshot> state;

    private void stubStore(Entry... initial) {
        state = new AtomicReference<>(new Snapshot(List.of(initial),
            StudentCountStore.sumOf(List.of(initial)), 0, OLD_TIME));
        lenient().when(store.save(anyList(), anyLong(), anyLong(), anyString())).thenAnswer(inv -> {
            var entries = new ArrayList<Entry>(inv.getArgument(0));
            long total = inv.getArgument(1);
            long prev = inv.getArgument(2);
            String at = inv.getArgument(3);
            var snap = new Snapshot(List.copyOf(entries), total, prev, at);
            state.set(snap);
            return Mono.just(snap);
        });
        when(store.load()).thenAnswer(inv -> Mono.just(state.get()));
    }

    @SuppressWarnings("unchecked")
    private void invokeRunOne(StudentCountService service, Snapshot snapshot, Entry pending)
        throws Exception {
        Method runOne = StudentCountService.class.getDeclaredMethod("runOne",
            Snapshot.class, Entry.class, BasicConfig.class);
        runOne.setAccessible(true);
        ((Mono<Void>) runOne.invoke(service, snapshot, pending, new BasicConfig())).block();
    }

    private StudentCountService service() {
        lenient().when(memberQueryService.streamMembers(anyString(), any()))
            .thenReturn(reactor.core.publisher.Flux.empty());
        lenient().when(web.isAllowedUrl(anyString())).thenReturn(true);
        return new StudentCountService(store, web, extractorProvider, schoolResolver,
            settingConfigMember, memberQueryService);
    }

    @Test
    void runOnePersistsRunningThenCommitsResult() throws Exception {
        var pending = new Entry("测试大学", 0, "ai", "PENDING", "", "", "",
            false, "", 0, "", Instant.now().toString(), "");
        stubStore(pending);
        List<String> statuses = new ArrayList<>();
        when(store.save(anyList(), anyLong(), anyLong(), anyString())).thenAnswer(inv -> {
            var entries = new ArrayList<Entry>(inv.getArgument(0));
            statuses.add(entries.get(0).status());
            long total = inv.getArgument(1);
            long prev = inv.getArgument(2);
            String at = inv.getArgument(3);
            var snap = new Snapshot(List.copyOf(entries), total, prev, at);
            state.set(snap);
            return Mono.just(snap);
        });
        when(extractorProvider.getIfAvailable()).thenReturn(extractor);
        when(web.search(anyString())).thenReturn(Mono.just(List.of(
            new Hit("测试大学简介", "https://www.test.edu.cn/intro", "在校生 12000 人"))));
        when(web.fetchExcerpt(anyString(), anyString()))
            .thenReturn(Mono.just("现有在校学生 12000 人"));
        when(extractor.extract(anyString(), anyString(), anyList()))
            .thenReturn(Mono.just(new Extraction(12000, "测试大学简介",
                "https://www.test.edu.cn/intro", "2026-01-01", false, "")));

        invokeRunOne(service(), state.get(), pending);

        assertThat(statuses).containsExactly("RUNNING", "DONE");
        var snap = state.get();
        assertThat(snap.entries().get(0).count()).isEqualTo(12000);
        assertThat(snap.total()).isEqualTo(12000);
        assertThat(snap.computedAt()).isNotEqualTo(OLD_TIME);
    }

    @Test
    void needsManualKeepsOriginalCountSourceAndTotal() throws Exception {
        var entry = new Entry("重庆某中学", 3000, "ai", "PENDING",
            "旧来源标题", "https://old.example.com/a", "2024", false, "旧依据",
            1, "", Instant.now().toString(), "");
        stubStore(entry);
        when(extractorProvider.getIfAvailable()).thenReturn(extractor);
        when(web.search(anyString())).thenReturn(Mono.just(List.of()));

        invokeRunOne(service(), state.get(), entry);

        var snap = state.get();
        Entry after = snap.entries().get(0);
        assertThat(after.status()).isEqualTo("NEEDS_MANUAL");
        assertThat(after.count()).isEqualTo(3000);
        assertThat(after.sourceTitle()).isEqualTo("旧来源标题");
        assertThat(snap.total()).isEqualTo(3000);
        assertThat(snap.computedAt()).isEqualTo(OLD_TIME);
    }

    @Test
    void failureKeepsOriginalCountAndSchedulesRetry() throws Exception {
        var entry = new Entry("重庆某中学", 3000, "ai", "PENDING",
            "旧来源", "https://old.example.com", "2024", false, "",
            1, "", Instant.now().toString(), "");
        stubStore(entry);
        when(extractorProvider.getIfAvailable()).thenReturn(extractor);
        when(web.search(anyString())).thenReturn(Mono.just(List.of(
            new Hit("某中学简介", "https://www.test.edu.cn/intro", "在校生"))));
        when(web.fetchExcerpt(anyString(), anyString())).thenReturn(Mono.just("在校生片段"));
        when(extractor.extract(anyString(), anyString(), anyList()))
            .thenReturn(Mono.error(new IllegalStateException("model timeout")));

        invokeRunOne(service(), state.get(), entry);

        var snap = state.get();
        Entry after = snap.entries().get(0);
        assertThat(after.status()).isEqualTo("FAILED");
        assertThat(after.count()).isEqualTo(3000);
        assertThat(after.error()).contains("model timeout");
        assertThat(after.nextRunAt()).isNotBlank();
        assertThat(snap.total()).isEqualTo(3000);
        assertThat(snap.computedAt()).isEqualTo(OLD_TIME);
    }

    @Test
    void refreshNowRunsImmediatelyWithoutScheduler() {
        var entry = new Entry("重庆测试中学", 2000, "manual", "DONE",
            "旧来源", "", "", false, "", 0, "", "", "");
        stubStore(entry);
        var config = new BasicConfig();
        config.setStudentCountEnabled(true);
        config.setStudentCountAiEnabled(true);
        when(settingConfigMember.getBasicConfig()).thenReturn(Mono.just(config));
        when(schoolResolver.schoolOfMember("")).thenReturn(Mono.just(""));
        when(extractorProvider.getIfAvailable()).thenReturn(extractor);
        when(web.search(anyString())).thenReturn(Mono.just(List.of(
            new Hit("重庆测试中学简介", "https://www.test.edu.cn/s", "在校学生 2600 人"))));
        when(web.fetchExcerpt(anyString(), anyString())).thenReturn(Mono.just("现有在校学生 2600 人"));
        when(extractor.extract(anyString(), anyString(), anyList()))
            .thenReturn(Mono.just(new Extraction(2600, "重庆测试中学简介",
                "https://www.test.edu.cn/s", "2026", false, "")));

        // 注意：没有调用 startScheduler()，手动重算依然立即完成
        var res = service().refreshNow("", "重庆测试中学").block();

        assertThat(res).isNotNull();
        assertThat(res.get("accepted")).isEqualTo(true);
        assertThat(res.get("status")).isEqualTo("DONE");
        assertThat(String.valueOf(res.get("message"))).contains("2600");
        assertThat(state.get().entries().get(0).mode()).isEqualTo("manual");
        assertThat(state.get().total()).isEqualTo(2600);
    }

    @Test
    void refreshAllSkipsManualEntries() {
        var manual = new Entry("人工学校", 1500, "manual", "DONE", "", "", "",
            false, "", 0, "", "", "");
        stubStore(manual);
        var config = new BasicConfig();
        config.setStudentCountEnabled(true);
        config.setStudentCountAiEnabled(true);
        when(settingConfigMember.getBasicConfig()).thenReturn(Mono.just(config));

        var res = service().refreshAll().block();

        assertThat(res).isNotNull();
        assertThat(res.get("accepted")).isEqualTo(false);
        assertThat(res.get("status")).isEqualTo("empty");
        assertThat(state.get().entries().get(0).status()).isEqualTo("DONE");
        assertThat(state.get().total()).isEqualTo(1500);
    }

    @Test
    void mergeBySchoolRespectsDeletionTombstones() {
        var older = new Entry("已删除学校", 3000, "ai", "DONE", "", "", "",
            false, "", 0, "", "2026-01-01T00:00:00Z", "");
        var newer = new Entry("已删除学校", 4000, "ai", "DONE", "", "", "",
            false, "", 0, "", "2026-02-01T00:00:00Z", "");
        var kept = new Entry("保留学校", 1000, "manual", "DONE", "", "", "",
            false, "", 0, "", "2026-01-01T00:00:00Z", "");

        var merged = StudentCountStore.mergeBySchool(
            List.of(kept), List.of(older, newer), java.util.Set.of("已删除学校"));
        assertThat(merged).extracting(Entry::school).containsExactly("保留学校");

        var withoutTombstone = StudentCountStore.mergeBySchool(
            List.of(kept), List.of(older, newer), java.util.Set.of());
        assertThat(withoutTombstone).extracting(Entry::school)
            .containsExactly("保留学校", "已删除学校");
        assertThat(withoutTombstone.get(1).count()).isEqualTo(4000);
    }

    @Test
    void tombstoneExpiresAfterTtlAndReAddedSchoolIsNotBlocked() {
        long expiredMillis = System.currentTimeMillis()
            - StudentCountStore.TOMBSTONE_TTL.toMillis() - 60_000L;
        String expiredTombstone = "同名学校|" + expiredMillis;
        String activeTombstone = "另一学校|" + System.currentTimeMillis();

        assertThat(StudentCountStore.pruneExpired(
            java.util.Set.of(expiredTombstone, activeTombstone), Instant.now()))
            .containsExactly(activeTombstone);
    }
}
