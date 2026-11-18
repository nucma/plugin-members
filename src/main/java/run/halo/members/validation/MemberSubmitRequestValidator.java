package run.halo.members.validation;

import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import run.halo.members.endpoint.MemberEndpoint;
import run.halo.members.security.SecurityService;
import run.halo.members.utils.EmailUtils;
import run.halo.members.utils.QqLinkUtils;

/**
 * Centralized validation and normalization for anonymous member submissions.
 */
@Component
@RequiredArgsConstructor
public class MemberSubmitRequestValidator {

    private static final Pattern DISPLAY_NAME_PATTERN =
        Pattern.compile("^[\\u4e00-\\u9fa5a-zA-Z0-9\\s\\-_]+$");

    private final SecurityService securityService;

    public MemberEndpoint.MemberSubmitRequest validateAndSanitize(
        MemberEndpoint.MemberSubmitRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("提交内容不能为空");
        }

        String displayName = StringUtils.trimToEmpty(request.displayName());
        String email = StringUtils.trimToEmpty(request.email());
        String school = StringUtils.trimToEmpty(request.school());
        String qq = StringUtils.trimToEmpty(request.qq());
        String qqFriendLink = StringUtils.trimToNull(request.qqFriendLink());
        String groupName = StringUtils.trimToNull(request.groupName());

        validateDisplayName(displayName);
        validateSchool(school);
        validateQq(qq);
        // 邮箱不再由用户填写：缺省（或只填了空白）时统一按 QQ 号推导，
        // 让老客户端即使仍传空值也能提交成功。
        if (StringUtils.isBlank(email)) {
            email = EmailUtils.resolveEmail(null, qq);
        }
        validateEmail(email);
        validateQqFriendLink(qqFriendLink);

        return new MemberEndpoint.MemberSubmitRequest(
            displayName,
            email,
            school,
            qq,
            qqFriendLink,
            groupName,
            // 验证码在端点校验并消费，业务层只保留原始回传值
            request.challengeId(),
            request.captchaCode(),
            // 邮箱验证码同样由端点校验消费，这里原样透传
            request.code()
        );
    }

    private void validateDisplayName(String displayName) {
        if (StringUtils.isBlank(displayName)) {
            throw new IllegalArgumentException("账号名称不能为空");
        }
        if (displayName.length() < 2 || displayName.length() > 50) {
            throw new IllegalArgumentException("账号名称长度必须在2-50字符之间");
        }
        if (!DISPLAY_NAME_PATTERN.matcher(displayName).matches()) {
            throw new IllegalArgumentException("账号名称包含非法字符");
        }
    }

    private void validateEmail(String email) {
        if (StringUtils.isBlank(email)) {
            throw new IllegalArgumentException("邮箱不能为空");
        }
        if (!securityService.isValidEmail(email)) {
            throw new IllegalArgumentException("邮箱格式不正确");
        }
        if (securityService.isTemporaryEmail(email)) {
            throw new IllegalArgumentException("不允许使用临时邮箱");
        }
    }

    private void validateSchool(String school) {
        if (StringUtils.isBlank(school)) {
            throw new IllegalArgumentException("账号所属学校不能为空");
        }
        if (!securityService.isValidSchoolName(school)) {
            throw new IllegalArgumentException("学校名称不合法");
        }
    }

    private void validateQq(String qq) {
        if (StringUtils.isBlank(qq)) {
            throw new IllegalArgumentException("QQ号不能为空");
        }
        if (!securityService.isValidQq(qq)) {
            throw new IllegalArgumentException("QQ号格式不正确");
        }
    }

    private void validateQqFriendLink(String qqFriendLink) {
        if (StringUtils.isBlank(qqFriendLink)) {
            return;
        }
        String error = QqLinkUtils.validate(qqFriendLink);
        if (error != null) {
            throw new IllegalArgumentException(error);
        }
    }
}
