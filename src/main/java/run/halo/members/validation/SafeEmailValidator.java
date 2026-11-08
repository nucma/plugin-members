package run.halo.members.validation;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.util.StringUtils;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import run.halo.members.security.SecurityService;

/**
 * 安全邮箱验证器
 * 
 * @author Sky
 * @since 2.0.0
 */
public class SafeEmailValidator implements ConstraintValidator<SafeEmail, String> {
    
    @Autowired
    private SecurityService securityService;
    
    private boolean allowTemporary;
    
    @Override
    public void initialize(SafeEmail constraintAnnotation) {
        this.allowTemporary = constraintAnnotation.allowTemporary();
    }
    
    @Override
    public boolean isValid(String email, ConstraintValidatorContext context) {
        if (!StringUtils.hasText(email)) {
            return false;
        }
        
        // 基本格式验证（口径收口在 SecurityService）
        if (!securityService.isValidEmail(email)) {
            context.disableDefaultConstraintViolation();
            context.buildConstraintViolationWithTemplate("邮箱格式不正确")
                .addConstraintViolation();
            return false;
        }
        
        // 检查是否为临时邮箱
        if (!allowTemporary && securityService.isTemporaryEmail(email)) {
            context.disableDefaultConstraintViolation();
            context.buildConstraintViolationWithTemplate("不允许使用临时邮箱")
                .addConstraintViolation();
            return false;
        }
        
        return true;
    }
}