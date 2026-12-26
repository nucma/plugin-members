package run.halo.members;

import lombok.Getter;
import org.springframework.context.ApplicationEvent;

/**
 * 已通过成员的学校发生变化。
 *
 * <p>与 {@link ReviewMemberEvent} 分开：审核事件还会触发通知，学校变更只用于在校生统计增量更新。
 * 事件里带的是变更后的成员，学校名从 spec 读。</p>
 *
 * @since 0.0.50
 */
@Getter
public class MemberSchoolChangedEvent extends ApplicationEvent {

    private final Member member;

    public MemberSchoolChangedEvent(Object source, Member member) {
        super(source);
        this.member = member;
    }
}
