package run.halo.members.service;

import reactor.core.publisher.Mono;
import run.halo.members.Member;
import run.halo.members.endpoint.MemberEndpoint;

/**
 * 成员服务接口
 * @since 1.0.0
 */
public interface MemberService {

    /**
     * 提交成员申请
     */
    Mono<Member> submitMember(MemberEndpoint.MemberSubmitRequest request);

    /**
     * 提交成员申请（官方直通模式：直接审核通过，并默认关闭新成员的「已认证」徽标）。
     * 默认方法保持接口单抽象方法，兼容既有 mock / lambda 实现。
     */
    default Mono<Member> submitMember(MemberEndpoint.MemberSubmitRequest request,
                                      boolean officialBypass) {
        return submitMember(request);
    }
}
