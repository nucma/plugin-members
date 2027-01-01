package run.halo.members;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

class MemberModelValidationTest {

    @Test
    void memberSpecDeclaresEnumAndFormatConstraints() throws Exception {
        var status = Member.MemberSpec.class.getDeclaredField("status")
            .getAnnotation(Pattern.class);
        assertEquals("^(PENDING|APPROVED|REJECTED|WITHDRAW_REQUESTED)$", status.regexp());
        assertEquals("PENDING", new Member.MemberSpec().getStatus());

        String joinedAt = Member.MemberSpec.class.getDeclaredField("joinedAt")
            .getAnnotation(Pattern.class).regexp();
        assertTrue(joinedAt.matches(".*\\\\d\\{4\\}-\\\\d\\{2\\}-\\\\d\\{2\\}.*"));

        assertEquals("^$|^red$|^gold$", Member.MemberSpec.class.getDeclaredField("badgeStyle")
            .getAnnotation(Pattern.class).regexp());
        assertEquals("^$|^classic$|^gold$", Member.MemberSpec.class.getDeclaredField("verifiedStyle")
            .getAnnotation(Pattern.class).regexp());
        assertEquals("^$|^\\d{5,12}$", Member.MemberSpec.class.getDeclaredField("qq")
            .getAnnotation(Pattern.class).regexp());
        assertTrue(Member.MemberSpec.class.getDeclaredField("displayName")
            .getAnnotation(Size.class).max() > 0);
    }

    @Test
    void memberGroupSpecRequiresNonBlankDisplayName() throws Exception {
        var displayName = MemberGroup.MemberGroupSpec.class.getDeclaredField("displayName");
        assertTrue(displayName.isAnnotationPresent(NotBlank.class));
        assertTrue(displayName.getAnnotation(Size.class).max() <= 100);
    }
}
