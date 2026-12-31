package run.halo.members.service.impl;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.members.Member;
import run.halo.members.MemberGroup;
import run.halo.members.service.MemberStatisticsService;

/**
 * 成员统计分析服务实现
 * 
 * @author Sky
 * @since 2.1.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemberStatisticsServiceImpl implements MemberStatisticsService {
    
    private final ReactiveExtensionClient client;
    
    @Override
    public Mono<OverallStatistics> getOverallStatistics() {
        log.debug("获取总体统计信息");
        
        return Mono.zip(
            // 获取所有成员
            client.listAll(Member.class, new run.halo.app.extension.ListOptions(),
                run.halo.app.extension.ExtensionUtil.defaultSort()).collectList(),
            // 获取所有分组
            client.listAll(MemberGroup.class, new run.halo.app.extension.ListOptions(),
                run.halo.app.extension.ExtensionUtil.defaultSort()).count()
        ).map(tuple -> {
            var members = tuple.getT1();
            int totalGroups = tuple.getT2().intValue();
            
            int total = members.size();
            int approved = (int) members.stream()
                .filter(m -> "APPROVED".equals(statusOf(m)))
                .count();
            int pending = (int) members.stream()
                .filter(m -> "PENDING".equals(statusOf(m)))
                .count();
            int rejected = (int) members.stream()
                .filter(m -> "REJECTED".equals(statusOf(m)))
                .count();
            
            double approvalRate = total > 0 ? (double) approved / total * 100 : 0;
            
            // 最受欢迎的分组（分组口径统一 trim/空白归为「未分组」）
            String mostPopularGroup = members.stream()
                .collect(Collectors.groupingBy(
                    MemberStatisticsServiceImpl::groupKey,
                    Collectors.counting()
                ))
                .entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("无");
            
            // 最受欢迎的学校（学校口径统一 trim/空白归为「未知」）
            String mostPopularSchool = members.stream()
                .collect(Collectors.groupingBy(
                    MemberStatisticsServiceImpl::schoolKey,
                    Collectors.counting()
                ))
                .entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("无");
            
            return new OverallStatistics(
                total,
                approved,
                pending,
                rejected,
                totalGroups,
                Math.round(approvalRate * 100.0) / 100.0,
                mostPopularGroup,
                mostPopularSchool
            );
        });
    }
    
    @Override
    public Mono<Map<String, Integer>> getGroupStatistics() {
        log.debug("获取分组统计");
        
        return client.listAll(Member.class, new run.halo.app.extension.ListOptions(),
                run.halo.app.extension.ExtensionUtil.defaultSort())
            .collect(Collectors.groupingBy(
                MemberStatisticsServiceImpl::groupKey,
                Collectors.collectingAndThen(Collectors.counting(), Long::intValue)
            ))
            .map(map -> map.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .collect(Collectors.toMap(
                    Map.Entry::getKey,
                    Map.Entry::getValue,
                    (e1, e2) -> e1,
                    LinkedHashMap::new
                ))
            );
    }
    
    @Override
    public Mono<Map<String, Integer>> getStatusStatistics() {
        log.debug("获取状态统计");
        
        return client.listAll(Member.class, new run.halo.app.extension.ListOptions(),
                run.halo.app.extension.ExtensionUtil.defaultSort())
            .collect(Collectors.groupingBy(
                m -> statusOf(m) == null || statusOf(m).isBlank() ? "UNKNOWN" : statusOf(m).trim(),
                Collectors.collectingAndThen(Collectors.counting(), Long::intValue)
            ));
    }
    
    @Override
    public Mono<Map<String, Integer>> getSchoolStatistics() {
        log.debug("获取学校统计（Top 10）");
        
        return client.listAll(Member.class, new run.halo.app.extension.ListOptions(),
                run.halo.app.extension.ExtensionUtil.defaultSort())
            .collect(Collectors.groupingBy(
                MemberStatisticsServiceImpl::schoolKey,
                Collectors.collectingAndThen(Collectors.counting(), Long::intValue)
            ))
            .map(map -> map.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(10)
                .collect(Collectors.toMap(
                    Map.Entry::getKey,
                    Map.Entry::getValue,
                    (e1, e2) -> e1,
                    LinkedHashMap::new
                ))
            );
    }
    
    /** 空 spec/空 metadata 的成员不能让统计整条链 NPE。 */
    private static String statusOf(Member member) {
        if (member == null || member.getSpec() == null) {
            return null;
        }
        return member.getSpec().getStatus();
    }

    /** 分组统计口径：trim 后为空或不存在的分组统一记为「未分组」。 */
    private static String groupKey(Member member) {
        if (member == null || member.getSpec() == null) {
            return "未分组";
        }
        String group = member.getSpec().getGroupName();
        if (group == null || group.isBlank()) {
            return "未分组";
        }
        return group.trim();
    }

    /** 学校统计口径：trim 后为空记为「未知」，避免同名学校因空白被拆成两组。 */
    private static String schoolKey(Member member) {
        if (member == null || member.getSpec() == null) {
            return "未知";
        }
        String school = member.getSpec().getSchool();
        if (school == null || school.isBlank()) {
            return "未知";
        }
        return school.trim();
    }

    @Override
    public Mono<Map<String, Integer>> getApplicationTrend(int days) {
        log.debug("获取最近{}天的申请趋势", days);
        
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd");
        LocalDate startDate = LocalDate.now().minusDays(days - 1);
        Instant cutoffTime = startDate.atStartOfDay(ZoneId.systemDefault()).toInstant();
        
        return client.listAll(Member.class, new run.halo.app.extension.ListOptions(),
                run.halo.app.extension.ExtensionUtil.defaultSort())
            .filter(member -> {
                Instant creationTime = member.getMetadata() == null
                    ? null : member.getMetadata().getCreationTimestamp();
                return creationTime != null && !creationTime.isBefore(cutoffTime);
            })
            .collect(Collectors.groupingBy(
                member -> {
                    Instant creationTime = member.getMetadata().getCreationTimestamp();
                    LocalDate date = creationTime.atZone(ZoneId.systemDefault()).toLocalDate();
                    return date.format(formatter);
                },
                Collectors.collectingAndThen(Collectors.counting(), Long::intValue)
            ))
            .map(map -> {
                Map<String, Integer> result = new LinkedHashMap<>();
                for (int i = 0; i < days; i++) {
                    String dateStr = startDate.plusDays(i).format(formatter);
                    result.put(dateStr, map.getOrDefault(dateStr, 0));
                }
                return result;
            });
    }
}
