package run.halo.members;

import lombok.Getter;
import org.springframework.context.ApplicationEvent;

/**
 * 成员申请事件
 * @since 1.0.34
 */
@Getter
public class MemberEvent extends ApplicationEvent {

    private final Member member;

    /** 免登录审核 token 明文：只随事件传给通知发布器，绝不写进成员注解。 */
    private final String reviewToken;

    public MemberEvent(Object source, Member member) {
        this(source, member, "");
    }

    public MemberEvent(Object source, Member member, String reviewToken) {
        super(source);
        this.member = member;
        this.reviewToken = reviewToken == null ? "" : reviewToken;
    }
}
