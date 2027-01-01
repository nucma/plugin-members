package run.halo.members;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 成员分组实体
 * @since 1.0.0
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "member.plugin.halo.run", version = "v1alpha1", 
     kind = "MemberGroup", plural = "membergroups", singular = "membergroup")
public class MemberGroup extends AbstractExtension {

    @Valid
    private MemberGroupSpec spec;

    @Data
    public static class MemberGroupSpec {
        @NotBlank(message = "分组显示名不能为空")
        @Size(max = 100, message = "分组显示名不能超过 100 字符")
        @Pattern(regexp = "^[^\\p{Cntrl}]{1,100}$", message = "分组显示名不能含控制字符")
        private String displayName;

        @Size(max = 500, message = "分组描述不能超过 500 字符")
        private String description;
    }
}
