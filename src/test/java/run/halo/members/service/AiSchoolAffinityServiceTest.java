package run.halo.members.service;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import run.halo.members.service.SchoolAffinityService.AffinityLink;
import run.halo.members.service.SchoolAffinityService.AffinityOptions;
import run.halo.members.service.SchoolAffinityService.Relation;

/**
 * 关系契约的口径测试（《成员关系网-关系规范》§一 / §二 / §三）。
 *
 * <p>这里锁的是「什么情况下这条关系会被丢掉」——它们直接决定星图上有没有一条线，
 * 出错时不会报错，只会画出错误的连线，所以必须有测试兜着。</p>
 */
class AiSchoolAffinityServiceTest {

    private static final List<String> SCHOOLS = List.of("重庆市南开中学", "重庆市南渝中学校");

    @Test
    @DisplayName("背景层永远不进允许清单：同城同省同圈层只能当标签")
    void backgroundNeverAllowed() {
        for (Relation relation : AiSchoolAffinityService.allowedRelations(null)) {
            assertThat(relation.drawable()).isTrue();
        }
        assertThat(AiSchoolAffinityService.allowedRelations(Set.of("cooperation", "region",
            "organization")))
            .doesNotContain(Relation.SAME_CITY, Relation.SAME_PROVINCE, Relation.SAME_CIRCLE,
                Relation.SAME_AUTHORITY);
    }

    @Test
    @DisplayName("只勾「合作」时模型拿不到地缘与组织键")
    void aspectsLimitCategories() {
        assertThat(AiSchoolAffinityService.allowedRelations(Set.of("cooperation")))
            .containsExactly(Relation.COOPERATION);
        assertThat(AiSchoolAffinityService.allowedRelations(Set.of("region")))
            .containsExactlyInAnyOrder(Relation.SAME_SCHOOL, Relation.SAME_DISTRICT);
    }

    @Test
    @DisplayName("模型编出的关系键直接丢弃，不兜底成别的类型")
    void unknownCategoryDropped() {
        var links = AiSchoolAffinityService.parse("""
            [{"a":"重庆市南开中学","b":"重庆市南渝中学校","strength":0.9,"category":"兄弟学校",
            "reason":"看起来很像"}]
            """, SCHOOLS, AffinityOptions.defaults(),
            AiSchoolAffinityService.allowedRelations(null));
        assertThat(links).isEmpty();
    }

    @Test
    @DisplayName("后台没勾的维度即使被模型输出也不收")
    void unselectedAspectDropped() {
        var links = AiSchoolAffinityService.parse("""
            [{"a":"重庆市南开中学","b":"重庆市南渝中学校","strength":0.9,
            "category":"group-school","reason":"南开集团"}]
            """, SCHOOLS, AffinityOptions.defaults(),
            AiSchoolAffinityService.allowedRelations(Set.of("cooperation")));
        assertThat(links).isEmpty();
    }

    @Test
    @DisplayName("strength 低于 0.35 不成边")
    void weakLinkDropped() {
        var links = AiSchoolAffinityService.parse("""
            [{"a":"重庆市南开中学","b":"重庆市南渝中学校","strength":0.2,
            "category":"cooperation","reason":"有过一次交流"}]
            """, SCHOOLS, AffinityOptions.defaults(),
            AiSchoolAffinityService.allowedRelations(null));
        assertThat(links).isEmpty();
    }

    @Test
    @DisplayName("结构层只认人工核实：模型给的结构关系一律 verified=false")
    void structureNeverTrustedFromModel() {
        var links = AiSchoolAffinityService.parse("""
            [{"a":"重庆市南开中学","b":"重庆市南渝中学校","strength":0.9,
            "category":"group-school","reason":"南开教育集团成员校",
            "evidence":[{"title":"南开官网","url":"https://www.nankai.cq.cn","date":"2025"}]}]
            """, SCHOOLS, AffinityOptions.defaults(),
            AiSchoolAffinityService.allowedRelations(null));
        assertThat(links).hasSize(1);
        assertThat(links.get(0).verified()).isFalse();
        assertThat(links.get(0).layer()).isEqualTo("structure");
        assertThat(links.get(0).direction()).isEqualTo("重庆市南开中学 -> 重庆市南渝中学校");
    }

    @Test
    @DisplayName("同一对学校只留层级最高那条")
    void oneEdgePerPair() {
        var links = AiSchoolAffinityService.parse("""
            [{"a":"重庆市南开中学","b":"重庆市南渝中学校","strength":0.5,
            "category":"same-district","reason":"同在沙坪坝"},
            {"a":"重庆市南开中学","b":"重庆市南渝中学校","strength":0.9,
            "category":"group-school","reason":"南开教育集团"}]
            """, SCHOOLS, AffinityOptions.defaults(),
            AiSchoolAffinityService.allowedRelations(null));
        assertThat(links).hasSize(1);
        assertThat(links.get(0).category()).isEqualTo("group-school");
    }

    @Test
    @DisplayName("points 最多 3 条、每条 12 字；reason 截到 40 字")
    void textLimits() {
        var longReason = "这是一条非常非常长的理由".repeat(6);
        var json = "[{\"a\":\"重庆市南开中学\",\"b\":\"重庆市南渝中学校\",\"strength\":0.6,"
            + "\"category\":\"same-district\",\"reason\":\"" + longReason + "\","
            + "\"points\":[\"一\",\"二\",\"三\",\"四\",\"五\"]}]";
        var links = AiSchoolAffinityService.parse(json, SCHOOLS, AffinityOptions.defaults(),
            AiSchoolAffinityService.allowedRelations(null));
        assertThat(links).hasSize(1);
        assertThat(links.get(0).points()).containsExactly("一", "二", "三");
        assertThat(links.get(0).reason()).hasSize(40);
    }

    @Test
    @DisplayName("非 http(s) 链接按「没有来源」处理")
    void onlyHttpUrlsKept() {
        assertThat(AiSchoolAffinityService.httpUrl("javascript:alert(1)")).isEmpty();
        assertThat(AiSchoolAffinityService.httpUrl("/gov/2025")).isEmpty();
        assertThat(AiSchoolAffinityService.httpUrl("HTTPS://a.cn/x")).isEqualTo("HTTPS://a.cn/x");
    }

    @Test
    @DisplayName("裹一层 links 对象的返回也能读")
    void acceptsWrappedObject() {
        var links = AiSchoolAffinityService.parse("""
            {"links":[{"a":"重庆市南开中学","b":"重庆市南渝中学校","strength":0.6,
            "category":"same-district","reason":"同在沙坪坝区"}]}
            """, SCHOOLS, AffinityOptions.defaults(),
            AiSchoolAffinityService.allowedRelations(null));
        assertThat(links).hasSize(1);
    }

    @Test
    @DisplayName("模型返回为空要抛错：吞掉会让空结果被当成「分析过、确实没关系」落盘")
    void emptyResponseThrows() {
        assertThatThrownBy(() -> AiSchoolAffinityService.parse("  ", SCHOOLS,
            AffinityOptions.defaults(), AiSchoolAffinityService.allowedRelations(null)))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("字典摘要进提示词，模型才不用自己猜区县")
    void geoDictionaryReachesPrompt() {
        var options = new AffinityOptions(Set.of("region"), 12,
            Map.of("重庆市南开中学", new String[] {"沙坪坝区", "重庆市", "重庆市"}));
        assertThat(options.geo()).containsKey("重庆市南开中学");
    }

    @Test
    @DisplayName("toMap 输出规范 §四 的全套字段")
    void linkMapCarriesContractFields() {
        var map = new AffinityLink("a", "b", 0.8, "geo", "same-district", null, "同区",
            List.of("同区县"), List.of(new AffinityLink.Evidence("官网", "https://a.cn", "")),
            0.9, true).toMap();
        assertThat(map).containsKeys("a", "b", "strength", "layer", "category", "reason",
            "points", "evidence", "confidence", "verified");
        assertThat(map).doesNotContainKey("direction");
    }

    @Test
    @DisplayName("学校少于两所时不调模型")
    void singleSchoolSkipsModel() {
        var service = new AiSchoolAffinityService(null);
        assertThat(service.analyze(List.of("重庆市南开中学"), AffinityOptions.defaults())
            .block()).isEmpty();
    }
}
