package run.halo.members;

import lombok.Getter;
import org.springframework.context.ApplicationEvent;

/**
 * 成员被删除（finalizer 移除完成）。
 *
 * <p>仅供在校生统计对账：删除后旧学校不应再计入公开总数。
 */
@Getter
public class MemberRemovedEvent extends ApplicationEvent {

    private final Member member;

    public MemberRemovedEvent(Object source, Member member) {
        super(source);
        this.member = member;
    }
}
