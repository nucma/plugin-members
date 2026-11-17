package run.halo.members.service;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import run.halo.members.service.SchoolDictService.Entry;

/**
 * 学校字典的匹配与收录口径测试。
 *
 * <p>规范化匹配错了会把两所不同的学校并成一所（星图上就多出一条莫须有的线），
 * 所以这里把「怎么算同一所」和「什么情况下不收」钉住。</p>
 */
class SchoolDictStoreTest {

    private static Entry entry(String name, List<String> alias, String district) {
        return new Entry(name, alias, "重庆市", "重庆市", district, "完中", "公办",
            "沙坪坝区教委", List.of("七龙珠"), "官网", "https://a.cn", null, null, "manual", true);
    }

    private static final List<Entry> DICT = List.of(
        entry("重庆市南开中学", List.of("重庆市南开中学校", "南开中学"), "沙坪坝区"),
        entry("重庆市大足一中", List.of("大足一中"), "大足区"));

    @Test
    @DisplayName("全称、带「学校」尾、带间隔号都能对上同一所")
    void normalizedMatch() {
        for (var alias : List.of("重庆南开中学", "重庆市南开中学校", "南开中学", "重庆市·南开中学")) {
            assertThat(SchoolDictStore.find(DICT, alias))
                .as(alias)
                .isNotNull();
        }
        // 只写「重庆南开」这种两字简称，字典里没登记就不认：宁可少一条线也不猜
        assertThat(SchoolDictStore.find(DICT, "重庆南开")).isNull();
    }

    @Test
    @DisplayName("查不到就返回 null：不做字头模糊匹配")
    void noPrefixFuzzyMatch() {
        // 「育才」开头能把龙水湖育才和育才中学并成一所，这类命中一律不许发生
        assertThat(SchoolDictStore.find(DICT, "重庆市育才中学校")).isNull();
        assertThat(SchoolDictStore.find(DICT, "")).isNull();
        assertThat(SchoolDictStore.find(List.of(), "重庆市南开中学")).isNull();
    }

    @Test
    @DisplayName("不同区的两所学校不会被当成同一所")
    void distinctSchoolsStayDistinct() {
        assertThat(SchoolDictStore.find(DICT, "重庆市大足一中").district())
            .isEqualTo("大足区");
        assertThat(SchoolDictStore.find(DICT, "重庆市南开中学").district())
            .isEqualTo("沙坪坝区");
    }

    @Test
    @DisplayName("去头去尾的规范化规则")
    void normalizeRules() {
        assertThat(SchoolDictStore.normalize(" 重庆市南开　中学 ")).isEqualTo("南开中学");
        // 「中学校」结尾会被削成「南开中」，别名表里同一所也按同样规则登记，所以仍能对上
        assertThat(SchoolDictStore.normalize("重庆市南开中学校")).isEqualTo("南开中");
        // 「学校」只有超过四字才去，「重庆市珊瑚学校」削成「珊瑚」就会认错校
        assertThat(SchoolDictStore.normalize("重庆市珊瑚学校")).isEqualTo("珊瑚学校");
    }
}
