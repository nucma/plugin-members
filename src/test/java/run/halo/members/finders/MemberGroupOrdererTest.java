package run.halo.members.finders;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import run.halo.app.extension.Metadata;
import run.halo.members.MemberGroup;
import run.halo.members.service.IpRegionLocator.IpRegion;
import run.halo.members.vo.MemberGroupVo;

class MemberGroupOrdererTest {

    private static MemberGroupVo group(String name, String displayName) {
        Metadata metadata = new Metadata();
        metadata.setName(name);
        MemberGroup.MemberGroupSpec spec = new MemberGroup.MemberGroupSpec();
        spec.setDisplayName(displayName);
        return MemberGroupVo.builder().metadata(metadata).spec(spec).members(List.of()).build();
    }

    private static List<String> names(List<MemberGroupVo> groups) {
        return groups.stream().map(g -> g.getSpec().getDisplayName()).toList();
    }

    private static final List<MemberGroupVo> SAMPLE = List.of(
        group("g-cq", "重庆地区"),
        group("g-hlj", "黑龙江地区"),
        group("g-core", "核心成员"),
        group("g-sc", "四川地区"),
        group("g-official", "官方成员")
    );

    @Test
    @DisplayName("固定前置分组按填写顺序排在最前，支持显示名或标识")
    void pinnedGroupsStayFirstInConfiguredOrder() {
        var ordered = MemberGroupOrderer.order(SAMPLE, List.of("g-official", "核心成员"), Optional.empty());
        assertEquals(List.of("官方成员", "核心成员", "重庆地区", "黑龙江地区", "四川地区"), names(ordered));
        // 原列表不被修改
        assertEquals("重庆地区", SAMPLE.get(0).getSpec().getDisplayName());
    }

    @Test
    @DisplayName("重庆访客：IP 地区标签紧跟在固定前置标签之后")
    void chongqingVisitorGetsChongqingRightAfterPinned() {
        var region = Optional.of(new IpRegion("重庆市", "重庆市"));
        var ordered = MemberGroupOrderer.order(SAMPLE, List.of("核心成员", "官方成员"), region);
        assertEquals(List.of("核心成员", "官方成员", "重庆地区", "黑龙江地区", "四川地区"), names(ordered));
    }

    @Test
    @DisplayName("未配置前置且获取不到 IP 时完全保持默认顺序")
    void fallbackToDefaultOrderWhenNoPinnedAndNoRegion() {
        assertEquals(names(SAMPLE),
            names(MemberGroupOrderer.order(SAMPLE, List.of(), Optional.empty())));
        assertEquals(names(SAMPLE),
            names(MemberGroupOrderer.order(SAMPLE, List.of("不存在的组"), Optional.empty())));
    }

    @Test
    @DisplayName("城市分组优先于省份分组：有沈阳地区就只提前沈阳，不把辽宁一起拉前")
    void cityGroupWinsOverProvinceGroup() {
        List<MemberGroupVo> groups = List.of(
            group("g-ln", "辽宁地区"),
            group("g-gd", "广东地区"),
            group("g-sy", "沈阳地区")
        );
        var ordered = MemberGroupOrderer.order(groups, List.of(),
            Optional.of(new IpRegion("辽宁省", "沈阳市")));
        assertEquals(List.of("沈阳地区", "辽宁地区", "广东地区"), names(ordered));
    }

    @Test
    @DisplayName("没有对应城市分组时回退省份分组")
    void provinceFallbackWhenCityGroupMissing() {
        var ordered = MemberGroupOrderer.order(SAMPLE, List.of("核心成员"),
            Optional.of(new IpRegion("四川省", "成都市")));
        assertEquals(List.of("核心成员", "四川地区", "重庆地区", "黑龙江地区", "官方成员"), names(ordered));
    }

    @Test
    @DisplayName("自治区/省/市后缀规整为短关键词")
    void normalizesRegionSuffixes() {
        assertEquals("重庆", MemberGroupOrderer.regionKeyword("重庆市"));
        assertEquals("黑龙江", MemberGroupOrderer.regionKeyword("黑龙江省"));
        assertEquals("内蒙古", MemberGroupOrderer.regionKeyword("内蒙古自治区"));
        assertEquals("新疆", MemberGroupOrderer.regionKeyword("新疆维吾尔自治区"));
        assertEquals("", MemberGroupOrderer.regionKeyword("中国"));
        assertEquals("", MemberGroupOrderer.regionKeyword("京"));
    }

    @Test
    @DisplayName("同名前置配置重复出现只排一次")
    void duplicatePinnedNamesDeduped() {
        var ordered = MemberGroupOrderer.order(SAMPLE, List.of("核心成员", "g-core"), Optional.empty());
        assertEquals(1, ordered.stream().filter(g -> "核心成员".equals(g.getSpec().getDisplayName())).count());
        assertEquals("核心成员", ordered.get(0).getSpec().getDisplayName());
    }
}
