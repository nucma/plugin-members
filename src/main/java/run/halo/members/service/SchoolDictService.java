package run.halo.members.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Mono;

/**
 * 学校字典补全：把「重庆市第 X 中学」这类校名翻译成省 / 市 / 区县 / 学段 / 性质 / 主管 / 圈层 /
 * 集团归属，供关系网的地缘层（P2）与结构层（P1）使用。
 *
 * <p>为什么放到后台：规范 §三 要求区县、集团来自「学校字典」而不是模型临场猜测，
 * 而字典在主题里硬编码时每加一所学校就得改一次主题、重新发包。改成后台按需补全后，
 * 新成员审批通过 → 十分钟防抖 → 只查字典里缺的那几所 → 落进 ConfigMap，
 * 主题只读结果（读不到再回落内置字典），发版频率和解耦度都回来了。</p>
 *
 * <p>该能力依赖 AI Foundation；站点未安装或未启用时不注册实现，
 * 调用方需通过 {@code ObjectProvider} 取用并在为空时回落主题内置字典。</p>
 *
 * @since 0.0.36
 */
public interface SchoolDictService {

    /**
     * 补全字典中还没有的学校。
     *
     * @param names 待补全的校名（已去重、已确认字典里没有）
     * @return 查得到的条目；模型认为不确定的学校可以不出现在结果里
     */
    Mono<List<Entry>> complete(List<String> names);

    /**
     * 一所学校的档案（规范 §四 {@code schools[]} 的元素）。
     *
     * @param name      规范校名
     * @param alias     别名 / 简称，用于把成员手填的校名对上规范名
     * @param province  省 / 直辖市
     * @param city      地级市
     * @param district  区县；为空表示不确定，该学校不参与 P2 地缘
     * @param stage     学段（高中 / 初中 / 完中…）
     * @param type      办学性质（公办 / 民办）
     * @param authority 主管部门
     * @param circles   圈层（七龙珠、市重点…），共同圈层比同区县更有说服力
     * @param src       依据标题（哪个官网 / 政府文件说的）
     * @param srcUrl    依据链接
     * @param group     作为成员校挂靠的集团（谁办的）
     * @param operator  作为主办校输出的关系（云校班 / 托管）
     * @param source    {@code ai} = 模型补全，{@code manual} = 人工核对过
     * @param verified  是否人工核实；只有它为真，结构层才允许画实线
     */
    record Entry(String name, List<String> alias, String province, String city, String district,
                 String stage, String type, String authority, List<String> circles, String src,
                 String srcUrl, Rel group, Rel operator, String source, boolean verified) {

        /**
         * 一条结构关系。
         *
         * @param host 主办校规范名（必须是联盟成员才成边，见规范 §2.6）
         * @param kind {@code group-school} / {@code cloud-class} / {@code trusteeship}
         * @param since 起始年份，可为空
         */
        public record Rel(String host, String kind, String since) {
        }

        public Map<String, Object> toMap() {
            var map = new LinkedHashMap<String, Object>();
            map.put("name", name);
            map.put("alias", alias == null ? List.of() : alias);
            map.put("province", nullToEmpty(province));
            map.put("city", nullToEmpty(city));
            map.put("district", nullToEmpty(district));
            map.put("stage", nullToEmpty(stage));
            map.put("type", nullToEmpty(type));
            map.put("authority", nullToEmpty(authority));
            map.put("circles", circles == null ? List.of() : circles);
            map.put("src", nullToEmpty(src));
            map.put("srcUrl", nullToEmpty(srcUrl));
            map.put("group", group == null ? null : relOf(group));
            map.put("operator", operator == null ? null : relOf(operator));
            map.put("source", nullToEmpty(source));
            map.put("verified", verified);
            return map;
        }

        private static Map<String, Object> relOf(Rel rel) {
            var map = new LinkedHashMap<String, Object>();
            map.put("host", nullToEmpty(rel.host()));
            map.put("kind", nullToEmpty(rel.kind()));
            map.put("since", nullToEmpty(rel.since()));
            return map;
        }

        /** 给提示词用的一行摘要：字典是后台核实过的，模型照抄即可。 */
        public String[] geoLine() {
            return List.of(
                    "省 " + nullToEmpty(province),
                    "市 " + nullToEmpty(city),
                    "区县 " + nullToEmpty(district),
                    "学段 " + nullToEmpty(stage),
                    "性质 " + nullToEmpty(type),
                    "主管 " + nullToEmpty(authority),
                    "圈层 " + (circles == null || circles.isEmpty() ? "—"
                        : String.join("、", circles)))
                .toArray(String[]::new);
        }

        private static String nullToEmpty(String value) {
            return value == null ? "" : value;
        }
    }
}
