package run.halo.members.service;

import java.util.List;

import reactor.core.publisher.Mono;

/**
 * 成员批量操作服务接口
 * 提供批量审核、删除、导出等功能
 * 
 * @author Sky
 * @since 2.1.0
 */
public interface MemberBatchService {
    
    /**
     * 批量审核成员
     * 
     * @param memberNames 成员名称列表
     * @param approved 是否通过审核
     * @return 操作结果
     */
    Mono<BatchOperationResult> batchApprove(List<String> memberNames, boolean approved);
    
    /**
     * 批量删除成员
     * 
     * @param memberNames 成员名称列表
     * @return 操作结果
     */
    Mono<BatchOperationResult> batchDelete(List<String> memberNames);
    
    /**
     * 批量修改分组
     * 
     * @param memberNames 成员名称列表
     * @param groupName 目标分组名称
     * @return 操作结果
     */
    Mono<BatchOperationResult> batchChangeGroup(List<String> memberNames, String groupName);
    
    /**
     * 导出成员数据（CSV格式）
     * 
     * @param memberNames 成员名称列表（为空则导出全部）
     * @return CSV内容
     */
    Mono<String> exportToCSV(List<String> memberNames);
    
    /**
     * 导出成员数据（JSON格式）
     * 
     * @param memberNames 成员名称列表（为空则导出全部）
     * @return JSON内容
     */
    Mono<String> exportToJSON(List<String> memberNames);

    /** 流式导出 CSV 分块（端点直接写响应流，避免全量驻留内存）。 */
    reactor.core.publisher.Flux<String> exportToCSVChunks(List<String> memberNames);

    /** 流式导出 JSON 分块。 */
    reactor.core.publisher.Flux<String> exportToJSONChunks(List<String> memberNames);

    /** 响应发出前逐条预检导出内容（不拼全文），缺失/空 spec/超限均抛错以便映射 400/413。 */
    reactor.core.publisher.Mono<Void> precheckExport(List<String> memberNames, boolean json);

    /** 发射预检缓存的分片，避免预检与发射双取数竞态（HALO-219/250）。 */
    reactor.core.publisher.Flux<String> cachedExportChunks(List<String> memberNames, boolean json);
    
    /**
     * 批量导入成员（从JSON数据）
     * 
     * @param jsonData JSON格式的成员数据
     * @param defaultGroup 默认分组（如果数据中未指定）
     * @return 操作结果
     */
    Mono<BatchOperationResult> batchImportFromJSON(String jsonData, String defaultGroup);
    
    /**
     * 批量导入成员（从CSV数据）
     * 
     * @param csvData CSV格式的成员数据
     * @param defaultGroup 默认分组（如果数据中未指定）
     * @return 操作结果
     */
    Mono<BatchOperationResult> batchImportFromCSV(String csvData, String defaultGroup);
    
    /**
     * 批量操作结果
     */
    record BatchOperationResult(
        int total,
        int success,
        int failed,
        List<String> failedMembers,
        String message
    ) {
        public static BatchOperationResult success(int total) {
            return new BatchOperationResult(total, total, 0, List.of(), "操作成功");
        }
        
        public static BatchOperationResult partial(int total, int success, List<String> failedMembers) {
            return new BatchOperationResult(
                total, 
                success, 
                total - success, 
                failedMembers, 
                String.format("部分成功：成功 %d，失败 %d", success, total - success)
            );
        }
        
        public static BatchOperationResult failed(int total, String message) {
            return new BatchOperationResult(total, 0, total, List.of(), message);
        }
    }
}
