package run.halo.members.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import reactor.core.publisher.Mono;

/**
 * 学校关联分析：判断成员所属学校之间是否存在结构、地缘或行为关系。
 *
 * <p>该能力依赖 AI Foundation。站点未安装或未启用时不会注册实现，
 * 调用方需通过 {@code ObjectProvider} 取用，并在为空时降级为「无关联」。</p>
 *
 * <p>字段结构对齐《成员关系网-关系规范》§四：前台按 {@code layer} 决定线型、
 * 按 {@code category} 决定关系名，按 {@code verified} + {@code evidence} 决定
 * 「能不能画线、点开看谁说的」。多出来的字段一律可空，旧主题只读
 * a/b/strength/category/reason，忽略新字段即可，不会渲染失败。</p>
 *
 * @since 1.15.0
 */
public interface SchoolAffinityService {

    /**
     * 按给定选项分析学校之间的关联。
     *
     * @param schools 去重后的学校名称
     * @param options 分析维度、条数上限与学校字典摘要
     * @return 关联边列表；无关联时返回空列表
     */
    Mono<List<AffinityLink>> analyze(List<String> schools, AffinityOptions options);

    /**
     * 关系类型表（规范 §一）。层、优先级、权重、是否有向、画不画线全部收在这里，
     * 免得提示词、解析、前台三处各写一份口径然后互相漂移。
     */
    enum Relation {
        GROUP_SCHOOL("group-school", "structure", 1, 0.90, true, true),
        CLOUD_CLASS("cloud-class", "structure", 1, 0.85, true, true),
        TRUSTEESHIP("trusteeship", "structure", 1, 0.68, true, true),
        SAME_SCHOOL("same-school", "geo", 2, 0.62, false, true),
        SAME_DISTRICT("same-district", "geo", 2, 0.52, false, true),
        COOPERATION("cooperation", "activity", 3, 0.30, false, true),
        ORGANIZATION("organization", "organization", 4, 0.38, false, true),
        // 背景层：规范 §一 明确「不画线」，只作为共同点标签与分组依据
        SAME_CITY("same-city", "background", 5, 0.45, false, false),
        SAME_PROVINCE("same-province", "background", 5, 0.32, false, false),
        SAME_CIRCLE("same-circle", "background", 5, 0.40, false, false),
        SAME_AUTHORITY("same-authority", "background", 5, 0.00, false, false);

        private final String key;
        private final String layer;
        private final int priority;
        private final double weight;
        private final boolean directed;
        private final boolean drawable;

        Relation(String key, String layer, int priority, double weight, boolean directed,
                 boolean drawable) {
            this.key = key;
            this.layer = layer;
            this.priority = priority;
            this.weight = weight;
            this.directed = directed;
            this.drawable = drawable;
        }

        public String key() {
            return key;
        }

        public String layer() {
            return layer;
        }

        public int priority() {
            return priority;
        }

        public double weight() {
            return weight;
        }

        public boolean directed() {
            return directed;
        }

        public boolean drawable() {
            return drawable;
        }

        /** 模型可能回中文关系名或旧键，这里只认规范里的英文键，认不出就返回空。 */
        public static Relation fromKey(String value) {
            if (value == null) {
                return null;
            }
            var normalized = value.trim().toLowerCase();
            for (Relation relation : values()) {
                if (relation.key.equals(normalized)) {
                    return relation;
                }
            }
            return null;
        }
    }

    /**
     * 分析选项。
     *
     * @param aspects  参与判断的维度（{@code cooperation} / {@code region} / {@code organization}）
     * @param maxLinks 最多返回的关联边数量
     * @param geo      学校字典摘要，键为校名、值为「省 市 区县」；模型据此判断地缘关系，
     *                 拿不到字典时为空，此时地缘一律不输出（规范 §三：区县为空不参与 P2）
     */
    record AffinityOptions(Set<String> aspects, int maxLinks, Map<String, String[]> geo) {

        public static final Set<String> ALL_ASPECTS =
            Set.of("cooperation", "region", "organization");

        public static AffinityOptions defaults() {
            return new AffinityOptions(ALL_ASPECTS, 12, Map.of());
        }

        public AffinityOptions {
            if (aspects == null || aspects.isEmpty()) {
                aspects = ALL_ASPECTS;
            }
            if (maxLinks < 1) {
                maxLinks = 12;
            }
            maxLinks = Math.min(maxLinks, 40);
            geo = geo == null ? Map.of() : Map.copyOf(geo);
        }

        public AffinityOptions(Set<String> aspects, int maxLinks) {
            this(aspects, maxLinks, Map.of());
        }
    }

    /**
     * 一条关联边（规范 §四 links[] 的元素）。
     *
     * @param a          学校 / 成员 A
     * @param b          学校 / 成员 B
     * @param strength   关联强度 0-1
     * @param layer      structure / geo / activity / organization / background
     * @param category   规范 §一 的英文键
     * @param direction  有向边的「主办校 -&gt; 承办校」，无向为 null
     * @param reason     ≤40 字，说明「凭什么」
     * @param points     共同点标签，≤3 条、每条 ≤12 字
     * @param evidence   依据链接；structure 层没有它就不算核实
     * @param confidence 置信度 0-1，&lt;0.5 前台不画线只进灰列
     * @param verified   是否人工核实过
     */
    record AffinityLink(String a, String b, double strength, String layer, String category,
                        String direction, String reason, List<String> points,
                        List<Evidence> evidence, double confidence, boolean verified) {

        /** 依据来源；{@code url} 为空表示「有说法但没链接」，前台据此标「未提供来源」。 */
        public record Evidence(String title, String url, String date) {
        }

        /**
         * 转成接口响应里的 Map。响应与 MCP 工具输出共用这一份，
         * 免得两处各排一遍字段名后写漏一个键。
         */
        public Map<String, Object> toMap() {
            var map = new LinkedHashMap<String, Object>();
            map.put("a", a);
            map.put("b", b);
            map.put("strength", strength);
            map.put("layer", layer);
            map.put("category", category);
            if (direction != null && !direction.isBlank()) {
                map.put("direction", direction);
            }
            map.put("reason", reason == null ? "" : reason);
            map.put("points", points == null ? List.of() : points);
            map.put("evidence", evidence == null ? List.of() : evidence.stream()
                .map(item -> {
                    var one = new LinkedHashMap<String, Object>();
                    one.put("title", item.title() == null ? "" : item.title());
                    one.put("url", item.url() == null ? "" : item.url());
                    if (item.date() != null && !item.date().isBlank()) {
                        one.put("date", item.date());
                    }
                    return one;
                }).toList());
            map.put("confidence", confidence);
            map.put("verified", verified);
            return map;
        }
    }

    /** 规范 §二.4：strength 低于该值不进连线；与后台 affinityMinStrength 默认值一致。 */
    double MIN_STRENGTH = 0.35;

    /** 规范 §二.5：每个成员最多 12 条边，超出按权重截断。 */
    int MAX_EDGES_PER_MEMBER = 12;

    /**
     * 同一对学校只留一条边（规范 §二.1：P1 &gt; P2 &gt; P3 &gt; P4，同层取权重高者）。
     * 输入顺序无关，结果按「优先级升序、同优先级权重降序」稳定排列。
     */
    static List<AffinityLink> dedupeByPairPriority(List<AffinityLink> links) {
        var byPair = new LinkedHashMap<String, AffinityLink>();
        for (var link : links) {
            var relation = Relation.fromKey(link.category());
            if (relation == null) {
                continue;
            }
            var pairKey = pairKey(link.a(), link.b());
            var kept = byPair.get(pairKey);
            if (kept == null || isStronger(relation, link, Relation.fromKey(kept.category()), kept)) {
                byPair.put(pairKey, link);
            }
        }
        var sorted = new ArrayList<>(byPair.values());
        sorted.sort((left, right) -> {
            var l = Relation.fromKey(left.category());
            var r = Relation.fromKey(right.category());
            if (l.priority() != r.priority()) {
                return Integer.compare(l.priority(), r.priority());
            }
            return Double.compare(right.strength(), left.strength());
        });
        return List.copyOf(sorted);
    }

    private static boolean isStronger(Relation candidate, AffinityLink candidateLink,
                                      Relation existing, AffinityLink existingLink) {
        if (existing == null) {
            return true;
        }
        if (candidate.priority() != existing.priority()) {
            return candidate.priority() < existing.priority();
        }
        return candidateLink.strength() > existingLink.strength();
    }

    /** 无向意义下的配对键：A|B 与 B|A 视为同一条边。 */
    static String pairKey(String a, String b) {
        return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
    }
}
