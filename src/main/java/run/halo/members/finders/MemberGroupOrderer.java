package run.halo.members.finders;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import run.halo.members.service.IpRegionLocator.IpRegion;
import run.halo.members.vo.MemberGroupVo;

/**
 * 成员页分组排序器：固定前置分组 → 访客 IP 归属地匹配分组 → 其余分组按原顺序。
 * 纯函数，不修改传入列表，便于单测与缓存复用。
 */
public final class MemberGroupOrderer {

    private static final String[] REGION_SUFFIXES = {
        "特别行政区", "维吾尔自治区", "壮族自治区", "回族自治区", "自治区", "自治州", "地区", "省", "市"
    };

    private MemberGroupOrderer() {}

    public static List<MemberGroupVo> order(List<MemberGroupVo> groups,
        List<String> pinnedNames, Optional<IpRegion> region) {
        if (groups == null || groups.isEmpty()) {
            return new ArrayList<>();
        }
        List<MemberGroupVo> result = new ArrayList<>(groups.size());
        boolean[] used = new boolean[groups.size()];

        // 1. 后台指定前置：严格按填写顺序，同名匹配显示名或分组标识
        if (pinnedNames != null) {
            for (String pinned : pinnedNames) {
                if (pinned == null || pinned.isBlank()) {
                    continue;
                }
                String target = pinned.trim();
                for (int i = 0; i < groups.size(); i++) {
                    if (!used[i] && matchesExact(groups.get(i), target)) {
                        used[i] = true;
                        result.add(groups.get(i));
                    }
                }
            }
        }

        // 2. IP 归属地：先按城市名匹配，城市无对应分组再按省份名匹配（避免一次拉上前一组省份标签）
        if (region != null && region.isPresent()) {
            String cityKey = regionKeyword(region.get().city());
            String provinceKey = regionKeyword(region.get().province());
            List<String> keys = new ArrayList<>(2);
            if (!cityKey.isEmpty()) {
                keys.add(cityKey.toLowerCase(Locale.ROOT));
            }
            if (!provinceKey.isEmpty() && !provinceKey.equalsIgnoreCase(cityKey)) {
                keys.add(provinceKey.toLowerCase(Locale.ROOT));
            }
            for (String key : keys) {
                List<MemberGroupVo> matched = new ArrayList<>();
                for (int i = 0; i < groups.size(); i++) {
                    if (!used[i]) {
                        String label = displayName(groups.get(i)).toLowerCase(Locale.ROOT);
                        if (label.contains(key)) {
                            matched.add(groups.get(i));
                        }
                    }
                }
                if (!matched.isEmpty()) {
                    for (MemberGroupVo g : matched) {
                        for (int i = 0; i < groups.size(); i++) {
                            if (!used[i] && groups.get(i) == g) {
                                used[i] = true;
                                break;
                            }
                        }
                    }
                    result.addAll(matched);
                    break;
                }
            }
        }

        // 3. 其余分组保持原相对顺序
        for (int i = 0; i < groups.size(); i++) {
            if (!used[i]) {
                result.add(groups.get(i));
            }
        }
        return result;
    }

    private static boolean matchesExact(MemberGroupVo group, String target) {
        if (group.getMetadata() != null && group.getMetadata().getName() != null
            && group.getMetadata().getName().trim().equalsIgnoreCase(target)) {
            return true;
        }
        String label = displayName(group);
        return !label.isEmpty() && label.trim().equalsIgnoreCase(target);
    }

    private static String displayName(MemberGroupVo group) {
        return group.getSpec() != null && group.getSpec().getDisplayName() != null
            ? group.getSpec().getDisplayName().trim() : "";
    }

    /** 把「重庆市」「四川省」「新疆维吾尔自治区」等规整为「重庆」「四川」「新疆」短关键词。 */
    static String regionKeyword(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim();
        for (String suffix : REGION_SUFFIXES) {
            if (value.endsWith(suffix) && value.length() > suffix.length()) {
                value = value.substring(0, value.length() - suffix.length());
                break;
            }
        }
        if (value.length() < 2 || value.equals("中国") || value.equals("未知")
            || value.equalsIgnoreCase("unknown")) {
            return "";
        }
        return value;
    }
}
