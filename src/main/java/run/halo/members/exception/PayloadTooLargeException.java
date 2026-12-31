package run.halo.members.exception;

/**
 * 请求体或操作规模超过上限时抛出，由端点映射为 413 Payload Too Large。
 */
public class PayloadTooLargeException extends RuntimeException {

    public PayloadTooLargeException(String message) {
        super(message);
    }
}
